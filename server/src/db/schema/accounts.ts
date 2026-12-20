import { integer, sqliteTable, text } from "drizzle-orm/sqlite-core";

/** DB.accounts — data-model.md. Timestamps are INTEGER epoch-ms. */
export const accounts = sqliteTable("accounts", {
  id: text("id").primaryKey(),
  name: text("name").notNull(),
  createdAt: integer("created_at").notNull(),
});

export type AccountRow = typeof accounts.$inferSelect;
export type AccountInsert = typeof accounts.$inferInsert;
