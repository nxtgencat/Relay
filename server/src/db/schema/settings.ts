import { sqliteTable, text } from "drizzle-orm/sqlite-core";

/** DB.settings — key/value store (generated master key, session secret). */
export const settings = sqliteTable("settings", {
  key: text("key").primaryKey(),
  value: text("value").notNull(),
});

export type SettingRow = typeof settings.$inferSelect;
export type SettingInsert = typeof settings.$inferInsert;
