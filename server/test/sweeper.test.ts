import { afterEach, describe, expect, test } from "bun:test";

import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getDevice,
  getIdempotencyKey,
  getMessage as getMessageRow,
  insertDevice,
  insertMessage,
  insertWebhook,
  listMessageEvents,
  updateDevice,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { getLogger } from "../src/lib/logger.ts";
import { bootstrapAccount, revokeDevice } from "../src/services/devices.ts";
import {
  claimMessages,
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

  test("revoke-cleared claimed row (claimed_by NULL) lease-expires from claim entry time", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const msgId = sendAndClaim(env, "sw-lease-3");
    revokeDevice(env.db, "dev_a", env.clock);
    const cleared = getMessageRow(env.db, msgId);
    expect(cleared?.state).toBe("claimed");
    expect(cleared?.claimedBy).toBeNull();
    expect(cleared?.claimedAt).toBeNull();

    // Not yet 15m from claim entry: orphan claimed row is left alone.
    env.clock.advance(60_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("claimed");

    env.clock.advance(LEASE_MS - 60_000);
    sweeperTick(env.deps, env.clock.now());
    const row = getMessageRow(env.db, msgId);
    expect(row?.state).toBe("pending");
    expect(row?.attempts).toBe(1);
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
    sweeperTick(env.deps, NOW + 10 * 60_000);
    expect(getDevice(env.db, "dev_a")?.onlineState).toBe(1);
    expect(webhookCount("device.offline")).toBe(0);
  });
});

describe("sweeper doorbell + idempotency purge + robustness", () => {
  test("pool doorbell publishes to all account device topics once; targeted only to its device", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addDevice(env, "dev_b");
    sendMessage(
      env.deps,
      ADMIN,
      { to: PHONE, body: "pool", scheduled_at: NOW + 60_000 },
      "sw-door-1",
    );
    sendMessage(
      env.deps,
      ADMIN,
      {
        to: PHONE,
        body: "targeted",
        device_id: "dev_b",
        scheduled_at: NOW + 120_000,
      },
      "sw-door-2",
    );
    env.published.length = 0; // ignore send-time message.updated publishes

    sweeperTick(env.deps, NOW);
    expect(env.published).toHaveLength(0);

    sweeperTick(env.deps, NOW + 60_000);
    const topics1 = env.published.map((p) => p.topic).sort();
    expect(topics1).toEqual(["device:dev_a", "device:dev_b"]);

    // Second tick at same time: no republish.
    sweeperTick(env.deps, NOW + 60_000);
    expect(env.published).toHaveLength(2);

    sweeperTick(env.deps, NOW + 120_000);
    expect(env.published).toHaveLength(3);
    expect(env.published[2]?.topic).toBe("device:dev_b");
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
    expect(res?.leaseExpired).toBe(1);
    expect(getMessageRow(env.db, "msg_corrupt")?.state).toBe("pending");
  });
});
