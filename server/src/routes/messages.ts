import { countMessages } from "../db/repos.ts";
import { AppError } from "../lib/errors.ts";
import {
  bulkSendEnvelopeSchema,
  idempotencyKeySchema,
  listMessagesQuerySchema,
  resolveMessageRequestSchema,
  sendMessageRequestSchema,
  type ListMessagesQuery,
} from "../protocol/schemas.ts";
import { parseJsonBody, parseQuery } from "../lib/validate.ts";
import {
  bulkSend,
  cancelMessage,
  getMessage,
  listMessages,
  resolveMessage,
  sendMessage,
  type ListMessagesOptions,
} from "../services/messages.ts";
import {
  messageDeps,
  requireDb,
  requireScopeActor,
  type RouteCtx,
  jsonResponse,
} from "./shared.ts";

/**
 * Thin message handlers: validate (strict protocol Zod) -> authorize ->
 * service -> mapper/status. The messages service owns idempotency,
 * transitions, webhook enqueue, and after-commit `message.updated`
 * publishing — routes never re-emit those events.
 */

function idempotencyKey(req: Request): string {
  const header = req.headers.get("idempotency-key");
  const parsed = idempotencyKeySchema.safeParse(header ?? "");
  if (!parsed.success) {
    throw AppError.validation(
      "idempotency key required (8-128 printable ASCII)",
      { field: "Idempotency-Key" },
    );
  }
  return parsed.data;
}

export async function sendMessageHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, sendMessageRequestSchema);
  const key = idempotencyKey(req);
  const actor = requireScopeActor(ctx, req, "sms:send");
  const result = sendMessage(messageDeps(ctx), actor, body, key);
  return jsonResponse({ message: result.message }, result.replayed ? 200 : 201);
}

export async function bulkSendHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  // Outer envelope only: per-item schema/semantic failures are reported
  // inside the 202 results by the service (wire.md Round-3 bulk errors).
  const body = await parseJsonBody(req, bulkSendEnvelopeSchema);
  const key = idempotencyKey(req);
  const actor = requireScopeActor(ctx, req, "sms:send");
  const result = bulkSend(messageDeps(ctx), actor, body, key);
  return jsonResponse({ results: result.results }, 202);
}

function encodeCursor(cursor: { createdAt: number; id: string }): string {
  return `${cursor.createdAt}.${cursor.id}`;
}

function decodeCursor(raw: string): { createdAt: number; id: string } {
  const dot = raw.indexOf(".");
  const createdAt = dot > 0 ? Number(raw.slice(0, dot)) : Number.NaN;
  const id = dot > 0 ? raw.slice(dot + 1) : "";
  if (!Number.isInteger(createdAt) || createdAt < 0 || id === "") {
    throw AppError.validation("invalid cursor", { field: "cursor" });
  }
  return { createdAt, id };
}

export async function listMessagesHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const query = parseQuery(req, listMessagesQuerySchema);
  const actor = requireScopeActor(ctx, req, "sms:read");
  const db = requireDb(ctx);
  const deps = messageDeps(ctx);

  const filters = {
    state: query.state,
    direction: query.direction,
    deviceId: query.device_id,
    fromTs: query.from_ts ?? query.from,
    toTs: query.to_ts ?? query.to,
  } satisfies Omit<ListMessagesOptions, "limit" | "cursor">;
  const total = countMessages(db, { accountId: actor.accountId, ...filters });
  const limit = query.limit ?? 50;

  // Keyset cursor path (also exposed alongside the wire offset contract).
  if (query.cursor !== undefined) {
    if ((query.offset ?? 0) > 0) {
      throw AppError.validation("cursor and offset are mutually exclusive", {
        field: "cursor",
      });
    }
    const page = listMessages(deps, actor, {
      ...filters,
      limit,
      cursor: decodeCursor(query.cursor),
    });
    return jsonResponse({
      items: page.items,
      total,
      limit: page.limit,
      offset: 0,
      next_cursor:
        page.nextCursor !== null ? encodeCursor(page.nextCursor) : null,
    });
  }

  // Wire offset semantics over the keyset service: walk pages internally
  // (in <=200 chunks) discarding `offset` rows, then take the page.
  const offset = query.offset ?? 0;
  let cursor: { createdAt: number; id: string } | null = null;
  let remaining = offset;
  while (remaining > 0) {
    const chunk = Math.min(200, remaining);
    const walked = listMessages(deps, actor, {
      ...filters,
      limit: chunk,
      cursor,
    });
    if (walked.items.length === 0) {
      break;
    }
    remaining -= walked.items.length;
    cursor = walked.nextCursor;
    if (cursor === null) {
      break;
    }
  }
  const page = listMessages(deps, actor, { ...filters, limit, cursor });
  return jsonResponse({
    items: page.items,
    total,
    limit: page.limit,
    offset,
    next_cursor:
      page.nextCursor !== null ? encodeCursor(page.nextCursor) : null,
  });
}

export async function getMessageHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "sms:read");
  const message = getMessage(messageDeps(ctx), actor, params["id"] ?? "");
  return jsonResponse({ message });
}

export async function cancelMessageHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "sms:send");
  const { message } = cancelMessage(
    messageDeps(ctx),
    actor,
    params["id"] ?? "",
  );
  return jsonResponse({ message });
}

export async function resolveMessageHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const body = await parseJsonBody(req, resolveMessageRequestSchema);
  // Operator override is admin-only (wire.md Round-2).
  const actor = requireScopeActor(ctx, req, "admin");
  const { message } = resolveMessage(
    messageDeps(ctx),
    actor,
    params["id"] ?? "",
    body.outcome,
  );
  return jsonResponse({ message });
}

export type { ListMessagesQuery };
