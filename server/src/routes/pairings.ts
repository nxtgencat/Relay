import { AppError } from "../lib/errors.ts";
import {
  createPairingRequestSchema,
  deviceInfoRequestSchema,
  sasConfirmRequestSchema,
} from "../protocol/schemas.ts";
import { bearerToken, parseJsonBody } from "../lib/validate.ts";
import {
  completePairingStep1,
  confirmSas,
  createPairing,
  pollPairing,
} from "../services/devices.ts";
import {
  clientIpFor,
  enforceRateLimit,
  requireConfig,
  requireDb,
  requireScopeActor,
  type RouteCtx,
  type UpgradeServer,
  jsonResponse,
} from "./shared.ts";

/**
 * Pairing ceremony routes (wire.md API.create/complete/poll-pairing):
 * create + poll are admin-gated; complete (step1) and sas-confirm carry
 * the one-time pairing secret as a Bearer token. Per-IP token buckets:
 * create 5/min, complete(+confirm) 30/min (429 + Retry-After). The pairing
 * secret itself is never logged.
 */

function pairingSecret(req: Request): string {
  const token = bearerToken(req);
  if (token === null || token === "") {
    // Unified failure: a missing secret is indistinguishable from a wrong one.
    throw AppError.pairingInvalid();
  }
  return token;
}

export async function createPairingHandler(
  ctx: RouteCtx,
  req: Request,
  _params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response> {
  await parseJsonBody(req, createPairingRequestSchema, { allowEmpty: true });
  const actor = requireScopeActor(ctx, req, "admin");
  enforceRateLimit(
    ctx.pairingCreateLimiter,
    clientIpFor(req, server),
    ctx.clock.now(),
  );
  const config = requireConfig(ctx);
  const created = createPairing(requireDb(ctx), actor.accountId, ctx.clock, {
    ...(config.publicUrl !== undefined ? { publicUrl: config.publicUrl } : {}),
  });
  return jsonResponse(
    {
      pairing_id: created.pairingId,
      qr_payload: created.qrPayload,
      qr_svg: created.qrSvg,
      expires_at: created.expiresAt,
      sas_code: created.sasCode,
    },
    201,
  );
}

export async function pollPairingHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "admin");
  const poll = pollPairing(
    requireDb(ctx),
    actor.accountId,
    params["id"] ?? "",
    ctx.clock,
  );
  return jsonResponse({ state: poll.state, device_id: poll.deviceId });
}

export async function completePairingHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response> {
  const body = await parseJsonBody(req, deviceInfoRequestSchema);
  enforceRateLimit(
    ctx.pairingCompleteLimiter,
    clientIpFor(req, server),
    ctx.clock.now(),
  );
  const secret = pairingSecret(req);
  completePairingStep1(
    requireDb(ctx),
    params["id"] ?? "",
    secret,
    body,
    ctx.clock,
  );
  return jsonResponse({ sas_required: true });
}

export async function sasConfirmHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response> {
  const body = await parseJsonBody(req, sasConfirmRequestSchema);
  enforceRateLimit(
    ctx.pairingCompleteLimiter,
    clientIpFor(req, server),
    ctx.clock.now(),
  );
  const secret = pairingSecret(req);
  const confirmed = confirmSas(
    requireDb(ctx),
    params["id"] ?? "",
    secret,
    body.code,
    ctx.clock,
  );
  return jsonResponse(
    { device_id: confirmed.deviceId, credential: confirmed.credential },
    201,
  );
}
