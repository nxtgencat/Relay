import { createHash } from "node:crypto";
import { mkdirSync, readdirSync, rmSync, statSync } from "node:fs";
import { basename, dirname, join } from "node:path";
import type { Logger } from "@logtape/logtape";
import { Database } from "bun:sqlite";

import type { Db } from "../db/client.ts";
import {
  deletePairing,
  deleteSetting,
  getInboundMessage,
  getMessage as getMessageRow,
  listOldTerminalPairings,
  listTerminalMessagesWithBody,
  purgeOldWebhookDeliveries,
  scrubInboundBody,
  updateMessage,
} from "../db/repos.ts";
import type { Clock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { getLogger } from "../lib/logger.ts";
import { entryAtFor } from "./messages.ts";

/**
 * Retention tick (EP.retention-tick, daily `Bun.cron` in index.ts — never
 * at boot; boot already sweeper-ticks): integrity quick-check gate, then
 * (1) scrub terminal message bodies at terminal-entry +
 * `config.retentionDays` (body -> NULL, body_hash = SHA-256 hex, and
 * phone addresses masked to `***`+last4 per server-store §6; the inbound
 * mirror row in `inbound_messages` is scrubbed to NULL with its from_addr
 * masked in the same tx — it has no hash column, the mirror `messages`
 * row keeps it; queued webhook payload snapshots are never altered),
 * (2) purge
 * finished webhook deliveries older than 90d, (3) delete pairings in
 * `expired`/`used` older than 30d together with their
 * `pairing_pending:<id>` settings stash. `retentionTick` never throws:
 * each phase is caught and logged by error code only (no bodies, phone
 * numbers, or error messages in logs).
 */

export const DAY_MS = 86_400_000;
export const SCRUB_BATCH = 500;
/** Scrub loop cap: at most 20 batches (10k rows) per tick. */
export const SCRUB_MAX_BATCHES = 20;
export const DELIVERY_PURGE_BATCH = 1000;
export const DELIVERY_RETENTION_MS = 90 * DAY_MS;
export const PAIRING_RETENTION_MS = 30 * DAY_MS;
const PAIRING_BATCH = 500;
export const BACKUP_KEEP = 7;

const TERMINAL_STATES: ReadonlySet<string> = new Set([
  "delivered",
  "failed",
  "expired",
  "cancelled",
]);

export interface RetentionDeps {
  readonly db: Db;
  readonly config: Config;
  readonly clock: Clock;
  readonly logger?: Logger;
  /** Raw bun:sqlite handle for PRAGMA/VACUUM; defaults to the drizzle `$client`. */
  readonly sqlite?: Database;
}

export interface RetentionResult {
  readonly scrubbed: number;
  readonly deliveriesPurged: number;
  readonly pairingsPurged: number;
}

export interface BackupResult {
  readonly path: string;
  readonly bytes: number;
}

/**
 * Phone masking on scrub (server-store §6): `***` + last 4 chars of the
 * original address (digits-or-chars), or bare `***` for shorter values.
 */
export function maskPhoneAddress(addr: string): string {
  return addr.length >= 4 ? `***${addr.slice(-4)}` : "***";
}

function maskNullable(addr: string | null): string | null {
  return addr === null ? null : maskPhoneAddress(addr);
}

function logOf(deps: RetentionDeps): Logger {
  return deps.logger ?? getLogger(["relay", "retention"]);
}

/** Log-safe error code only — never messages, paths, or bodies. */
function errorCode(err: unknown): string {
  if (err !== null && typeof err === "object") {
    const code = (err as { readonly code?: unknown }).code;
    if (typeof code === "string" && code !== "") {
      return code;
    }
    if (err instanceof Error && err.name !== "") {
      return err.name;
    }
  }
  return "error";
}

/** Raw sqlite handle behind a drizzle Db (`$client`) or a bare Database. */
function resolveRaw(source: Db | Database): Database | undefined {
  if (source instanceof Database) {
    return source;
  }
  return (source as { readonly $client?: Database }).$client;
}

function rawFor(deps: RetentionDeps): Database | undefined {
  return deps.sqlite ?? resolveRaw(deps.db);
}

/** True when every row of `pragma` reports "ok" (quick/integrity check). */
function pragmaOk(raw: Database, pragma: string): boolean {
  const rows = raw.query(pragma).all() as Record<string, unknown>[];
  return rows.length > 0 && rows.every((row) => Object.values(row)[0] === "ok");
}

// --------------------------------------------------------------------- tick

export function retentionTick(
  deps: RetentionDeps,
  now: number = deps.clock.now(),
): RetentionResult {
  const log = logOf(deps);
  const zero: RetentionResult = {
    scrubbed: 0,
    deliveriesPurged: 0,
    pairingsPurged: 0,
  };

  // 0. Integrity gate: a failed quick_check skips the whole tick.
  try {
    const raw = rawFor(deps);
    if (raw === undefined || !pragmaOk(raw, "PRAGMA quick_check")) {
      log.error("integrity check failed", {
        code: "integrity_check_failed",
        phase: "retention",
      });
      return zero;
    }
  } catch (err) {
    log.error("integrity check failed", {
      code: errorCode(err),
      phase: "retention",
    });
    return zero;
  }

  // 1. Scrub terminal bodies past retention: batches of 500 (per-row tx)
  // until a short batch, capped at SCRUB_MAX_BATCHES (20 × 500 = 10k
  // rows) per tick. A batch that scrubs nothing (e.g. only fresh terminal
  // rows not yet past retention) also stops the loop — rescanning the
  // same candidate head cannot make progress this tick.
  let scrubbed = 0;
  try {
    const retentionMs = deps.config.retentionDays * DAY_MS;
    for (let batchIndex = 0; batchIndex < SCRUB_MAX_BATCHES; batchIndex++) {
      const candidates = listTerminalMessagesWithBody(deps.db, SCRUB_BATCH);
      if (candidates.length === 0) {
        break;
      }
      let scrubbedThisBatch = 0;
      for (const candidate of candidates) {
        try {
          const did = deps.db.transaction(
            (tx) => {
              const row = getMessageRow(tx, candidate.id);
              if (
                row === undefined ||
                row.body === null ||
                !TERMINAL_STATES.has(row.state)
              ) {
                return false;
              }
              const terminalEntryAt =
                entryAtFor(tx, row.id, row.state) ?? row.updatedAt;
              if (terminalEntryAt + retentionMs > now) {
                return false;
              }
              const bodyHash = createHash("sha256")
                .update(row.body, "utf8")
                .digest("hex");
              updateMessage(tx, row.id, {
                body: null,
                bodyHash,
                toAddr: maskPhoneAddress(row.toAddr),
                fromAddr: maskNullable(row.fromAddr),
              });
              const inbound = getInboundMessage(tx, row.id);
              if (inbound !== undefined) {
                scrubInboundBody(
                  tx,
                  row.id,
                  maskPhoneAddress(inbound.fromAddr),
                );
              }
              return true;
            },
            { behavior: "immediate" },
          );
          if (did) {
            scrubbed += 1;
            scrubbedThisBatch += 1;
          }
        } catch (err) {
          log.error("retention scrub failed", {
            code: errorCode(err),
            phase: "scrub",
            message_id: candidate.id,
          });
        }
      }
      if (candidates.length < SCRUB_BATCH || scrubbedThisBatch === 0) {
        break;
      }
    }
  } catch (err) {
    log.error("retention phase failed", {
      code: errorCode(err),
      phase: "scrub",
    });
  }

  // 2. Purge finished webhook deliveries older than 90d (batches of 1000).
  let deliveriesPurged = 0;
  try {
    const cutoff = now - DELIVERY_RETENTION_MS;
    for (;;) {
      const batch = deps.db.transaction(
        (tx) => purgeOldWebhookDeliveries(tx, cutoff, DELIVERY_PURGE_BATCH),
        { behavior: "immediate" },
      );
      deliveriesPurged += batch;
      if (batch < DELIVERY_PURGE_BATCH) {
        break;
      }
    }
  } catch (err) {
    log.error("retention phase failed", {
      code: errorCode(err),
      phase: "deliveries_purge",
    });
  }

  // 3. Delete old finished pairings + their pairing_pending stash (same tx).
  let pairingsPurged = 0;
  try {
    const cutoff = now - PAIRING_RETENTION_MS;
    for (;;) {
      const deleted = deps.db.transaction(
        (tx) => {
          let count = 0;
          for (const pairing of listOldTerminalPairings(
            tx,
            cutoff,
            PAIRING_BATCH,
          )) {
            deletePairing(tx, pairing.id);
            deleteSetting(tx, `pairing_pending:${pairing.id}`);
            count += 1;
          }
          return count;
        },
        { behavior: "immediate" },
      );
      pairingsPurged += deleted;
      if (deleted < PAIRING_BATCH) {
        break;
      }
    }
  } catch (err) {
    log.error("retention phase failed", {
      code: errorCode(err),
      phase: "pairings_purge",
    });
  }

  return { scrubbed, deliveriesPurged, pairingsPurged };
}

// ------------------------------------------------------------------- backup

/**
 * Consistent snapshot via `VACUUM INTO '<dest>'` (single quotes doubled;
 * parent dirs created recursively), verified with `integrity_check` on a
 * readonly second connection. A failed verification deletes the partial
 * file and throws. An existing dest is replaced.
 */
export function backupDb(
  source: Db | Database,
  destPath: string,
): BackupResult {
  const raw = resolveRaw(source);
  if (raw === undefined) {
    throw new Error("backup source has no raw sqlite handle");
  }
  mkdirSync(dirname(destPath), { recursive: true });
  rmSync(destPath, { force: true });
  const escaped = destPath.replaceAll("'", "''");
  raw.exec(`VACUUM INTO '${escaped}'`);
  try {
    const copy = new Database(destPath, { readonly: true });
    try {
      if (!pragmaOk(copy, "PRAGMA integrity_check")) {
        throw new Error("backup integrity check failed");
      }
    } finally {
      copy.close();
    }
  } catch (err) {
    rmSync(destPath, { force: true });
    throw err;
  }
  return { path: destPath, bytes: Bun.file(destPath).size };
}

function pruneOldBackups(dbPath: string, log: Logger): void {
  const dir = dirname(dbPath);
  const prefix = `${basename(dbPath)}.bak-`;
  let names: string[];
  try {
    names = readdirSync(dir);
  } catch (err) {
    log.warn("backup prune failed", {
      code: errorCode(err),
      phase: "backup_prune",
    });
    return;
  }
  const entries = names
    .filter((name) => name.startsWith(prefix))
    .map((name) => {
      const path = join(dir, name);
      let mtimeMs: number;
      try {
        mtimeMs = statSync(path).mtimeMs;
      } catch {
        mtimeMs = 0;
      }
      return { name, path, mtimeMs };
    })
    .sort((a, b) => b.mtimeMs - a.mtimeMs || b.name.localeCompare(a.name));
  for (const entry of entries.slice(BACKUP_KEEP)) {
    try {
      rmSync(entry.path, { force: true });
    } catch (err) {
      log.warn("backup prune failed", {
        code: errorCode(err),
        phase: "backup_prune",
      });
    }
  }
}

/**
 * Nightly backup to `<dbPath>.bak-<YYYYMMDD>` (UTC date of `now`), pruning
 * sibling `*.bak-*` files to the newest {@link BACKUP_KEEP}. Never throws;
 * returns the backup result, or null (logged) on failure.
 */
export function nightlyBackup(
  deps: RetentionDeps,
  now: number = deps.clock.now(),
): BackupResult | null {
  const log = logOf(deps);
  try {
    const raw = rawFor(deps);
    if (raw === undefined) {
      throw new Error("backup source has no raw sqlite handle");
    }
    const date = new Date(now);
    const pad = (n: number): string => String(n).padStart(2, "0");
    const ymd = `${date.getUTCFullYear()}${pad(date.getUTCMonth() + 1)}${pad(date.getUTCDate())}`;
    const result = backupDb(raw, `${deps.config.dbPath}.bak-${ymd}`);
    pruneOldBackups(deps.config.dbPath, log);
    return result;
  } catch (err) {
    log.error("nightly backup failed", {
      code: errorCode(err),
      phase: "backup",
    });
    return null;
  }
}
