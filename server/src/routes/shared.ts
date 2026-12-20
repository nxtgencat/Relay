import type { Db } from "../db/client.ts";
import {
  SESSION_COOKIE_NAME,
  requireScope,
  verifySession,
  type Actor,
  type DeviceActor,
  type Scope,
} from "../lib/auth.ts";
import type { Clock } from "../lib/clock.ts";
import { systemClock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { AppError } from "../lib/errors.ts";
import type { PublishFn } from "../lib/realtime.ts";
import {
  apiKeyLimiter,
  loginLimiter,
  pairingCompleteLimiter,
  pairingCreateLimiter,
  type FixedWindowLimiter,
  type TokenBucketLimiter,
} from "../lib/ratelimit.ts";
import {
  apiKeyHeader,
  bearerToken,
  clientIp,
  cookieValue,
} from "../lib/validate.ts";
import { authenticateDevice } from "../services/devices.ts";
import { authenticateApiKey } from "../services/keys.ts";
import type { MessageDeps } from "../services/messages.ts";

/**
 * Shared route context + actor resolution (units/server-api.md auth order:
 * device token -> scoped API key (`Authorization: Bearer` or `x-api-key`,
 * NEVER query) -> admin session cookie). Handlers follow the order
 * validate -> authorize -> service -> mapper; this module owns the middle
 * step plus rate-limit buckets (one limiter set per app instance).
 */

export interface RouteCtx {
  readonly version: string;
  readonly db: Db | undefined;
  readonly config: Config | undefined;
  readonly clock: Clock;
  readonly publish: PublishFn | undefined;
  readonly sessionSecret: string | undefined;
  readonly pairingCreateLimiter: FixedWindowLimiter;
  readonly pairingCompleteLimiter: FixedWindowLimiter;
  readonly loginLimiter: FixedWindowLimiter;
  /** Per-API-key token bucket (600/min, burst 60 by default). */
  readonly apiKeyLimiter: TokenBucketLimiter;
}

/** Structural slice of a Bun server used for WS upgrades + client IP. */
export interface UpgradeServer {
  upgrade(req: Request, opts: { readonly data: unknown }): boolean;
  requestIP?: (req: Request) => { readonly address: string } | null;
}

export function makeCtx(input: {
  readonly version: string;
  readonly db?: Db;
  readonly config?: Config;
  readonly clock?: Clock;
  readonly publish?: PublishFn;
  readonly sessionSecret?: string;
  /** Test/config override for the per-API-key bucket (prod defaults 600/60). */
  readonly apiRateLimit?: {
    readonly perMinute: number;
    readonly burst: number;
  };
}): RouteCtx {
  const perMinute =
    input.apiRateLimit?.perMinute ?? input.config?.apiRateLimitPerMinute;
  const burst = input.apiRateLimit?.burst ?? input.config?.apiRateLimitBurst;
  return {
    version: input.version,
    db: input.db,
    config: input.config,
    clock: input.clock ?? systemClock,
    publish: input.publish,
    sessionSecret: input.sessionSecret,
    pairingCreateLimiter: pairingCreateLimiter(),
    pairingCompleteLimiter: pairingCompleteLimiter(),
    loginLimiter: loginLimiter(),
    apiKeyLimiter:
      perMinute !== undefined && burst !== undefined
        ? apiKeyLimiter(perMinute, burst)
        : apiKeyLimiter(),
  };
}

export function requireDb(ctx: RouteCtx): Db {
  if (ctx.db === undefined || ctx.config === undefined) {
    throw AppError.internal("app not configured");
  }
  return ctx.db;
}

export function requireConfig(ctx: RouteCtx): Config {
  if (ctx.config === undefined || ctx.db === undefined) {
    throw AppError.internal("app not configured");
  }
  return ctx.config;
}

export function messageDeps(ctx: RouteCtx): MessageDeps {
  return {
    db: requireDb(ctx),
    clock: ctx.clock,
    config: requireConfig(ctx),
    ...(ctx.publish !== undefined ? { publish: ctx.publish } : {}),
  };
}

/**
 * Resolve the caller actor, or null when unauthenticated. A presented
 * bearer/x-api-key credential is authoritative: an invalid one yields null
 * (no silent downgrade to a session cookie also present on the request).
 */
export function resolveActor(ctx: RouteCtx, req: Request): Actor | null {
  const db = ctx.db;
  if (db === undefined) {
    return null;
  }
  const token = bearerToken(req) ?? apiKeyHeader(req);
  if (token !== null) {
    if (token.startsWith("rt_dev_")) {
      return authenticateDevice(db, token);
    }
    return authenticateApiKey(db, token, ctx.clock);
  }
  if (ctx.sessionSecret !== undefined) {
    const cookie = cookieValue(req, SESSION_COOKIE_NAME);
    if (cookie !== null) {
      const verified = verifySession(cookie, ctx.sessionSecret, ctx.clock);
      if (verified !== null) {
        return { kind: "admin-session", accountId: verified.accountId };
      }
    }
  }
  return null;
}

/**
 * Consume one token from the per-API-key bucket (api-key actors only;
 * device/session actors are not bucketed here). Exceeding the bucket is
 * 429 `rate_limited` with Retry-After (catalogs/errors.md).
 */
export function enforceApiKeyRateLimit(ctx: RouteCtx, actor: Actor): void {
  if (actor.kind !== "api-key") {
    return;
  }
  const result = ctx.apiKeyLimiter.take(actor.keyId, ctx.clock.now());
  if (!result.allowed) {
    throw AppError.rateLimited(result.retryAfterS);
  }
}

/** Any authenticated actor, else 401 (validation already happened). */
export function requireActor(ctx: RouteCtx, req: Request): Actor {
  const actor = resolveActor(ctx, req);
  if (actor === null) {
    throw AppError.unauthorized();
  }
  enforceApiKeyRateLimit(ctx, actor);
  return actor;
}

/** Actor passing `requireScope` (401 null, 403 insufficient scope). */
export function requireScopeActor(
  ctx: RouteCtx,
  req: Request,
  scope: Scope,
): Actor {
  const actor = resolveActor(ctx, req);
  requireScope(actor, scope);
  // requireScope throws for null/device actors, so actor is non-null here.
  enforceApiKeyRateLimit(ctx, actor as Actor);
  return actor as Actor;
}

/** Device-token actor for phone routes (401 unauthenticated, 403 other actors). */
export function requireDeviceActor(ctx: RouteCtx, req: Request): DeviceActor {
  const actor = resolveActor(ctx, req);
  if (actor === null) {
    throw AppError.unauthorized();
  }
  if (actor.kind !== "device") {
    throw AppError.forbiddenScope("device");
  }
  return actor;
}

/** Dashboard session actor (events WS, logout). Anything else -> 401. */
export function requireSessionActor(
  ctx: RouteCtx,
  req: Request,
): Extract<Actor, { kind: "admin-session" }> {
  const actor = resolveActor(ctx, req);
  if (actor === null || actor.kind !== "admin-session") {
    throw AppError.unauthorized();
  }
  return actor;
}

/** Throw 429 (with Retry-After) when the limiter denies this key. */
export function enforceRateLimit(
  limiter: FixedWindowLimiter,
  key: string,
  nowMs: number,
): void {
  const result = limiter.take(key, nowMs);
  if (!result.allowed) {
    throw AppError.rateLimited(result.retryAfterS);
  }
}

export function clientIpFor(req: Request, server?: UpgradeServer): string {
  return clientIp(req, server);
}

export function jsonResponse(body: unknown, status = 200): Response {
  return Response.json(body, { status });
}

/** One mounted route handler (returns undefined only after a WS upgrade). */
export type RouteHandler = (
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
) => Promise<Response | undefined>;
