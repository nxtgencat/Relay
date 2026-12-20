import { afterEach, describe, expect, test } from "bun:test";

import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getDevice,
  getIdempotencyKey,
  getMessage as getMessageRow,
  insertAccount,
  insertDevice,
  insertIdempotencyKey,
  insertWebhook,
  listMessageEvents,
  updateDevice,
  updateMessage,
  type MessageRow,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { AppError } from "../src/lib/errors.ts";
import { getLogger } from "../src/lib/logger.ts";
import { bootstrapAccount } from "../src/services/devices.ts";
import {
  bulkSend,
  cancelMessage,
  claimMessages,
  computeFingerprint,
  getMessage,
  inboundMessage,
  listMessages,
  reportMessage,
  resolveMessage,
  sendMessage,
  type MessageDeps,
  type SendInput,
} from "../src/services/messages.ts";
import { sweeperTick } from "../src/services/sweeper.ts";

const NOW = 1_735_689_600_000;
const HOUR = 3_600_000;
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
    logger: getLogger(["relay", "test", "messages"]),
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

function devRef(deviceId: string, accountId = "acc_primary") {
  return { accountId, deviceId };
}

function addDevice(
  env: Env,
  id: string,
  opts: {
    accountId?: string;
    sims?: { slot: number; sub_id: number }[];
    smsPerMinute?: number | null;
    revokedAt?: number | null;
    onlineState?: number;
    lastSeenAt?: number | null;
  } = {},
): void {
  insertDevice(env.db, {
    id,
    accountId: opts.accountId ?? "acc_primary",
    name: `Phone ${id}`,
    credentialHash: `hash-${id}`,
    model: "Pixel 8",
    androidVersion: "15",
    appVersion: "0.1.0",
    lastSeenAt: opts.lastSeenAt === undefined ? NOW : opts.lastSeenAt,
    onlineState: opts.onlineState ?? 1,
    simsJson:
      opts.sims === undefined
        ? JSON.stringify([{ slot: 0, sub_id: 101 }])
        : JSON.stringify(opts.sims),
    smsPerMinute: opts.smsPerMinute === undefined ? null : opts.smsPerMinute,
    revokedAt: opts.revokedAt ?? null,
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

function baseInput(over: Partial<SendInput> = {}): SendInput {
  return { to: PHONE, body: "hello there", ...over };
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

function sqlCount(sql: string, ...params: (string | number)[]): number {
  const row = handle?.sqlite.query(sql).get(...params) as { c: number };
  return row.c;
}

function webhookCount(eventType: string): number {
  return sqlCount(
    "SELECT COUNT(*) AS c FROM webhook_deliveries WHERE event_type = ?",
    eventType,
  );
}

function sendOne(env: Env, over: Partial<SendInput> = {}, key = "idem-send-1") {
  return sendMessage(env.deps, ADMIN, baseInput(over), key);
}

async function claimedEnv() {
  const env = await setup();
  addDevice(env, "dev_a");
  addDevice(env, "dev_b");
  const sent = sendOne(env);
  const claim = claimMessages(env.deps, devRef("dev_a"), 10);
  expect(claim.messages).toHaveLength(1);
  return { env, msgId: sent.message.id };
}

function report(
  env: Env,
  deviceId: string,
  msgId: string,
  event: string,
  parts: { index: number; result: string }[],
  partCount: number,
  accountId = "acc_primary",
) {
  return reportMessage(env.deps, devRef(deviceId, accountId), msgId, {
    event,
    parts,
    part_count: partCount,
    at: env.clock.now(),
  } as never);
}

describe("sendMessage", () => {
  test("happy path: pending row, frozen DTO fields, no lease leakage, expiry from CFG ttl", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const res = sendOne(env);
    expect(res.replayed).toBe(false);
    const m = res.message;
    expect(m.state).toBe("pending");
    expect(m.direction).toBe("out");
    expect(m.to).toBe(PHONE);
    expect(m.from).toBeNull();
    expect(m.body).toBe("hello there");
    expect(m.account_id).toBe("acc_primary");
    expect(m.device_id).toBeNull();
    expect(m.scheduled_at).toBe(NOW);
    expect(m.expires_at).toBe(NOW + HOUR);
    expect(m.attempts).toBe(0);
    expect(m.created_at).toBe(NOW);
    expect("claimed_by" in m).toBe(false);
    expect("lease_expires_at" in m).toBe(false);
    expect("body_hash" in m).toBe(false);

    const row = getMessageRow(env.db, m.id);
    expect(row?.state).toBe("pending");
    const events = listMessageEvents(env.db, m.id);
    expect(events).toHaveLength(1);
    expect(events[0]?.fromState).toBeNull();
    expect(events[0]?.toState).toBe("pending");
    const idem = getIdempotencyKey(env.db, "acc_primary", "idem-send-1");
    expect(idem?.messageId).toBe(m.id);
    expect(idem?.responseJson).toContain(m.id);
    expect(idem?.expiresAt).toBeNull();
  });

  test("idempotent replay: identical message, replayed=true, exactly one row", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const first = sendOne(env);
    const second = sendOne(env);
    expect(second.replayed).toBe(true);
    expect(second.message).toEqual(first.message);
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(1);
  });

  test("same key different body -> 422 key_reused; missing key -> 400", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    sendOne(env);
    expectAppError(
      () => sendOne(env, { body: "different" }),
      422,
      "key_reused",
    );
    expectAppError(
      () => sendMessage(env.deps, ADMIN, baseInput(), "" as never),
      400,
      "validation_failed",
    );
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(1);
  });

  test("validation: bad E.164, oversize body, >10 parts, unknown key -> 400 with zero writes", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const bad: unknown[] = [
      { to: "4155552671", body: "hi" },
      { to: "+9999999999", body: "hi" },
      { to: PHONE, body: "x".repeat(1601) },
      // 1600 emoji = 3200 UCS-2 units -> 48 parts > 10
      { to: PHONE, body: "😀".repeat(1600) },
      { to: PHONE, body: "hi", unknown_field: 1 },
      { to: PHONE, body: "" },
    ];
    for (const [i, input] of bad.entries()) {
      expectAppError(
        () => sendMessage(env.deps, ADMIN, input, `idem-bad-${i}`),
        400,
        "validation_failed",
      );
    }
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(0);
    expect(sqlCount("SELECT COUNT(*) AS c FROM idempotency_keys")).toBe(0);
  });

  test("segmentation: GSM-7 extended chars count 2 septets (81 euro signs = 2 parts, accepted)", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const res = sendOne(env, { body: "€".repeat(81) }, "idem-euro");
    expect(res.message.state).toBe("pending");
  });

  test("scheduled/ttl: >7d schedule 400, expiry before scheduled+60s 400, ttl clamped to [60,604800]", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    expectAppError(
      () =>
        sendMessage(
          env.deps,
          ADMIN,
          baseInput({ scheduled_at: NOW + 7 * 24 * HOUR + 1 }),
          "idem-sched-1",
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        sendMessage(
          env.deps,
          ADMIN,
          baseInput({ scheduled_at: NOW + HOUR, ttl_seconds: 60 }),
          "idem-sched-2",
        ),
      400,
      "validation_failed",
    );
    const clamped = sendMessage(
      env.deps,
      ADMIN,
      baseInput({ ttl_seconds: 30 }),
      "idem-sched-3",
    );
    expect(clamped.message.expires_at).toBe(NOW + 60_000);
    const ok = sendMessage(
      env.deps,
      ADMIN,
      baseInput({ scheduled_at: NOW + 120_000, ttl_seconds: 3600 }),
      "idem-sched-4",
    );
    expect(ok.message.scheduled_at).toBe(NOW + 120_000);
    expect(ok.message.expires_at).toBe(NOW + HOUR);
  });

  test("device_id: unknown / revoked / cross-account -> 400 details.field=device_id", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addDevice(env, "dev_revoked", { revokedAt: NOW });
    insertAccount(env.db, { id: "acc_other", name: "Other", createdAt: NOW });
    addDevice(env, "dev_other", { accountId: "acc_other" });
    for (const [i, deviceId] of [
      "dev_missing",
      "dev_revoked",
      "dev_other",
    ].entries()) {
      const err = expectAppError(
        () =>
          sendMessage(
            env.deps,
            ADMIN,
            baseInput({ device_id: deviceId }),
            `idem-dev-${i}`,
          ),
        400,
        "validation_failed",
      );
      expect(err.details?.["field"]).toBe("device_id");
    }
    const ok = sendOne(env, { device_id: "dev_a" }, "idem-dev-ok");
    expect(ok.message.device_id).toBe("dev_a");
  });

  test("subscription_ref: malformed 400; targeted slot validated vs heartbeat sims; pool slot not send-checked", async () => {
    const env = await setup();
    addDevice(env, "dev_a", { sims: [{ slot: 0, sub_id: 101 }] });
    expectAppError(
      () => sendOne(env, { subscription_ref: "slot:9" }, "idem-sub-1"),
      400,
      "validation_failed",
    );
    const err = expectAppError(
      () =>
        sendOne(
          env,
          { device_id: "dev_a", subscription_ref: "slot:1" },
          "idem-sub-2",
        ),
      400,
      "validation_failed",
    );
    expect(err.details?.["field"]).toBe("subscription_ref");
    const targeted = sendOne(
      env,
      { device_id: "dev_a", subscription_ref: "slot:0" },
      "idem-sub-3",
    );
    expect(targeted.message.subscription_ref).toBe("slot:0");
    // Pool sends are not inventory-checked at send time; claim filters.
    const pool = sendOne(env, { subscription_ref: "slot:3" }, "idem-sub-4");
    expect(pool.message.subscription_ref).toBe("slot:3");
    expect(pool.message.device_id).toBeNull();

    // Unknown inventory (sims_json NULL: no heartbeat yet) accepts any
    // slot at send time; the phone validates at radio time (no_sim).
    updateDevice(env.db, "dev_a", { simsJson: null });
    const unknownInv = sendOne(
      env,
      { device_id: "dev_a", subscription_ref: "slot:2" },
      "idem-sub-5",
    );
    expect(unknownInv.message.subscription_ref).toBe("slot:2");
  });
});

describe("bulkSend", () => {
  test("per-item results: semantic failures are per-item, valid items created", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const res = bulkSend(
      env.deps,
      ADMIN,
      {
        messages: [
          baseInput({ body: "one" }),
          { to: "not-a-phone", body: "bad" },
          baseInput({ body: "three", device_id: "dev_missing" }),
          baseInput({ body: "four" }),
        ],
      },
      "idem-bulk-1",
    );
    expect(res.replayed).toBe(false);
    expect(res.results).toHaveLength(4);
    expect(res.results[0]?.message_id).toBeTruthy();
    expect(res.results[0]?.error).toBeUndefined();
    expect(res.results[1]?.message_id).toBeUndefined();
    expect(res.results[1]?.error?.code).toBe("validation_failed");
    expect(res.results[2]?.error?.code).toBe("validation_failed");
    expect(res.results[3]?.message_id).toBeTruthy();
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(2);
  });

  test("publishes message.updated per created message after commit; failures and replays publish nothing", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const input = {
      messages: [
        baseInput({ body: "pub-1" }),
        { to: "not-a-phone", body: "bad" },
        baseInput({ body: "pub-2" }),
      ],
    };
    const res = bulkSend(env.deps, ADMIN, input, "idem-bulk-publish");
    const createdIds = res.results
      .map((r) => r.message_id)
      .filter((id): id is string => id !== undefined);
    expect(createdIds).toHaveLength(2);
    const updates = env.published.filter(
      (p) =>
        typeof p.payload === "object" &&
        p.payload !== null &&
        (p.payload as { type?: string }).type === "message.updated",
    );
    expect(updates).toHaveLength(2);
    expect(updates.map((u) => u.topic)).toEqual([
      "account:acc_primary",
      "account:acc_primary",
    ]);
    const publishedIds = updates
      .map((u) => (u.payload as { message: { id: string } }).message.id)
      .sort();
    expect(publishedIds).toEqual([...createdIds].sort());
    for (const update of updates) {
      const payload = update.payload as {
        type: string;
        message: { state: string };
      };
      expect(Object.keys(payload).sort()).toEqual(["message", "type"]);
      expect(payload.message.state).toBe("pending");
    }
    // Replay publishes nothing new.
    bulkSend(env.deps, ADMIN, input, "idem-bulk-publish");
    expect(
      env.published.filter(
        (p) =>
          typeof p.payload === "object" &&
          p.payload !== null &&
          (p.payload as { type?: string }).type === "message.updated",
      ),
    ).toHaveLength(2);
  });

  test("whole-request schema failures -> 400 (empty / >500)", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    expectAppError(
      () => bulkSend(env.deps, ADMIN, { messages: [] }, "idem-bulk-empty"),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        bulkSend(
          env.deps,
          ADMIN,
          {
            messages: Array.from({ length: 501 }, () => baseInput()),
          },
          "idem-bulk-big",
        ),
      400,
      "validation_failed",
    );
  });

  test("replay returns stored snapshot with no new rows; diff fingerprint -> 422; inflight batch -> 409", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const input = {
      messages: [baseInput({ body: "a" }), baseInput({ body: "b" })],
    };
    const first = bulkSend(env.deps, ADMIN, input, "idem-bulk-replay");
    const second = bulkSend(env.deps, ADMIN, input, "idem-bulk-replay");
    expect(second.replayed).toBe(true);
    expect(second.results).toEqual(first.results);
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(2);
    expectAppError(
      () =>
        bulkSend(
          env.deps,
          ADMIN,
          { messages: [baseInput({ body: "changed" })] },
          "idem-bulk-replay",
        ),
      422,
      "key_reused",
    );

    // Inflight: batch row exists (crash mid-batch) with no response_json.
    const inflightInput = { messages: [baseInput({ body: "x" })] };
    insertIdempotencyKey(env.db, {
      accountId: "acc_primary",
      key: "idem-bulk-inflight",
      fingerprint: computeFingerprint("POST /v1/messages/bulk", inflightInput),
      messageId: null,
      batchId: "batch_inflight",
      responseJson: null,
      createdAt: NOW,
      expiresAt: null,
    });
    expectAppError(
      () => bulkSend(env.deps, ADMIN, inflightInput, "idem-bulk-inflight"),
      409,
      "idempotency_inflight",
    );
  });
});

describe("claimMessages", () => {
  test("race: two same-account devices claiming one pool message -> exactly one wins", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addDevice(env, "dev_b");
    const sent = sendOne(env);
    const [a, b] = await Promise.all([
      (async () => claimMessages(env.deps, devRef("dev_a"), 10))(),
      (async () => claimMessages(env.deps, devRef("dev_b"), 10))(),
    ]);
    const total = a.messages.length + b.messages.length;
    expect(total).toBe(1);
    const winner = a.messages[0] ?? b.messages[0];
    expect(winner?.id).toBe(sent.message.id);
    expect(winner?.body).toBe("hello there");
    expect("account_id" in (winner ?? {})).toBe(false);
    expect("claimed_by" in (winner ?? {})).toBe(false);
    const row = getMessageRow(env.db, sent.message.id);
    expect(row?.state).toBe("claimed");
    expect(row?.deviceId).toBeNull(); // assignment happens at radio_started
    expect(row?.claimedAt).toBe(NOW);
    expect(row?.leaseExpiresAt).toBe(NOW + 15 * 60_000);
  });

  test("targeted message only claimable by its device; scheduled/expired not eligible", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addDevice(env, "dev_b");
    sendOne(env, { device_id: "dev_b" }, "idem-claim-target");
    expect(claimMessages(env.deps, devRef("dev_a"), 10).messages).toHaveLength(
      0,
    );
    expect(claimMessages(env.deps, devRef("dev_b"), 10).messages).toHaveLength(
      1,
    );

    sendOne(env, { scheduled_at: NOW + 1_800_000 }, "idem-claim-future");
    expect(claimMessages(env.deps, devRef("dev_a"), 10).messages).toHaveLength(
      0,
    );
    env.clock.advance(HOUR + 1);
    // Claim at/after expires_at (created+1h) is ineligible.
    expect(claimMessages(env.deps, devRef("dev_a"), 10).messages).toHaveLength(
      0,
    );
  });

  test("pool slot rule: device without the slot cannot claim slot:N pool message", async () => {
    const env = await setup();
    addDevice(env, "dev_a", { sims: [{ slot: 0, sub_id: 101 }] });
    addDevice(env, "dev_b", { sims: [{ slot: 1, sub_id: 202 }] });
    sendOne(env, { subscription_ref: "slot:1" }, "idem-claim-slot");
    expect(claimMessages(env.deps, devRef("dev_a"), 10).messages).toHaveLength(
      0,
    );
    const b = claimMessages(env.deps, devRef("dev_b"), 10);
    expect(b.messages).toHaveLength(1);
  });

  test("pacing: bucket empties -> empty + retry_after_s; refill over time", async () => {
    const env = await setup();
    addDevice(env, "dev_pacing", { smsPerMinute: 2 });
    for (let i = 0; i < 5; i++) {
      sendOne(env, { body: `m${i}` }, `idem-pacing-${i}`);
    }
    const first = claimMessages(env.deps, devRef("dev_pacing"), 10);
    expect(first.messages).toHaveLength(2);
    // Partial pacing fill also carries retry_after_s (more eligible work).
    expect(first.retry_after_s).toBeGreaterThanOrEqual(1);
    const second = claimMessages(env.deps, devRef("dev_pacing"), 10);
    expect(second.messages).toHaveLength(0);
    expect(second.retry_after_s).toBeGreaterThanOrEqual(1);
    expect(second.retry_after_s).toBeLessThanOrEqual(30);
    env.clock.advance(30_000); // 2/min -> one token
    const third = claimMessages(env.deps, devRef("dev_pacing"), 10);
    expect(third.messages).toHaveLength(1);
  });

  test("starvation: >3*max slot-ineligible pool msgs ahead do not hide eligible ones", async () => {
    const env = await setup();
    addDevice(env, "dev_a", { sims: [{ slot: 0, sub_id: 101 }] });
    // 7 ineligible (slot:1 not on dev_a), due earlier than the eligible pair.
    for (let i = 0; i < 7; i++) {
      sendOne(
        env,
        { body: `blocked-${i}`, subscription_ref: "slot:1" },
        `idem-starve-blocked-${i}`,
      );
    }
    const eligibleA = sendOne(
      env,
      {
        body: "eligible-a",
        subscription_ref: "slot:0",
        scheduled_at: NOW + 5000,
      },
      "idem-starve-a",
    );
    const eligibleB = sendOne(
      env,
      { body: "eligible-b", scheduled_at: NOW + 5000 },
      "idem-starve-b",
    );
    env.clock.advance(10_000);
    // max=2: the old max*3=6 fetch window contained only ineligible rows.
    const claim = claimMessages(env.deps, devRef("dev_a"), 2);
    expect(claim.messages).toHaveLength(2);
    expect(claim.messages.map((m) => m.id).sort()).toEqual(
      [eligibleA.message.id, eligibleB.message.id].sort(),
    );
  });

  test("revoked/unknown device -> 401; max out of range -> 400", async () => {
    const env = await setup();
    addDevice(env, "dev_revoked", { revokedAt: NOW });
    sendOne(env);
    expectAppError(
      () => claimMessages(env.deps, devRef("dev_revoked"), 10),
      401,
      "unauthorized",
    );
    expectAppError(
      () => claimMessages(env.deps, devRef("dev_missing"), 10),
      401,
      "unauthorized",
    );
    addDevice(env, "dev_a");
    expectAppError(
      () => claimMessages(env.deps, devRef("dev_a"), 0),
      400,
      "validation_failed",
    );
    expectAppError(
      () => claimMessages(env.deps, devRef("dev_a"), 51),
      400,
      "validation_failed",
    );
  });
});

describe("reportMessage aggregation", () => {
  test("happy: radio_started assigns device, sent parts -> sent, delivered parts -> delivered, webhooks once", async () => {
    const { env, msgId } = await claimedEnv();
    addWebhook(env, ["message.sent", "message.delivered", "message.failed"]);

    const started = report(env, "dev_a", msgId, "radio_started", [], 1);
    expect(started.message.state).toBe("sending");
    expect(started.message.device_id).toBe("dev_a");
    expect(getMessageRow(env.db, msgId)?.state).toBe("sending");

    const partial = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 0, result: "ok" }],
      2,
    );
    expect(partial.message.state).toBe("sending");
    expect(partial.deduplicated).toBe(false);
    const parsed = JSON.parse(
      getMessageRow(env.db, msgId)?.partsJson ?? "{}",
    ) as unknown;
    expect(parsed).toEqual({ sent: { "0": "ok" }, delivered: {} });

    const sent = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 1, result: "ok" }],
      2,
    );
    expect(sent.message.state).toBe("sent");
    expect(sent.message.sent_at).toBe(NOW);
    expect(webhookCount("message.sent")).toBe(1);

    report(env, "dev_a", msgId, "delivered", [{ index: 0, result: "ok" }], 2);
    const delivered = report(
      env,
      "dev_a",
      msgId,
      "delivered",
      [{ index: 1, result: "ok" }],
      2,
    );
    expect(delivered.message.state).toBe("delivered");
    expect(delivered.message.delivered_at).toBe(NOW);
    expect(webhookCount("message.delivered")).toBe(1);
    expect(webhookCount("message.failed")).toBe(0);

    const payload = sqlCount(
      "SELECT COUNT(*) AS c FROM webhook_deliveries WHERE event_type='message.sent' AND payload_json LIKE '%\"state\":\"sent\"%'",
    );
    expect(payload).toBe(1);
    const bodyLeak = sqlCount(
      "SELECT COUNT(*) AS c FROM webhook_deliveries WHERE payload_json LIKE '%hello there%'",
    );
    expect(bodyLeak).toBe(0);
  });

  test("late report after terminal -> deduplicated, no state change, no extra webhook, no extra event", async () => {
    const { env, msgId } = await claimedEnv();
    addWebhook(env, ["message.sent", "message.delivered"]);
    report(env, "dev_a", msgId, "radio_started", [], 1);
    report(env, "dev_a", msgId, "delivered", [{ index: 0, result: "ok" }], 1);
    expect(getMessageRow(env.db, msgId)?.state).toBe("delivered");
    const eventsBefore = sqlCount(
      "SELECT COUNT(*) AS c FROM message_events WHERE message_id = ?",
      msgId,
    );
    const late = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 0, result: "ok" }],
      1,
    );
    expect(late.deduplicated).toBe(true);
    expect(late.message.state).toBe("delivered");
    expect(webhookCount("message.delivered")).toBe(1);
    expect(webhookCount("message.sent")).toBe(0);
    expect(
      sqlCount(
        "SELECT COUNT(*) AS c FROM message_events WHERE message_id = ?",
        msgId,
      ),
    ).toBe(eventsBefore);
  });

  test("retryable-all requeues: parts reset, attempts+1, lease cleared, error_code kept; reclaim works", async () => {
    const { env, msgId } = await claimedEnv();
    report(env, "dev_a", msgId, "radio_started", [], 1);
    const res = report(
      env,
      "dev_a",
      msgId,
      "failed",
      [{ index: 0, result: "RADIO_OFF" }],
      1,
    );
    expect(res.message.state).toBe("pending");
    expect(res.message.attempts).toBe(1);
    expect(res.message.error_code).toBe("RADIO_OFF");
    const row = getMessageRow(env.db, msgId);
    expect(row?.partsJson).toBe("{}");
    expect(row?.claimedBy).toBeNull();
    expect(row?.claimedAt).toBeNull();
    expect(row?.leaseExpiresAt).toBeNull();

    // device_id was assigned at radio_started, so the same device reclaims.
    const reclaim = claimMessages(env.deps, devRef("dev_a"), 10);
    expect(reclaim.messages.map((m) => m.id)).toEqual([msgId]);
    expect(getMessageRow(env.db, msgId)?.attempts).toBe(1); // claim does not increment
  });

  test("mixed ok+retryable -> terminal failed; terminal part error -> failed with error_code", async () => {
    const { env, msgId } = await claimedEnv();
    addWebhook(env, ["message.failed"]);
    report(env, "dev_a", msgId, "radio_started", [], 2);
    const mixed = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [
        { index: 0, result: "ok" },
        { index: 1, result: "NO_SERVICE" },
      ],
      2,
    );
    expect(mixed.message.state).toBe("failed");
    expect(mixed.message.error_code).toBe("NO_SERVICE");
    expect(webhookCount("message.failed")).toBe(1);

    const env2 = await setup();
    addDevice(env2, "dev_a");
    const sent2 = sendOne(env2);
    claimMessages(env2.deps, devRef("dev_a"), 10);
    report(env2, "dev_a", sent2.message.id, "radio_started", [], 1);
    const failed = report(
      env2,
      "dev_a",
      sent2.message.id,
      "failed",
      [{ index: 0, result: "GENERIC_FAILURE" }],
      1,
    );
    expect(failed.message.state).toBe("failed");
    expect(failed.message.error_code).toBe("GENERIC_FAILURE");
  });

  test("duplicate_skip -> deduplicated no-op; duplicate part report -> deduplicated", async () => {
    const { env, msgId } = await claimedEnv();
    const skip = report(env, "dev_a", msgId, "duplicate_skip", [], 1);
    expect(skip.deduplicated).toBe(true);
    expect(skip.message.state).toBe("claimed");

    report(env, "dev_a", msgId, "radio_started", [], 1);
    const first = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 0, result: "ok" }],
      2,
    );
    expect(first.deduplicated).toBe(false);
    const dupe = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 0, result: "ok" }],
      2,
    );
    expect(dupe.deduplicated).toBe(true);
    expect(dupe.message.state).toBe("sending");
  });

  test("ownership: other device -> 404, cross-account -> 404, cleared claimant -> deduplicated", async () => {
    const { env, msgId } = await claimedEnv();
    expectAppError(
      () => report(env, "dev_b", msgId, "radio_started", [], 1),
      404,
      "not_found",
    );
    expectAppError(
      () => report(env, "dev_a", msgId, "radio_started", [], 1, "acc_other"),
      404,
      "not_found",
    );
    expectAppError(
      () => report(env, "dev_a", "msg_missing", "radio_started", [], 1),
      404,
      "not_found",
    );

    // Lease-expire the claim (sweeper) so claimed_by is cleared, then the
    // former claimant's late report is a deduplicated no-op (R3).
    env.clock.advance(15 * 60_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("pending");
    const late = report(
      env,
      "dev_a",
      msgId,
      "sent",
      [{ index: 0, result: "ok" }],
      1,
    );
    expect(late.deduplicated).toBe(true);
    expect(late.message.state).toBe("pending");
  });

  test("invalid report payload -> 400 (part index out of range, unknown event)", async () => {
    const { env, msgId } = await claimedEnv();
    expectAppError(
      () =>
        report(env, "dev_a", msgId, "sent", [{ index: 5, result: "ok" }], 1),
      400,
      "validation_failed",
    );
    expectAppError(
      () => report(env, "dev_a", msgId, "bogus_event", [], 1),
      400,
      "validation_failed",
    );
  });
});

describe("cancel / resolve", () => {
  test("cancel pending -> cancelled + webhook + idempotency expiry; cancel claimed ok", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addWebhook(env, ["message.cancelled"]);
    const sent = sendOne(env, {}, "idem-cancel-1");
    const cancelled = cancelMessage(env.deps, ADMIN, sent.message.id);
    expect(cancelled.message.state).toBe("cancelled");
    expect(webhookCount("message.cancelled")).toBe(1);
    const idem = getIdempotencyKey(env.db, "acc_primary", "idem-cancel-1");
    expect(idem?.expiresAt).toBe(NOW + 7 * 24 * HOUR);

    const sent2 = sendOne(env, { body: "second" }, "idem-cancel-2");
    claimMessages(env.deps, devRef("dev_a"), 10);
    const cancelled2 = cancelMessage(env.deps, ADMIN, sent2.message.id);
    expect(cancelled2.message.state).toBe("cancelled");
    const row2 = getMessageRow(env.db, sent2.message.id) as MessageRow;
    expect(row2.claimedBy).toBeNull();
  });

  test("cancel sending -> 409; cancel terminal -> 409; cross-account -> 404", async () => {
    const { env, msgId } = await claimedEnv();
    report(env, "dev_a", msgId, "radio_started", [], 1);
    expectAppError(
      () => cancelMessage(env.deps, ADMIN, msgId),
      409,
      "conflict",
    );
    expectAppError(
      () => cancelMessage(env.deps, { accountId: "acc_other" }, msgId),
      404,
      "not_found",
    );
    const env2 = await setup();
    addDevice(env2, "dev_a");
    const s = sendOne(env2, {}, "idem-cancel-term");
    cancelMessage(env2.deps, ADMIN, s.message.id);
    expectAppError(
      () => cancelMessage(env2.deps, ADMIN, s.message.id),
      409,
      "conflict",
    );
  });

  test("resolve: only unknown -> delivered/failed; pending -> 409", async () => {
    const { env, msgId } = await claimedEnv();
    addWebhook(env, ["message.unknown", "message.delivered"]);
    expectAppError(
      () => resolveMessage(env.deps, ADMIN, msgId, "delivered"),
      409,
      "conflict",
    );
    report(env, "dev_a", msgId, "radio_started", [], 1);
    env.clock.advance(10 * 60_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("unknown");
    const resolved = resolveMessage(env.deps, ADMIN, msgId, "delivered");
    expect(resolved.message.state).toBe("delivered");
    expect(resolved.message.delivered_at).toBe(NOW + 10 * 60_000);
    expect(webhookCount("message.delivered")).toBe(1);
    expect(getMessageRow(env.db, msgId)?.claimedBy).toBeNull();
  });

  test("unknown revive: late delivered report from claimant revives unknown -> delivered", async () => {
    const { env, msgId } = await claimedEnv();
    report(env, "dev_a", msgId, "radio_started", [], 1);
    env.clock.advance(10 * 60_000);
    sweeperTick(env.deps, env.clock.now());
    expect(getMessageRow(env.db, msgId)?.state).toBe("unknown");
    const revived = report(
      env,
      "dev_a",
      msgId,
      "delivered",
      [{ index: 0, result: "ok" }],
      1,
    );
    expect(revived.message.state).toBe("delivered");
  });
});

describe("get / list", () => {
  test("keyset DESC pagination + filters state/direction/device/from-to", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const ids: string[] = [];
    for (let i = 0; i < 4; i++) {
      ids.push(sendOne(env, { body: `m${i}` }, `idem-list-${i}`).message.id);
      env.clock.advance(1000);
    }
    const page1 = listMessages(env.deps, ADMIN, { limit: 2 });
    expect(page1.items.map((m) => m.id)).toEqual([ids[3]!, ids[2]!]);
    expect(page1.nextCursor).not.toBeNull();
    const page2 = listMessages(env.deps, ADMIN, {
      limit: 2,
      cursor: page1.nextCursor ?? undefined,
    });
    expect(page2.items.map((m) => m.id)).toEqual([ids[1]!, ids[0]!]);
    expect(page2.nextCursor).toBeNull();

    const byDevice = listMessages(env.deps, ADMIN, { deviceId: "dev_a" });
    expect(byDevice.items).toHaveLength(0);
    const byRange = listMessages(env.deps, ADMIN, {
      fromTs: NOW + 2000,
      toTs: NOW + 3000,
    });
    expect(byRange.items.map((m) => m.id)).toEqual([ids[3]!, ids[2]!]);
    const clamped = listMessages(env.deps, ADMIN, { limit: 9999 });
    expect(clamped.items).toHaveLength(4);
  });

  test("get cross-account -> 404; scrubbed body -> null + body_hash present", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const sent = sendOne(env);
    expectAppError(
      () => getMessage(env.deps, { accountId: "acc_other" }, sent.message.id),
      404,
      "not_found",
    );
    updateMessage(env.db, sent.message.id, {
      body: null,
      bodyHash: "a".repeat(64),
    });
    const dto = getMessage(env.deps, ADMIN, sent.message.id);
    expect(dto.body).toBeNull();
    expect(dto.body_hash).toBe("a".repeat(64));
  });
});

describe("inboundMessage", () => {
  test("inserts inbound + mirror delivered in one tx, webhook with body snapshot; dedupe replay", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    addWebhook(env, ["message.received"]);
    const input = {
      dedupe_key: "dk-1",
      from: "+14155552671",
      body: "your code is 123456",
      received_at: NOW - 5000,
      subscription_ref: "default",
    };
    const first = inboundMessage(env.deps, devRef("dev_a"), input);
    expect(first.deduplicated).toBe(false);
    const dto = getMessage(env.deps, ADMIN, first.id);
    expect(dto.direction).toBe("in");
    expect(dto.state).toBe("delivered");
    expect(dto.from).toBe("+14155552671");
    expect(dto.to).toBeNull();
    expect(dto.body).toBe("your code is 123456");
    expect(dto.device_id).toBe("dev_a");
    expect(dto.received_at).toBe(NOW - 5000);
    expect(webhookCount("message.received")).toBe(1);
    const payloadCount = sqlCount(
      "SELECT COUNT(*) AS c FROM webhook_deliveries WHERE payload_json LIKE '%your code is 123456%'",
    );
    expect(payloadCount).toBe(1);

    // After-commit message.updated mirror (same payload shape as send).
    const updates = env.published.filter(
      (p) =>
        typeof p.payload === "object" &&
        p.payload !== null &&
        (p.payload as { type?: string }).type === "message.updated",
    );
    expect(updates).toHaveLength(1);
    expect(updates[0]?.topic).toBe("account:acc_primary");
    const updatePayload = updates[0]?.payload as {
      type: string;
      message: { id: string; state: string; direction: string };
    };
    expect(Object.keys(updatePayload).sort()).toEqual(["message", "type"]);
    expect(updatePayload.message.id).toBe(first.id);
    expect(updatePayload.message.state).toBe("delivered");
    expect(updatePayload.message.direction).toBe("in");

    const second = inboundMessage(env.deps, devRef("dev_a"), input);
    expect(second).toEqual({ id: first.id, deduplicated: true });
    // Dedupe replay publishes nothing new.
    expect(
      env.published.filter(
        (p) =>
          typeof p.payload === "object" &&
          p.payload !== null &&
          (p.payload as { type?: string }).type === "message.updated",
      ),
    ).toHaveLength(1);
    expect(sqlCount("SELECT COUNT(*) AS c FROM inbound_messages")).toBe(1);
    expect(sqlCount("SELECT COUNT(*) AS c FROM messages")).toBe(1);
    expect(webhookCount("message.received")).toBe(1);
  });

  test("inbound from unknown device -> 401; bad subscription_ref -> 400", async () => {
    const env = await setup();
    addDevice(env, "dev_a");
    const input = {
      dedupe_key: "dk-2",
      from: "+14155552671",
      body: "hi",
      received_at: NOW,
    };
    expectAppError(
      () => inboundMessage(env.deps, devRef("dev_missing"), input),
      401,
      "unauthorized",
    );
    expectAppError(
      () =>
        inboundMessage(env.deps, devRef("dev_a"), {
          ...input,
          subscription_ref: "carrier:pigeon",
        }),
      400,
      "validation_failed",
    );
    expect(getDevice(env.db, "dev_a")).toBeDefined();
  });
});
