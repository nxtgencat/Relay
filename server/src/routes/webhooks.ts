import {
  createWebhookRequestSchema,
  listWebhookDeliveriesQuerySchema,
  updateWebhookRequestSchema,
} from "../protocol/schemas.ts";
import { parseJsonBody, parseQuery } from "../lib/validate.ts";
import { listWebhookDeliveriesForAccount } from "../services/webhook-delivery.ts";
import {
  createWebhook,
  deleteWebhookRecord,
  listWebhooks,
  updateWebhook,
} from "../services/webhooks.ts";
import {
  requireConfig,
  requireDb,
  requireScopeActor,
  type RouteCtx,
  jsonResponse,
} from "./shared.ts";

/**
 * Webhook CRUD routes (`webhooks:manage`; wire.md Round-3 webhook CRUD):
 * create 201 `{webhook, secret?}` (secret only when generated/rotated),
 * list `{items}`, patch 200 `{webhook, secret?}`, delete 204. URL SSRF
 * validation (incl. one DNS block-check) lives in the service.
 */

function ownHost(req: Request): string {
  return new URL(req.url).host;
}

export async function createWebhookHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, createWebhookRequestSchema);
  const actor = requireScopeActor(ctx, req, "webhooks:manage");
  const result = await createWebhook(
    requireDb(ctx),
    requireConfig(ctx),
    actor.accountId,
    body,
    ctx.clock,
    ownHost(req),
  );
  return jsonResponse(
    {
      webhook: result.webhook,
      ...(result.secret !== undefined ? { secret: result.secret } : {}),
    },
    201,
  );
}

export async function listWebhooksHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "webhooks:manage");
  return jsonResponse({ items: listWebhooks(requireDb(ctx), actor.accountId) });
}

export async function updateWebhookHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const body = await parseJsonBody(req, updateWebhookRequestSchema);
  const actor = requireScopeActor(ctx, req, "webhooks:manage");
  const result = await updateWebhook(
    requireDb(ctx),
    requireConfig(ctx),
    actor.accountId,
    params["id"] ?? "",
    body,
    ownHost(req),
  );
  return jsonResponse({
    webhook: result.webhook,
    ...(result.secret !== undefined ? { secret: result.secret } : {}),
  });
}

/** GET /v1/webhooks/:id/deliveries — payload excluded (dashboard list). */
export async function listWebhookDeliveriesHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const query = parseQuery(req, listWebhookDeliveriesQuerySchema);
  const actor = requireScopeActor(ctx, req, "webhooks:manage");
  const items = listWebhookDeliveriesForAccount(
    requireDb(ctx),
    actor.accountId,
    params["id"] ?? "",
    query.limit ?? 50,
  );
  return jsonResponse({ items });
}

export async function deleteWebhookHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "webhooks:manage");
  deleteWebhookRecord(requireDb(ctx), actor.accountId, params["id"] ?? "");
  return new Response(null, { status: 204 });
}
