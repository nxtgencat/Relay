import type { Logger } from "@logtape/logtape";

import type { Db } from "../db/client.ts";
import {
  getDevice,
  getMessage as getMessageRow,
  listAllDevices,
  listMessagesByStates,
  purgeExpiredIdempotencyKeys,
  purgeStaleBatchIdempotencyKeys,
  updateDevice,
  type DbOrTx,
  type DeviceRow,
  type MessageRow,
} from "../db/repos.ts";
import {
  SENDING_TIMEOUT_MS,
  UNKNOWN_TTL_MS,
  type MsgEvent,
  type MsgState,
} from "../domain/message-state.ts";
import { getLogger } from "../lib/logger.ts";
import {
  CLAIM_LEASE_MS,
  applyMessageTransition,
  entryAtFor,
  publishMessageUpdatedSafe,
  toMessageDto,
  type MessageDeps,
  type TransitionOutcome,
} from "./messages.ts";
import { enqueueEvents } from "./webhooks.ts";

/**
 * Sweeper tick (wire.md §Sweeper, 30s interval timer): lease expiry,
 * sending timeout, TTL/unknown expiry, presence transitions, scheduled
 * doorbell publish, and idempotency purge. Every item runs in its own
 * transaction and failures are logged per item — `sweeperTick` never
 * throws. Publishes happen after each item's transaction commits.
 *
 * Clock rules (wire.md nit-fixes): sending (10m) and unknown (7d) ages are
 * measured from the entry transition in `message_events`, never from
 * `updated_at` (part reports must not reset them). `updated_at` is only a
 * last-resort fallback for manually inserted rows with no events.
 *
 * Revoke-cleared `claimed` rows (claimed_by NULL, lease fields cleared by
 * devices.revokeDevice) release IMMEDIATELY via the domain `revoked`
 * event (claimed→pending, no attempts increment — T3/controller ruling,
 * fix-loop round 1). Rows with a live claimant keep the lease-expired
 * path (attempts+1). Idempotency purge also deletes stale crashed bulk
 * batches (batch_id set, response_json NULL, created >1h ago).
 */

export const HEARTBEAT_INTERVAL_MS = 60_000;
export const PRESENCE_THRESHOLD_MS = 3 * HEARTBEAT_INTERVAL_MS;
/** Crashed bulk batches (no response_json) older than this are purged. */
export const STALE_BATCH_MS = 3_600_000;

export interface SweeperResult {
  readonly leaseExpired: number;
  /** claimed rows released via domain `revoked` (no attempt burned). */
  readonly revokedReleased: number;
  readonly sendingTimeout: number;
  /** pending/claimed TTL expiry (excludes unknown ageing). */
  readonly ttlExpired: number;
  readonly unknownExpired: number;
  readonly presenceTransitions: number;
  readonly doorbells: number;
  readonly idempotencyPurged: number;
}

function logOf(deps: MessageDeps): Logger {
  return deps.logger ?? getLogger(["relay", "sweeper"]);
}

function errText(err: unknown): string {
  return err instanceof Error ? err.message : "unknown error";
}

type PickFn = (
  tx: DbOrTx,
  row: MessageRow,
) => { readonly event: MsgEvent; readonly reason: string } | null;

/**
 * Run one candidate through the domain machine in its own transaction.
 * Returns the outcome when applied; publishes after commit. Per-item
 * errors are logged and swallowed (returns null).
 */
function transitionOne(
  deps: MessageDeps,
  now: number,
  phase: string,
  messageId: string,
  pick: PickFn,
): TransitionOutcome | null {
  try {
    const outcome = deps.db.transaction(
      (tx) => {
        const row = getMessageRow(tx, messageId);
        if (row === undefined) {
          return null;
        }
        const picked = pick(tx, row);
        if (picked === null) {
          return null;
        }
        return applyMessageTransition(tx, deps.config, row, picked.event, now, {
          reason: picked.reason,
        });
      },
      { behavior: "immediate" },
    );
    if (outcome !== null && outcome.applied) {
      publishMessageUpdatedSafe(deps, outcome.row);
    }
    return outcome;
  } catch (err) {
    logOf(deps).error("sweeper item failed", {
      error: errText(err),
      phase,
      message_id: messageId,
    });
    return null;
  }
}

function leaseDeadline(tx: DbOrTx, row: MessageRow): number | undefined {
  if (row.leaseExpiresAt !== null) {
    return row.leaseExpiresAt;
  }
  if (row.claimedAt !== null) {
    return row.claimedAt + CLAIM_LEASE_MS;
  }
  const entry = entryAtFor(tx, row.id, "claimed");
  if (entry !== undefined) {
    return entry + CLAIM_LEASE_MS;
  }
  return row.updatedAt + CLAIM_LEASE_MS;
}

function entryOrUpdated(tx: DbOrTx, row: MessageRow, state: MsgState): number {
  return entryAtFor(tx, row.id, state) ?? row.updatedAt;
}

// ------------------------------------------------------------- doorbell set

const doorbelledByDb = new WeakMap<object, Set<string>>();

function doorbellSet(db: Db): Set<string> {
  let set = doorbelledByDb.get(db);
  if (set === undefined) {
    set = new Set<string>();
    doorbelledByDb.set(db, set);
  }
  return set;
}

function publishDoorbell(deps: MessageDeps, row: MessageRow): void {
  if (deps.publish === undefined) {
    return;
  }
  const payload = {
    type: "message.doorbell",
    message_id: row.id,
    account_id: row.accountId,
    message: toMessageDto(row),
  };
  // TODO Task 6: realtime topic fan-out is wired through deps.publish;
  // pool messages go to every account device topic (wire.md nit-fixes).
  try {
    if (row.deviceId !== null) {
      deps.publish(`device:${row.deviceId}`, payload);
    } else {
      for (const device of listAllDevices(deps.db)) {
        if (device.accountId === row.accountId && device.revokedAt === null) {
          deps.publish(`device:${device.id}`, payload);
        }
      }
    }
  } catch (err) {
    logOf(deps).warn("doorbell publish failed", { error: errText(err) });
  }
}

// ------------------------------------------------------------------- tick

export function sweeperTick(deps: MessageDeps, now: number): SweeperResult {
  const log = logOf(deps);
  let leaseExpired = 0;
  let revokedReleased = 0;
  let sendingTimeout = 0;
  let ttlExpired = 0;
  let unknownExpired = 0;
  let presenceTransitions = 0;
  let doorbells = 0;
  let idempotencyPurged = 0;

  // -- TTL expiry for pending/claimed (before lease: one transition). ----
  try {
    for (const candidate of listMessagesByStates(deps.db, [
      "pending",
      "claimed",
    ])) {
      if (now < candidate.expiresAt) {
        continue;
      }
      const outcome = transitionOne(
        deps,
        now,
        "ttl_expired",
        candidate.id,
        (tx, row) => {
          void tx;
          if (
            (row.state === "pending" || row.state === "claimed") &&
            now >= row.expiresAt
          ) {
            return { event: { type: "ttl_expired" }, reason: "ttl_expired" };
          }
          return null;
        },
      );
      if (outcome?.applied === true) {
        ttlExpired += 1;
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "ttl_expired",
    });
  }

  // -- Claim release: revoke-cleared rows immediately, lease expiry else --
  try {
    for (const candidate of listMessagesByStates(deps.db, ["claimed"])) {
      let pickedRevoked = false;
      const outcome = transitionOne(
        deps,
        now,
        "claim_release",
        candidate.id,
        (tx, row) => {
          if (row.state !== "claimed") {
            return null;
          }
          // claimed_by NULL ⇒ revokeDevice already released the claimant:
          // free the message now via `revoked`, burning no attempt.
          if (row.claimedBy === null) {
            pickedRevoked = true;
            return { event: { type: "revoked" }, reason: "revoked" };
          }
          const deadline = leaseDeadline(tx, row);
          if (deadline !== undefined && deadline <= now) {
            return {
              event: { type: "lease_expired" },
              reason: "lease_expired",
            };
          }
          return null;
        },
      );
      if (outcome?.applied === true) {
        if (pickedRevoked) {
          revokedReleased += 1;
        } else {
          leaseExpired += 1;
        }
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "claim_release",
    });
  }

  // -- Sending timeout -> unknown ------------------------------------------
  try {
    for (const candidate of listMessagesByStates(deps.db, ["sending"])) {
      const outcome = transitionOne(
        deps,
        now,
        "timeout_sending",
        candidate.id,
        (tx, row) => {
          if (row.state !== "sending") {
            return null;
          }
          const entry = entryOrUpdated(tx, row, "sending");
          if (entry + SENDING_TIMEOUT_MS <= now) {
            return {
              event: { type: "timeout_sending" },
              reason: "timeout_sending",
            };
          }
          return null;
        },
      );
      if (outcome?.applied === true) {
        sendingTimeout += 1;
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "timeout_sending",
    });
  }

  // -- Unknown ageing -> expired -------------------------------------------
  try {
    for (const candidate of listMessagesByStates(deps.db, ["unknown"])) {
      const outcome = transitionOne(
        deps,
        now,
        "unknown_expired",
        candidate.id,
        (tx, row) => {
          if (row.state !== "unknown") {
            return null;
          }
          const entry = entryOrUpdated(tx, row, "unknown");
          if (entry + UNKNOWN_TTL_MS <= now) {
            return {
              event: { type: "ttl_expired" },
              reason: "unknown_expired",
            };
          }
          return null;
        },
      );
      if (outcome?.applied === true) {
        unknownExpired += 1;
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "unknown_expired",
    });
  }

  // -- Presence transitions --------------------------------------------------
  try {
    for (const candidate of listAllDevices(deps.db)) {
      try {
        const flipped = deps.db.transaction(
          (tx): DeviceRow | null => {
            const device = getDevice(tx, candidate.id);
            if (device === undefined || device.revokedAt !== null) {
              return null;
            }
            const online =
              device.lastSeenAt !== null &&
              now - device.lastSeenAt < PRESENCE_THRESHOLD_MS
                ? 1
                : 0;
            if (online === device.onlineState) {
              return null;
            }
            const updated = updateDevice(tx, device.id, {
              onlineState: online,
            });
            if (updated === undefined) {
              return null;
            }
            enqueueEvents(tx, device.accountId, [
              {
                type: online === 1 ? "device.online" : "device.offline",
                at: now,
                deviceId: device.id,
                data: {
                  device_id: device.id,
                  name: device.name,
                  online: online === 1,
                  last_seen_at: device.lastSeenAt,
                },
              },
            ]);
            return updated;
          },
          { behavior: "immediate" },
        );
        if (flipped !== null) {
          presenceTransitions += 1;
          if (deps.publish !== undefined) {
            try {
              deps.publish(`account:${flipped.accountId}`, {
                type: "device.presence",
                device_id: flipped.id,
                online: flipped.onlineState === 1,
                last_seen_at: flipped.lastSeenAt,
              });
            } catch (err) {
              log.warn("presence publish failed", { error: errText(err) });
            }
          }
        }
      } catch (err) {
        log.error("sweeper item failed", {
          error: errText(err),
          phase: "presence",
          device_id: candidate.id,
        });
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "presence",
    });
  }

  // -- Scheduled doorbell ----------------------------------------------------
  try {
    if (deps.publish !== undefined) {
      const seen = doorbellSet(deps.db);
      for (const candidate of listMessagesByStates(deps.db, ["pending"], 500)) {
        if (
          candidate.direction !== "out" ||
          candidate.scheduledAt > now ||
          candidate.expiresAt <= now ||
          seen.has(candidate.id)
        ) {
          continue;
        }
        seen.add(candidate.id);
        publishDoorbell(deps, candidate);
        doorbells += 1;
      }
    }
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "doorbell",
    });
  }

  // -- Idempotency purge (expired windows + stale crashed bulk batches) ---
  try {
    idempotencyPurged = deps.db.transaction(
      (tx) =>
        purgeExpiredIdempotencyKeys(tx, now) +
        purgeStaleBatchIdempotencyKeys(tx, now - STALE_BATCH_MS),
      { behavior: "immediate" },
    );
  } catch (err) {
    log.error("sweeper phase failed", {
      error: errText(err),
      phase: "idempotency_purge",
    });
  }

  return {
    leaseExpired,
    revokedReleased,
    sendingTimeout,
    ttlExpired,
    unknownExpired,
    presenceTransitions,
    doorbells,
    idempotencyPurged,
  };
}
