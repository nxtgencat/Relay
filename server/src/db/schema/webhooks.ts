import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  sqliteTable,
  text,
} from "drizzle-orm/sqlite-core";

import { accounts } from "./accounts.ts";

export const DELIVERY_STATUSES = [
  "pending",
  "claimed",
  "delivered",
  "dead",
] as const;
export type DeliveryStatus = (typeof DELIVERY_STATUSES)[number];

/** DB.webhooks — data-model.md. `secret_enc` is AES-256-GCM ciphertext (wire.md). */
export const webhooks = sqliteTable(
  "webhooks",
  {
    id: text("id").primaryKey(),
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    url: text("url").notNull(),
    eventsJson: text("events_json").notNull(),
    secretEnc: text("secret_enc").notNull(),
    enabled: integer("enabled").notNull().default(1),
    createdAt: integer("created_at").notNull(),
  },
  (t) => [
    index("webhooks_account_idx").on(t.accountId),
    check("webhooks_enabled_check", sql`${t.enabled} IN (0, 1)`),
  ],
);

export type WebhookRow = typeof webhooks.$inferSelect;
export type WebhookInsert = typeof webhooks.$inferInsert;

/** DB.webhook_deliveries — data-model.md + wire.md sweeper columns (status, lease_expires_at). */
export const webhookDeliveries = sqliteTable(
  "webhook_deliveries",
  {
    id: text("id").primaryKey(),
    webhookId: text("webhook_id")
      .notNull()
      .references(() => webhooks.id, { onDelete: "restrict" }),
    eventType: text("event_type").notNull(),
    payloadJson: text("payload_json").notNull(),
    attempts: integer("attempts").notNull().default(0),
    nextAttemptAt: integer("next_attempt_at").notNull(),
    lastStatus: text("last_status"),
    status: text("status", { enum: DELIVERY_STATUSES })
      .notNull()
      .default("pending"),
    leaseExpiresAt: integer("lease_expires_at"),
    createdAt: integer("created_at").notNull(),
  },
  (t) => [
    index("webhook_deliveries_next_status_idx").on(t.nextAttemptAt, t.status),
    check(
      "webhook_deliveries_status_check",
      sql`${t.status} IN ('pending', 'claimed', 'delivered', 'dead')`,
    ),
  ],
);

export type WebhookDeliveryRow = typeof webhookDeliveries.$inferSelect;
export type WebhookDeliveryInsert = typeof webhookDeliveries.$inferInsert;
