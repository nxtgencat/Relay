import { defineConfig } from "drizzle-kit";

/** drizzle-kit: schema TS → SQL migrations in ./drizzle (kit default out dir). */
export default defineConfig({
  dialect: "sqlite",
  schema: "./src/db/schema/index.ts",
  out: "./drizzle",
});
