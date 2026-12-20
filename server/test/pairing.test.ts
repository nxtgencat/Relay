import { afterEach, describe, expect, test } from "bun:test";

import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getDevice,
  getDeviceByCredentialHash,
  getMessage,
  getPairing,
  getSetting,
  insertMessage,
  insertWebhook,
  updateDevice,
} from "../src/db/repos.ts";
import type { Actor } from "../src/lib/auth.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig } from "../src/lib/config.ts";
import { AppError } from "../src/lib/errors.ts";
import { hashToken } from "../src/lib/tokens.ts";
import {
  authenticateDevice,
  bootstrapAccount,
  completePairingStep1,
  confirmSas,
  computeSasCode,
  createPairing,
  deviceSelfRotate,
  heartbeat,
  pollPairing,
  revokeDevice,
  rotateDeviceCredential,
} from "../src/services/devices.ts";

const NOW = 1_735_689_600_000;
const PAIRING_TTL_MS = 600_000;

let handle: DbHandle | undefined;

async function setup(): Promise<{ db: Db; clock: FakeClock }> {
  handle = openDb(":memory:");
  runMigrations(handle);
  const clock = new FakeClock(NOW);
  await bootstrapAccount(
    handle.db,
    loadConfig({ RELAY_LAN_MODE: "true" }),
    clock,
  );
  return { db: handle.db, clock };
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

const DEVICE_INFO = {
  device_name: "Pixel 8",
  model: "Pixel 8",
  android_version: "15",
  app_version: "0.1.0",
  sims: [
    { slot: 0, sub_id: 101, carrier: "Example Mobile", number_last4: "4567" },
  ],
};

type PairedDevice = {
  readonly pairingId: string;
  readonly secretPlain: string;
  readonly sasCode: string;
  readonly deviceId: string;
  readonly credential: string;
  readonly actor: Extract<Actor, { kind: "device" }>;
};

async function pairHappyPath(db: Db, clock: FakeClock): Promise<PairedDevice> {
  const created = createPairing(db, "acc_primary", clock);
  const step1 = completePairingStep1(
    db,
    created.pairingId,
    created.secretPlain,
    DEVICE_INFO,
    clock,
  );
  expect(step1.state).toBe("sas_required");
  const confirmed = confirmSas(
    db,
    created.pairingId,
    created.secretPlain,
    created.sasCode,
    clock,
  );
  return {
    pairingId: created.pairingId,
    secretPlain: created.secretPlain,
    sasCode: created.sasCode,
    deviceId: confirmed.deviceId,
    credential: confirmed.credential,
    actor: {
      kind: "device",
      accountId: "acc_primary",
      deviceId: confirmed.deviceId,
    },
  };
}

function deviceCount(db: Db): number {
  void db;
  const row = handle?.sqlite
    .query("SELECT COUNT(*) AS c FROM devices")
    .get() as { c: number };
  return row.c;
}

function wrongCode(code: string): string {
  return String((Number(code) + 1) % 1_000_000).padStart(6, "0");
}

function expectAppError(
  fn: () => unknown,
  status: number,
  code: string,
): AppError {
  try {
    fn();
  } catch (err) {
    expect(err).toBeInstanceOf(AppError);
    const appErr = err as AppError;
    expect(appErr.status).toBe(status);
    expect(appErr.code).toBe(code);
    return appErr;
  }
  throw new Error(`expected AppError ${status} ${code}, but nothing thrown`);
}

describe("createPairing", () => {
  test("secret shown once, SHA-256 hash at rest, QR payload + SAS + 10m TTL", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock, {
      publicUrl: "https://relay.example.test:8443",
    });
    expect(created.secretPlain).toMatch(/^[A-Za-z0-9_-]{22}$/);
    expect(created.expiresAt).toBe(NOW + PAIRING_TTL_MS);
    expect(created.sasCode).toMatch(/^\d{6}$/);
    expect(computeSasCode(created.secretPlain, created.pairingId)).toBe(
      created.sasCode,
    );
    expect(created.qrPayload.startsWith("relay://pair?v=1&server=")).toBe(true);
    expect(
      created.qrPayload.includes(
        `server=${encodeURIComponent("https://relay.example.test:8443")}`,
      ),
    ).toBe(true);
    expect(created.qrPayload.includes(`pairing_id=${created.pairingId}`)).toBe(
      true,
    );
    expect(created.qrPayload.includes(`secret=${created.secretPlain}`)).toBe(
      true,
    );

    const row = getPairing(db, created.pairingId);
    expect(row?.state).toBe("open");
    expect(row?.accountId).toBe("acc_primary");
    expect(row?.secretHash).toBe(hashToken(created.secretPlain));
    expect(row?.expiresAt).toBe(NOW + PAIRING_TTL_MS);
    expect(JSON.stringify(row).includes(created.secretPlain)).toBe(false);
  });

  test("unknown account -> 404 not_found", async () => {
    const { db, clock } = await setup();
    expectAppError(
      () => createPairing(db, "acc_missing", clock),
      404,
      "not_found",
    );
  });

  // Independent SAS test vector (expected value NOT derived via
  // computeSasCode): secret="test-secret-for-sas-vector",
  // pairing_id="pair_test_123",
  // HMAC-SHA256(key=secret, msg="relay-sas-v1|pair_test_123") first 4
  // bytes BE uint32 = 987334709; 987334709 % 1_000_000 = 334709 -> "334709".
  test("SAS frozen vector: HMAC-SHA256(secret, relay-sas-v1|pairing_id) u32be % 1e6, zero-padded 6", () => {
    expect(computeSasCode("test-secret-for-sas-vector", "pair_test_123")).toBe(
      "334709",
    );
  });
});

describe("pairing happy path + replay", () => {
  test("step1 -> sas_required, correct SAS creates device + credential once, marks used", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);

    expect(paired.credential).toMatch(/^rt_dev_[A-Za-z0-9_-]{43}$/);
    const device = getDevice(db, paired.deviceId);
    expect(device?.accountId).toBe("acc_primary");
    expect(device?.name).toBe("Pixel 8");
    expect(device?.model).toBe("Pixel 8");
    expect(device?.androidVersion).toBe("15");
    expect(device?.appVersion).toBe("0.1.0");
    expect(device?.credentialHash).toBe(hashToken(paired.credential));
    expect(device?.revokedAt).toBeNull();
    expect(JSON.parse(device?.simsJson ?? "null")).toEqual(DEVICE_INFO.sims);
    expect(JSON.stringify(device).includes(paired.credential)).toBe(false);

    const pairing = getPairing(db, paired.pairingId);
    expect(pairing?.state).toBe("used");
    expect(pairing?.deviceId).toBe(paired.deviceId);
    expect(
      getSetting(db, `pairing_pending:${paired.pairingId}`),
    ).toBeUndefined();
    expect(deviceCount(db)).toBe(1);

    // The minted credential authenticates as the device actor.
    expect(authenticateDevice(db, paired.credential)).toEqual(paired.actor);
  });

  test("replay: used secret rejected at step1 and confirm, no second device", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    expectAppError(
      () =>
        completePairingStep1(
          db,
          paired.pairingId,
          paired.secretPlain,
          DEVICE_INFO,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expectAppError(
      () =>
        confirmSas(
          db,
          paired.pairingId,
          paired.secretPlain,
          paired.sasCode,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(deviceCount(db)).toBe(1);
  });
});

describe("pairing invalid unified errors", () => {
  test("wrong secret at step1 -> 401 pairing_invalid; unknown pairing id -> same code", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    const err = expectAppError(
      () =>
        completePairingStep1(
          db,
          created.pairingId,
          "wrong-secret-value",
          DEVICE_INFO,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(err.message).toBe("pairing invalid");
    expectAppError(
      () =>
        completePairingStep1(
          db,
          "pair_missing",
          created.secretPlain,
          DEVICE_INFO,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    // No pending step stored, so even the correct SAS cannot confirm yet.
    expectAppError(
      () =>
        confirmSas(
          db,
          created.pairingId,
          created.secretPlain,
          created.sasCode,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(deviceCount(db)).toBe(0);
    expect(pollPairing(db, "acc_primary", created.pairingId, clock).state).toBe(
      "open",
    );
  });

  test("expired (at TTL boundary) -> same 401 pairing_invalid, poll reports expired, no device", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    clock.advance(PAIRING_TTL_MS); // exactly expiresAt
    expectAppError(
      () =>
        completePairingStep1(
          db,
          created.pairingId,
          created.secretPlain,
          DEVICE_INFO,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(pollPairing(db, "acc_primary", created.pairingId, clock)).toEqual({
      pairingId: created.pairingId,
      state: "expired",
      deviceId: null,
    });
    expectAppError(
      () =>
        confirmSas(
          db,
          created.pairingId,
          created.secretPlain,
          created.sasCode,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(deviceCount(db)).toBe(0);
  });

  test("wrong secret at confirm -> 401 pairing_invalid, pairing stays open", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    completePairingStep1(
      db,
      created.pairingId,
      created.secretPlain,
      DEVICE_INFO,
      clock,
    );
    expectAppError(
      () =>
        confirmSas(
          db,
          created.pairingId,
          "wrong-secret-value",
          created.sasCode,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(pollPairing(db, "acc_primary", created.pairingId, clock).state).toBe(
      "open",
    );
    expect(deviceCount(db)).toBe(0);
  });
});

describe("SAS confirm", () => {
  test("wrong code rejects but pairing stays open; correct code then completes", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    completePairingStep1(
      db,
      created.pairingId,
      created.secretPlain,
      DEVICE_INFO,
      clock,
    );
    expectAppError(
      () =>
        confirmSas(
          db,
          created.pairingId,
          created.secretPlain,
          wrongCode(created.sasCode),
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(pollPairing(db, "acc_primary", created.pairingId, clock).state).toBe(
      "open",
    );
    expect(deviceCount(db)).toBe(0);

    const confirmed = confirmSas(
      db,
      created.pairingId,
      created.secretPlain,
      created.sasCode,
      clock,
    );
    expect(confirmed.deviceId).toBeTruthy();
    expect(deviceCount(db)).toBe(1);
  });

  test("5 wrong SAS attempts expire the pairing; correct code afterwards still rejected", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    completePairingStep1(
      db,
      created.pairingId,
      created.secretPlain,
      DEVICE_INFO,
      clock,
    );
    for (let i = 0; i < 5; i++) {
      expectAppError(
        () =>
          confirmSas(
            db,
            created.pairingId,
            created.secretPlain,
            wrongCode(created.sasCode),
            clock,
          ),
        401,
        "pairing_invalid",
      );
    }
    expect(pollPairing(db, "acc_primary", created.pairingId, clock).state).toBe(
      "expired",
    );
    expectAppError(
      () =>
        confirmSas(
          db,
          created.pairingId,
          created.secretPlain,
          created.sasCode,
          clock,
        ),
      401,
      "pairing_invalid",
    );
    expect(deviceCount(db)).toBe(0);
  });

  test("malformed code (not 6 digits) -> 400 validation_failed", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    completePairingStep1(
      db,
      created.pairingId,
      created.secretPlain,
      DEVICE_INFO,
      clock,
    );
    expectAppError(
      () =>
        confirmSas(db, created.pairingId, created.secretPlain, "12345", clock),
      400,
      "validation_failed",
    );
  });
});

describe("completePairingStep1 validation", () => {
  test("bad deviceInfo -> 400 and pairing remains usable", async () => {
    const { db, clock } = await setup();
    const created = createPairing(db, "acc_primary", clock);
    expectAppError(
      () =>
        completePairingStep1(
          db,
          created.pairingId,
          created.secretPlain,
          { ...DEVICE_INFO, sims: [{ slot: 9, sub_id: 1 }] },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        completePairingStep1(
          db,
          created.pairingId,
          created.secretPlain,
          { ...DEVICE_INFO, unexpected: true },
          clock,
        ),
      400,
      "validation_failed",
    );
    expect(pollPairing(db, "acc_primary", created.pairingId, clock).state).toBe(
      "open",
    );
    const step1 = completePairingStep1(
      db,
      created.pairingId,
      created.secretPlain,
      DEVICE_INFO,
      clock,
    );
    expect(step1).toEqual({ state: "sas_required" });
  });
});

describe("pollPairing", () => {
  test("used pairing reports device_id; cross-account and missing -> 404", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    expect(pollPairing(db, "acc_primary", paired.pairingId, clock)).toEqual({
      pairingId: paired.pairingId,
      state: "used",
      deviceId: paired.deviceId,
    });
    expectAppError(
      () => pollPairing(db, "acc_other", paired.pairingId, clock),
      404,
      "not_found",
    );
    expectAppError(
      () => pollPairing(db, "acc_primary", "pair_missing", clock),
      404,
      "not_found",
    );
  });
});

describe("heartbeat", () => {
  test("updates last_seen_at, sims_json, app_version on the device row", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    clock.advance(60_000);
    const sims = [
      { slot: 1, sub_id: 202, carrier: "Other Carrier", number_last4: "8901" },
    ];
    const row = heartbeat(
      db,
      paired.actor,
      { battery: 87, sims, app_version: "0.2.0" },
      clock,
    );
    expect(row.id).toBe(paired.deviceId);
    expect(row.lastSeenAt).toBe(NOW + 60_000);
    expect(row.appVersion).toBe("0.2.0");
    expect(JSON.parse(row.simsJson ?? "null")).toEqual(sims);
    const persisted = getDevice(db, paired.deviceId);
    expect(persisted?.lastSeenAt).toBe(NOW + 60_000);
    expect(persisted?.appVersion).toBe("0.2.0");
  });

  test("invalid battery / extra keys -> 400; unknown device actor -> 401", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    expectAppError(
      () =>
        heartbeat(
          db,
          paired.actor,
          { battery: 101, sims: [], app_version: "0.2.0" },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        heartbeat(
          db,
          paired.actor,
          { battery: 50, sims: [], app_version: "0.2.0", extra: 1 },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        heartbeat(
          db,
          { kind: "device", accountId: "acc_primary", deviceId: "dev_missing" },
          { battery: 50, sims: [], app_version: "0.2.0" },
          clock,
        ),
      401,
      "unauthorized",
    );
    expectAppError(
      () =>
        heartbeat(
          db,
          { kind: "device", accountId: "acc_other", deviceId: paired.deviceId },
          { battery: 50, sims: [], app_version: "0.2.0" },
          clock,
        ),
      401,
      "unauthorized",
    );
  });
});

describe("credential rotation", () => {
  test("admin rotate: new credential works, old hash lookup fails immediately", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    expect(authenticateDevice(db, paired.credential)).toEqual(paired.actor);

    const rotated = rotateDeviceCredential(db, paired.deviceId);
    expect(rotated.deviceId).toBe(paired.deviceId);
    expect(rotated.credential).toMatch(/^rt_dev_[A-Za-z0-9_-]{43}$/);
    expect(rotated.credential).not.toBe(paired.credential);

    expect(authenticateDevice(db, paired.credential)).toBeNull();
    expect(
      getDeviceByCredentialHash(db, hashToken(paired.credential)),
    ).toBeUndefined();
    expect(authenticateDevice(db, rotated.credential)).toEqual(paired.actor);
    expect(
      getDeviceByCredentialHash(db, hashToken(rotated.credential))?.id,
    ).toBe(paired.deviceId);
  });

  test("self-rotate: device actor rotates own credential; cross-account actor -> 401", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);
    const rotated = deviceSelfRotate(db, paired.actor);
    expect(authenticateDevice(db, paired.credential)).toBeNull();
    expect(authenticateDevice(db, rotated.credential)).toEqual(paired.actor);
    expectAppError(
      () =>
        deviceSelfRotate(db, {
          kind: "device",
          accountId: "acc_other",
          deviceId: paired.deviceId,
        }),
      401,
      "unauthorized",
    );
    expectAppError(
      () =>
        deviceSelfRotate(db, {
          kind: "device",
          accountId: "acc_primary",
          deviceId: "dev_missing",
        }),
      401,
      "unauthorized",
    );
  });

  test("rotate unknown device -> 404; garbage credential authenticates as null", async () => {
    const { db, clock } = await setup();
    await pairHappyPath(db, clock);
    expectAppError(
      () => rotateDeviceCredential(db, "dev_missing"),
      404,
      "not_found",
    );
    expect(authenticateDevice(db, "rt_dev_" + "A".repeat(43))).toBeNull();
    expect(authenticateDevice(db, "")).toBeNull();
  });
});

describe("revokeDevice", () => {
  test("revokes credential, clears claimed_by on claimed messages, blocks heartbeat/rotate; idempotent", async () => {
    const { db, clock } = await setup();
    const paired = await pairHappyPath(db, clock);

    insertMessage(db, {
      id: "msg_claimed_1",
      accountId: "acc_primary",
      deviceId: null,
      direction: "out",
      toAddr: "+14155552671",
      fromAddr: null,
      body: "hello",
      bodyHash: null,
      subscriptionRef: "default",
      state: "claimed",
      clientRef: null,
      scheduledAt: NOW,
      expiresAt: NOW + 3_600_000,
      attempts: 0,
      claimedBy: paired.deviceId,
      claimedAt: NOW,
      leaseExpiresAt: NOW + 900_000,
      partsJson: null,
      sentAt: null,
      deliveredAt: null,
      errorCode: null,
      receivedAt: null,
      createdAt: NOW,
      updatedAt: NOW,
    });

    insertWebhook(db, {
      id: "wh_revoke",
      accountId: "acc_primary",
      url: "https://example.test/hook",
      eventsJson: JSON.stringify(["device.revoked"]),
      secretEnc: "enc",
      enabled: 1,
      createdAt: NOW,
    });
    updateDevice(db, paired.deviceId, { onlineState: 1 });
    const revokedWebhookCount = (): number =>
      (
        handle?.sqlite
          .query(
            "SELECT COUNT(*) AS c FROM webhook_deliveries WHERE event_type = 'device.revoked'",
          )
          .get() as { c: number }
      ).c;

    clock.advance(30_000);
    const revoked = revokeDevice(db, paired.deviceId, clock);
    expect(revoked.revokedAt).toBe(NOW + 30_000);
    expect(revoked.credentialHash).toBeNull();
    // Same-tx: device.revoked webhook enqueued + online_state forced 0.
    expect(revoked.onlineState).toBe(0);
    expect(revokedWebhookCount()).toBe(1);

    // Revoked device lookup fails everywhere.
    expect(authenticateDevice(db, paired.credential)).toBeNull();
    expect(
      getDeviceByCredentialHash(db, hashToken(paired.credential)),
    ).toBeUndefined();
    expectAppError(
      () =>
        heartbeat(
          db,
          paired.actor,
          { battery: 50, sims: [], app_version: "0.2.0" },
          clock,
        ),
      401,
      "unauthorized",
    );
    expectAppError(
      () => rotateDeviceCredential(db, paired.deviceId),
      401,
      "unauthorized",
    );
    expectAppError(
      () => deviceSelfRotate(db, paired.actor),
      401,
      "unauthorized",
    );

    // T4 semantics: claimed_by cleared on claimed messages in the revoke tx.
    // (claimed -> pending state release is the T5 sweeper/state-machine job.)
    const msg = getMessage(db, "msg_claimed_1");
    expect(msg?.claimedBy).toBeNull();
    expect(msg?.claimedAt).toBeNull();
    expect(msg?.leaseExpiresAt).toBeNull();
    expect(msg?.state).toBe("claimed");

    // Idempotent: second revoke does not move revoked_at, no 2nd webhook.
    clock.advance(30_000);
    const again = revokeDevice(db, paired.deviceId, clock);
    expect(again.revokedAt).toBe(NOW + 30_000);
    expect(revokedWebhookCount()).toBe(1);
  });

  test("revoke unknown device -> 404 not_found", async () => {
    const { db, clock } = await setup();
    expectAppError(
      () => revokeDevice(db, "dev_missing", clock),
      404,
      "not_found",
    );
  });
});
