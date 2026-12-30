import {
  and,
  asc,
  count,
  desc,
  eq,
  gt,
  gte,
  inArray,
  isNotNull,
  isNull,
  like,
  lt,
  lte,
  notInArray,
  or,
} from "drizzle-orm";

import type { Db } from "./client.ts";
import {
  accounts,
  apiKeys,
  devices,
  idempotencyKeys,
  inboundMessages,
  messageEvents,
  messages,
  pairings,
  settings,
  webhookDeliveries,
  webhooks,
  type AccountInsert,
  type AccountRow,
  type ApiKeyInsert,
  type ApiKeyRow,
  type DeviceInsert,
  type DeviceRow,
  type Direction,
  type IdempotencyKeyInsert,
  type IdempotencyKeyRow,
  type InboundMessageInsert,
  type InboundMessageRow,
  type MessageEventInsert,
  type MessageEventRow,
  type MessageInsert,
  type MessageRow,
  type MsgState,
  type PairingInsert,
  type PairingRow,
  type SettingRow,
  type WebhookDeliveryInsert,
  type WebhookDeliveryRow,
  type WebhookInsert,
  type WebhookRow,
} from "./schema/index.ts";

/**
 * Typed repositories over the Drizzle sync driver. Every function is
 * synchronous — bun:sqlite transactions must never contain async work
 * (plan global constraints). Services compose these inside `db.transaction`
 * (pass the tx as the `db` argument where a `DbOrTx` is accepted); the
 * state-transition helper below owns its own BEGIN IMMEDIATE transaction
 * so a transition and its audit event commit or roll back together.
 */
type Tx = Parameters<Parameters<Db["transaction"]>[0]>[0];
export type DbOrTx = Db | Tx;

export type {
  AccountInsert,
  AccountRow,
  ApiKeyInsert,
  ApiKeyRow,
  DeviceInsert,
  DeviceRow,
  IdempotencyKeyInsert,
  IdempotencyKeyRow,
  InboundMessageInsert,
  InboundMessageRow,
  MessageEventInsert,
  MessageEventRow,
  MessageInsert,
  MessageRow,
  PairingInsert,
  PairingRow,
  WebhookDeliveryInsert,
  WebhookDeliveryRow,
  WebhookInsert,
  WebhookRow,
};

// ---------------------------------------------------------------- accounts

export function insertAccount(db: DbOrTx, row: AccountInsert): AccountRow {
  return db.insert(accounts).values(row).returning().get();
}

export function getAccount(db: DbOrTx, id: string): AccountRow | undefined {
  return db.select().from(accounts).where(eq(accounts.id, id)).get();
}

// ----------------------------------------------------------------- devices

export function insertDevice(db: DbOrTx, row: DeviceInsert): DeviceRow {
  return db.insert(devices).values(row).returning().get();
}

export function getDevice(db: DbOrTx, id: string): DeviceRow | undefined {
  return db.select().from(devices).where(eq(devices.id, id)).get();
}

/** Auth lookup by credential hash; revoked devices have credential_hash NULL. */
export function getDeviceByCredentialHash(
  db: DbOrTx,
  credentialHash: string,
): DeviceRow | undefined {
  return db
    .select()
    .from(devices)
    .where(eq(devices.credentialHash, credentialHash))
    .get();
}

/** All devices (sweeper presence scan), stable account/id order. */
export function listAllDevices(db: DbOrTx): DeviceRow[] {
  return db
    .select()
    .from(devices)
    .orderBy(asc(devices.accountId), asc(devices.id))
    .all();
}

export function updateDevice(
  db: DbOrTx,
  id: string,
  patch: Partial<Omit<DeviceRow, "id">>,
): DeviceRow | undefined {
  return db
    .update(devices)
    .set(patch)
    .where(eq(devices.id, id))
    .returning()
    .get();
}

// ----------------------------------------------------------------- api keys

export function insertApiKey(db: DbOrTx, row: ApiKeyInsert): ApiKeyRow {
  return db.insert(apiKeys).values(row).returning().get();
}

export function getApiKey(db: DbOrTx, id: string): ApiKeyRow | undefined {
  return db.select().from(apiKeys).where(eq(apiKeys.id, id)).get();
}

/** Auth lookup by SHA-256 lookup hash; callers must also check revoked_at. */
export function getApiKeyByLookupHash(
  db: DbOrTx,
  lookupHash: string,
): ApiKeyRow | undefined {
  return db
    .select()
    .from(apiKeys)
    .where(eq(apiKeys.lookupHash, lookupHash))
    .get();
}

export function listApiKeys(db: DbOrTx, accountId: string): ApiKeyRow[] {
  return db
    .select()
    .from(apiKeys)
    .where(eq(apiKeys.accountId, accountId))
    .orderBy(asc(apiKeys.createdAt), asc(apiKeys.id))
    .all();
}

export function updateApiKey(
  db: DbOrTx,
  id: string,
  patch: Partial<Omit<ApiKeyRow, "id">>,
): ApiKeyRow | undefined {
  return db
    .update(apiKeys)
    .set(patch)
    .where(eq(apiKeys.id, id))
    .returning()
    .get();
}

// ---------------------------------------------------------------- pairings

export function insertPairing(db: DbOrTx, row: PairingInsert): PairingRow {
  return db.insert(pairings).values(row).returning().get();
}

export function getPairing(db: DbOrTx, id: string): PairingRow | undefined {
  return db.select().from(pairings).where(eq(pairings.id, id)).get();
}

export function updatePairing(
  db: DbOrTx,
  id: string,
  patch: Partial<Omit<PairingRow, "id">>,
): PairingRow | undefined {
  return db
    .update(pairings)
    .set(patch)
    .where(eq(pairings.id, id))
    .returning()
    .get();
}

export function deletePairing(db: DbOrTx, id: string): void {
  db.delete(pairings).where(eq(pairings.id, id)).run();
}

/** Retention purge candidates: finished pairings created before `cutoff`. */
export function listOldTerminalPairings(
  db: DbOrTx,
  cutoff: number,
  limit: number,
): PairingRow[] {
  return db
    .select()
    .from(pairings)
    .where(
      and(
        inArray(pairings.state, ["expired", "used"]),
        lt(pairings.createdAt, cutoff),
      ),
    )
    .orderBy(asc(pairings.createdAt), asc(pairings.id))
    .limit(limit)
    .all();
}

/** Sweeper candidates: open pairings past their TTL, oldest expiry first. */
export function listExpiredOpenPairings(
  db: DbOrTx,
  now: number,
  limit: number,
): PairingRow[] {
  return db
    .select()
    .from(pairings)
    .where(and(eq(pairings.state, "open"), lte(pairings.expiresAt, now)))
    .orderBy(asc(pairings.expiresAt), asc(pairings.id))
    .limit(limit)
    .all();
}

// ---------------------------------------------------------------- messages

export function insertMessage(db: DbOrTx, row: MessageInsert): MessageRow {
  return db.insert(messages).values(row).returning().get();
}

export function getMessage(db: DbOrTx, id: string): MessageRow | undefined {
  return db.select().from(messages).where(eq(messages.id, id)).get();
}

export function updateMessage(
  db: DbOrTx,
  id: string,
  patch: Partial<Omit<MessageRow, "id">>,
): MessageRow | undefined {
  return db
    .update(messages)
    .set(patch)
    .where(eq(messages.id, id))
    .returning()
    .get();
}

/**
 * Retention scrub candidates: terminal messages still carrying a body,
 * oldest `updated_at` first (the terminal-entry fallback clock).
 */
export function listTerminalMessagesWithBody(
  db: DbOrTx,
  limit: number,
): MessageRow[] {
  return db
    .select()
    .from(messages)
    .where(
      and(
        inArray(messages.state, [
          "delivered",
          "failed",
          "expired",
          "cancelled",
        ]),
        isNotNull(messages.body),
      ),
    )
    .orderBy(asc(messages.updatedAt), asc(messages.id))
    .limit(limit)
    .all();
}

/** Sweeper candidates: messages in any of `states`, FIFO (scheduled_at, id). */
export function listMessagesByStates(
  db: DbOrTx,
  states: readonly MsgState[],
  limit = 1000,
): MessageRow[] {
  if (states.length === 0) {
    return [];
  }
  return db
    .select()
    .from(messages)
    .where(inArray(messages.state, [...states]))
    .orderBy(asc(messages.scheduledAt), asc(messages.id))
    .limit(limit)
    .all();
}

/**
 * Claim candidates for a device: pending, due, unexpired, and either
 * targeted at this device or pool (device_id NULL), FIFO by
 * (scheduled_at, id). Slot filtering happens in the service.
 */
export function listClaimCandidates(
  db: DbOrTx,
  opts: {
    readonly accountId: string;
    readonly deviceId: string;
    readonly now: number;
    readonly limit: number;
    /** Ids already examined by the caller (claim loop batches). */
    readonly excludeIds?: readonly string[];
  },
): MessageRow[] {
  const conditions = [
    eq(messages.accountId, opts.accountId),
    eq(messages.state, "pending"),
    lte(messages.scheduledAt, opts.now),
    gt(messages.expiresAt, opts.now),
    eq(messages.direction, "out"),
    or(eq(messages.deviceId, opts.deviceId), isNull(messages.deviceId)),
  ];
  if (opts.excludeIds !== undefined && opts.excludeIds.length > 0) {
    conditions.push(notInArray(messages.id, [...opts.excludeIds]));
  }
  return db
    .select()
    .from(messages)
    .where(and(...conditions))
    .orderBy(asc(messages.scheduledAt), asc(messages.id))
    .limit(opts.limit)
    .all();
}

/**
 * Atomic claim: only a still-pending row transitions, so a racing second
 * claimer gets `undefined`. Returns the claimed row (UPDATE…RETURNING).
 */
export function claimMessageRow(
  db: DbOrTx,
  id: string,
  deviceId: string,
  claimedAt: number,
  leaseExpiresAt: number,
): MessageRow | undefined {
  return db
    .update(messages)
    .set({
      state: "claimed",
      claimedBy: deviceId,
      claimedAt,
      leaseExpiresAt,
      updatedAt: claimedAt,
    })
    .where(and(eq(messages.id, id), eq(messages.state, "pending")))
    .returning()
    .get();
}

export interface ListMessagesFilter {
  readonly accountId: string;
  readonly state?: MsgState;
  readonly direction?: Direction;
  readonly deviceId?: string;
  readonly fromTs?: number;
  readonly toTs?: number;
  /** Page size (repository trusts the route/service bound, max 200). */
  readonly limit: number;
  /** Keyset cursor: rows strictly older than (createdAt, id), DESC order. */
  readonly cursor?: { readonly createdAt: number; readonly id: string };
}

export interface ListMessagesResult {
  readonly items: MessageRow[];
  readonly nextCursor: {
    readonly createdAt: number;
    readonly id: string;
  } | null;
}

/** Keyset list, newest first (`created_at DESC, id DESC`). */
export function listMessages(
  db: DbOrTx,
  filter: ListMessagesFilter,
): ListMessagesResult {
  const conditions = [eq(messages.accountId, filter.accountId)];
  if (filter.state !== undefined) {
    conditions.push(eq(messages.state, filter.state));
  }
  if (filter.direction !== undefined) {
    conditions.push(eq(messages.direction, filter.direction));
  }
  if (filter.deviceId !== undefined) {
    conditions.push(eq(messages.deviceId, filter.deviceId));
  }
  if (filter.fromTs !== undefined) {
    conditions.push(gte(messages.createdAt, filter.fromTs));
  }
  if (filter.toTs !== undefined) {
    conditions.push(lte(messages.createdAt, filter.toTs));
  }
  if (filter.cursor !== undefined) {
    const { createdAt, id } = filter.cursor;
    const cursorCondition = or(
      lt(messages.createdAt, createdAt),
      and(eq(messages.createdAt, createdAt), lt(messages.id, id)),
    );
    if (cursorCondition !== undefined) {
      conditions.push(cursorCondition);
    }
  }
  const rows = db
    .select()
    .from(messages)
    .where(and(...conditions))
    .orderBy(desc(messages.createdAt), desc(messages.id))
    .limit(filter.limit + 1)
    .all();
  const items = rows.slice(0, filter.limit);
  const last = items[items.length - 1];
  const nextCursor =
    rows.length > filter.limit && last !== undefined
      ? { createdAt: last.createdAt, id: last.id }
      : null;
  return { items, nextCursor };
}

export interface CountMessagesFilter {
  readonly accountId: string;
  readonly state?: MsgState;
  readonly direction?: Direction;
  readonly deviceId?: string;
  readonly fromTs?: number;
  readonly toTs?: number;
}

/** Total matching a list filter (wire list envelope `total`). */
export function countMessages(db: DbOrTx, filter: CountMessagesFilter): number {
  const conditions = [eq(messages.accountId, filter.accountId)];
  if (filter.state !== undefined) {
    conditions.push(eq(messages.state, filter.state));
  }
  if (filter.direction !== undefined) {
    conditions.push(eq(messages.direction, filter.direction));
  }
  if (filter.deviceId !== undefined) {
    conditions.push(eq(messages.deviceId, filter.deviceId));
  }
  if (filter.fromTs !== undefined) {
    conditions.push(gte(messages.createdAt, filter.fromTs));
  }
  if (filter.toTs !== undefined) {
    conditions.push(lte(messages.createdAt, filter.toTs));
  }
  const row = db
    .select({ value: count() })
    .from(messages)
    .where(and(...conditions))
    .get();
  return row?.value ?? 0;
}

export function insertMessageEvent(
  db: DbOrTx,
  row: MessageEventInsert,
): MessageEventRow {
  return db.insert(messageEvents).values(row).returning().get();
}

/** Events for a message, oldest first (sweeper entry-time lookups read these). */
export function listMessageEvents(
  db: DbOrTx,
  messageId: string,
): MessageEventRow[] {
  return db
    .select()
    .from(messageEvents)
    .where(eq(messageEvents.messageId, messageId))
    .orderBy(asc(messageEvents.at), asc(messageEvents.id))
    .all();
}

export interface TransitionInput {
  readonly messageId: string;
  readonly eventId: string;
  readonly toState: MsgState;
  readonly reason: string;
  /** Epoch-ms of the transition; also written to `updated_at`. */
  readonly at: number;
  /** Column changes applied alongside the state (lease, parts, timestamps…). */
  readonly changes?: Partial<
    Pick<
      MessageRow,
      | "deviceId"
      | "body"
      | "bodyHash"
      | "subscriptionRef"
      | "scheduledAt"
      | "expiresAt"
      | "attempts"
      | "claimedBy"
      | "claimedAt"
      | "leaseExpiresAt"
      | "partsJson"
      | "sentAt"
      | "deliveredAt"
      | "errorCode"
      | "receivedAt"
    >
  >;
}

/**
 * Apply a message transition and insert its `message_events` audit row in
 * the same BEGIN IMMEDIATE transaction (plan: transition + event in one tx).
 * Throws when the message does not exist; callers map that to 404. Legality
 * of the transition itself is the domain state machine's job (Task 3).
 */
export function txWithEvent(db: Db, input: TransitionInput): MessageRow {
  return db.transaction(
    (tx) => {
      const current = tx
        .select()
        .from(messages)
        .where(eq(messages.id, input.messageId))
        .get();
      if (current === undefined) {
        throw new Error(`message not found: ${input.messageId}`);
      }
      const updated = tx
        .update(messages)
        .set({ ...input.changes, state: input.toState, updatedAt: input.at })
        .where(eq(messages.id, input.messageId))
        .returning()
        .get();
      tx.insert(messageEvents)
        .values({
          id: input.eventId,
          messageId: input.messageId,
          fromState: current.state,
          toState: input.toState,
          reason: input.reason,
          at: input.at,
        })
        .run();
      return updated;
    },
    { behavior: "immediate" },
  );
}

/** Plan wording alias: updateState with its event row in the same tx. */
export const updateMessageState = txWithEvent;

/**
 * Device-revoke release (Task 4 scope): clears the lease fields on every
 * `claimed` message held by the device so no orphan claimant remains. The
 * `claimed -> pending` state transition itself (with its message_events
 * row) is applied by the Task 5 state machine / sweeper revoked-event path.
 * Returns the number of messages released.
 */
export function clearClaimsForDevice(
  db: DbOrTx,
  deviceId: string,
  now: number,
): number {
  return db
    .update(messages)
    .set({
      claimedBy: null,
      claimedAt: null,
      leaseExpiresAt: null,
      updatedAt: now,
    })
    .where(and(eq(messages.claimedBy, deviceId), eq(messages.state, "claimed")))
    .returning()
    .all().length;
}

// --------------------------------------------------------- inbound messages

export function insertInboundMessage(
  db: DbOrTx,
  row: InboundMessageInsert,
): InboundMessageRow {
  return db.insert(inboundMessages).values(row).returning().get();
}

export function getInboundMessage(
  db: DbOrTx,
  id: string,
): InboundMessageRow | undefined {
  return db
    .select()
    .from(inboundMessages)
    .where(eq(inboundMessages.id, id))
    .get();
}

/**
 * Retention scrub of the inbound system-of-record row: body -> NULL and
 * from_addr -> the masked address (server-store §6 phone masking) for the
 * given id (the mirror `messages` row keeps the SHA-256 `body_hash`).
 * Returns rows updated (0 when the id is an outbound message).
 */
export function scrubInboundBody(
  db: DbOrTx,
  id: string,
  maskedFromAddr: string,
): number {
  return db
    .update(inboundMessages)
    .set({ body: null, fromAddr: maskedFromAddr })
    .where(eq(inboundMessages.id, id))
    .returning()
    .all().length;
}

export function getInboundByDedupe(
  db: DbOrTx,
  deviceId: string,
  dedupeKey: string,
): InboundMessageRow | undefined {
  return db
    .select()
    .from(inboundMessages)
    .where(
      and(
        eq(inboundMessages.deviceId, deviceId),
        eq(inboundMessages.dedupeKey, dedupeKey),
      ),
    )
    .get();
}

// -------------------------------------------------------------- idempotency

export function insertIdempotencyKey(
  db: DbOrTx,
  row: IdempotencyKeyInsert,
): IdempotencyKeyRow {
  return db.insert(idempotencyKeys).values(row).returning().get();
}

export function getIdempotencyKey(
  db: DbOrTx,
  accountId: string,
  key: string,
): IdempotencyKeyRow | undefined {
  return db
    .select()
    .from(idempotencyKeys)
    .where(
      and(
        eq(idempotencyKeys.accountId, accountId),
        eq(idempotencyKeys.key, key),
      ),
    )
    .get();
}

export function getIdempotencyByMessageId(
  db: DbOrTx,
  messageId: string,
): IdempotencyKeyRow | undefined {
  return db
    .select()
    .from(idempotencyKeys)
    .where(eq(idempotencyKeys.messageId, messageId))
    .get();
}

export type IdempotencyPatch = Partial<
  Pick<
    IdempotencyKeyRow,
    "fingerprint" | "messageId" | "batchId" | "responseJson" | "expiresAt"
  >
>;

export function updateIdempotencyKey(
  db: DbOrTx,
  accountId: string,
  key: string,
  patch: IdempotencyPatch,
): IdempotencyKeyRow | undefined {
  return db
    .update(idempotencyKeys)
    .set(patch)
    .where(
      and(
        eq(idempotencyKeys.accountId, accountId),
        eq(idempotencyKeys.key, key),
      ),
    )
    .returning()
    .get();
}

const TERMINAL_MSG_STATES: ReadonlySet<string> = new Set([
  "delivered",
  "failed",
  "expired",
  "cancelled",
]);

/**
 * Purge guard: a row may be purged only when every linked message is
 * terminal (`sent` counts as non-terminal — delivery may still arrive).
 * Singles link via `message_id`; bulk batches link via the message ids in
 * the stored `response_json` snapshot. A missing message row (already
 * retention-deleted) does not block the purge; an unparseable bulk
 * snapshot fails closed (row kept).
 */
function linkedMessagesTerminal(db: DbOrTx, row: IdempotencyKeyRow): boolean {
  if (row.messageId !== null) {
    const message = getMessage(db, row.messageId);
    return message === undefined || TERMINAL_MSG_STATES.has(message.state);
  }
  if (row.batchId !== null) {
    if (row.responseJson === null) {
      return false;
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(row.responseJson) as unknown;
    } catch {
      return false;
    }
    if (
      typeof parsed !== "object" ||
      parsed === null ||
      !Array.isArray((parsed as Record<string, unknown>)["results"])
    ) {
      return false;
    }
    const results = (parsed as Record<string, unknown>)["results"] as unknown[];
    for (const item of results) {
      if (typeof item !== "object" || item === null) {
        continue;
      }
      const messageId = (item as Record<string, unknown>)["message_id"];
      if (typeof messageId !== "string") {
        continue;
      }
      const message = getMessage(db, messageId);
      if (message !== undefined && !TERMINAL_MSG_STATES.has(message.state)) {
        return false;
      }
    }
    return true;
  }
  return true;
}

/**
 * Sweeper purge: delete idempotency rows whose replay window has ended
 * AND whose linked messages are all terminal (see guard above).
 */
export function purgeExpiredIdempotencyKeys(db: DbOrTx, now: number): number {
  const candidates = db
    .select()
    .from(idempotencyKeys)
    .where(lte(idempotencyKeys.expiresAt, now))
    .all();
  let purged = 0;
  for (const row of candidates) {
    if (!linkedMessagesTerminal(db, row)) {
      continue;
    }
    db.delete(idempotencyKeys)
      .where(
        and(
          eq(idempotencyKeys.accountId, row.accountId),
          eq(idempotencyKeys.key, row.key),
        ),
      )
      .run();
    purged += 1;
  }
  return purged;
}

/**
 * Sweeper purge for crashed bulk batches: rows stamped with a batch_id
 * that never received their response snapshot (server died mid-batch)
 * would replay as 409 inflight forever. Delete only those older than
 * `cutoff`; completed batches (response_json present) are untouched.
 */
export function purgeStaleBatchIdempotencyKeys(
  db: DbOrTx,
  cutoff: number,
): number {
  return db
    .delete(idempotencyKeys)
    .where(
      and(
        isNotNull(idempotencyKeys.batchId),
        isNull(idempotencyKeys.responseJson),
        lt(idempotencyKeys.createdAt, cutoff),
      ),
    )
    .returning()
    .all().length;
}

// ---------------------------------------------------------------- webhooks

export function insertWebhook(db: DbOrTx, row: WebhookInsert): WebhookRow {
  return db.insert(webhooks).values(row).returning().get();
}

/** Webhooks registered for an account (enqueue fan-out), stable order. */
export function listWebhooksByAccount(
  db: DbOrTx,
  accountId: string,
): WebhookRow[] {
  return db
    .select()
    .from(webhooks)
    .where(eq(webhooks.accountId, accountId))
    .orderBy(asc(webhooks.createdAt), asc(webhooks.id))
    .all();
}

export function getWebhook(db: DbOrTx, id: string): WebhookRow | undefined {
  return db.select().from(webhooks).where(eq(webhooks.id, id)).get();
}

export function updateWebhook(
  db: DbOrTx,
  id: string,
  patch: Partial<Omit<WebhookRow, "id">>,
): WebhookRow | undefined {
  return db
    .update(webhooks)
    .set(patch)
    .where(eq(webhooks.id, id))
    .returning()
    .get();
}

export function deleteWebhook(db: DbOrTx, id: string): void {
  db.delete(webhooks).where(eq(webhooks.id, id)).run();
}

/** Mark a webhook's pending/claimed deliveries dead (webhook deleted). */
export function retireWebhookDeliveries(db: DbOrTx, webhookId: string): number {
  return db
    .update(webhookDeliveries)
    .set({ status: "dead" })
    .where(
      and(
        eq(webhookDeliveries.webhookId, webhookId),
        inArray(webhookDeliveries.status, ["pending", "claimed"]),
      ),
    )
    .returning()
    .all().length;
}

/**
 * Remove a webhook's delivery rows. Required before deleting the webhook
 * row itself: deliveries reference it with ON DELETE RESTRICT.
 */
export function deleteWebhookDeliveries(db: DbOrTx, webhookId: string): number {
  return db
    .delete(webhookDeliveries)
    .where(eq(webhookDeliveries.webhookId, webhookId))
    .returning()
    .all().length;
}

export function insertWebhookDelivery(
  db: DbOrTx,
  row: WebhookDeliveryInsert,
): WebhookDeliveryRow {
  return db.insert(webhookDeliveries).values(row).returning().get();
}

export function getWebhookDelivery(
  db: DbOrTx,
  id: string,
): WebhookDeliveryRow | undefined {
  return db
    .select()
    .from(webhookDeliveries)
    .where(eq(webhookDeliveries.id, id))
    .get();
}

/**
 * Atomically claim a pending delivery for draining: only a `pending` row
 * whose next_attempt_at<=now (due revalidation at claim time, so a row
 * rescheduled after listing cannot be claimed early) transitions, so a
 * second claimer gets `undefined` (delivery lease 5m).
 */
export function claimWebhookDelivery(
  db: DbOrTx,
  deliveryId: string,
  leaseExpiresAt: number,
  now: number = Date.now(),
): WebhookDeliveryRow | undefined {
  return db
    .update(webhookDeliveries)
    .set({ status: "claimed", leaseExpiresAt })
    .where(
      and(
        eq(webhookDeliveries.id, deliveryId),
        eq(webhookDeliveries.status, "pending"),
        lte(webhookDeliveries.nextAttemptAt, now),
      ),
    )
    .returning()
    .get();
}

/**
 * Due deliveries for the drain loop: `pending` with next_attempt_at<=now,
 * plus `claimed` rows whose lease has expired (reclaimable). Joins enabled
 * webhooks ONLY — deliveries of disabled webhooks are retained untouched
 * (wire.md: drain skips disabled, rows stay pending).
 */
export function listDueWebhookDeliveries(
  db: DbOrTx,
  now: number,
  limit = 50,
): WebhookDeliveryRow[] {
  const rows = db
    .select({ delivery: webhookDeliveries })
    .from(webhookDeliveries)
    .innerJoin(webhooks, eq(webhookDeliveries.webhookId, webhooks.id))
    .where(
      and(
        eq(webhooks.enabled, 1),
        or(
          and(
            eq(webhookDeliveries.status, "pending"),
            lte(webhookDeliveries.nextAttemptAt, now),
          ),
          and(
            eq(webhookDeliveries.status, "claimed"),
            lte(webhookDeliveries.leaseExpiresAt, now),
          ),
        ),
      ),
    )
    .orderBy(asc(webhookDeliveries.nextAttemptAt), asc(webhookDeliveries.id))
    .limit(limit)
    .all();
  return rows.map((r) => r.delivery);
}

/**
 * Reclaim an expired-lease claimed delivery: atomically transitions only a
 * `claimed` row whose lease_expires_at<=now to a fresh lease, so a second
 * reclaimer gets `undefined`.
 */
export function reclaimWebhookDelivery(
  db: DbOrTx,
  deliveryId: string,
  leaseExpiresAt: number,
  now: number = Date.now(),
): WebhookDeliveryRow | undefined {
  return db
    .update(webhookDeliveries)
    .set({ status: "claimed", leaseExpiresAt })
    .where(
      and(
        eq(webhookDeliveries.id, deliveryId),
        eq(webhookDeliveries.status, "claimed"),
        lte(webhookDeliveries.leaseExpiresAt, now),
      ),
    )
    .returning()
    .get();
}

/** Write a delivery attempt outcome (status/attempts/last_status/schedule). */
export function updateWebhookDeliveryOutcome(
  db: DbOrTx,
  deliveryId: string,
  outcome: {
    readonly status: WebhookDeliveryRow["status"];
    readonly attempts: number;
    readonly lastStatus: string | null;
    readonly nextAttemptAt: number;
    readonly leaseExpiresAt: number | null;
  },
): WebhookDeliveryRow | undefined {
  return db
    .update(webhookDeliveries)
    .set({
      status: outcome.status,
      attempts: outcome.attempts,
      lastStatus: outcome.lastStatus,
      nextAttemptAt: outcome.nextAttemptAt,
      leaseExpiresAt: outcome.leaseExpiresAt,
    })
    .where(eq(webhookDeliveries.id, deliveryId))
    .returning()
    .get();
}

/**
 * Deliveries of one webhook, newest first. The account check rides the join:
 * a webhook of another account yields no rows (callers map that to 404).
 */
export function listWebhookDeliveries(
  db: DbOrTx,
  accountId: string,
  webhookId: string,
  limit = 50,
): WebhookDeliveryRow[] {
  const rows = db
    .select({ delivery: webhookDeliveries })
    .from(webhookDeliveries)
    .innerJoin(webhooks, eq(webhookDeliveries.webhookId, webhooks.id))
    .where(and(eq(webhooks.id, webhookId), eq(webhooks.accountId, accountId)))
    .orderBy(desc(webhookDeliveries.createdAt), desc(webhookDeliveries.id))
    .limit(limit)
    .all();
  return rows.map((r) => r.delivery);
}

/**
 * Retention purge, one batch: finished (`delivered`/`dead`) deliveries
 * created before `cutoff`, oldest first. Pending/claimed rows are always
 * retained. Returns rows deleted.
 */
export function purgeOldWebhookDeliveries(
  db: DbOrTx,
  cutoff: number,
  limit = 1000,
): number {
  const rows = db
    .select({ id: webhookDeliveries.id })
    .from(webhookDeliveries)
    .where(
      and(
        inArray(webhookDeliveries.status, ["delivered", "dead"]),
        lt(webhookDeliveries.createdAt, cutoff),
      ),
    )
    .orderBy(asc(webhookDeliveries.createdAt), asc(webhookDeliveries.id))
    .limit(limit)
    .all();
  if (rows.length === 0) {
    return 0;
  }
  return db
    .delete(webhookDeliveries)
    .where(
      inArray(
        webhookDeliveries.id,
        rows.map((r) => r.id),
      ),
    )
    .returning()
    .all().length;
}

// ----------------------------------------------------------------- settings

export function getSetting(db: DbOrTx, key: string): string | undefined {
  const row = db.select().from(settings).where(eq(settings.key, key)).get();
  return row?.value;
}

export function setSetting(db: DbOrTx, key: string, value: string): void {
  db.insert(settings)
    .values({ key, value })
    .onConflictDoUpdate({ target: settings.key, set: { value } })
    .run();
}

export function deleteSetting(db: DbOrTx, key: string): void {
  db.delete(settings).where(eq(settings.key, key)).run();
}

/** Settings rows whose key starts with `prefix` (sweeper cleanup scans). */
export function listSettingsByPrefix(
  db: DbOrTx,
  prefix: string,
  limit: number,
): SettingRow[] {
  return db
    .select()
    .from(settings)
    .where(like(settings.key, `${prefix}%`))
    .orderBy(asc(settings.key))
    .limit(limit)
    .all();
}
