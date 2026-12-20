import { afterEach, describe, expect, test } from "bun:test";

import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getDevice,
  getIdempotencyKey,
  getMessage as getMessageRow,
  getPairing,
  getSetting,
  insertDevice,
  insertIdempotencyKey,
  insertMessage,
  insertPairing,
  insertWebhook,
  listMessageEvents,
  setSetting,
  updateDevice,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { AppError } from "../src/lib/errors.ts";
import { getLogger } from "../src/lib/logger.ts";
import { bootstrapAccount, revokeDevice } from "../src/services/devices.ts";
import {
  bulkSend,
  claimMessages,
  computeFingerprint,
  reportMessage,
  sendMessage,
  type MessageDeps,
} from "../src/services/messages.ts";
import { sweeperTick } from "../src/services/sweeper.ts";

const NOW = 1_735_689_600_000;
const HOUR = 3_600_000;
const LEASE_MS = 15 * 60_000;
const PHONE = "+14155552671";

let handle: DbHandle | undefined;

interface Env {
  readonly db: Db;
  readonly clock: FakeClock;
  readonly config: Config;
  readonly deps: MessageDeps;
  readonly published: { topic: string; payload: unknown }[];
}

async function setup(extraEnv: Record<string, string> = {}): Promise<Env> {
  handle = openDb(":memory:");
  runMigrations(handle);
  const clock = new FakeClock(NOW);
  const config = loadConfig({ RELAY_LAN_MODE: "true", ...extraEnv });
  await bootstrapAccount(handle.db, config, clock);
  const published: { topic: string; payload: unknown }[] = [];
  const deps: MessageDeps = {
    db: handle.db,
    clock,
    config,
    logger: getLogger(["relay", "test", "sweeper"]),
    publish: (topic, payload) => {
      published.push({ topic, payload });
    },
  };
  return { db: handle.db, clock, config, deps, published };
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

function addDevice(
  env: Env,
  id: string,
  opts: { onlineState?: number; lastSeenAt?: number | null } = {},
): void {
  insertDevice(env.db, {
    id,
    accountId: "acc_primary",
    name: `Phone ${id}`,
    credentialHash: `hash-${id}`,
    model: "Pixel 8",
    androidVersion: "15",
    appVersion: "0.1.0",
    lastSeenAt: opts.lastSeenAt === undefined ? NOW : opts.lastSeenAt,
    onlineState: opts.onlineState ?? 1,
    simsJson: JSON.stringify([{ slot: 0, sub_id: 101 }]),
    smsPerMinute: null,
    revokedAt: null,
    createdAt: NOW,
  });
}

function addWebhook(env: Env, events: string[]): void {
  insertWebhook(env.db, {
    id: "wh_1",
    accountId: "acc_primary",
    url: "https://example.test/hook",
    eventsJson: JSON.stringify(events),
    secretEnc: "enc",
    enabled: 1,
    createdAt: NOW,
  });
}

const ADMIN = { accountId: "acc_primary" };

function sendAndClaim(
  env: Env,
  key: string,
  over: { body?: string; ttl_seconds?: number } = {},
) {
  const sent = sendMessage(
    env.deps,
    ADMIN,
    { to: PHONE, body: over.body ?? "hello", ttl_seconds: over.ttl_seconds },
    key,
  );
  const claim = claimMessages(
    env.deps,
    { accountId: "acc_primary", deviceId: "dev_a" },
    10,
  );
  expect(claim.messages.map((m) => m.id)).toContain(sent.message.id);
  return sent.message.id;
}

function reportOk(
  env: Env,
  msgId: string,
  event: string,
  parts: { index: number; result: string }[],
  partCount: number,
) {
  return reportMessage(
    env.deps,
    { accountId: "acc_primary", deviceId: "dev_a" },
    msgId,
    { event, parts, part_count: partCount, at: env.clock.now() } as never,
  );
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

function webhookCount(eventType: string): number {
  const row = handle?.sqlite
    .query("SELECT COUNT(*) AS c FROM webhook_deliveries WHERE event_type = ?")
    .get(eventType) as { c: number };
  return row.c;
}

describe("sweeper lease expiry", () => {
  test("claimed past lease -> pending, attempts+1, lease cleared, claim event logged", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const msgId = sendAndClaim(env, "sw-lease-1");

    env.clock.advance(LEASE_MS - 1);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("claimed");

    env.clock.advance(1);
    const res = sweeperTick(env.deps, env.clock.now());
    expect(res.leaseExpired).toBe(1);
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("pending");
    expect(row?.attempts).toBe(1);
    expect(row?.claimedBy).toBeNull();
    expect(row?.claimedAt).toBeNull();
    expect(row?.leaseExpiresAt).toBeNull();
    const reasons = listMessageEvents(env.db, msgId).map((e) => e.reason);
    expect(reasons).toContain("lease_expired");
  });

  test("lease expiry with attempts exhausted -> expired + webhook + idempotency expiry set", async () => {
    const env = await setup({ RELAY_MAX_SEND_ATTEMPTS: "1" });
    addDevice(env, "dev_a");
    addWebhook(env, ["message.expired"]);
    const msgId = sendAndClaim(env, "sw-lease-2");
    env.clock.advance(LEASE_MS);
    sweeperTick(env.deps, env.clock.now());
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("expired");
    expect(row?.attempts).toBe(1);
    expect(webhookCount("message.expired")).toBe(1);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-lease-2")?.expiresAt,
    ).toBe(NOW + LEASE_MS + 7 * 24 * HOUR);
  });

  test("revoke-cleared claimed row (claimed_by NULL) releases immediately via revoked event, attempts unchanged", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const msgId = sendAndClaim(env, "sw-lease-3");
    revokeDevice(env.db, "dev_a", env.clock);
    const cleared = getMessageRow(env.db, msgId);
    expect(cleared?.state).toBe("claimed");
    expect(cleared?.claimedBy).toBeNull();
    expect(cleared?.claimedAt).toBeNull();

    // Next tick (well before the 15m lease deadline): released at once,
    // no attempt burned (domain revoked semantics — controller ruling).
    env.clock.advance(60_000);
    const res = sweeperTick(env.deps, env.clock.now());
    expect(res.revokedReleased).toBe(1);
    expect(res.leaseExpired).toBe(0);
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("pending");
    expect(row?.attempts).toBe(0);
    expect(row?.claimedBy).toBeNull();
    expect(row?.leaseExpiresAt).toBeNull();
    const reasons = listMessageEvents(env.db, msgId).map((e) => e.reason);
    expect(reasons).toContain("revoked");
    expect(reasons).not.toContain("lease_expired");
  });
});

describe("sweeper sending timeout + unknown expiry", () => {
  test("sending 10m from ENTRY (not last part report) -> unknown + webhook", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addWebhook(env, ["message.unknown"]);
    const msgId = sendAndClaim(env, "sw-send-1");
    reportOk(env, msgId, "radio_started", [], 2);

    env.clock.advance(9 * 60_000);
    reportOk(env, msgId, "sent", [{ index: 0, result: "ok" }], 2);
    expect(getMessageRow(env.db, msgId)?.state).toBe("sending");

    env.clock.advance(60_000); // exactly entry+10m, 1m after the part report
    const res = sweeperTick(env.deps, env.clock.now());
    expect(res.sendingTimeout).toBe(1);
    expect(getMessageRow(env.db, msgId)?.state).toBe("unknown");
    expect(webhookCount("message.unknown")).toBe(1);
  });

  test("unknown 7d from entry -> expired + webhook; 1ms before stays unknown", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addWebhook(env, ["message.unknown", "message.expired"]);
    const msgId = sendAndClaim(env, "sw-unknown-1");
    reportOk(env, msgId, "radio_started", [], 1);
    env.clock.advance(10 * 60_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("unknown");
    const unknownEntry = NOW + 10 * 60_000;

    env.clock.set(unknownEntry + 7 * 24 * HOUR - 1);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("unknown");

    env.clock.advance(1);
    const res = sweeperTick(env.deps, env.clock.now());
    expect(res.unknownExpired).toBe(1);
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("expired");
    expect(row?.claimedBy).toBeNull();
    expect(webhookCount("message.expired")).toBe(1);
  });
});

describe("sweeper TTL expiry", () => {
  test("pending past expires_at -> expired (TTL alone), webhook once", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addWebhook(env, ["message.expired"]);
    const sent = sendMessage(
      env.deps,
      ADMIN,
      { to: PHONE, body: "hi", ttl_seconds: 60 },
      "sw-ttl-1",
    );
    env.clock.advance(59_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, sent.message.id)?.state).toBe("pending");
    env.clock.advance(1000); // exactly expires_at
    const res = sweeperTick(env.deps, env.clock.now());
    expect(res.ttlExpired).toBe(1);
    expect(getMessageRow(env.db, sent.message.id)?.state).toBe("expired");
    expect(webhookCount("message.expired")).toBe(1);
  });

  test("claimed past expires_at -> expired via TTL with lease cleared (before lease deadline)", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const msgId = sendAndClaim(env, "sw-ttl-2", { ttl_seconds: 60 });
    env.clock.advance(61_000);
    sweeperTick(env.deps, env.clock.now());
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("expired");
    expect(row?.claimedBy).toBeNull();
    expect(row?.attempts).toBe(0); // TTL path does not spend an attempt
  });
});

describe("sweeper presence", () => {
  test("online/offline flips vs 3x60s heartbeat threshold, webhook only on transitions", async () => {
    const env = await setup();
    addDevice(env, "dev_a", { onlineState: 0, lastSeenAt: NOW });
    addWebhook(env, ["device.online", "device.offline"]);

    sweeperTick(env.deps, NOW + 10_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(1);
    expect(webhookCount("device.online")).toBe(1);
    expect(webhookCount("device.offline")).toBe(0);

    // Same state again: no duplicate webhook (stored state debounce).
    sweeperTick(env.deps, NOW + 20_000);
    expect(webhookCount("device.online")).toBe(1);

    sweeperTick(env.deps, NOW + 179_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(1);
    sweeperTick(env.deps, NOW + 180_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(0);
    expect(webhookCount("device.offline")).toBe(1);
    sweeperTick(env.deps, NOW + 181_000);
    expect(webhookCount("device.offline")).toBe(1);

    // Fresh heartbeat (last_seen update) flips back online.
    updateDevice(env.db, "dev_a", { lastSeenAt: NOW + 181_000 });
    sweeperTick(env.deps, NOW + 181_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(1);
    expect(webhookCount("device.online")).toBe(2);
  });

  test("revoked devices are skipped by presence sweeper", async () => {
    const env = await setup();
    addDevice(env, "dev_a", { onlineState: 1, lastSeenAt: NOW });
    addWebhook(env, ["device.offline"]);
    revokeDevice(env.db, "dev_a", env.clock);
    // Revoke itself forces online_state=0; the sweeper skips revoked
    // devices entirely (no duplicate device.offline webhook).
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(0);
    sweeperTick(env.deps, NOW + 10 * 60_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(0);
    expect(webhookCount("device.offline")).toBe(0);
  });
});

describe("sweeper doorbell + idempotency purge + robustness", () => {
  test("doorbell: one frozen {type:messages.available,ids} publish per topic; pool to all devices, targeted only to its device", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addDevice(env, "dev_b");
    const pool1 = sendMessage(
      env.deps,
      ADMIN,
      { to: PHONE, body: "pool-1", scheduled_at: NOW + 60_000 },
      "sw-door-1",
    );
    const pool2 = sendMessage(
      env.deps,
      ADMIN,
      { to: PHONE, body: "pool-2", scheduled_at: NOW + 60_000 },
      "sw-door-3",
    );
    const targeted = sendMessage(
      env.deps,
      ADMIN,
      {
        to: PHONE,
        body: "targeted",
        device_id: "dev_b",
        scheduled_at: NOW + 60_000,
      },
      "sw-door-2",
    );
    env.published.length = 0; // ignore send-time message.updated publishes

    sweeperTick(env.deps, NOW);
    expect(env.published).toHaveLength(0);

    const res = sweeperTick(env.deps, NOW + 60_000);
    expect(res.doorbells).toBe(3);
    // Exactly one publish per device topic (dev_b gets pool+targeted once).
    expect(env.published.map((p) => p.topic).sort()).toEqual([
      "device:dev_a",
      "device:dev_b",
    ]);
    const byTopic = new Map(
      env.published.map((p) => [p.topic, p.payload] as const),
    );
    for (const payload of byTopic.values()) {
      expect(Object.keys(payload as object).sort()).toEqual(["ids", "type"]);
      expect((payload as { type: string }).type).toBe("messages.available");
    }
    const devAIds = (byTopic.get("device:dev_a") as { ids: string[] }).ids;
    expect([...devAIds].sort()).toEqual(
      [pool1.message.id, pool2.message.id].sort(),
    );
    const devBIds = (byTopic.get("device:dev_b") as { ids: string[] }).ids;
    expect([...devBIds].sort()).toEqual(
      [pool1.message.id, pool2.message.id, targeted.message.id].sort(),
    );

    // Second tick at same time: no republish.
    sweeperTick(env.deps, NOW + 60_000);
    expect(env.published).toHaveLength(2);
    sweeperTick(env.deps, NOW + 120_000);
    expect(env.published).toHaveLength(2);
  });

  test("bulk idempotency purge guard: sent message blocks purge past expires_at; after delivered+7d purged", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const bulk = bulkSend(
      env.deps,
      ADMIN,
      { messages: [{ to: PHONE, body: "guard me" }] },
      "sw-bulk-guard",
    );
    const msgId = bulk.results[0]?.message_id;
    expect(msgId).toBeTruthy();
    const idem = getIdempotencyKey(env.db, "acc_primary", "sw-bulk-guard");
    expect(idem?.batchId).toBeTruthy();
    expect(idem?.expiresAt).toBe(NOW + 7 * 24 * HOUR);

    claimMessages(
      env.deps,
      { accountId: "acc_primary", deviceId: "dev_a" },
      10,
    );
    reportOk(env, msgId as string, "sent", [{ index: 0, result: "ok" }], 1);
    expect(getMessageRow(env.db, msgId as string)?.state).toBe("sent");

    // Past expires_at, but `sent` is non-terminal: row must survive.
    env.clock.set(NOW + 7 * 24 * HOUR + 1000);
    const blocked = sweeperTick(env.deps, env.clock.now());
    expect(blocked.idempotencyPurged).toBe(0);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-bulk-guard"),
    ).toBeDefined();

    reportOk(
      env,
      msgId as string,
      "delivered",
      [{ index: 0, result: "ok" }],
      1,
    );
    expect(getMessageRow(env.db, msgId as string)?.state).toBe("delivered");

    env.clock.advance(7 * 24 * HOUR);
    const purged = sweeperTick(env.deps, env.clock.now());
    expect(purged.idempotencyPurged).toBe(1);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-bulk-guard"),
    ).toBeUndefined();
  });

  test("pairings phase: past-TTL open pairings expired; pending stashes of expired/used deleted, fresh kept", async () => {
    const env = await setup();
    insertPairing(env.db, {
      id: "pair_old",
      accountId: "acc_primary",
      secretHash: "hash-old",
      state: "open",
      expiresAt: NOW - 1,
      createdAt: NOW - 600_000,
      deviceId: null,
    });
    insertPairing(env.db, {
      id: "pair_used",
      accountId: "acc_primary",
      secretHash: "hash-used",
      state: "used",
      expiresAt: NOW + 600_000,
      createdAt: NOW - 1000,
      deviceId: null,
    });
    insertPairing(env.db, {
      id: "pair_fresh",
      accountId: "acc_primary",
      secretHash: "hash-fresh",
      state: "open",
      expiresAt: NOW + 600_000,
      createdAt: NOW - 1000,
      deviceId: null,
    });
    setSetting(env.db, "pairing_pending:pair_old", "{}");
    setSetting(env.db, "pairing_pending:pair_used", "{}");
    setSetting(env.db, "pairing_pending:pair_fresh", "{}");

    const res = sweeperTick(env.deps, NOW);
    expect(res.pairingsExpired).toBe(1);
    expect(res.pairingPendingPurged).toBe(2);
    expect(getPairing(env.db, "pair_old")?.state).toBe("expired");
    expect(getPairing(env.db, "pair_fresh")?.state).toBe("open");
    expect(getSetting(env.db, "pairing_pending:pair_old")).toBeUndefined();
    expect(getSetting(env.db, "pairing_pending:pair_used")).toBeUndefined();
    expect(getSetting(env.db, "pairing_pending:pair_fresh")).toBeDefined();
  });

  test("idempotency rows purged once expires_at passes", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const sent = sendMessage(
      env.deps,
      ADMIN,
      { to: PHONE, body: "hi" },
      "sw-purge-1",
    );
    // Terminal transition sets expires_at = now+7d (via cancel).
    const { cancelMessage } = await import("../src/services/messages.ts");
    cancelMessage(env.deps, ADMIN, sent.message.id);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-purge-1"),
    ).toBeDefined();

    sweeperTick(env.deps, NOW + 1000);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-purge-1"),
    ).toBeDefined();

    const res = sweeperTick(env.deps, NOW + 7 * 24 * HOUR);
    expect(res.idempotencyPurged).toBe(1);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-purge-1"),
    ).toBeUndefined();
  });

  test("tick never throws on a corrupt claimed row with no lease fields or events", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    insertMessage(env.db, {
      id: "msg_corrupt",
      accountId: "acc_primary",
      deviceId: null,
      direction: "out",
      toAddr: PHONE,
      fromAddr: null,
      body: "hi",
      bodyHash: null,
      subscriptionRef: "default",
      state: "claimed",
      clientRef: null,
      scheduledAt: NOW - HOUR,
      expiresAt: NOW + HOUR,
      attempts: 0,
      claimedBy: null,
      claimedAt: null,
      leaseExpiresAt: null,
      partsJson: null,
      sentAt: null,
      deliveredAt: null,
      errorCode: null,
      receivedAt: null,
      createdAt: NOW - HOUR,
      updatedAt: NOW - HOUR,
    });
    let res: ReturnType<typeof sweeperTick> | undefined;
    expect(() => {
      res = sweeperTick(env.deps, NOW);
    }).not.toThrow();
    // claimed_by NULL → immediate revoke-release, no attempt burned.
    expect(res?.revokedReleased).toBe(1);
    expect(res?.leaseExpired).toBe(0);
    expect(getMessageRow(env.db, "msg_corrupt")?.state).toBe("pending");
    expect(getMessageRow(env.db, "msg_corrupt")?.attempts).toBe(0);
  });

  test("stale bulk batch (no response_json, >1h) purged and key reusable; fresh and completed batches untouched", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const staleInput = { messages: [{ to: PHONE, body: "stale batch" }] };
    const freshInput = { messages: [{ to: PHONE, body: "fresh batch" }] };
    const staleFp = computeFingerprint("POST /v1/messages/bulk", staleInput);
    const freshFp = computeFingerprint("POST /v1/messages/bulk", freshInput);

    // Crashed batch from 2h ago: batch row, never completed.
    insertIdempotencyKey(env.db, {
      accountId: "acc_primary",
      key: "sw-batch-stale",
      fingerprint: staleFp,
      messageId: null,
      batchId: "batch_stale",
      responseJson: null,
      createdAt: NOW - 2 * HOUR,
      expiresAt: null,
    });
    // In-flight batch from just now: must survive.
    insertIdempotencyKey(env.db, {
      accountId: "acc_primary",
      key: "sw-batch-fresh",
      fingerprint: freshFp,
      messageId: null,
      batchId: "batch_fresh",
      responseJson: null,
      createdAt: NOW,
      expiresAt: null,
    });
    // Completed batch from 2h ago: this rule must not touch it
    // (response_json present; expires_at NULL in this synthetic row).
    insertIdempotencyKey(env.db, {
      accountId: "acc_primary",
      key: "sw-batch-done",
      fingerprint: staleFp,
      messageId: null,
      batchId: "batch_done",
      responseJson: JSON.stringify({ results: [] }),
      createdAt: NOW - 2 * HOUR,
      expiresAt: null,
    });

    const res = sweeperTick(env.deps, NOW);
    expect(res.idempotencyPurged).toBe(1);
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-batch-stale"),
    ).toBeUndefined();
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-batch-fresh"),
    ).toBeDefined();
    expect(
      getIdempotencyKey(env.db, "acc_primary", "sw-batch-done"),
    ).toBeDefined();

    // Purged key is reusable for a clean bulk send.
    const sent = bulkSend(env.deps, ADMIN, staleInput, "sw-batch-stale");
    expect(sent.replayed).toBe(false);
    expect(sent.results[0]?.message_id).toBeTruthy();

    // Fresh inflight batch still blocks its key with 409.
    expectAppError(
      () => bulkSend(env.deps, ADMIN, freshInput, "sw-batch-fresh"),
      409,
      "idempotency_inflight",
    );
  });
});
