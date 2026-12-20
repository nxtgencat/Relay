import { createHmac, randomBytes } from "node:crypto";

import type { Db } from "../db/client.ts";
import { getSetting, setSetting } from "../db/repos.ts";
import type { Config } from "./config.ts";
import { AppError } from "./errors.ts";
import { secretEquals } from "./tokens.ts";

/**
 * Authentication principals + authorization helpers (ADR-003, wire.md):
 * - `admin-session`: dashboard cookie (HMAC-signed, see below).
 * - `api-key`: scoped `rt_live_` token (services/keys.ts authenticates).
 * - `device`: `rt_dev_` credential (services/devices.ts authenticates).
 * Cross-account resource access is 404 (`assertSameAccount` / services),
 * never 403 — there is no account-existence oracle.
 */

/** Frozen API-key scope set (wire.md / foundations/security.md). */
export const SCOPES = [
  "sms:send",
  "sms:read",
  "devices:read",
  "webhooks:manage",
  "admin",
] as const;
export type Scope = (typeof SCOPES)[number];

export type Actor =
  | { readonly kind: "admin-session"; readonly accountId: string }
  | {
      readonly kind: "api-key";
      readonly accountId: string;
      readonly keyId: string;
      readonly scopes: readonly Scope[];
    }
  | {
      readonly kind: "device";
      readonly accountId: string;
      readonly deviceId: string;
    };

export type DeviceActor = Extract<Actor, { kind: "device" }>;

/**
 * Gate an API-key/session endpoint by scope.
 * - `null` actor (unauthenticated) -> 401 `unauthorized`.
 * - Admin sessions and keys holding the `admin` scope pass every scope.
 * - Device actors hold no API scopes -> 403 (device endpoints check the
 *   actor kind instead of scopes).
 * - Otherwise the key must list `scope` -> else 403 `scope_required`.
 */
export function requireScope(actor: Actor | null, scope: Scope): void {
  if (actor === null) {
    throw AppError.unauthorized();
  }
  if (actor.kind === "admin-session") {
    return;
  }
  if (actor.kind === "api-key") {
    if (actor.scopes.includes("admin") || actor.scopes.includes(scope)) {
      return;
    }
    throw AppError.forbiddenScope(scope);
  }
  throw AppError.forbiddenScope(scope);
}

/** Cross-account access is indistinguishable from missing: 404 not_found. */
export function assertSameAccount(actor: Actor, accountId: string): void {
  if (actor.accountId !== accountId) {
    throw AppError.notFound();
  }
}

// ---------------------------------------------------------- session cookie

/** Dashboard session cookie name (wire.md API.auth-login). */
export const SESSION_COOKIE_NAME = "relay_session";
/** Session lifetime: 24h (wire.md API.auth-login). */
export const SESSION_TTL_MS = 86_400_000;

const SESSION_SECRET_SETTING_KEY = "session_secret";
const ADMIN_PASSWORD_HASH_SETTING_KEY = "admin_password_hash";

/**
 * Resolve the session HMAC key: `CFG.session_secret` when configured
 * (loadConfig enforces >= 32 chars), otherwise a secret generated on first
 * use and persisted in DB.settings (`session_secret`) so cookies survive
 * restarts.
 */
export function resolveSessionSecret(db: Db, config: Config): string {
  if (config.sessionSecret !== undefined) {
    return config.sessionSecret;
  }
  const stored = getSetting(db, SESSION_SECRET_SETTING_KEY);
  if (stored !== undefined) {
    return stored;
  }
  const generated = randomBytes(32).toString("base64url");
  setSetting(db, SESSION_SECRET_SETTING_KEY, generated);
  return generated;
}

/**
 * Sign a session value: `<exp>.<accountId>.<base64url HMAC-SHA256>` where
 * the HMAC payload is exactly `exp|accountId` (wire.md) and `exp` is
 * epoch-ms (now + 24h from the injected clock).
 */
export function signSession(
  accountId: string,
  secret: string,
  clock: { now(): number },
): string {
  const exp = clock.now() + SESSION_TTL_MS;
  const payload = `${exp}|${accountId}`;
  const signature = createHmac("sha256", secret)
    .update(payload, "utf8")
    .digest("base64url");
  return `${exp}.${accountId}.${signature}`;
}

/**
 * Verify a session value. Returns `{accountId, exp}` or `null` for any
 * malformed, tampered, wrongly-signed, or expired value (no oracle).
 */
export function verifySession(
  value: string,
  secret: string,
  clock: { now(): number },
): { readonly accountId: string; readonly exp: number } | null {
  const firstDot = value.indexOf(".");
  const lastDot = value.lastIndexOf(".");
  if (firstDot <= 0 || lastDot <= firstDot) {
    return null;
  }
  const expText = value.slice(0, firstDot);
  const accountId = value.slice(firstDot + 1, lastDot);
  const signature = value.slice(lastDot + 1);
  if (accountId === "" || signature === "") {
    return null;
  }
  const exp = Number(expText);
  if (!Number.isInteger(exp) || exp <= clock.now()) {
    return null;
  }
  const expected = createHmac("sha256", secret)
    .update(`${expText}|${accountId}`, "utf8")
    .digest("base64url");
  if (!secretEquals(signature, expected)) {
    return null;
  }
  return { accountId, exp };
}

/** `Set-Cookie` value for the session cookie (HttpOnly, SameSite=Lax). */
export function buildSessionCookie(
  value: string,
  opts: { readonly secure: boolean },
): string {
  const maxAgeS = Math.floor(SESSION_TTL_MS / 1000);
  const secure = opts.secure ? "; Secure" : "";
  return (
    `${SESSION_COOKIE_NAME}=${value}; HttpOnly; SameSite=Lax; Path=/; ` +
    `Max-Age=${maxAgeS}${secure}`
  );
}

/** `Set-Cookie` value that clears the session cookie. */
export function clearSessionCookie(opts: { readonly secure: boolean }): string {
  const secure = opts.secure ? "; Secure" : "";
  return (
    `${SESSION_COOKIE_NAME}=; HttpOnly; SameSite=Lax; Path=/; ` +
    `Max-Age=0${secure}`
  );
}

// ------------------------------------------------------------ admin password

/**
 * Verify a dashboard login password against the argon2id hash seeded by
 * `bootstrapAccount` (services/devices.ts) in DB.settings. Returns false
 * when no admin password has been seeded (e.g. LAN mode without one).
 */
export async function verifyAdminPassword(
  db: Db,
  password: string,
): Promise<boolean> {
  const hash = getSetting(db, ADMIN_PASSWORD_HASH_SETTING_KEY);
  if (hash === undefined) {
    return false;
  }
  return Bun.password.verify(password, hash);
}
