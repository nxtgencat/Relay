import { getApiKey } from "../db/repos.ts";
import { AppError } from "../lib/errors.ts";
import { createApiKeyRequestSchema } from "../protocol/schemas.ts";
import { parseJsonBody } from "../lib/validate.ts";
import { createApiKey, listApiKeys, revokeApiKey } from "../services/keys.ts";
import {
  requireDb,
  requireScopeActor,
  type RouteCtx,
  jsonResponse,
} from "./shared.ts";

/**
 * API-key admin routes (admin session or `admin`-scoped key only —
 * wire.md §Credentials). Plaintext is returned exactly once at creation;
 * listings carry only the masked prefix display. Cross-account ids 404.
 */

export async function createApiKeyHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, createApiKeyRequestSchema);
  const actor = requireScopeActor(ctx, req, "admin");
  const created = createApiKey(
    requireDb(ctx),
    actor.accountId,
    body,
    ctx.clock,
  );
  return jsonResponse(
    {
      id: created.id,
      name: created.name,
      prefix: created.prefix,
      scopes: created.scopes,
      created_at: created.createdAt,
      key: created.plain,
    },
    201,
  );
}

export async function listApiKeysHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "admin");
  const rows = listApiKeys(requireDb(ctx), actor.accountId);
  return jsonResponse({
    items: rows.map((row) => ({
      id: row.id,
      name: row.name,
      prefix: row.prefix,
      scopes: row.scopes,
      created_at: row.createdAt,
      last_used_at: row.lastUsedAt,
      revoked_at: row.revokedAt,
    })),
  });
}

export async function revokeApiKeyHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "admin");
  const db = requireDb(ctx);
  const keyId = params["id"] ?? "";
  const row = getApiKey(db, keyId);
  if (row === undefined || row.accountId !== actor.accountId) {
    throw AppError.notFound("api key not found");
  }
  const revoked = revokeApiKey(db, keyId, ctx.clock);
  return jsonResponse({ id: revoked.id, revoked_at: revoked.revokedAt });
}
