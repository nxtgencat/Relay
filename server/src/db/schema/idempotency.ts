import {
  integer,
  primaryKey,
  sqliteTable,
  text,
} from "drizzle-orm/sqlite-core";

import { accounts } from "./accounts.ts";
import { messages } from "./messages.ts";

/**
 * DB.idempotency_keys — data-model.md + wire.md round-2 (batch_id,
 * response_json, message_id nullable). PK (account_id, key) is the single
 * idempotency source of truth; rows are inserted inflight at send time.
 */
export const idempotencyKeys = sqliteTable(
  "idempotency_keys",
  {
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    key: text("key").notNull(),
    fingerprint: text("fingerprint").notNull(),
    messageId: text("message_id").references(() => messages.id, {
      onDelete: "restrict",
    }),
    batchId: text("batch_id"),
    responseJson: text("response_json"),
    createdAt: integer("created_at").notNull(),
    expiresAt: integer("expires_at"),
  },
  (t) => [primaryKey({ columns: [t.accountId, t.key] })],
);

export type IdempotencyKeyRow = typeof idempotencyKeys.$inferSelect;
export type IdempotencyKeyInsert = typeof idempotencyKeys.$inferInsert;
