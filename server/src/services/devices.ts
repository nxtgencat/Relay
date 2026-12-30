import { createHmac, randomBytes } from "node:crypto";
import { renderSVG } from "uqr";
import { z } from "zod";

import type { Db } from "../db/client.ts";
import {
  clearClaimsForDevice,
  deleteSetting,
  getAccount,
  getDevice,
  getDeviceByCredentialHash,
  getPairing,
  getSetting,
  insertAccount,
  insertDevice,
  insertPairing,
  setSetting,
  updateDevice,
  updatePairing,
  type DeviceRow,
  type PairingRow,
} from "../db/repos.ts";
import type { PairingState } from "../db/schema/index.ts";
import { type Actor, type DeviceActor } from "../lib/auth.ts";
import { systemClock, type Clock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { AppError } from "../lib/errors.ts";
import { newId } from "../lib/ids.ts";
import { hashToken, newToken, secretEquals } from "../lib/tokens.ts";
import { enqueueEvents } from "./webhooks.ts";

/**
 * Devices service (UNIT.server-devices, wire.md §Credentials): first-boot
 * bootstrap, QR pairing ceremony, heartbeat, revocation, rotation.
 *
 * Pairing flow: `createPairing` mints a 128-bit one-time secret (SHA-256
 * hash stored, TTL 10m) + SAS code. `completePairingStep1` validates the
 * secret and stashes the device info as *pending* (no device row yet);
 * `confirmSas` verifies the SAS code and, in ONE transaction, inserts the
 * device row, marks the pairing used, and clears the pending stash.
 * The schema has no pending-info column, so the stash lives in
 * DB.settings under `pairing_pending:<pairingId>` (cleared on use/expiry).
 * All secret/expiry/replay failures collapse to ERR.pairing-invalid 401.
 */

export const PRIMARY_ACCOUNT_ID = "acc_primary";
export const PAIRING_TTL_MS = 600_000;
/** Wrong SAS codes allowed before the pairing is expired (then re-pair). */
export const MAX_SAS_ATTEMPTS = 5;

const ADMIN_PASSWORD_HASH_SETTING_KEY = "admin_password_hash";

function pendingKey(pairingId: string): string {
  return `pairing_pending:${pairingId}`;
}

// --------------------------------------------------------------- wire inputs

export const simSchema = z.strictObject({
  slot: z.number().int().min(0).max(3),
  sub_id: z.number().int().min(0),
  carrier: z.string().min(1).max(64).optional(),
  number_last4: z
    .string()
    .regex(/^\d{4}$/)
    .optional(),
});
export type SimInput = z.infer<typeof simSchema>;

export const deviceInfoSchema = z.strictObject({
  device_name: z.string().min(1).max(128),
  model: z.string().min(1).max(64).optional(),
  android_version: z.string().min(1).max(64).optional(),
  app_version: z.string().min(1).max(64).optional(),
  sims: z.array(simSchema).max(4).default([]),
});
export type DeviceInfoInput = z.infer<typeof deviceInfoSchema>;

export const heartbeatPayloadSchema = z.strictObject({
  battery: z.number().int().min(0).max(100),
  sims: z.array(simSchema).max(4),
  app_version: z.string().min(1).max(64),
});
export type HeartbeatPayload = z.infer<typeof heartbeatPayloadSchema>;

const sasCodeSchema = z.string().regex(/^\d{6}$/);

const pendingSchema = z.object({
  deviceInfo: deviceInfoSchema,
  attempts: z.number().int().min(0),
});
type PairingPending = z.infer<typeof pendingSchema>;

/**
 * Frozen SAS derivation: 6 digits from
 * `u32be(HMAC-SHA256(key=pairing_secret, "relay-sas-v1|<pairing_id>")[0..4]) mod 1e6`.
 * Inputs are exactly what the QR payload carries, so the phone can compute
 * the same code the dashboard displays. Exported for the fake-phone smoke.
 */
export function computeSasCode(secretPlain: string, pairingId: string): string {
  const digest = createHmac("sha256", secretPlain)
    .update(`relay-sas-v1|${pairingId}`, "utf8")
    .digest();
  return String(digest.readUInt32BE(0) % 1_000_000).padStart(6, "0");
}

// ------------------------------------------------------------------ bootstrap

/**
 * Idempotent first-boot seed (wire.md §Credentials): ensures the
 * `acc_primary` account exists and, when `CFG.auth_admin_password` is set
 * and no hash is stored yet, seeds the argon2id hash in DB.settings
 * (`admin_password_hash` — the accounts table has no credential column).
 * Healing only fills missing pieces: an existing hash is never overwritten,
 * so the password is unchanged across restarts (change it by deleting the
 * setting while stopped). LAN mode without a password creates the account
 * with no admin login until a later boot provides one.
 */
export async function bootstrapAccount(
  db: Db,
  config: Config,
  clock: Clock = systemClock,
): Promise<{ readonly accountId: string; readonly created: boolean }> {
  if (config.adminPassword !== undefined && config.adminPassword.length < 12) {
    // loadConfig enforces this; guard direct callers too.
    throw new Error("RELAY_ADMIN_PASSWORD: must be at least 12 characters");
  }
  // Argon2id hashing is async I/O: keep it outside the transaction.
  const adminPasswordHash =
    config.adminPassword === undefined
      ? undefined
      : await Bun.password.hash(config.adminPassword, "argon2id");
  const created = db.transaction(
    (tx) => {
      let inserted = false;
      if (getAccount(tx, PRIMARY_ACCOUNT_ID) === undefined) {
        insertAccount(tx, {
          id: PRIMARY_ACCOUNT_ID,
          name: "Primary",
          createdAt: clock.now(),
        });
        inserted = true;
      }
      if (
        adminPasswordHash !== undefined &&
        getSetting(tx, ADMIN_PASSWORD_HASH_SETTING_KEY) === undefined
      ) {
        setSetting(tx, ADMIN_PASSWORD_HASH_SETTING_KEY, adminPasswordHash);
      }
      return inserted;
    },
    { behavior: "immediate" },
  );
  return { accountId: PRIMARY_ACCOUNT_ID, created };
}

// ------------------------------------------------------------------- pairing

export interface CreatedPairing {
  readonly pairingId: string;
  readonly qrPayload: string;
  /** SVG rendering of `qrPayload`, rendered at creation (secret is hash-only at rest, so it cannot be rebuilt later). */
  readonly qrSvg: string;
  /** One-time pairing secret — returned once here, only its hash is stored. */
  readonly secretPlain: string;
  readonly sasCode: string;
  readonly expiresAt: number;
}

export function createPairing(
  db: Db,
  accountId: string,
  clock: Clock,
  opts?: { readonly publicUrl?: string },
): CreatedPairing {
  if (z.string().min(1).safeParse(accountId).success === false) {
    throw AppError.validation("validation failed");
  }
  if (getAccount(db, accountId) === undefined) {
    throw AppError.notFound("account not found");
  }
  const now = clock.now();
  const pairingId = newId();
  const secretPlain = randomBytes(16).toString("base64url");
  const expiresAt = now + PAIRING_TTL_MS;
  insertPairing(db, {
    id: pairingId,
    accountId,
    secretHash: hashToken(secretPlain),
    state: "open",
    expiresAt,
    createdAt: now,
    deviceId: null,
  });
  const server = encodeURIComponent(opts?.publicUrl ?? "");
  const qrPayload =
    `relay://pair?v=1&server=${server}` +
    `&pairing_id=${pairingId}&secret=${secretPlain}`;
  return {
    pairingId,
    qrPayload,
    qrSvg: renderSVG(qrPayload),
    secretPlain,
    sasCode: computeSasCode(secretPlain, pairingId),
    expiresAt,
  };
}

function expirePairing(db: Db, pairingId: string): void {
  db.transaction(
    (tx) => {
      updatePairing(tx, pairingId, { state: "expired" });
      deleteSetting(tx, pendingKey(pairingId));
    },
    { behavior: "immediate" },
  );
}

/**
 * Shared pairing gate for step1/confirm. Every failure — unknown id,
 * wrong secret, used, expired — throws the same ERR.pairing-invalid;
 * an open-but-past-TTL row is transitioned to `expired` as a side effect.
 */
function assertOpenPairing(
  db: Db,
  pairingId: string,
  secret: string,
  clock: Clock,
): PairingRow {
  const row = getPairing(db, pairingId);
  if (
    row === undefined ||
    row.state !== "open" ||
    !secretEquals(hashToken(secret), row.secretHash)
  ) {
    throw AppError.pairingInvalid();
  }
  if (clock.now() >= row.expiresAt) {
    expirePairing(db, pairingId);
    throw AppError.pairingInvalid();
  }
  return row;
}

function loadPending(
  db: Parameters<Parameters<Db["transaction"]>[0]>[0] | Db,
  pairingId: string,
): PairingPending | null {
  const raw = getSetting(db, pendingKey(pairingId));
  if (raw === undefined) {
    return null;
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw) as unknown;
  } catch {
    return null;
  }
  const result = pendingSchema.safeParse(parsed);
  return result.success ? result.data : null;
}

/**
 * Step 1 (phone, pairing-secret bearer): validates the one-time secret and
 * stashes device info as pending. Does NOT create a device or consume the
 * pairing — that happens at SAS confirm. Re-calling step1 while open
 * refreshes the device info but preserves the SAS attempt count.
 */
export function completePairingStep1(
  db: Db,
  pairingId: string,
  secret: string,
  deviceInfo: unknown,
  clock: Clock,
): { readonly state: "sas_required" } {
  const parsed = deviceInfoSchema.safeParse(deviceInfo);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  assertOpenPairing(db, pairingId, secret, clock);
  const attempts = loadPending(db, pairingId)?.attempts ?? 0;
  setSetting(
    db,
    pendingKey(pairingId),
    JSON.stringify({
      deviceInfo: parsed.data,
      attempts,
    }),
  );
  return { state: "sas_required" };
}

export interface ConfirmedPairing {
  readonly deviceId: string;
  /** Device credential plaintext — shown once, only its hash is stored. */
  readonly credential: string;
  readonly pairingId: string;
  readonly accountId: string;
}

/**
 * Step 2 (phone, pairing-secret bearer + SAS code): on a correct code, ONE
 * transaction inserts the device row, stores the credential hash, marks
 * the pairing `used`, and clears the pending stash. A wrong code throws
 * ERR.pairing-invalid and leaves the pairing open for retry (up to
 * MAX_SAS_ATTEMPTS, after which the pairing expires).
 */
export function confirmSas(
  db: Db,
  pairingId: string,
  secret: string,
  code: string,
  clock: Clock,
): ConfirmedPairing {
  if (!sasCodeSchema.safeParse(code).success) {
    throw AppError.validation("validation failed");
  }
  const pairing = assertOpenPairing(db, pairingId, secret, clock);
  const pending = loadPending(db, pairingId);
  if (pending === null) {
    // Step1 was never completed (or already consumed): unified failure.
    throw AppError.pairingInvalid();
  }
  if (!secretEquals(code, computeSasCode(secret, pairingId))) {
    const attempts = pending.attempts + 1;
    if (attempts >= MAX_SAS_ATTEMPTS) {
      expirePairing(db, pairingId);
    } else {
      setSetting(
        db,
        pendingKey(pairingId),
        JSON.stringify({
          deviceInfo: pending.deviceInfo,
          attempts,
        }),
      );
    }
    throw AppError.pairingInvalid();
  }

  const token = newToken("rt_dev_");
  const deviceId = newId();
  const now = clock.now();
  const info = pending.deviceInfo;
  db.transaction(
    (tx) => {
      // Re-validate inside the tx: a racing confirm may have consumed the
      // pairing between the check above and this transaction.
      const current = getPairing(tx, pairingId);
      if (current === undefined || current.state !== "open") {
        throw AppError.pairingInvalid();
      }
      if (loadPending(tx, pairingId) === null) {
        throw AppError.pairingInvalid();
      }
      insertDevice(tx, {
        id: deviceId,
        accountId: pairing.accountId,
        name: info.device_name,
        credentialHash: token.hash,
        model: info.model ?? null,
        androidVersion: info.android_version ?? null,
        appVersion: info.app_version ?? null,
        lastSeenAt: now,
        onlineState: 0,
        simsJson: JSON.stringify(info.sims),
        smsPerMinute: null,
        revokedAt: null,
        createdAt: now,
      });
      updatePairing(tx, pairingId, { state: "used", deviceId });
      deleteSetting(tx, pendingKey(pairingId));
    },
    { behavior: "immediate" },
  );
  return {
    deviceId,
    credential: token.plain,
    pairingId,
    accountId: pairing.accountId,
  };
}

export interface PairingPoll {
  readonly pairingId: string;
  readonly state: PairingState;
  readonly deviceId: string | null;
}

/**
 * Dashboard poll (admin, account-scoped): unknown or cross-account pairings
 * are 404. An open pairing past its TTL reports (and becomes) `expired`.
 */
export function pollPairing(
  db: Db,
  accountId: string,
  pairingId: string,
  clock: Clock,
): PairingPoll {
  const row = getPairing(db, pairingId);
  if (row === undefined || row.accountId !== accountId) {
    throw AppError.notFound("pairing not found");
  }
  let state = row.state;
  if (state === "open" && clock.now() >= row.expiresAt) {
    expirePairing(db, pairingId);
    state = "expired";
  }
  return { pairingId: row.id, state, deviceId: row.deviceId };
}

// ------------------------------------------------------------------ heartbeat

function resolveDeviceRow(db: Db, actor: DeviceActor): DeviceRow {
  const row = getDevice(db, actor.deviceId);
  if (
    row === undefined ||
    row.accountId !== actor.accountId ||
    row.revokedAt !== null
  ) {
    throw AppError.unauthorized();
  }
  return row;
}

/**
 * Device heartbeat: refreshes `last_seen_at`, SIM inventory, and app
 * version. `battery` is validated but not persisted (no column; it only
 * proves presence). Presence (`online_state`) transitions are owned by
 * the Task 5 sweeper, not here.
 */
export function heartbeat(
  db: Db,
  device: DeviceActor,
  payload: unknown,
  clock: Clock,
): DeviceRow {
  const parsed = heartbeatPayloadSchema.safeParse(payload);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  const row = resolveDeviceRow(db, device);
  const updated = updateDevice(db, row.id, {
    lastSeenAt: clock.now(),
    simsJson: JSON.stringify(parsed.data.sims),
    appVersion: parsed.data.app_version,
  });
  if (updated === undefined) {
    throw AppError.internal("device vanished during heartbeat");
  }
  return updated;
}

// ------------------------------------------------------- credential lifecycle

/**
 * Authenticate an `rt_dev_` plaintext credential. Revoked devices have a
 * NULL credential_hash, so their old plaintext simply misses the lookup.
 */
export function authenticateDevice(
  db: Db,
  plainCredential: string,
): Actor | null {
  if (plainCredential === "") {
    return null;
  }
  const row = getDeviceByCredentialHash(db, hashToken(plainCredential));
  if (row === undefined || row.revokedAt !== null) {
    return null;
  }
  return { kind: "device", accountId: row.accountId, deviceId: row.id };
}

function rotateCredential(
  db: Db,
  deviceId: string,
): { readonly deviceId: string; readonly credential: string } {
  const row = getDevice(db, deviceId);
  if (row === undefined) {
    throw AppError.notFound("device not found");
  }
  if (row.revokedAt !== null) {
    // Rotation must never resurrect a revoked credential.
    throw AppError.unauthorized("device revoked");
  }
  const token = newToken("rt_dev_");
  const updated = updateDevice(db, deviceId, { credentialHash: token.hash });
  if (updated === undefined) {
    throw AppError.notFound("device not found");
  }
  return { deviceId, credential: token.plain };
}

/** Admin rotation: the old credential stops authenticating immediately. */
export function rotateDeviceCredential(
  db: Db,
  deviceId: string,
): { readonly deviceId: string; readonly credential: string } {
  return rotateCredential(db, deviceId);
}

/** Device self-rotation (phone presents its current credential as actor). */
export function deviceSelfRotate(
  db: Db,
  device: DeviceActor,
): { readonly deviceId: string; readonly credential: string } {
  const row = resolveDeviceRow(db, device);
  return rotateCredential(db, row.id);
}

/**
 * Revoke a device in one transaction: `revoked_at` set, credential hash
 * cleared (old plaintext stops authenticating), `online_state` forced to
 * 0, lease fields cleared on its `claimed` messages, and a
 * `device.revoked` webhook enqueued for matching account webhooks. The
 * `claimed -> pending` state release proper is applied by the Task 5
 * state machine/sweeper revoked-event path.
 * Idempotent: re-revoking keeps the original `revoked_at` and enqueues
 * no second webhook.
 */
export function revokeDevice(
  db: Db,
  deviceId: string,
  clock: Clock = systemClock,
): DeviceRow {
  return db.transaction(
    (tx) => {
      const row = getDevice(tx, deviceId);
      if (row === undefined) {
        throw AppError.notFound("device not found");
      }
      if (row.revokedAt !== null) {
        return row;
      }
      const now = clock.now();
      const updated = updateDevice(tx, deviceId, {
        revokedAt: now,
        credentialHash: null,
        onlineState: 0,
      });
      clearClaimsForDevice(tx, deviceId, now);
      enqueueEvents(tx, row.accountId, [
        {
          type: "device.revoked",
          at: now,
          deviceId,
        },
      ]);
      return updated ?? row;
    },
    { behavior: "immediate" },
  );
}
