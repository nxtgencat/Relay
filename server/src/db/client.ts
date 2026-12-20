import { existsSync } from "node:fs";
import { Database } from "bun:sqlite";
import { drizzle, type BunSQLiteDatabase } from "drizzle-orm/bun-sqlite";

import { schema } from "./schema/index.ts";

/** Drizzle handle over the single bun:sqlite connection (sync driver). */
export type Db = BunSQLiteDatabase<typeof schema>;

/**
 * Open the SQLite database: one `bun:sqlite` connection (strict mode,
 * prepared-statement cache on by default) with WAL journaling, foreign keys
 * enforced, a 5s busy timeout, and synchronous=NORMAL (ADR-004).
 *
 * `path` is the database file (`:memory:` works for tests; journal_mode
 * stays `memory` there). Callers own the handle and must `closeDb` it.
 */
export interface DbHandle {
  readonly sqlite: Database;
  readonly db: Db;
  readonly path: string;
  /** Whether the file already existed before this open created/opened it. */
  readonly existedBeforeOpen: boolean;
}

export function openDb(path: string): DbHandle {
  const existedBeforeOpen = path !== ":memory:" && existsSync(path);
  const sqlite = new Database(path, { strict: true, create: true });
  sqlite.exec("PRAGMA journal_mode = WAL");
  sqlite.exec("PRAGMA foreign_keys = ON");
  sqlite.exec("PRAGMA busy_timeout = 5000");
  sqlite.exec("PRAGMA synchronous = NORMAL");
  const db = drizzle(sqlite, { schema });
  return { sqlite, db, path, existedBeforeOpen };
}

export function closeDb(handle: DbHandle): void {
  handle.sqlite.close();
}
