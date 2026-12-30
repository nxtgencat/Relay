import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  sqliteTable,
  text,
  uniqueIndex,
} from "drizzle-orm/sqlite-core";

import { accounts } from "./accounts.ts";
import { devices } from "./devices.ts";

export const MSG_STATES = [
  "pending",
  "claimed",
  "sending",
  "sent",
  "delivered",
  "failed",
  "unknown",
  "expired",
  "cancelled",
] as const;
export type MsgState = (typeof MSG_STATES)[number];

export const DIRECTIONS = ["out", "in"] as const;
export type Direction = (typeof DIRECTIONS)[number];

/**
 * DB.messages — data-model.md + wire.md sweeper columns (claimed_by,
 * claimed_at, lease_expires_at, parts_json). `body` is nullable because the
 * retention scrub sets body → NULL (body_hash keeps SHA-256 hex).
 * Idempotency lives ONLY in DB.idempotency_keys (wire.md).
 */
export const messages = sqliteTable(
  "messages",
  {
    id: text("id").primaryKey(),
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    deviceId: text("device_id").references(() => devices.id, {
      onDelete: "restrict",
    }),
    direction: text("direction", { enum: DIRECTIONS }).notNull(),
    toAddr: text("to_addr").notNull(),
    fromAddr: text("from_addr"),
    body: text("body"),
    bodyHash: text("body_hash"),
    subscriptionRef: text("subscription_ref"),
    state: text("state", { enum: MSG_STATES }).notNull(),
    clientRef: text("client_ref"),
    scheduledAt: integer("scheduled_at").notNull(),
    expiresAt: integer("expires_at").notNull(),
    attempts: integer("attempts").notNull().default(0),
    claimedBy: text("claimed_by").references(() => devices.id, {
      onDelete: "restrict",
    }),
    claimedAt: integer("claimed_at"),
    leaseExpiresAt: integer("lease_expires_at"),
    partsJson: text("parts_json"),
    sentAt: integer("sent_at"),
    deliveredAt: integer("delivered_at"),
    errorCode: text("error_code"),
    receivedAt: integer("received_at"),
    createdAt: integer("created_at").notNull(),
    updatedAt: integer("updated_at").notNull(),
  },
  (t) => [
    index("messages_state_scheduled_idx").on(t.state, t.scheduledAt),
    index("messages_account_created_idx").on(t.accountId, t.createdAt),
    check(
      "messages_state_check",
      sql`${t.state} IN ('pending', 'claimed', 'sending', 'sent', 'delivered', 'failed', 'unknown', 'expired', 'cancelled')`,
    ),
    check("messages_direction_check", sql`${t.direction} IN ('out', 'in')`),
  ],
);

export type MessageRow = typeof messages.$inferSelect;
export type MessageInsert = typeof messages.$inferInsert;

/** DB.message_events — append-only audit log (ADR-004). */
export const messageEvents = sqliteTable(
  "message_events",
  {
    id: text("id").primaryKey(),
    messageId: text("message_id")
      .notNull()
      .references(() => messages.id, { onDelete: "restrict" }),
    fromState: text("from_state", { enum: MSG_STATES }),
    toState: text("to_state", { enum: MSG_STATES }).notNull(),
    reason: text("reason").notNull(),
    at: integer("at").notNull(),
  },
  (t) => [index("message_events_message_idx").on(t.messageId)],
);

export type MessageEventRow = typeof messageEvents.$inferSelect;
export type MessageEventInsert = typeof messageEvents.$inferInsert;

/**
 * DB.inbound_messages — system of record for direction=in (wire.md inbound
 * freeze); the same tx inserts a mirror DB.messages row with the same id.
 */
export const inboundMessages = sqliteTable(
  "inbound_messages",
  {
    id: text("id").primaryKey(),
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    deviceId: text("device_id")
      .notNull()
      .references(() => devices.id, { onDelete: "restrict" }),
    dedupeKey: text("dedupe_key").notNull(),
    fromAddr: text("from_addr").notNull(),
    // Nullable: the retention scrub sets body -> NULL (the mirror
    // messages row keeps body_hash; inbound has no hash column).
    body: text("body"),
    receivedAt: integer("received_at").notNull(),
    createdAt: integer("created_at").notNull(),
  },
  (t) => [
    uniqueIndex("inbound_messages_device_dedupe_unique").on(
      t.deviceId,
      t.dedupeKey,
    ),
  ],
);

export type InboundMessageRow = typeof inboundMessages.$inferSelect;
export type InboundMessageInsert = typeof inboundMessages.$inferInsert;
