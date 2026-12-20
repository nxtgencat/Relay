import {
  buildSessionCookie,
  clearSessionCookie,
  signSession,
  verifyAdminPassword,
} from "../lib/auth.ts";
import { AppError } from "../lib/errors.ts";
import { loginRequestSchema } from "../protocol/schemas.ts";
import { parseJsonBody } from "../lib/validate.ts";
import { PRIMARY_ACCOUNT_ID } from "../services/devices.ts";
import {
  clientIpFor,
  enforceRateLimit,
  requireDb,
  requireSessionActor,
  type RouteCtx,
  type UpgradeServer,
} from "./shared.ts";

/**
 * Dashboard session auth (wire.md API.auth-login/logout): login verifies
 * the admin password (argon2id, seeded by bootstrapAccount) and sets the
 * 24h HMAC `relay_session` cookie; logout requires a valid session and
 * clears it. Login is per-IP rate limited (10/min).
 */

function isSecureRequest(req: Request): boolean {
  return new URL(req.url).protocol === "https:";
}

export async function loginHandler(
  ctx: RouteCtx,
  req: Request,
  _params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response> {
  const body = await parseJsonBody(req, loginRequestSchema);
  if (ctx.sessionSecret === undefined) {
    throw AppError.internal("app not configured");
  }
  enforceRateLimit(ctx.loginLimiter, clientIpFor(req, server), ctx.clock.now());
  const ok = await verifyAdminPassword(requireDb(ctx), body.password);
  if (!ok) {
    throw AppError.unauthorized("invalid credentials");
  }
  const value = signSession(PRIMARY_ACCOUNT_ID, ctx.sessionSecret, ctx.clock);
  return Response.json(
    { status: "ok" },
    {
      status: 200,
      headers: {
        "set-cookie": buildSessionCookie(value, {
          secure: isSecureRequest(req),
        }),
      },
    },
  );
}

export async function logoutHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  requireSessionActor(ctx, req);
  return Response.json(
    { status: "ok" },
    {
      status: 200,
      headers: {
        "set-cookie": clearSessionCookie({ secure: isSecureRequest(req) }),
      },
    },
  );
}
