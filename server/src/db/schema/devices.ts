import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  sqliteTable,
  text,
} from "drizzle-orm/sqlite-core";

import { accounts } from "./accounts.ts";

/**
 * DB.devices — data-model.md + wire.md round-2 (sims_json, sms_per_minute,
 * online_state). `credential_hash` is nullable-unique: revoke sets it NULL,
 * and SQLite permits multiple NULLs in a UNIQUE column. No push-token
 * columns (R-GOOGLE-001).
 */
export const devices = sqliteTable(
  "devices",
  {
    id: text("id").primaryKey(),
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    name: text("name").notNull(),
    credentialHash: text("credential_hash").unique(),
    model: text("model"),
    androidVersion: text("android_version"),
    appVersion: text("app_version"),
    lastSeenAt: integer("last_seen_at"),
    onlineState: integer("online_state").notNull().default(0),
    simsJson: text("sims_json"),
    smsPerMinute: integer("sms_per_minute"),
    revokedAt: integer("revoked_at"),
    createdAt: integer("created_at").notNull(),
  },
  (t) => [
    index("devices_account_idx").on(t.accountId),
    check("devices_online_state_check", sql`${t.onlineState} IN (0, 1)`),
  ],
);

export type DeviceRow = typeof devices.$inferSelect;
export type DeviceInsert = typeof devices.$inferInsert;
