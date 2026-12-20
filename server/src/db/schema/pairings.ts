import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  sqliteTable,
  text,
} from "drizzle-orm/sqlite-core";

import { accounts } from "./accounts.ts";
import { devices } from "./devices.ts";

export const PAIRING_STATES = ["open", "used", "expired"] as const;
export type PairingState = (typeof PAIRING_STATES)[number];

/** DB.pairings — data-model.md. */
export const pairings = sqliteTable(
  "pairings",
  {
    id: text("id").primaryKey(),
    accountId: text("account_id")
      .notNull()
      .references(() => accounts.id, { onDelete: "restrict" }),
    secretHash: text("secret_hash").notNull(),
    state: text("state", { enum: PAIRING_STATES }).notNull().default("open"),
    expiresAt: integer("expires_at").notNull(),
    createdAt: integer("created_at").notNull(),
    deviceId: text("device_id").references(() => devices.id, {
      onDelete: "restrict",
    }),
  },
  (t) => [
    index("pairings_expires_idx").on(t.expiresAt),
    check(
      "pairings_state_check",
      sql`${t.state} IN ('open', 'used', 'expired')`,
    ),
  ],
);

export type PairingRow = typeof pairings.$inferSelect;
export type PairingInsert = typeof pairings.$inferInsert;
