import { createHmac } from "node:crypto";
import { lookup } from "node:dns/promises";
import { isIP } from "node:net";
import type { Logger } from "@logtape/logtape";

import type { Db } from "../db/client.ts";
import {
  claimWebhookDelivery,
  getWebhook,
  listDueWebhookDeliveries,
  listWebhookDeliveries,
  reclaimWebhookDelivery,
  updateWebhookDeliveryOutcome,
  type WebhookDeliveryRow,
} from "../db/repos.ts";
import type { Clock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { AppError } from "../lib/errors.ts";
import { getLogger } from "../lib/logger.ts";
import { decryptWebhookSecret, isBlockedAddress } from "./webhooks.ts";

/**
 * Webhook delivery drain (wire.md §Webhooks + Round-2/3 freezes): claims due
 * rows with a 5m lease, validates SSRF at delivery time (authoritative),
 * POSTs pin-IP (resolved IP in the URL, real Host header, TLS SNI = original
 * hostname) with HMAC signing, and schedules retries from `created_at`.
 *
 * Retry offsets are cumulative from first attempt and indexed by
 * attemptsMade (attempts incremented only when an HTTP attempt happens —
 * connect failures count too, so a permanently unresolvable host is bounded
 * by the 10-attempt budget): OFFSETS[1]=30s … OFFSETS[9]=48h is the 10th
 * attempt. 3xx/4xx (≠429) stop after the 4th POST; 429 Retry-After is a
 * floor capped at 1h (invalid ignored) over the scheduled offset.
 */

/** Cumulative offsets from created_at, indexed by attemptsMade (0 unused). */
export const RETRY_OFFSETS_MS = [
  0, 30_000, 120_000, 600_000, 2_700_000, 7_200_000, 21_600_000, 43_200_000,
  86_400_000, 172_800_000,
] as const;
export const MAX_ATTEMPTS = 10;
export const FOUR_XX_MAX_ATTEMPTS = 4;
export const CLAIM_LEASE_MS = 300_000;
export const RETRY_AFTER_CAP_MS = 3_600_000;

export interface WebhookDeliveryDeps {
  readonly db: Db;
  readonly config: Config;
  readonly clock: Clock;
  readonly logger?: Logger;
}

export interface DrainCounts {
  readonly claimed: number;
  readonly delivered: number;
  readonly retried: number;
  readonly dead: number;
}

export interface WebhookDeliveryDto {
  readonly id: string;
  readonly event_type: string;
  readonly attempts: number;
  readonly last_status: string | null;
  readonly status: WebhookDeliveryRow["status"];
  readonly next_attempt_at: number;
  readonly created_at: number;
}

export function toWebhookDeliveryDto(
  row: WebhookDeliveryRow,
): WebhookDeliveryDto {
  return {
    id: row.id,
    event_type: row.eventType,
    attempts: row.attempts,
    last_status: row.lastStatus,
    status: row.status,
    next_attempt_at: row.nextAttemptAt,
    created_at: row.createdAt,
  };
}

/**
 * Deliveries list for the dashboard API: 404 for a missing/cross-account
 * webhook; payload deliberately excluded (snapshots may carry message
 * bodies for received events).
 */
export function listWebhookDeliveriesForAccount(
  db: Db,
  accountId: string,
  webhookId: string,
  limit = 50,
): WebhookDeliveryDto[] {
  const webhook = getWebhook(db, webhookId);
  if (webhook === undefined || webhook.accountId !== accountId) {
    throw AppError.notFound("webhook not found");
  }
  return listWebhookDeliveries(db, accountId, webhookId, limit).map(
    toWebhookDeliveryDto,
  );
}

/**
 * Frozen wire signing (wire.md §Webhooks): signed string
 * `"<unix-seconds>.<rawBody>"`, HMAC-SHA256 hex under the webhook secret
 * (utf8 bytes when given as a string). Returns the full
 * `X-Relay-Signature` header value `t=<sec>,v1=<hex>`.
 */
export function signWebhookPayload(
  secret: string | Buffer,
  timestampSec: number,
  body: string,
): string {
  const v1 = createHmac("sha256", secret)
    .update(`${timestampSec}.${body}`)
    .digest("hex");
  return `t=${timestampSec},v1=${v1}`;
}

type FetchFn = (input: string, init: BunFetchRequestInit) => Promise<Response>;

function logOf(deps: WebhookDeliveryDeps): Logger {
  return deps.logger ?? getLogger(["relay", "webhooks"]);
}

/** Log-safe error code only — never messages, URLs, bodies, or secrets. */
function errorCode(err: unknown): string {
  if (err !== null && typeof err === "object") {
    const code = (err as { readonly code?: unknown }).code;
    if (typeof code === "string" && code !== "") {
      return code;
    }
    if (err instanceof Error && err.name !== "") {
      return err.name;
    }
  }
  return "error";
}

function failureKind(err: unknown): "timeout" | "network_error" {
  if (err !== null && typeof err === "object") {
    const name = (err as { readonly name?: unknown }).name;
    if (name === "TimeoutError" || name === "AbortError") {
      return "timeout";
    }
  }
  return "network_error";
}

/** Retry-After (delta-seconds or HTTP-date) in ms from `now`; invalid → null. */
function parseRetryAfterMs(value: string | null, now: number): number | null {
  if (value === null) {
    return null;
  }
  const trimmed = value.trim();
  if (/^\d+$/.test(trimmed)) {
    const seconds = Number(trimmed);
    return Number.isSafeInteger(seconds) ? seconds * 1000 : null;
  }
  const parsed = Date.parse(trimmed);
  if (!Number.isFinite(parsed)) {
    return null;
  }
  const ms = parsed - now;
  return ms > 0 ? ms : null;
}

function bracketIp(address: string): string {
  return isIP(address) === 6 ? `[${address}]` : address;
}

async function resolveAddresses(
  url: URL,
): Promise<{ readonly addresses: string[]; readonly hostname: string }> {
  const hostname = url.hostname.replace(/^\[|\]$/g, "");
  if (isIP(hostname) !== 0) {
    return { addresses: [hostname], hostname };
  }
  const resolved = await lookup(hostname, { all: true, verbatim: true });
  return { addresses: resolved.map((r) => r.address), hostname };
}

interface OutcomeWriter {
  dead(token: string, attempts: number): void;
  retryable(attemptsMade: number, lastStatus: string, next: number): void;
}

function makeWriter(
  deps: WebhookDeliveryDeps,
  row: WebhookDeliveryRow,
  counts: { delivered: number; retried: number; dead: number },
): OutcomeWriter {
  const write = (patch: Parameters<typeof updateWebhookDeliveryOutcome>[2]) =>
    updateWebhookDeliveryOutcome(deps.db, row.id, patch);
  return {
    dead(token, attempts) {
      write({
        status: "dead",
        attempts,
        lastStatus: token,
        nextAttemptAt: row.nextAttemptAt,
        leaseExpiresAt: null,
      });
      counts.dead += 1;
    },
    retryable(attemptsMade, lastStatus, next) {
      write({
        status: "pending",
        attempts: attemptsMade,
        lastStatus,
        nextAttemptAt: next,
        leaseExpiresAt: null,
      });
      counts.retried += 1;
    },
  };
}

/** Schedule after a retryable failure (5xx/network/timeout/DNS). */
function scheduleRetryable(
  row: WebhookDeliveryRow,
  now: number,
  attemptsMade: number,
  lastStatus: string,
  writer: OutcomeWriter,
): void {
  if (attemptsMade >= MAX_ATTEMPTS) {
    writer.dead(lastStatus, attemptsMade);
    return;
  }
  const offset = RETRY_OFFSETS_MS[attemptsMade] ?? RETRY_OFFSETS_MS[9]!;
  const next = Math.max(row.createdAt + offset, now + 1000);
  writer.retryable(attemptsMade, lastStatus, next);
}

async function processClaimed(
  deps: WebhookDeliveryDeps,
  row: WebhookDeliveryRow,
  now: number,
  doFetch: FetchFn,
  counts: { delivered: number; retried: number; dead: number },
): Promise<void> {
  const writer = makeWriter(deps, row, counts);
  const webhook = getWebhook(deps.db, row.webhookId);
  if (webhook === undefined) {
    writer.dead("webhook_gone", row.attempts);
    return;
  }
  if (webhook.enabled !== 1) {
    // Disabled between listing and claiming: hand the row back untouched.
    updateWebhookDeliveryOutcome(deps.db, row.id, {
      status: "pending",
      attempts: row.attempts,
      lastStatus: row.lastStatus,
      nextAttemptAt: row.nextAttemptAt,
      leaseExpiresAt: null,
    });
    return;
  }

  let secret: string;
  try {
    secret = decryptWebhookSecret(deps.db, deps.config, webhook.secretEnc);
  } catch {
    writer.dead("secret_error", row.attempts);
    return;
  }

  // Delivery-time URL validation (authoritative SSRF gate; own-host is a
  // create-time check — no request host exists here).
  let url: URL | undefined;
  try {
    url = new URL(webhook.url);
  } catch {
    url = undefined;
  }
  const schemeOk =
    url !== undefined &&
    (deps.config.lanMode
      ? url.protocol === "http:" || url.protocol === "https:"
      : url.protocol === "https:");
  if (
    url === undefined ||
    !schemeOk ||
    url.hostname === "" ||
    url.username !== "" ||
    url.password !== ""
  ) {
    writer.dead("ssrf_blocked", row.attempts);
    return;
  }

  let addresses: readonly string[];
  let hostname: string;
  try {
    const resolved = await resolveAddresses(url);
    addresses = resolved.addresses;
    hostname = resolved.hostname;
  } catch {
    // DNS failure counts as a (bounded) network attempt — an HTTP attempt
    // was effectively made against a name that no longer resolves.
    scheduleRetryable(row, now, row.attempts + 1, "network_error", writer);
    return;
  }
  if (addresses.length === 0) {
    scheduleRetryable(row, now, row.attempts + 1, "network_error", writer);
    return;
  }
  if (
    !deps.config.lanMode &&
    addresses.some((addr) => isBlockedAddress(addr))
  ) {
    writer.dead("ssrf_blocked", row.attempts);
    return;
  }

  const attemptsMade = row.attempts + 1;
  const t = Math.floor(deps.clock.now() / 1000);
  const headers: Record<string, string> = {
    Host: url.host,
    "Content-Type": "application/json",
    "X-Relay-Signature": signWebhookPayload(secret, t, row.payloadJson),
    "X-Relay-Event": row.eventType,
    "X-Relay-Delivery-Id": row.id,
    "X-Relay-Timestamp": `${t}`,
  };
  const portPart = url.port !== "" ? `:${url.port}` : "";

  let response: Response | undefined;
  let lastKind: "timeout" | "network_error" = "network_error";
  for (const address of addresses) {
    const pinned = `${url.protocol}//${bracketIp(address)}${portPart}${url.pathname}${url.search}`;
    try {
      response = await doFetch(pinned, {
        method: "POST",
        headers,
        body: row.payloadJson,
        proxy: false,
        redirect: "manual",
        signal: AbortSignal.timeout(deps.config.webhookTimeoutMs),
        ...(url.protocol === "https:" ? { tls: { serverName: hostname } } : {}),
      });
      break;
    } catch (err) {
      lastKind = failureKind(err);
    }
  }
  if (response === undefined) {
    scheduleRetryable(row, now, attemptsMade, lastKind, writer);
    return;
  }

  // Opaqueredirect-style zero status (non-Bun runtimes) reads as a 3xx stop.
  const status = response.status === 0 ? 302 : response.status;
  const retryAfterMs =
    status === 429
      ? parseRetryAfterMs(response.headers.get("retry-after"), now)
      : null;
  try {
    await response.body?.cancel();
  } catch {
    // Discarding the body is best-effort; the outcome is already decided.
  }

  if (status >= 200 && status < 300) {
    updateWebhookDeliveryOutcome(deps.db, row.id, {
      status: "delivered",
      attempts: attemptsMade,
      lastStatus: `${status}`,
      nextAttemptAt: row.nextAttemptAt,
      leaseExpiresAt: null,
    });
    counts.delivered += 1;
    return;
  }
  if (status === 429) {
    if (attemptsMade >= MAX_ATTEMPTS) {
      writer.dead("429", attemptsMade);
      return;
    }
    const offset = RETRY_OFFSETS_MS[attemptsMade] ?? RETRY_OFFSETS_MS[9]!;
    let next = row.createdAt + offset;
    if (retryAfterMs !== null) {
      next = Math.max(next, now + Math.min(retryAfterMs, RETRY_AFTER_CAP_MS));
    }
    next = Math.max(next, now + 1000);
    writer.retryable(attemptsMade, "429", next);
    return;
  }
  if (status >= 300 && status < 500) {
    if (attemptsMade >= FOUR_XX_MAX_ATTEMPTS) {
      writer.dead(`${status}`, attemptsMade);
      return;
    }
    const offset = RETRY_OFFSETS_MS[attemptsMade]!;
    const next = Math.max(row.createdAt + offset, now + 1000);
    writer.retryable(attemptsMade, `${status}`, next);
    return;
  }
  scheduleRetryable(row, now, attemptsMade, `${status}`, writer);
}

/**
 * Drain due deliveries (30s tick co-located with the sweeper in index.ts —
 * the accepted simplification vs immediate-on-enqueue). Never throws:
 * per-row failures are logged by error code only, and a row whose outcome
 * write failed stays `claimed` until its lease expires, then is reclaimed.
 */
export async function drainDueWebhooks(
  deps: WebhookDeliveryDeps,
  now: number = deps.clock.now(),
  limit = 50,
): Promise<DrainCounts> {
  const counts = { claimed: 0, delivered: 0, retried: 0, dead: 0 };
  const log = logOf(deps);

  // One FetchSession per drain (bounded keep-alive pool; @types/bun exposes
  // Bun.FetchSession and Bun 1.5 constructs it — per-request proxy:false and
  // redirect:"manual" still apply). Falls back to plain fetch if unavailable.
  let session: InstanceType<typeof Bun.FetchSession> | undefined;
  try {
    session = new Bun.FetchSession({ keepAlive: { idleTimeout: 30 } });
  } catch {
    session = undefined;
  }
  const doFetch: FetchFn =
    session !== undefined
      ? (session.fetch as FetchFn)
      : (fetch as unknown as FetchFn);

  try {
    const due = listDueWebhookDeliveries(deps.db, now, limit);
    const leaseExpiresAt = now + CLAIM_LEASE_MS;
    for (const candidate of due) {
      let claimed: WebhookDeliveryRow | undefined;
      try {
        claimed =
          claimWebhookDelivery(deps.db, candidate.id, leaseExpiresAt, now) ??
          reclaimWebhookDelivery(deps.db, candidate.id, leaseExpiresAt, now);
      } catch (err) {
        log.error("webhook claim failed", {
          code: errorCode(err),
          delivery_id: candidate.id,
        });
        continue;
      }
      if (claimed === undefined) {
        continue; // lost the claim race
      }
      counts.claimed += 1;
      try {
        await processClaimed(deps, claimed, now, doFetch, counts);
      } catch (err) {
        log.error("webhook delivery failed", {
          code: errorCode(err),
          delivery_id: claimed.id,
        });
      }
    }
  } catch (err) {
    log.error("webhook drain failed", { code: errorCode(err) });
  } finally {
    try {
      session?.close();
    } catch {
      // Session teardown is best-effort.
    }
  }
  return counts;
}
