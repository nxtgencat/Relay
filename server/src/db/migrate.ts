import { copyFileSync, statSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { migrate } from "drizzle-orm/bun-sqlite/migrator";
import { readMigrationFiles } from "drizzle-orm/migrator";

import type { DbHandle } from "./client.ts";

/**
 * Boot migrator (ADR-004/ADR-009): applies pending drizzle migrations
 * (journal table `__drizzle_migrations`, all pending in one transaction,
 * idempotent across restarts). Before applying anything to an existing
 * non-empty database file, a backup copy is taken next to it as
 * `<path>.bak-<epoch-ms>` after checkpointing the WAL, so the copy is a
 * consistent snapshot.
 *
 * The migrations folder defaults to `server/drizzle/` (drizzle-kit default
 * `out`), resolved relative to this source file so the process working
 * directory does not matter under `bun run`. Embedding the folder into the
 * compiled binary (`type: "text"` imports, ADR-009 addendum) is Task 6's
 * wiring concern; it swaps the folder source, not this logic.
 */
const DEFAULT_MIGRATIONS_FOLDER = fileURLToPath(
  new URL("../../drizzle", import.meta.url),
);

export interface MigrationResult {
  /** Number of migrations applied by this call (0 when already up to date). */
  readonly appliedCount: number;
  /** Backup path taken before migrating, or null when no backup was needed. */
  readonly backupPath: string | null;
}

function lastAppliedMillis(handle: DbHandle): number | null {
  try {
    const row = handle.sqlite
      .query('SELECT MAX("created_at") AS v FROM "__drizzle_migrations"')
      .get() as { v: number | null } | undefined;
    return row?.v ?? null;
  } catch {
    // Journal table does not exist yet: nothing has been applied.
    return null;
  }
}

export function runMigrations(
  handle: DbHandle,
  migrationsFolder: string = DEFAULT_MIGRATIONS_FOLDER,
): MigrationResult {
  const migrations = readMigrationFiles({ migrationsFolder });
  const lastApplied = lastAppliedMillis(handle);
  const pending =
    lastApplied === null
      ? migrations
      : migrations.filter((m) => m.folderMillis > lastApplied);
  if (pending.length === 0) {
    return { appliedCount: 0, backupPath: null };
  }

  let backupPath: string | null = null;
  if (
    handle.path !== ":memory:" &&
    handle.existedBeforeOpen &&
    statSync(handle.path).size > 0
  ) {
    handle.sqlite.exec("PRAGMA wal_checkpoint(TRUNCATE)");
    backupPath = `${handle.path}.bak-${Date.now()}`;
    copyFileSync(handle.path, backupPath);
  }

  migrate(handle.db, { migrationsFolder });
  return { appliedCount: pending.length, backupPath };
}
