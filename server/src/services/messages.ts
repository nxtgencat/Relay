import { createHash } from "node:crypto";
import type { Logger } from "@logtape/logtape";
import { parsePhoneNumberFromString } from "libphonenumber-js/max";
import { z } from "zod";

import type { Db } from "../db/client.ts";
import {
  claimMessageRow,
  getAccount,
  getDevice,
  getIdempotencyByMessageId,
  getIdempotencyKey,
  getInboundByDedupe,
  getMessage as getMessageRow,
  insertIdempotencyKey,
  insertInboundMessage,
  insertMessage,
  insertMessageEvent,
  listClaimCandidates,
  listMessageEvents,
  listMessages as listMessageRows,
  updateDevice,
  updateIdempotencyKey,
  updateMessage,
  type DbOrTx,
  type DeviceRow,
  type IdempotencyKeyRow,
  type MessageRow,
} from "../db/repos.ts";
import {
  DIRECTIONS,
  MSG_STATES,
  type Direction,
  type MsgState as DbMsgState,
} from "../db/schema/index.ts";
import {
  EFFECTS,
  RETRYABLE_ERROR_CODES,
  transition,
  type Effect,
  type MsgEvent,
  type MsgState,
  type PartReport,
  type PartsAccumulated,
  type ReportDimension,
} from "../domain/message-state.ts";
import type { Clock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { AppError } from "../lib/errors.ts";
import { getLogger } from "../lib/logger.ts";
import { newId } from "../lib/ids.ts";
import { enqueueEvents, type WebhookEventType } from "./webhooks.ts";

/**
 * Messages service (wire.md endpoint contracts + Round-2/3 freezes):
 * send/bulk with Idempotency-Key storage, pull-claim with pacing, part
 * reports aggregated through the pure domain machine, cancel/resolve,
 * keyset list/get, and inbound mirroring. Webhook rows are enqueued in
 * the same transaction as each transition; HTTP delivery is a later
 * milestone. After a committing transition the injected `publish` (Task 6
 * realtime wire-up) receives a `message.updated` on the account topic —
 * routes must not publish the same event again.
 *
 * Documented interpretations where the wire text is ambiguous:
 * - Send-time `slot:N` validation against heartbeat SIM inventory happens
 *   only for device-targeted sends and only when inventory is known
 *   (`sims_json` parses to an array, possibly empty). Unknown inventory
 *   (NULL/corrupt) accepts the ref and the phone validates (`no_sim`).
 * - Pool `slot:N` messages are filtered at claim time against the claiming
 *   device's inventory; `sub:N` pool refs are not server-filtered (the
 *   phone reports `no_sim` for an unresolvable explicit sub).
 * - Inbound mirror rows have no recipient address on record: `to_addr` is
 *   stored as "" and the DTO maps it back to `to: null` for direction=in.
 */

export type PublishFn = (topic: string, payload: unknown) => void;

export interface MessageDeps {
  readonly db: Db;
  readonly clock: Clock;
  readonly config: Config;
  readonly logger?: Logger;
  readonly publish?: PublishFn;
}

export interface AccountActor {
  readonly accountId: string;
}

export interface DeviceRef {
  readonly accountId: string;
  readonly deviceId: string;
}

export const CLAIM_LEASE_MS = 15 * 60_000;
export const IDEMPOTENCY_TERMINAL_RETENTION_MS = 7 * 24 * 60 * 60_000;
export const SINGLE_SEND_PATH = "POST /v1/messages";
export const BULK_SEND_PATH = "POST /v1/messages/bulk";

const MAX_BODY_CHARS = 1600;
const MAX_PARTS = 10;
const MAX_SCHEDULE_AHEAD_MS = 7 * 24 * 60 * 60_000;
const MIN_TTL_SECONDS = 60;
const MAX_TTL_SECONDS = 604800;
const E164_REGEX = /^\+[1-9]\d{7,14}$/;
const SUBSCRIPTION_REF_REGEX = /^(default|slot:[0-3]|sub:\d+)$/;
const IDEMPOTENCY_KEY_REGEX = /^[\x21-\x7e]{8,128}$/;

function logOf(deps: MessageDeps): Logger {
  return deps.logger ?? getLogger(["relay", "messages"]);
}

// --------------------------------------------------------------------- DTO

export interface MessageDto {
  readonly id: string;
  readonly account_id: string;
  readonly device_id: string | null;
  readonly direction: Direction;
  readonly to: string | null;
  readonly from: string | null;
  readonly state: DbMsgState;
  readonly subscription_ref: string | null;
  readonly client_ref: string | null;
  readonly scheduled_at: number;
  readonly expires_at: number;
  readonly attempts: number;
  readonly error_code: string | null;
  readonly sent_at: number | null;
  readonly delivered_at: number | null;
  readonly received_at: number | null;
  readonly created_at: number;
  readonly updated_at: number;
  readonly body: string | null;
  /** Present only after the retention scrub sets body -> NULL. */
  readonly body_hash?: string;
}

export type ClaimedMessageDto = Omit<MessageDto, "account_id">;

/** Single DTO mapper (frozen wire fields; lease internals never leak). */
export function toMessageDto(row: MessageRow): MessageDto {
  const dto: MessageDto = {
    id: row.id,
    account_id: row.accountId,
    device_id: row.deviceId,
    direction: row.direction,
    to: row.direction === "in" && row.toAddr === "" ? null : row.toAddr,
    from: row.fromAddr,
    state: row.state,
    subscription_ref: row.subscriptionRef,
    client_ref: row.clientRef,
    scheduled_at: row.scheduledAt,
    expires_at: row.expiresAt,
    attempts: row.attempts,
    error_code: row.errorCode,
    sent_at: row.sentAt,
    delivered_at: row.deliveredAt,
    received_at: row.receivedAt,
    created_at: row.createdAt,
    updated_at: row.updatedAt,
    body: row.body,
  };
  if (row.body === null && row.bodyHash !== null) {
    return { ...dto, body_hash: row.bodyHash };
  }
  return dto;
}

export function toClaimedMessageDto(row: MessageRow): ClaimedMessageDto {
  const { account_id: _accountId, ...rest } = toMessageDto(row);
  void _accountId;
  return rest;
}

function messageWebhookData(
  row: MessageRow,
  at: number,
): Record<string, unknown> {
  const dto = toMessageDto(row);
  const data: Record<string, unknown> = {
    id: dto.id,
    to: dto.to,
    direction: dto.direction,
    state: dto.state,
    at,
  };
  if (dto.from !== null) {
    data["from"] = dto.from;
  }
  if (dto.device_id !== null) {
    data["device_id"] = dto.device_id;
  }
  if (dto.error_code !== null) {
    data["error"] = dto.error_code;
  }
  return data;
}

// ------------------------------------------------------- canonical hashing

/** Canonical JSON for fingerprints: recursive key-sort, no whitespace. */
export function canonicalJson(value: unknown): string {
  if (
    value === null ||
    typeof value === "number" ||
    typeof value === "boolean"
  ) {
    return JSON.stringify(value) ?? "null";
  }
  if (typeof value === "string") {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return `[${value.map((item) => canonicalJson(item)).join(",")}]`;
  }
  if (typeof value === "object") {
    const entries = Object.entries(value as Record<string, unknown>)
      .filter(([, v]) => v !== undefined)
      .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));
    const parts = entries.map(
      ([k, v]) => `${JSON.stringify(k)}:${canonicalJson(v)}`,
    );
    return `{${parts.join(",")}}`;
  }
  return "null";
}

/** fingerprint = SHA256(method+" "+path+"\n"+canonical(body)) per wire.md. */
export function computeFingerprint(path: string, input: unknown): string {
  return createHash("sha256")
    .update(`${path}\n${canonicalJson(input)}`, "utf8")
    .digest("hex");
}

function assertIdempotencyKey(key: string): void {
  if (typeof key !== "string" || !IDEMPOTENCY_KEY_REGEX.test(key)) {
    throw AppError.validation(
      "idempotency key required (8-128 printable ASCII)",
      {
        field: "Idempotency-Key",
      },
    );
  }
}

function isUniqueError(err: unknown): boolean {
  return err instanceof Error && /unique|constraint/i.test(err.message);
}

// ------------------------------------------------------------- segmentation

const GSM7_BASIC =
  "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#$¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
const GSM7_EXTENDED = "^{}\\[~]|€\f";
const GSM7_BASIC_SET: ReadonlySet<string> = new Set([...GSM7_BASIC]);
const GSM7_EXTENDED_SET: ReadonlySet<string> = new Set([...GSM7_EXTENDED]);

export interface SegmentationEstimate {
  readonly encoding: "gsm7" | "ucs2";
  /** Septets for GSM-7, UTF-16 code units for UCS-2. */
  readonly units: number;
  readonly parts: number;
}

/**
 * Server-side segmentation estimate (wire.md R3): GSM-7 when every char is
 * in the basic or extended alphabet (extended chars cost 2 septets; 160
 * single / 153 per part), otherwise UCS-2 (70 single / 67 per part).
 */
export function estimateSegmentation(body: string): SegmentationEstimate {
  let septets = 0;
  let gsm = true;
  for (const ch of body) {
    if (GSM7_BASIC_SET.has(ch)) {
      septets += 1;
    } else if (GSM7_EXTENDED_SET.has(ch)) {
      septets += 2;
    } else {
      gsm = false;
      break;
    }
  }
  if (gsm) {
    return {
      encoding: "gsm7",
      units: septets,
      parts: septets <= 160 ? 1 : Math.ceil(septets / 153),
    };
  }
  const units = body.length;
  return {
    encoding: "ucs2",
    units,
    parts: units <= 70 ? 1 : Math.ceil(units / 67),
  };
}

// ------------------------------------------------------------------ schemas

const subscriptionRefSchema = z
  .string()
  .regex(SUBSCRIPTION_REF_REGEX, "invalid subscription_ref");

const sendFields = {
  to: z.string().min(1),
  body: z.string().min(1),
  device_id: z.string().min(1).optional(),
  subscription_ref: subscriptionRefSchema.optional(),
  ttl_seconds: z.number().int().min(1).optional(),
  client_ref: z.string().min(1).max(128).optional(),
};

export const sendMessageInputSchema = z.strictObject({
  ...sendFields,
  scheduled_at: z.number().int().min(0).optional(),
});
export type SendInput = z.infer<typeof sendMessageInputSchema>;

export const bulkItemSchema = z.strictObject(sendFields);
export type BulkItemInput = z.infer<typeof bulkItemSchema>;

export const bulkSendInputSchema = z.strictObject({
  messages: z.array(z.unknown()).min(1).max(500),
});

const reportPartSchema = z.strictObject({
  index: z.number().int().min(0),
  result: z
    .string()
    .min(1)
    .max(64)
    .regex(/^(ok|[A-Z][A-Z0-9_]*)$/),
});

export const reportMessageInputSchema = z.strictObject({
  event: z.enum([
    "radio_started",
    "sent",
    "delivered",
    "failed",
    "duplicate_skip",
  ]),
  parts: z.array(reportPartSchema).max(MAX_PARTS),
  part_count: z.number().int().min(1).max(MAX_PARTS),
  at: z.number().int().min(0),
});
export type ReportInput = z.infer<typeof reportMessageInputSchema>;

export const inboundMessageInputSchema = z.strictObject({
  dedupe_key: z.string().min(1).max(256),
  from: z.string().min(1).max(64),
  body: z.string().min(1).max(10_000),
  received_at: z.number().int().min(0),
  subscription_ref: subscriptionRefSchema.optional(),
});
export type InboundInput = z.infer<typeof inboundMessageInputSchema>;

// --------------------------------------------------------------- small utils

function safePublish(deps: MessageDeps, topic: string, payload: unknown): void {
  if (deps.publish === undefined) {
    return;
  }
  try {
    deps.publish(topic, payload);
  } catch (err) {
    logOf(deps).warn("publish failed", {
      error: err instanceof Error ? err.message : "unknown error",
    });
  }
}

function publishMessageUpdated(deps: MessageDeps, row: MessageRow): void {
  safePublish(deps, `account:${row.accountId}`, {
    type: "message.updated",
    message: toMessageDto(row),
  });
}

/**
 * Publish `message.updated` for a committed row (sweeper use). Publish
 * failures are logged and swallowed — never fail a committed transition.
 */
export function publishMessageUpdatedSafe(
  deps: MessageDeps,
  row: MessageRow,
): void {
  publishMessageUpdated(deps, row);
}

function resolveDevice(db: DbOrTx, device: DeviceRef): DeviceRow {
  const row = getDevice(db, device.deviceId);
  if (
    row === undefined ||
    row.accountId !== device.accountId ||
    row.revokedAt !== null
  ) {
    throw AppError.unauthorized();
  }
  return row;
}

function touchDevice(db: DbOrTx, deviceId: string, now: number): void {
  updateDevice(db, deviceId, { lastSeenAt: now });
}

interface SimInfo {
  readonly slot: number;
  readonly sub_id: number;
}

/** Parsed SIM inventory; `null` means unknown (NULL/corrupt sims_json). */
function parseSims(simsJson: string | null): SimInfo[] | null {
  if (simsJson === null) {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(simsJson);
    if (!Array.isArray(parsed)) {
      return null;
    }
    const sims: SimInfo[] = [];
    for (const item of parsed as unknown[]) {
      if (typeof item !== "object" || item === null) {
        return null;
      }
      const rec = item as Record<string, unknown>;
      const slot = rec["slot"];
      const subId = rec["sub_id"];
      if (
        typeof slot !== "number" ||
        !Number.isInteger(slot) ||
        typeof subId !== "number" ||
        !Number.isInteger(subId)
      ) {
        return null;
      }
      sims.push({ slot, sub_id: subId });
    }
    return sims;
  } catch {
    return null;
  }
}

function parseParts(partsJson: string | null): PartsAccumulated {
  const empty: PartsAccumulated = { sent: {}, delivered: {} };
  if (partsJson === null) {
    return empty;
  }
  try {
    const parsed: unknown = JSON.parse(partsJson);
    if (typeof parsed !== "object" || parsed === null) {
      return empty;
    }
    const root = parsed as Record<string, unknown>;
    const out: PartsAccumulated = { sent: {}, delivered: {} };
    for (const dim of ["sent", "delivered"] as const) {
      const record = root[dim];
      if (typeof record !== "object" || record === null) {
        continue;
      }
      for (const [key, value] of Object.entries(
        record as Record<string, unknown>,
      )) {
        const idx = Number(key);
        if (Number.isInteger(idx) && idx >= 0 && typeof value === "string") {
          out[dim][idx] = value;
        }
      }
    }
    return out;
  } catch {
    return empty;
  }
}

function mergeParts(
  accumulated: PartsAccumulated,
  dimension: ReportDimension,
  parts: readonly PartReport[],
): PartsAccumulated {
  const merged: PartsAccumulated = {
    sent: { ...accumulated.sent },
    delivered: { ...accumulated.delivered },
  };
  for (const part of parts) {
    if (dimension === "delivered" && part.result === "RESULT_CANCELED") {
      continue;
    }
    const record = merged[dimension];
    if (record[part.index] === undefined) {
      record[part.index] = part.result;
    }
  }
  return merged;
}

const RETRYABLE_SET: ReadonlySet<string> = new Set(RETRYABLE_ERROR_CODES);

function firstTerminalErrorCode(
  merged: PartsAccumulated,
  event: MsgEvent,
): string | null {
  if (event.type === "report") {
    for (const dim of ["sent", "delivered"] as const) {
      for (let i = 0; i < event.partCount; i++) {
        const v = merged[dim][i];
        if (v !== undefined && v !== "ok" && !RETRYABLE_SET.has(v)) {
          return v;
        }
      }
    }
    for (const part of event.parts) {
      if (part.result !== "ok" && !RETRYABLE_SET.has(part.result)) {
        return part.result;
      }
    }
  }
  return null;
}

function firstRetryableCode(
  merged: PartsAccumulated,
  event: MsgEvent,
): string | null {
  const limit =
    event.type === "report"
      ? event.partCount
      : Math.max(
          Object.keys(merged.sent).length,
          Object.keys(merged.delivered).length,
        );
  for (const dim of ["sent", "delivered"] as const) {
    for (let i = 0; i < limit; i++) {
      const v = merged[dim][i];
      if (v !== undefined && RETRYABLE_SET.has(v)) {
        return v;
      }
    }
  }
  return null;
}

function lastRetryableCode(
  merged: PartsAccumulated,
  event: MsgEvent,
): string | null {
  if (event.type === "report") {
    for (let i = event.parts.length - 1; i >= 0; i--) {
      const part = event.parts[i];
      if (part !== undefined && RETRYABLE_SET.has(part.result)) {
        return part.result;
      }
    }
  }
  for (const dim of ["delivered", "sent"] as const) {
    const values = Object.values(merged[dim]);
    for (let i = values.length - 1; i >= 0; i--) {
      const v = values[i];
      if (v !== undefined && RETRYABLE_SET.has(v)) {
        return v;
      }
    }
  }
  return null;
}

/**
 * Entry time into `state`: the last message_events row whose to_state is
 * `state` from a different state (same-state part reports never reset
 * sweeper clocks — wire.md nit-fixes). Undefined when no such row exists.
 */
export function entryAtFor(
  db: DbOrTx,
  messageId: string,
  state: MsgState,
): number | undefined {
  const events = listMessageEvents(db, messageId);
  for (let i = events.length - 1; i >= 0; i--) {
    const ev = events[i];
    if (ev !== undefined && ev.toState === state && ev.fromState !== state) {
      return ev.at;
    }
  }
  return undefined;
}

// ----------------------------------------------------- transition applier

export interface TransitionOutcome {
  readonly row: MessageRow;
  readonly prevState: MsgState;
  readonly nextState: MsgState;
  readonly effects: readonly Effect[];
  readonly deduplicated: boolean;
  /** True when the transition was applied (state change or new parts). */
  readonly applied: boolean;
}

export interface ApplyTransitionOpts {
  readonly reason: string;
  /** Domain errors map to 400 validation_failed by default, 409 conflict. */
  readonly errorStatus?: 400 | 409;
}

const WEBHOOK_TRANSITION_STATES: ReadonlySet<MsgState> = new Set([
  "sent",
  "delivered",
  "failed",
  "unknown",
  "expired",
  "cancelled",
]);

/**
 * Apply one domain transition inside the caller's transaction: computes
 * ctx (entryAt from message_events, parsed parts), evaluates
 * `transition()`, persists state + effects, inserts the audit event, and
 * enqueues webhook + terminal-idempotency-expiry rows. Deduplicated
 * outcomes perform no writes. Throws AppError on domain errors.
 */
export function applyMessageTransition(
  tx: DbOrTx,
  config: Config,
  current: MessageRow,
  event: MsgEvent,
  now: number,
  opts: ApplyTransitionOpts,
): TransitionOutcome {
  const prev = current.state as MsgState;
  const accumulated = parseParts(current.partsJson);
  const result = transition(prev, event, {
    attempts: current.attempts,
    maxAttempts: config.maxSendAttempts,
    now,
    expiresAt: current.expiresAt,
    entryAt: entryAtFor(tx, current.id, prev),
    partsAccumulated: accumulated,
  });
  if ("error" in result) {
    if (opts.errorStatus === 409) {
      throw AppError.conflict("invalid state transition");
    }
    throw AppError.validation("invalid state transition", {
      from: prev,
      event: event.type,
    });
  }
  if (result.deduplicated === true) {
    return {
      row: current,
      prevState: prev,
      nextState: result.next,
      effects: result.effects,
      deduplicated: true,
      applied: false,
    };
  }

  const next = result.next;
  const effects = result.effects;
  const merged =
    event.type === "report"
      ? mergeParts(accumulated, event.dimension, event.parts)
      : accumulated;

  const patch: Partial<Omit<MessageRow, "id">> = {
    state: next,
    updatedAt: now,
  };
  if (effects.includes(EFFECTS.resetParts)) {
    patch.partsJson = "{}";
  } else if (event.type === "report") {
    patch.partsJson = JSON.stringify(merged);
  }
  if (effects.includes(EFFECTS.incrementAttempts)) {
    patch.attempts = current.attempts + 1;
  }
  if (effects.includes(EFFECTS.clearLease)) {
    patch.claimedBy = null;
    patch.claimedAt = null;
    patch.leaseExpiresAt = null;
  }
  if (
    prev === "claimed" &&
    (next === "sending" ||
      next === "sent" ||
      next === "delivered" ||
      next === "failed") &&
    current.claimedBy !== null
  ) {
    patch.deviceId = current.claimedBy;
  }
  if (next === "sent" && prev !== "sent") {
    patch.sentAt = now;
  }
  if (next === "delivered") {
    patch.deliveredAt = now;
  }
  if (effects.includes(EFFECTS.resetParts)) {
    patch.errorCode = lastRetryableCode(merged, event) ?? current.errorCode;
  } else if (next === "failed") {
    // Terminal error code wins; a mixed ok+retryable failure keeps the
    // retryable code that made the dimension fail.
    patch.errorCode =
      firstTerminalErrorCode(merged, event) ??
      firstRetryableCode(merged, event) ??
      current.errorCode;
  } else if (next === "sent" || next === "delivered") {
    patch.errorCode = null;
  }

  const updated = updateMessage(tx, current.id, patch);
  if (updated === undefined) {
    throw AppError.internal("message vanished during transition");
  }

  const stateChanged = next !== prev;
  if (stateChanged || event.type === "report") {
    insertMessageEvent(tx, {
      id: newId(),
      messageId: current.id,
      fromState: prev,
      toState: next,
      reason: opts.reason,
      at: now,
    });
  }

  if (stateChanged && WEBHOOK_TRANSITION_STATES.has(next)) {
    enqueueEvents(tx, current.accountId, [
      {
        type: `message.${next}` as WebhookEventType,
        at: now,
        messageId: current.id,
        deviceId: updated.deviceId ?? undefined,
        data: messageWebhookData(updated, now),
      },
    ]);
  }

  if (effects.includes(EFFECTS.terminal)) {
    const idem = getIdempotencyByMessageId(tx, current.id);
    if (idem !== undefined) {
      updateIdempotencyKey(tx, idem.accountId, idem.key, {
        expiresAt: now + IDEMPOTENCY_TERMINAL_RETENTION_MS,
      });
    }
  }

  return {
    row: updated,
    prevState: prev,
    nextState: next,
    effects,
    deduplicated: false,
    applied: true,
  };
}

// ------------------------------------------------------------ outbound build

interface OutboundFields {
  readonly to: string;
  readonly body: string;
  readonly device_id?: string;
  readonly subscription_ref?: string;
  readonly scheduled_at?: number;
  readonly ttl_seconds?: number;
  readonly client_ref?: string;
}

/**
 * Validate send semantics and build the (not yet inserted) message row.
 * Throws AppError 400 with `details.field` for phone/body/schedule/
 * device/subscription problems; unknown/revoked/cross-account device is a
 * 400 per wire R3 (`field: device_id`), never a bare 404.
 */
function buildOutboundRow(
  deps: MessageDeps,
  accountId: string,
  input: OutboundFields,
  now: number,
): MessageRow {
  if (getAccount(deps.db, accountId) === undefined) {
    throw AppError.notFound("account not found");
  }

  if (!E164_REGEX.test(input.to)) {
    throw AppError.validation("invalid phone number", { field: "to" });
  }
  const parsedPhone = parsePhoneNumberFromString(input.to);
  if (parsedPhone === undefined || !parsedPhone.isValid()) {
    throw AppError.validation("invalid phone number", { field: "to" });
  }

  const charCount = [...input.body].length;
  if (charCount < 1 || charCount > MAX_BODY_CHARS) {
    throw AppError.validation("body must be 1-1600 characters", {
      field: "body",
    });
  }
  const estimate = estimateSegmentation(input.body);
  if (estimate.parts > MAX_PARTS) {
    throw AppError.validation("body exceeds maximum of 10 parts", {
      field: "body",
    });
  }

  const ttlSeconds = Math.min(
    MAX_TTL_SECONDS,
    Math.max(
      MIN_TTL_SECONDS,
      input.ttl_seconds ?? deps.config.messageTtlSeconds,
    ),
  );
  const expiresAt = now + ttlSeconds * 1000;
  const scheduledAt = input.scheduled_at ?? now;
  if (scheduledAt > now + MAX_SCHEDULE_AHEAD_MS) {
    throw AppError.validation("scheduled_at is more than 7 days ahead", {
      field: "scheduled_at",
    });
  }
  if (expiresAt < scheduledAt + 60_000) {
    throw AppError.validation(
      "expires_at must be at least 60s after scheduled_at",
      { field: "scheduled_at" },
    );
  }

  let deviceRow: DeviceRow | undefined;
  if (input.device_id !== undefined) {
    deviceRow = getDevice(deps.db, input.device_id);
    if (
      deviceRow === undefined ||
      deviceRow.accountId !== accountId ||
      deviceRow.revokedAt !== null
    ) {
      throw AppError.validation(
        "device_id does not reference a usable device",
        {
          field: "device_id",
        },
      );
    }
    // Targeted slot validation vs heartbeat inventory (known inventory
    // only; unknown inventory accepts and the phone validates).
    const ref = input.subscription_ref;
    if (ref !== undefined && ref.startsWith("slot:")) {
      const slot = Number(ref.slice("slot:".length));
      const sims = parseSims(deviceRow.simsJson);
      if (sims !== null && !sims.some((s) => s.slot === slot)) {
        throw AppError.validation("subscription_ref slot not on device", {
          field: "subscription_ref",
        });
      }
    }
  }

  return {
    id: newId(),
    accountId,
    deviceId: input.device_id ?? null,
    direction: "out",
    toAddr: parsedPhone.number,
    fromAddr: null,
    body: input.body,
    bodyHash: null,
    subscriptionRef: input.subscription_ref ?? null,
    state: "pending",
    clientRef: input.client_ref ?? null,
    scheduledAt,
    expiresAt,
    attempts: 0,
    claimedBy: null,
    claimedAt: null,
    leaseExpiresAt: null,
    partsJson: null,
    sentAt: null,
    deliveredAt: null,
    errorCode: null,
    receivedAt: null,
    createdAt: now,
    updatedAt: now,
  };
}

function insertCreatedMessage(
  tx: DbOrTx,
  row: MessageRow,
  at: number,
): MessageRow {
  const inserted = insertMessage(tx, row);
  insertMessageEvent(tx, {
    id: newId(),
    messageId: row.id,
    fromState: null,
    toState: "pending",
    reason: "created",
    at,
  });
  return inserted;
}

// -------------------------------------------------------------- idempotency

interface SendResult {
  readonly message: MessageDto;
  readonly replayed: boolean;
}

function parseStoredSingle(responseJson: string | null): MessageDto {
  if (responseJson === null) {
    throw AppError.idempotencyInflight();
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(responseJson) as unknown;
  } catch {
    throw AppError.internal("corrupt stored idempotency response");
  }
  if (
    typeof parsed !== "object" ||
    parsed === null ||
    typeof (parsed as Record<string, unknown>)["message"] !== "object"
  ) {
    throw AppError.internal("corrupt stored idempotency response");
  }
  return (parsed as Record<string, unknown>)["message"] as MessageDto;
}

function resolveSingleExisting(
  row: IdempotencyKeyRow,
  fingerprint: string,
): SendResult {
  if (row.fingerprint !== fingerprint) {
    throw AppError.keyReused();
  }
  return { message: parseStoredSingle(row.responseJson), replayed: true };
}

export function sendMessage(
  deps: MessageDeps,
  actor: AccountActor,
  input: unknown,
  idempotencyKey: string,
): SendResult {
  assertIdempotencyKey(idempotencyKey);
  const parsed = sendMessageInputSchema.safeParse(input);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  const fingerprint = computeFingerprint(SINGLE_SEND_PATH, parsed.data);

  const existing = getIdempotencyKey(deps.db, actor.accountId, idempotencyKey);
  if (existing !== undefined) {
    return resolveSingleExisting(existing, fingerprint);
  }

  const now = deps.clock.now();
  const row = buildOutboundRow(deps, actor.accountId, parsed.data, now);
  const dto = toMessageDto(row);
  const responseJson = JSON.stringify({ message: dto });

  let result: SendResult;
  try {
    result = deps.db.transaction(
      (tx) => {
        const inserted = insertCreatedMessage(tx, row, now);
        insertIdempotencyKey(tx, {
          accountId: actor.accountId,
          key: idempotencyKey,
          fingerprint,
          messageId: inserted.id,
          batchId: null,
          responseJson,
          createdAt: now,
          expiresAt: null,
        });
        return { message: toMessageDto(inserted), replayed: false };
      },
      { behavior: "immediate" },
    );
  } catch (err) {
    if (!isUniqueError(err)) {
      throw err;
    }
    // Lost a concurrent insert race: re-read (wire freeze: retry the read
    // a few times, then surface inflight only if still unresolved).
    let rowAfter: IdempotencyKeyRow | undefined;
    for (let attempt = 0; attempt < 3; attempt++) {
      rowAfter = getIdempotencyKey(deps.db, actor.accountId, idempotencyKey);
      if (rowAfter !== undefined) {
        break;
      }
    }
    if (rowAfter === undefined) {
      throw AppError.idempotencyInflight();
    }
    return resolveSingleExisting(rowAfter, fingerprint);
  }
  publishMessageUpdated(deps, row);
  return result;
}

// ---------------------------------------------------------------------- bulk

export interface BulkItemResult {
  readonly index: number;
  readonly message_id?: string;
  readonly error?: { readonly code: string; readonly message: string };
}

export interface BulkResult {
  readonly results: readonly BulkItemResult[];
  readonly replayed: boolean;
  readonly batchId?: string;
}

function parseStoredBulk(responseJson: string | null): BulkItemResult[] {
  if (responseJson === null) {
    throw AppError.idempotencyInflight();
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(responseJson) as unknown;
  } catch {
    throw AppError.internal("corrupt stored idempotency response");
  }
  if (
    typeof parsed !== "object" ||
    parsed === null ||
    !Array.isArray((parsed as Record<string, unknown>)["results"])
  ) {
    throw AppError.internal("corrupt stored idempotency response");
  }
  return (parsed as Record<string, unknown>)["results"] as BulkItemResult[];
}

function resolveBulkExisting(
  row: IdempotencyKeyRow,
  fingerprint: string,
): BulkResult {
  if (row.fingerprint !== fingerprint) {
    throw AppError.keyReused();
  }
  return {
    results: parseStoredBulk(row.responseJson),
    replayed: true,
    batchId: row.batchId ?? undefined,
  };
}

export function bulkSend(
  deps: MessageDeps,
  actor: AccountActor,
  input: unknown,
  idempotencyKey: string,
): BulkResult {
  assertIdempotencyKey(idempotencyKey);
  const parsedOuter = bulkSendInputSchema.safeParse(input);
  if (!parsedOuter.success) {
    throw AppError.validation("validation failed");
  }
  if (getAccount(deps.db, actor.accountId) === undefined) {
    throw AppError.notFound("account not found");
  }
  const fingerprint = computeFingerprint(BULK_SEND_PATH, input);
  const items = parsedOuter.data.messages;

  const existing = getIdempotencyKey(deps.db, actor.accountId, idempotencyKey);
  if (existing !== undefined) {
    return resolveBulkExisting(existing, fingerprint);
  }

  const now = deps.clock.now();
  const batchId = newId();
  try {
    deps.db.transaction(
      (tx) => {
        insertIdempotencyKey(tx, {
          accountId: actor.accountId,
          key: idempotencyKey,
          fingerprint,
          messageId: null,
          batchId,
          responseJson: null,
          createdAt: now,
          expiresAt: null,
        });
      },
      { behavior: "immediate" },
    );
  } catch (err) {
    if (!isUniqueError(err)) {
      throw err;
    }
    const rowAfter = getIdempotencyKey(
      deps.db,
      actor.accountId,
      idempotencyKey,
    );
    if (rowAfter === undefined) {
      throw AppError.idempotencyInflight();
    }
    return resolveBulkExisting(rowAfter, fingerprint);
  }

  // Per-item transactions: a crash mid-batch leaves the batch row without
  // response_json, which replays as 409 inflight (simplest correct call).
  const results: BulkItemResult[] = [];
  for (const [index, item] of items.entries()) {
    try {
      const parsedItem = bulkItemSchema.safeParse(item);
      if (!parsedItem.success) {
        throw AppError.validation("validation failed");
      }
      const itemNow = deps.clock.now();
      const row = buildOutboundRow(
        deps,
        actor.accountId,
        parsedItem.data,
        itemNow,
      );
      const inserted = deps.db.transaction(
        (tx) => insertCreatedMessage(tx, row, itemNow),
        { behavior: "immediate" },
      );
      // After this item's transaction commits: same `message.updated`
      // payload as the single-send path, per created message.
      publishMessageUpdated(deps, inserted);
      results.push({ index, message_id: inserted.id });
    } catch (err) {
      if (err instanceof AppError) {
        results.push({
          index,
          error: { code: err.code, message: err.message },
        });
      } else {
        logOf(deps).error("bulk item failed", {
          error: err instanceof Error ? err.message : "unknown error",
          index,
        });
        results.push({
          index,
          error: { code: "internal", message: "internal error" },
        });
      }
    }
  }

  const completedAt = deps.clock.now();
  deps.db.transaction(
    (tx) => {
      updateIdempotencyKey(tx, actor.accountId, idempotencyKey, {
        responseJson: JSON.stringify({ results }),
        // Replay window: every bulk message reaches a terminal state within
        // its TTL (<=7d), after which the sweeper purges the row.
        expiresAt: completedAt + IDEMPOTENCY_TERMINAL_RETENTION_MS,
      });
    },
    { behavior: "immediate" },
  );
  return { results, replayed: false, batchId };
}

// ------------------------------------------------------------------ claim

interface TokenBucket {
  tokens: number;
  lastMs: number;
  capacity: number;
}

const pacingBuckets = new WeakMap<object, Map<string, TokenBucket>>();

function bucketFor(
  deps: MessageDeps,
  deviceId: string,
  capacity: number,
  now: number,
): TokenBucket {
  let byDevice = pacingBuckets.get(deps.db);
  if (byDevice === undefined) {
    byDevice = new Map<string, TokenBucket>();
    pacingBuckets.set(deps.db, byDevice);
  }
  let bucket = byDevice.get(deviceId);
  if (bucket === undefined) {
    bucket = { tokens: capacity, lastMs: now, capacity };
    byDevice.set(deviceId, bucket);
    return bucket;
  }
  if (bucket.capacity !== capacity) {
    bucket.capacity = capacity;
    bucket.tokens = Math.min(bucket.tokens, capacity);
  }
  if (now > bucket.lastMs) {
    const refill = ((now - bucket.lastMs) / 60_000) * capacity;
    bucket.tokens = Math.min(capacity, bucket.tokens + refill);
    bucket.lastMs = now;
  }
  return bucket;
}

export interface ClaimResult {
  readonly messages: readonly ClaimedMessageDto[];
  readonly retry_after_s?: number;
}

export function claimMessages(
  deps: MessageDeps,
  device: DeviceRef,
  max: number,
): ClaimResult {
  if (!Number.isInteger(max) || max < 1 || max > 50) {
    throw AppError.validation("max must be an integer in 1..50", {
      field: "max",
    });
  }
  const deviceRow = resolveDevice(deps.db, device);
  const capacity = deviceRow.smsPerMinute ?? deps.config.smsPerMinuteDefault;
  const now = deps.clock.now();
  const bucket = bucketFor(deps, device.deviceId, capacity, now);
  const allowance = Math.floor(bucket.tokens + 1e-9);

  const outcome = deps.db.transaction(
    (tx) => {
      const current = resolveDevice(tx, device);
      const sims = parseSims(current.simsJson);
      const isSlotEligible = (row: MessageRow): boolean => {
        const ref = row.subscriptionRef;
        if (ref === null || !ref.startsWith("slot:")) {
          return true;
        }
        const slot = Number(ref.slice("slot:".length));
        // Pool slot rule: claiming device inventory must contain the slot.
        return sims !== null && sims.some((s) => s.slot === slot);
      };
      const wantedTotal = Math.min(max, allowance);
      const batchSize = max * 3;
      const claimed: MessageRow[] = [];
      const seen = new Set<string>();
      let eligibleCount = 0;
      let lastBatchFull = false;
      // Loop candidate batches (excluding ids already examined) until the
      // pacing allowance is filled or candidates are exhausted — eligible
      // messages behind any number of slot-ineligible ones must not starve.
      while (claimed.length < wantedTotal) {
        const candidates = listClaimCandidates(tx, {
          accountId: device.accountId,
          deviceId: device.deviceId,
          now,
          limit: batchSize,
          excludeIds: [...seen],
        });
        if (candidates.length === 0) {
          lastBatchFull = false;
          break;
        }
        lastBatchFull = candidates.length === batchSize;
        for (const candidate of candidates) {
          seen.add(candidate.id);
          if (isSlotEligible(candidate)) {
            eligibleCount += 1;
          }
        }
        for (const candidate of candidates) {
          if (claimed.length >= wantedTotal) {
            break;
          }
          if (!isSlotEligible(candidate)) {
            continue;
          }
          const evaluated = transition(
            candidate.state as MsgState,
            { type: "claim" },
            {
              attempts: candidate.attempts,
              maxAttempts: deps.config.maxSendAttempts,
              now,
              expiresAt: candidate.expiresAt,
            },
          );
          if ("error" in evaluated || evaluated.next !== "claimed") {
            continue;
          }
          const claimedRow = claimMessageRow(
            tx,
            candidate.id,
            device.deviceId,
            now,
            now + CLAIM_LEASE_MS,
          );
          if (claimedRow === undefined) {
            continue; // lost a race despite BEGIN IMMEDIATE (other connection)
          }
          insertMessageEvent(tx, {
            id: newId(),
            messageId: candidate.id,
            fromState: "pending",
            toState: "claimed",
            reason: "claim",
            at: now,
          });
          claimed.push(claimedRow);
        }
        if (!lastBatchFull) {
          break; // candidates exhausted
        }
      }
      // Probe one more batch when no unclaimed eligible row is known yet
      // (allowance filled at a batch boundary, or allowance was 0 so the
      // loop never ran): more eligible work may remain undiscovered.
      let hasMoreEligible = eligibleCount > claimed.length;
      if (
        !hasMoreEligible &&
        claimed.length < max &&
        claimed.length >= allowance
      ) {
        const probe = listClaimCandidates(tx, {
          accountId: device.accountId,
          deviceId: device.deviceId,
          now,
          limit: batchSize,
          excludeIds: [...seen],
        });
        hasMoreEligible = probe.some(isSlotEligible);
      }
      touchDevice(tx, device.deviceId, now);
      return { claimed, eligibleCount, hasMoreEligible };
    },
    { behavior: "immediate" },
  );

  bucket.tokens = Math.max(0, bucket.tokens - outcome.claimed.length);

  const result: ClaimResult = {
    messages: outcome.claimed.map(toClaimedMessageDto),
  };
  // Pacing-limited (full or partial): fewer than requested were claimed
  // because the token allowance ran out while eligible work remains.
  const pacingLimited =
    outcome.claimed.length < max &&
    allowance < max &&
    outcome.claimed.length >= allowance &&
    outcome.hasMoreEligible;
  if (pacingLimited) {
    const retryAfterS = Math.max(
      1,
      Math.ceil(((1 - bucket.tokens) * 60_000) / capacity / 1000),
    );
    return { ...result, retry_after_s: retryAfterS };
  }
  return result;
}

// ------------------------------------------------------------------ report

export interface ReportResult {
  readonly message: MessageDto;
  readonly deduplicated: boolean;
}

function domainEventFromReport(report: ReportInput): MsgEvent {
  switch (report.event) {
    case "radio_started":
      return { type: "radio_started" };
    case "duplicate_skip":
      return { type: "duplicate_skip" };
    case "sent":
      return {
        type: "report",
        dimension: "sent",
        parts: report.parts,
        partCount: report.part_count,
      };
    case "delivered":
      return {
        type: "report",
        dimension: "delivered",
        parts: report.parts,
        partCount: report.part_count,
      };
    case "failed":
      // Radio failures surface on the sent dimension; delivery-dimension
      // terminal errors arrive as `delivered` reports and fail via the
      // domain aggregation over both dimensions.
      return {
        type: "report",
        dimension: "sent",
        parts: report.parts,
        partCount: report.part_count,
      };
  }
}

const TERMINAL_SET: ReadonlySet<MsgState> = new Set([
  "delivered",
  "failed",
  "expired",
  "cancelled",
]);

export function reportMessage(
  deps: MessageDeps,
  device: DeviceRef,
  messageId: string,
  report: unknown,
): ReportResult {
  const parsed = reportMessageInputSchema.safeParse(report);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  const preRead = getMessageRow(deps.db, messageId);
  if (preRead === undefined || preRead.accountId !== device.accountId) {
    throw AppError.notFound("message not found");
  }
  resolveDevice(deps.db, device);
  const now = deps.clock.now();
  const event = domainEventFromReport(parsed.data);

  type TxOutcome =
    | { readonly kind: "deduplicated"; readonly row: MessageRow }
    | { readonly kind: "applied"; readonly outcome: TransitionOutcome };

  const outcome: TxOutcome = deps.db.transaction(
    (tx) => {
      const row = getMessageRow(tx, messageId);
      if (row === undefined || row.accountId !== device.accountId) {
        throw AppError.notFound("message not found");
      }
      touchDevice(tx, device.deviceId, now);
      // Round-3 ownership: terminal absorbs; cleared claimant deduplicates;
      // another device's live claim is indistinguishable from missing.
      if (TERMINAL_SET.has(row.state as MsgState) || row.claimedBy === null) {
        return { kind: "deduplicated", row } as TxOutcome;
      }
      if (row.claimedBy !== device.deviceId) {
        throw AppError.notFound("message not found");
      }
      const applied = applyMessageTransition(tx, deps.config, row, event, now, {
        reason: `report:${parsed.data.event}`,
      });
      return { kind: "applied", outcome: applied } as TxOutcome;
    },
    { behavior: "immediate" },
  );

  if (outcome.kind === "deduplicated") {
    return { message: toMessageDto(outcome.row), deduplicated: true };
  }
  if (outcome.outcome.deduplicated) {
    return { message: toMessageDto(outcome.outcome.row), deduplicated: true };
  }
  publishMessageUpdated(deps, outcome.outcome.row);
  return { message: toMessageDto(outcome.outcome.row), deduplicated: false };
}

// ---------------------------------------------------------- cancel / resolve

function operatorTransition(
  deps: MessageDeps,
  actor: AccountActor,
  messageId: string,
  event: MsgEvent,
  reason: string,
  guard: (state: MsgState) => boolean,
): { readonly message: MessageDto } {
  const preRead = getMessageRow(deps.db, messageId);
  if (preRead === undefined || preRead.accountId !== actor.accountId) {
    throw AppError.notFound("message not found");
  }
  if (!guard(preRead.state as MsgState)) {
    throw AppError.conflict("message state does not allow this operation");
  }
  const now = deps.clock.now();
  const outcome = deps.db.transaction(
    (tx) => {
      const row = getMessageRow(tx, messageId);
      if (row === undefined || row.accountId !== actor.accountId) {
        throw AppError.notFound("message not found");
      }
      if (!guard(row.state as MsgState)) {
        throw AppError.conflict("message state does not allow this operation");
      }
      return applyMessageTransition(tx, deps.config, row, event, now, {
        reason,
        errorStatus: 409,
      });
    },
    { behavior: "immediate" },
  );
  publishMessageUpdated(deps, outcome.row);
  return { message: toMessageDto(outcome.row) };
}

export function cancelMessage(
  deps: MessageDeps,
  actor: AccountActor,
  messageId: string,
): { readonly message: MessageDto } {
  return operatorTransition(
    deps,
    actor,
    messageId,
    { type: "cancel" },
    "cancel",
    (state) => state === "pending" || state === "claimed",
  );
}

export function resolveMessage(
  deps: MessageDeps,
  actor: AccountActor,
  messageId: string,
  outcomeInput: unknown,
): { readonly message: MessageDto } {
  const parsed = z.enum(["delivered", "failed"]).safeParse(outcomeInput);
  if (!parsed.success) {
    throw AppError.validation("validation failed", { field: "outcome" });
  }
  return operatorTransition(
    deps,
    actor,
    messageId,
    { type: "resolve", outcome: parsed.data },
    "resolve",
    (state) => state === "unknown",
  );
}

// --------------------------------------------------------------- list / get

export interface ListMessagesOptions {
  readonly state?: string;
  readonly direction?: string;
  readonly deviceId?: string;
  readonly fromTs?: number;
  readonly toTs?: number;
  readonly limit?: number;
  readonly cursor?: { readonly createdAt: number; readonly id: string } | null;
}

export interface ListMessagesServiceResult {
  readonly items: readonly MessageDto[];
  readonly nextCursor: {
    readonly createdAt: number;
    readonly id: string;
  } | null;
  readonly limit: number;
}

export function listMessages(
  deps: MessageDeps,
  actor: AccountActor,
  opts: ListMessagesOptions = {},
): ListMessagesServiceResult {
  let state: DbMsgState | undefined;
  if (opts.state !== undefined) {
    if (!(MSG_STATES as readonly string[]).includes(opts.state)) {
      throw AppError.validation("invalid state filter", { field: "state" });
    }
    state = opts.state as DbMsgState;
  }
  let direction: Direction | undefined;
  if (opts.direction !== undefined) {
    if (!(DIRECTIONS as readonly string[]).includes(opts.direction)) {
      throw AppError.validation("invalid direction filter", {
        field: "direction",
      });
    }
    direction = opts.direction as Direction;
  }
  for (const [field, value] of [
    ["fromTs", opts.fromTs],
    ["toTs", opts.toTs],
  ] as const) {
    if (value !== undefined && (!Number.isInteger(value) || value < 0)) {
      throw AppError.validation("invalid timestamp filter", { field });
    }
  }
  let limit = 50;
  if (opts.limit !== undefined) {
    if (!Number.isFinite(opts.limit)) {
      throw AppError.validation("invalid limit", { field: "limit" });
    }
    limit = Math.min(200, Math.max(1, Math.floor(opts.limit)));
  }
  let cursor: { createdAt: number; id: string } | undefined;
  if (opts.cursor !== undefined && opts.cursor !== null) {
    if (
      !Number.isInteger(opts.cursor.createdAt) ||
      typeof opts.cursor.id !== "string" ||
      opts.cursor.id === ""
    ) {
      throw AppError.validation("invalid cursor", { field: "cursor" });
    }
    cursor = opts.cursor;
  }
  const result = listMessageRows(deps.db, {
    accountId: actor.accountId,
    state,
    direction,
    deviceId: opts.deviceId,
    fromTs: opts.fromTs,
    toTs: opts.toTs,
    limit,
    cursor,
  });
  return {
    items: result.items.map(toMessageDto),
    nextCursor: result.nextCursor,
    limit,
  };
}

export function getMessage(
  deps: MessageDeps,
  actor: AccountActor,
  messageId: string,
): MessageDto {
  const row = getMessageRow(deps.db, messageId);
  if (row === undefined || row.accountId !== actor.accountId) {
    throw AppError.notFound("message not found");
  }
  return toMessageDto(row);
}

// ------------------------------------------------------------------ inbound

export interface InboundResult {
  readonly id: string;
  readonly deduplicated: boolean;
}

export function inboundMessage(
  deps: MessageDeps,
  device: DeviceRef,
  input: unknown,
): InboundResult {
  const parsed = inboundMessageInputSchema.safeParse(input);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  const deviceRow = resolveDevice(deps.db, device);
  const existing = getInboundByDedupe(
    deps.db,
    device.deviceId,
    parsed.data.dedupe_key,
  );
  if (existing !== undefined) {
    return { id: existing.id, deduplicated: true };
  }

  const now = deps.clock.now();
  const id = newId();
  const mirror: MessageRow = {
    id,
    accountId: device.accountId,
    deviceId: device.deviceId,
    direction: "in",
    toAddr: "",
    fromAddr: parsed.data.from,
    body: parsed.data.body,
    bodyHash: null,
    subscriptionRef: parsed.data.subscription_ref ?? null,
    state: "delivered",
    clientRef: null,
    scheduledAt: parsed.data.received_at,
    expiresAt: parsed.data.received_at,
    attempts: 0,
    claimedBy: null,
    claimedAt: null,
    leaseExpiresAt: null,
    partsJson: null,
    sentAt: null,
    deliveredAt: null,
    errorCode: null,
    receivedAt: parsed.data.received_at,
    createdAt: now,
    updatedAt: now,
  };

  try {
    const result = deps.db.transaction(
      (tx): InboundResult => {
        const raced = getInboundByDedupe(
          tx,
          device.deviceId,
          parsed.data.dedupe_key,
        );
        if (raced !== undefined) {
          return { id: raced.id, deduplicated: true };
        }
        insertInboundMessage(tx, {
          id,
          accountId: device.accountId,
          deviceId: device.deviceId,
          dedupeKey: parsed.data.dedupe_key,
          fromAddr: parsed.data.from,
          body: parsed.data.body,
          receivedAt: parsed.data.received_at,
          createdAt: now,
        });
        insertMessage(tx, mirror);
        insertMessageEvent(tx, {
          id: newId(),
          messageId: id,
          fromState: null,
          toState: "delivered",
          reason: "received",
          at: now,
        });
        enqueueEvents(tx, device.accountId, [
          {
            type: "message.received",
            at: parsed.data.received_at,
            messageId: id,
            deviceId: device.deviceId,
            data: { ...toMessageDto(mirror) },
          },
        ]);
        touchDevice(tx, deviceRow.id, now);
        return { id, deduplicated: false };
      },
      { behavior: "immediate" },
    );
    // After commit: same `message.updated` payload as the send paths.
    // Deduplicated replays publish nothing.
    if (!result.deduplicated) {
      publishMessageUpdated(deps, mirror);
    }
    return result;
  } catch (err) {
    if (isUniqueError(err)) {
      const raced = getInboundByDedupe(
        deps.db,
        device.deviceId,
        parsed.data.dedupe_key,
      );
      if (raced !== undefined) {
        return { id: raced.id, deduplicated: true };
      }
    }
    throw err;
  }
}
