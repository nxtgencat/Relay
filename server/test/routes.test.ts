import { afterEach, describe, expect, test } from "bun:test";

import { buildApp, routeTable, type App } from "../src/app.ts";
import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getWebhook,
  insertAccount,
  insertDevice,
  insertMessage,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { createRealtime } from "../src/lib/realtime.ts";
import { TokenBucketLimiter } from "../src/lib/ratelimit.ts";
import {
  bootstrapAccount,
  completePairingStep1,
  confirmSas,
  createPairing,
} from "../src/services/devices.ts";
import { createApiKey } from "../src/services/keys.ts";
import {
  sendMessage,
  SINGLE_SEND_PATH as SERVICE_SINGLE,
  BULK_SEND_PATH as SERVICE_BULK,
  type MessageDeps,
} from "../src/services/messages.ts";
import { sweeperTick } from "../src/services/sweeper.ts";
import { SINGLE_SEND_PATH, BULK_SEND_PATH } from "../src/protocol/schemas.ts";

const NOW = 1_735_689_600_000;
const PHONE = "+14155552671";
const ADMIN_PASSWORD = "correct horse battery staple";

let handle: DbHandle | undefined;

interface Env {
  readonly app: App;
  readonly db: Db;
  readonly clock: FakeClock;
  readonly config: Config;
  readonly messageDeps: MessageDeps;
}

interface CallOpts {
  readonly body?: unknown;
  readonly rawBody?: string;
  readonly headers?: Record<string, string>;
  readonly cookie?: string;
  readonly token?: string;
}

async function setup(
  opts: {
    lanMode?: boolean;
    apiRateLimit?: { readonly perMinute: number; readonly burst: number };
  } = {},
): Promise<Env> {
  handle = openDb(":memory:");
  runMigrations(handle);
  const clock = new FakeClock(NOW);
  const env: Record<string, string> = {
    RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
  };
  if (opts.lanMode === false) {
    // non-LAN (admin password present satisfies loadConfig)
  } else {
    env["RELAY_LAN_MODE"] = "true";
  }
  const config = loadConfig(env);
  await bootstrapAccount(handle.db, config, clock);
  const app = buildApp({
    version: "0.1.0-test",
    db: handle.db,
    config,
    clock,
    ...(opts.apiRateLimit !== undefined
      ? { apiRateLimit: opts.apiRateLimit }
      : {}),
  });
  const messageDeps: MessageDeps = { db: handle.db, clock, config };
  return { app, db: handle.db, clock, config, messageDeps };
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

async function call(
  env: Env,
  method: string,
  path: string,
  opts: CallOpts = {},
): Promise<Response> {
  const headers: Record<string, string> = { ...(opts.headers ?? {}) };
  let body: string | undefined;
  if (opts.rawBody !== undefined) {
    body = opts.rawBody;
  } else if (opts.body !== undefined) {
    body = JSON.stringify(opts.body);
    headers["content-type"] = "application/json";
  }
  if (opts.token !== undefined) {
    headers["authorization"] = `Bearer ${opts.token}`;
  }
  if (opts.cookie !== undefined) {
    headers["cookie"] = opts.cookie;
  }
  const res = await env.app.fetch(
    new Request(`http://test${path}`, { method, headers, body }),
  );
  if (res === undefined) {
    throw new Error(`no response for ${method} ${path} (ws upgraded?)`);
  }
  return res;
}

async function json<T>(res: Response): Promise<T> {
  return (await res.json()) as T;
}

function messageCount(env: Env): number {
  const row = handle?.sqlite
    .query("SELECT COUNT(*) AS c FROM messages")
    .get() as { c: number };
  void env;
  return row.c;
}

async function loginCookie(env: Env): Promise<string> {
  const res = await call(env, "POST", "/v1/auth/login", {
    body: { password: ADMIN_PASSWORD },
  });
  expect(res.status).toBe(200);
  const setCookie = res.headers.get("set-cookie") ?? "";
  const pair = setCookie.split(";")[0] ?? "";
  expect(pair.startsWith("relay_session=")).toBe(true);
  return pair;
}

async function makeKey(
  env: Env,
  scopes: readonly string[],
  name = "test-key",
): Promise<string> {
  const created = createApiKey(
    env.db,
    "acc_primary",
    { name, scopes },
    env.clock,
  );
  return created.plain;
}

interface Paired {
  readonly deviceId: string;
  readonly credential: string;
}

async function pairDevice(env: Env): Promise<Paired> {
  const created = createPairing(env.db, "acc_primary", env.clock);
  const info = {
    device_name: "Pixel 8",
    model: "Pixel 8",
    android_version: "15",
    app_version: "0.1.0",
    sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
  };
  completePairingStep1(
    env.db,
    created.pairingId,
    created.secretPlain,
    info,
    env.clock,
  );
  const confirmed = confirmSas(
    env.db,
    created.pairingId,
    created.secretPlain,
    created.sasCode,
    env.clock,
  );
  return { deviceId: confirmed.deviceId, credential: confirmed.credential };
}

const DEVICE_INFO_BODY = {
  device_name: "Pixel 8",
  model: "Pixel 8",
  android_version: "15",
  app_version: "0.1.0",
  sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
};

interface ErrorBodyShape {
  readonly error: {
    readonly code: string;
    readonly message: string;
    readonly details?: Record<string, unknown>;
  };
}

async function expectError(
  res: Response,
  status: number,
  code: string,
): Promise<ErrorBodyShape> {
  expect(res.status).toBe(status);
  const body = await json<ErrorBodyShape>(res);
  expect(body.error.code).toBe(code);
  return body;
}

// ------------------------------------------------------------------ realtime

describe("realtime publish helpers", () => {
  test("doorbell payloads publish uncompressed, others default", () => {
    const calls: { topic: string; data: string; compress?: boolean }[] = [];
    const fakeServer = {
      publish(topic: string, data: string, compress?: boolean): number {
        calls.push({ topic, data, compress });
        return 1;
      },
    };
    const realtime = createRealtime(() => fakeServer);
    realtime.publishToDevice("dev_1", {
      type: "messages.available",
      ids: ["msg_1"],
    });
    realtime.publishToAccount("acc_primary", {
      type: "message.updated",
      message: { id: "msg_1" },
    });
    expect(calls).toHaveLength(2);
    expect(calls[0]?.topic).toBe("device:dev_1");
    expect(calls[0]?.compress).toBe(false);
    // Wire envelope (catalogs/ws-events.md): {v:1, type, ...}; the
    // sweeper publishes the frozen doorbell `{type, ids}` and the
    // realtime wrapper adds `v:1`.
    expect(JSON.parse(calls[0]?.data ?? "{}")).toEqual({
      v: 1,
      type: "messages.available",
      ids: ["msg_1"],
    });
    expect(calls[1]?.topic).toBe("account:acc_primary");
    expect(calls[1]?.compress).toBeUndefined();
    expect(JSON.parse(calls[1]?.data ?? "{}")).toEqual({
      v: 1,
      type: "message.updated",
      message: { id: "msg_1" },
    });
  });

  test("v:1 envelope wrap is idempotent (no double-wrap)", () => {
    const calls: { topic: string; data: string; compress?: boolean }[] = [];
    const fakeServer = {
      publish(topic: string, data: string, compress?: boolean): number {
        calls.push({ topic, data, compress });
        return 1;
      },
    };
    const realtime = createRealtime(() => fakeServer);
    realtime.publishToDevice("dev_1", {
      v: 1,
      type: "messages.available",
      ids: ["msg_1"],
    });
    expect(calls).toHaveLength(1);
    expect(JSON.parse(calls[0]?.data ?? "{}")).toEqual({
      v: 1,
      type: "messages.available",
      ids: ["msg_1"],
    });
    expect(calls[0]?.compress).toBe(false);
  });

  test("no server bound -> publish is a safe no-op", () => {
    const realtime = createRealtime(() => null);
    expect(() =>
      realtime.publishToDevice("dev_1", { type: "message.doorbell" }),
    ).not.toThrow();
  });
});

// ------------------------------------------------------- per-key rate bucket

describe("TokenBucketLimiter", () => {
  test("burst trips, refill over time, idle buckets evicted (bounded memory)", () => {
    const limiter = new TokenBucketLimiter(600, 2, {
      maxEntries: 2,
      idleEvictMs: 1000,
    });
    expect(limiter.take("k1", 0).allowed).toBe(true);
    expect(limiter.take("k1", 0).allowed).toBe(true);
    const denied = limiter.take("k1", 0);
    expect(denied.allowed).toBe(false);
    expect(denied.retryAfterS).toBeGreaterThanOrEqual(1);
    // 600/min = 1 token per 100ms.
    expect(limiter.take("k1", 100).allowed).toBe(true);
    // Idle eviction once over capacity.
    limiter.take("k2", 2000);
    limiter.take("k3", 2000);
    // Over capacity with nothing idle yet: recent buckets are kept.
    expect(limiter.size).toBe(3);
    // Once k2/k3/k4 go idle, the next take evicts them.
    limiter.take("k5", 4000);
    expect(limiter.size).toBeLessThanOrEqual(2);
  });
});

describe("per-api-key rate limit route", () => {
  test("burst trips 429 rate_limited + Retry-After; other key and session unaffected", async () => {
    const env = await setup({ apiRateLimit: { perMinute: 60, burst: 2 } });
    const key1 = await makeKey(env, ["sms:read"], "bucket-key-1");
    const key2 = await makeKey(env, ["sms:read"], "bucket-key-2");
    for (let i = 0; i < 2; i++) {
      const ok = await call(env, "GET", "/v1/messages", { token: key1 });
      expect(ok.status).toBe(200);
    }
    const tripped = await call(env, "GET", "/v1/messages", { token: key1 });
    await expectError(tripped, 429, "rate_limited");
    expect(
      Number(tripped.headers.get("retry-after") ?? "0"),
    ).toBeGreaterThanOrEqual(1);
    const otherKey = await call(env, "GET", "/v1/messages", { token: key2 });
    expect(otherKey.status).toBe(200);
    const cookie = await loginCookie(env);
    const viaSession = await call(env, "GET", "/v1/messages", { cookie });
    expect(viaSession.status).toBe(200);
  });
});

// ----------------------------------------------------------------- auth/login

describe("auth routes", () => {
  test("login wrong password 401; correct sets HttpOnly cookie; logout needs session", async () => {
    const env = await setup();
    const bad = await call(env, "POST", "/v1/auth/login", {
      body: { password: "nope-nope-nope" },
    });
    await expectError(bad, 401, "unauthorized");

    const res = await call(env, "POST", "/v1/auth/login", {
      body: { password: ADMIN_PASSWORD },
    });
    expect(res.status).toBe(200);
    const setCookie = res.headers.get("set-cookie") ?? "";
    expect(setCookie).toContain("relay_session=");
    expect(setCookie).toContain("HttpOnly");
    expect(setCookie).toContain("SameSite=Lax");
    const cookie = setCookie.split(";")[0] ?? "";

    const noSession = await call(env, "POST", "/v1/auth/logout", { body: {} });
    await expectError(noSession, 401, "unauthorized");

    const out = await call(env, "POST", "/v1/auth/logout", {
      body: {},
      cookie,
    });
    expect(out.status).toBe(200);
    expect(out.headers.get("set-cookie") ?? "").toContain("Max-Age=0");
  });

  test("session cookie authenticates admin routes; garbage cookie -> 401", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const ok = await call(env, "GET", "/v1/api-keys", { cookie });
    expect(ok.status).toBe(200);
    const bad = await call(env, "GET", "/v1/api-keys", {
      cookie: "relay_session=garbage.value.here",
    });
    await expectError(bad, 401, "unauthorized");
  });
});

// --------------------------------------------------------------- messages API

describe("messages routes: auth matrix", () => {
  test("no key 401; sms:read key POST send 403 scope_required; device token on sms routes 403", async () => {
    const env = await setup();
    const body = { to: PHONE, body: "hi" };
    const headers = { "idempotency-key": "matrix-key-01" };

    const noKey = await call(env, "POST", "/v1/messages", { body, headers });
    await expectError(noKey, 401, "unauthorized");

    const readKey = await makeKey(env, ["sms:read"]);
    const forbidden = await call(env, "POST", "/v1/messages", {
      body,
      headers: { "idempotency-key": "matrix-key-02" },
      token: readKey,
    });
    const err = await expectError(forbidden, 403, "scope_required");
    expect(err.error.details?.["scope"]).toBe("sms:send");

    const paired = await pairDevice(env);
    const deviceForbidden = await call(env, "GET", "/v1/messages", {
      token: paired.credential,
    });
    await expectError(deviceForbidden, 403, "scope_required");

    expect(messageCount(env)).toBe(0);
  });

  test("cross-account message get -> 404; unknown id -> 404", async () => {
    const env = await setup();
    insertAccount(env.db, { id: "acc_other", name: "Other", createdAt: NOW });
    insertMessage(env.db, {
      id: "msg_other_acct",
      accountId: "acc_other",
      deviceId: null,
      direction: "out",
      toAddr: PHONE,
      fromAddr: null,
      body: "secret",
      bodyHash: null,
      subscriptionRef: null,
      state: "pending",
      clientRef: null,
      scheduledAt: NOW,
      expiresAt: NOW + 3_600_000,
      attempts: 0,
      claimedBy: null,
      claimedAt: null,
      leaseExpiresAt: null,
      partsJson: null,
      sentAt: null,
      deliveredAt: null,
      errorCode: null,
      receivedAt: null,
      createdAt: NOW,
      updatedAt: NOW,
    });
    const key = await makeKey(env, ["sms:read"]);
    const cross = await call(env, "GET", "/v1/messages/msg_other_acct", {
      token: key,
    });
    await expectError(cross, 404, "not_found");
    const missing = await call(env, "GET", "/v1/messages/msg_missing", {
      token: key,
    });
    await expectError(missing, 404, "not_found");
  });
});

describe("messages routes: validation", () => {
  test("unknown body key -> 400 zero writes; bad JSON -> 400; missing Idempotency-Key -> 400", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);

    const unknownKey = await call(env, "POST", "/v1/messages", {
      body: { to: PHONE, body: "hi", surprise: true },
      headers: { "idempotency-key": "valid-key-0042" },
      token: key,
    });
    await expectError(unknownKey, 400, "validation_failed");

    const badJson = await call(env, "POST", "/v1/messages", {
      rawBody: "{not json",
      headers: {
        "idempotency-key": "valid-key-0042",
        "content-type": "application/json",
      },
      token: key,
    });
    await expectError(badJson, 400, "validation_failed");

    const noIdem = await call(env, "POST", "/v1/messages", {
      body: { to: PHONE, body: "hi" },
      token: key,
    });
    await expectError(noIdem, 400, "validation_failed");

    expect(messageCount(env)).toBe(0);
  });

  test("body > 64KB -> 413 payload_too_large, zero writes", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const res = await call(env, "POST", "/v1/messages", {
      body: { to: PHONE, body: "x".repeat(70_000) },
      headers: { "idempotency-key": "big-body-key-1" },
      token: key,
    });
    await expectError(res, 413, "payload_too_large");
    expect(messageCount(env)).toBe(0);
  });

  test("chunked body (no Content-Length) >64KB aborts while streaming -> 413, zero writes", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode("x".repeat(70_000)));
        controller.close();
      },
    });
    const res = await env.app.fetch(
      new Request("http://test/v1/messages", {
        method: "POST",
        headers: {
          authorization: `Bearer ${key}`,
          "idempotency-key": "chunked-key-001",
          "content-type": "application/json",
        },
        body: stream as unknown as RequestInit["body"],
      }),
    );
    expect(res?.status).toBe(413);
    const body = await json<{ error: { code: string } }>(res as Response);
    expect(body.error.code).toBe("payload_too_large");
    expect(messageCount(env)).toBe(0);
  });

  test("malformed path escape -> 400 validation_failed (never 500)", async () => {
    const env = await setup();
    const res = await env.app.fetch(
      new Request("http://test/v1/messages/%E0%A4%A"),
    );
    expect(res?.status).toBe(400);
    const body = await json<ErrorBodyShape>(res as Response);
    expect(body.error.code).toBe("validation_failed");
  });

  test("DB write failure SQLITE_FULL -> 503 queue_full", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const fakeError = new Error("SQLITE_FULL: database or disk is full");
    (fakeError as { code?: string }).code = "SQLITE_FULL";
    (env.db as unknown as { transaction: unknown }).transaction = () => {
      throw fakeError;
    };
    const res = await call(env, "POST", "/v1/messages", {
      body: { to: PHONE, body: "no room" },
      headers: { "idempotency-key": "db-full-key-01" },
      token: key,
    });
    await expectError(res, 503, "queue_full");
  });
});

describe("messages routes: send/replay, bulk, cancel", () => {
  test("send 201 fresh, replay 200 byte-identical body, one row", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send", "sms:read"]);
    const opts: CallOpts = {
      body: { to: PHONE, body: "hello relay", client_ref: "route-1" },
      headers: { "idempotency-key": "send-replay-01" },
      token: key,
    };
    const first = await call(env, "POST", "/v1/messages", opts);
    expect(first.status).toBe(201);
    const firstText = await first.text();
    const replay = await call(env, "POST", "/v1/messages", opts);
    expect(replay.status).toBe(200);
    const replayText = await replay.text();
    // Byte-identical raw response body on replay.
    expect(replayText).toBe(firstText);
    expect(messageCount(env)).toBe(1);
  });

  test("concurrent duplicate sends (same key+body): exactly one row, 201+200, identical body bytes", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const opts: CallOpts = {
      body: { to: PHONE, body: "race me once" },
      headers: { "idempotency-key": "concurrent-dup-01" },
      token: key,
    };
    const [a, b] = await Promise.all([
      call(env, "POST", "/v1/messages", opts),
      call(env, "POST", "/v1/messages", opts),
    ]);
    const statuses = [a.status, b.status].sort((x, y) => x - y);
    expect(statuses).toEqual([200, 201]);
    const [textA, textB] = await Promise.all([a.text(), b.text()]);
    expect(textB).toBe(textA);
    expect(messageCount(env)).toBe(1);
  });

  test("bulk 202 with per-item results; replay 202 same results", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const opts: CallOpts = {
      body: {
        messages: [
          { to: PHONE, body: "one" },
          { to: "not-a-phone", body: "two" },
        ],
      },
      headers: { "idempotency-key": "bulk-route-001" },
      token: key,
    };
    const first = await call(env, "POST", "/v1/messages/bulk", opts);
    expect(first.status).toBe(202);
    const firstBody = await json<{
      results: {
        index: number;
        message_id?: string;
        error?: { code: string };
      }[];
    }>(first);
    expect(firstBody.results).toHaveLength(2);
    expect(firstBody.results[0]?.message_id).toBeTruthy();
    expect(firstBody.results[1]?.error?.code).toBe("validation_failed");
    const replay = await call(env, "POST", "/v1/messages/bulk", opts);
    expect(replay.status).toBe(202);
    expect(await replay.json()).toEqual(firstBody);
  });

  test("cancel 200 then wrong-state cancel 409", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const send = await sendMessage(
      env.messageDeps,
      { accountId: "acc_primary" },
      { to: PHONE, body: "cancel me" },
      "cancel-key-001",
    );
    const ok = await call(env, "DELETE", `/v1/messages/${send.message.id}`, {
      token: key,
    });
    expect(ok.status).toBe(200);
    const body = await json<{ message: { state: string } }>(ok);
    expect(body.message.state).toBe("cancelled");
    const again = await call(env, "DELETE", `/v1/messages/${send.message.id}`, {
      token: key,
    });
    await expectError(again, 409, "conflict");
  });

  test("resolve: admin-only, 200 from unknown, 409 wrong state", async () => {
    const env = await setup();
    const paired = await pairDevice(env);
    const key = await makeKey(env, ["sms:send"]);
    const cookie = await loginCookie(env);
    const sent = sendMessage(
      env.messageDeps,
      { accountId: "acc_primary" },
      { to: PHONE, body: "will go unknown" },
      "resolve-key-01",
    );
    void paired;
    // claim + radio_started via services, then sweeper timeout -> unknown
    const { claimMessages, reportMessage } =
      await import("../src/services/messages.ts");
    const claimed = claimMessages(
      env.messageDeps,
      { accountId: "acc_primary", deviceId: paired.deviceId },
      10,
    );
    expect(claimed.messages.map((m) => m.id)).toContain(sent.message.id);
    reportMessage(
      env.messageDeps,
      { accountId: "acc_primary", deviceId: paired.deviceId },
      sent.message.id,
      { event: "radio_started", parts: [], part_count: 1, at: NOW },
    );
    env.clock.advance(11 * 60_000);
    sweeperTick(env.messageDeps, env.clock.now());

    const forbidden = await call(
      env,
      "POST",
      `/v1/messages/${sent.message.id}/resolve`,
      { body: { outcome: "delivered" }, token: key },
    );
    await expectError(forbidden, 403, "scope_required");

    const ok = await call(
      env,
      "POST",
      `/v1/messages/${sent.message.id}/resolve`,
      {
        body: { outcome: "delivered" },
        cookie,
      },
    );
    expect(ok.status).toBe(200);
    const wrongState = await call(
      env,
      "POST",
      `/v1/messages/${sent.message.id}/resolve`,
      { body: { outcome: "failed" }, cookie },
    );
    await expectError(wrongState, 409, "conflict");
  });
});

describe("messages routes: list offset + cursor", () => {
  test("offset pages are disjoint with total; cursor continues", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:read"]);
    for (let i = 0; i < 5; i++) {
      sendMessage(
        env.messageDeps,
        { accountId: "acc_primary" },
        { to: PHONE, body: `msg ${i}` },
        `list-key-000${i}`,
      );
      env.clock.advance(1000);
    }
    interface ListBody {
      items: { id: string }[];
      total: number;
      limit: number;
      offset: number;
      next_cursor?: string | null;
    }
    const page = async (qs: string): Promise<ListBody> => {
      const res = await call(env, "GET", `/v1/messages?${qs}`, { token: key });
      expect(res.status).toBe(200);
      return json<ListBody>(res);
    };
    const p0 = await page("limit=2&offset=0");
    const p1 = await page("limit=2&offset=2");
    const p2 = await page("limit=2&offset=4");
    expect(p0.total).toBe(5);
    expect(p0.items).toHaveLength(2);
    expect(p1.items).toHaveLength(2);
    expect(p2.items).toHaveLength(1);
    expect(p1.offset).toBe(2);
    const all = [...p0.items, ...p1.items, ...p2.items].map((m) => m.id);
    expect(new Set(all).size).toBe(5);

    expect(p0.next_cursor).toBeTruthy();
    const c1 = await page(
      `limit=2&cursor=${encodeURIComponent(p0.next_cursor ?? "")}`,
    );
    expect(c1.items.map((m) => m.id)).toEqual(p1.items.map((m) => m.id));

    const tooFar = await call(env, "GET", "/v1/messages?offset=10001", {
      token: key,
    });
    await expectError(tooFar, 400, "validation_failed");
  });
});

// ---------------------------------------------------------------- device API

describe("device routes", () => {
  test("claim requires device actor: api key 403, no auth 401, device 200", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    sendMessage(
      env.messageDeps,
      { accountId: "acc_primary" },
      { to: PHONE, body: "claim me" },
      "claim-key-0001",
    );
    const viaKey = await call(env, "POST", "/v1/device/messages/claim", {
      body: { max: 10 },
      token: key,
    });
    await expectError(viaKey, 403, "scope_required");
    const noAuth = await call(env, "POST", "/v1/device/messages/claim", {
      body: { max: 10 },
    });
    await expectError(noAuth, 401, "unauthorized");

    const paired = await pairDevice(env);
    const ok = await call(env, "POST", "/v1/device/messages/claim", {
      body: { max: 10 },
      token: paired.credential,
    });
    expect(ok.status).toBe(200);
    const body = await json<{
      messages: { id: string; account_id?: string }[];
    }>(ok);
    expect(body.messages).toHaveLength(1);
    expect(body.messages[0]?.account_id).toBeUndefined();
  });

  test("report lifecycle + dedup 200; other-device report 404", async () => {
    const env = await setup();
    const first = await pairDevice(env);
    const second = await pairDevice(env);
    const sent = sendMessage(
      env.messageDeps,
      { accountId: "acc_primary" },
      { to: PHONE, body: "lifecycle" },
      "lifecycle-key1",
    );
    const claim = await call(env, "POST", "/v1/device/messages/claim", {
      body: { max: 10 },
      token: first.credential,
    });
    expect(claim.status).toBe(200);

    const otherDevice = await call(
      env,
      "POST",
      `/v1/device/messages/${sent.message.id}/report`,
      {
        body: { event: "radio_started", parts: [], part_count: 1, at: NOW },
        token: second.credential,
      },
    );
    await expectError(otherDevice, 404, "not_found");

    const report = async (
      partsBody: unknown,
      token: string,
    ): Promise<Response> =>
      call(env, "POST", `/v1/device/messages/${sent.message.id}/report`, {
        body: partsBody,
        token,
      });
    const started = await report(
      { event: "radio_started", parts: [], part_count: 1, at: NOW },
      first.credential,
    );
    expect(started.status).toBe(200);
    const sentRes = await report(
      {
        event: "sent",
        parts: [{ index: 0, result: "ok" }],
        part_count: 1,
        at: NOW,
      },
      first.credential,
    );
    expect(sentRes.status).toBe(200);
    const delivered = await report(
      {
        event: "delivered",
        parts: [{ index: 0, result: "ok" }],
        part_count: 1,
        at: NOW,
      },
      first.credential,
    );
    expect(delivered.status).toBe(200);
    const dup = await report(
      {
        event: "delivered",
        parts: [{ index: 0, result: "ok" }],
        part_count: 1,
        at: NOW,
      },
      first.credential,
    );
    expect(dup.status).toBe(200);
    const dupBody = await json<{
      message: { state: string };
      deduplicated?: boolean;
    }>(dup);
    expect(dupBody.deduplicated).toBe(true);
    expect(dupBody.message.state).toBe("delivered");
  });

  test("heartbeat 200 device-config; inbound fresh 201 dup 200", async () => {
    const env = await setup();
    const paired = await pairDevice(env);
    const hb = await call(env, "POST", "/v1/device/heartbeat", {
      body: {
        battery: 87,
        sims: [{ slot: 0, sub_id: 101 }],
        app_version: "0.2.0",
      },
      token: paired.credential,
    });
    expect(hb.status).toBe(200);
    const hbBody = await json<{
      server_time: number;
      heartbeat_interval_s: number;
      sms_per_minute: number;
    }>(hb);
    expect(hbBody.heartbeat_interval_s).toBe(60);
    expect(hbBody.sms_per_minute).toBe(env.config.smsPerMinuteDefault);
    expect(hbBody.server_time).toBe(NOW);

    const inboundBody = {
      dedupe_key: "inbound-1",
      from: "+14155552672",
      body: "hi back",
      received_at: NOW,
      subscription_ref: "default",
    };
    const fresh = await call(env, "POST", "/v1/device/inbound", {
      body: inboundBody,
      token: paired.credential,
    });
    expect(fresh.status).toBe(201);
    const freshBody = await json<{ id: string; deduplicated: boolean }>(fresh);
    expect(freshBody.deduplicated).toBe(false);
    const dup = await call(env, "POST", "/v1/device/inbound", {
      body: inboundBody,
      token: paired.credential,
    });
    expect(dup.status).toBe(200);
    const dupBody = await json<{ id: string; deduplicated: boolean }>(dup);
    expect(dupBody).toEqual({ id: freshBody.id, deduplicated: true });
  });

  test("self-rotate: new credential works, old 401", async () => {
    const env = await setup();
    const paired = await pairDevice(env);
    const rot = await call(env, "POST", "/v1/device/rotate-credential", {
      body: {},
      token: paired.credential,
    });
    expect(rot.status).toBe(200);
    const rotBody = await json<{ credential: string }>(rot);
    expect(rotBody.credential).toMatch(/^rt_dev_/);
    const oldRejected = await call(env, "POST", "/v1/device/heartbeat", {
      body: { battery: 10, sims: [], app_version: "0.2.0" },
      token: paired.credential,
    });
    await expectError(oldRejected, 401, "unauthorized");
    const ok = await call(env, "POST", "/v1/device/heartbeat", {
      body: { battery: 10, sims: [], app_version: "0.2.0" },
      token: rotBody.credential,
    });
    expect(ok.status).toBe(200);
  });
});

// ------------------------------------------------------------------- devices

describe("devices routes (admin)", () => {
  test("list/get/revoke/rotate; cross-account 404; revoked device 401s", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const paired = await pairDevice(env);

    const list = await call(env, "GET", "/v1/devices", { cookie });
    expect(list.status).toBe(200);
    const listBody = await json<{ items: { id: string }[] }>(list);
    expect(listBody.items.map((d) => d.id)).toContain(paired.deviceId);

    insertAccount(env.db, { id: "acc_other2", name: "Other2", createdAt: NOW });
    insertDevice(env.db, {
      id: "dev_other_acct",
      accountId: "acc_other2",
      name: "Foreign phone",
      credentialHash: "hash-other",
      model: null,
      androidVersion: null,
      appVersion: null,
      lastSeenAt: null,
      onlineState: 0,
      simsJson: null,
      smsPerMinute: null,
      revokedAt: null,
      createdAt: NOW,
    });
    const cross = await call(env, "GET", "/v1/devices/dev_other_acct", {
      cookie,
    });
    await expectError(cross, 404, "not_found");

    const rot = await call(
      env,
      "POST",
      `/v1/devices/${paired.deviceId}/rotate-credential`,
      { body: {}, cookie },
    );
    expect(rot.status).toBe(200);

    const revoke = await call(env, "DELETE", `/v1/devices/${paired.deviceId}`, {
      cookie,
    });
    expect(revoke.status).toBe(200);
    const revoked401 = await call(env, "POST", "/v1/device/heartbeat", {
      body: { battery: 10, sims: [], app_version: "0.2.0" },
      token: paired.credential,
    });
    await expectError(revoked401, 401, "unauthorized");
  });

  test("devices:read scope required for list", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:read"]);
    const res = await call(env, "GET", "/v1/devices", { token: key });
    await expectError(res, 403, "scope_required");
  });
});

// ------------------------------------------------------------------- pairings

describe("pairing routes", () => {
  test("full ceremony over HTTP: create -> complete -> sas-confirm -> poll used", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const created = await call(env, "POST", "/v1/pairings", {
      body: {},
      cookie,
      headers: { "x-forwarded-for": "198.51.100.7" },
    });
    expect(created.status).toBe(201);
    const createdBody = await json<{
      pairing_id: string;
      qr_payload: string;
      expires_at: number;
      sas_code: string;
    }>(created);
    expect(createdBody.sas_code).toMatch(/^\d{6}$/);
    const qr = new URL(createdBody.qr_payload);
    const secret = qr.searchParams.get("secret") ?? "";
    expect(secret).toBeTruthy();
    expect(qr.searchParams.get("pairing_id")).toBe(createdBody.pairing_id);
    // secret must not ride along outside the QR payload
    expect("secret_plain" in createdBody).toBe(false);
    expect("secret" in createdBody).toBe(false);

    const wrong = await call(
      env,
      "POST",
      `/v1/pairings/${createdBody.pairing_id}/complete`,
      {
        body: DEVICE_INFO_BODY,
        token: "wrong-secret-value",
        headers: { "x-forwarded-for": "198.51.100.9" },
      },
    );
    await expectError(wrong, 401, "pairing_invalid");

    const step1 = await call(
      env,
      "POST",
      `/v1/pairings/${createdBody.pairing_id}/complete`,
      {
        body: DEVICE_INFO_BODY,
        token: secret,
        headers: { "x-forwarded-for": "198.51.100.9" },
      },
    );
    expect(step1.status).toBe(200);
    expect(await json(step1)).toEqual({ sas_required: true });

    const wrongSas = createdBody.sas_code === "000000" ? "000001" : "000000";
    const badConfirm = await call(
      env,
      "POST",
      `/v1/pairings/${createdBody.pairing_id}/sas-confirm`,
      {
        body: { code: wrongSas },
        token: secret,
        headers: { "x-forwarded-for": "198.51.100.9" },
      },
    );
    await expectError(badConfirm, 401, "pairing_invalid");

    const confirm = await call(
      env,
      "POST",
      `/v1/pairings/${createdBody.pairing_id}/sas-confirm`,
      {
        body: { code: createdBody.sas_code },
        token: secret,
        headers: { "x-forwarded-for": "198.51.100.9" },
      },
    );
    expect(confirm.status).toBe(201);
    const confirmBody = await json<{ device_id: string; credential: string }>(
      confirm,
    );
    expect(confirmBody.credential).toMatch(/^rt_dev_/);

    const poll = await call(
      env,
      "GET",
      `/v1/pairings/${createdBody.pairing_id}`,
      {
        cookie,
      },
    );
    expect(poll.status).toBe(200);
    const pollBody = await json<{ state: string; device_id: string | null }>(
      poll,
    );
    expect(pollBody.state).toBe("used");
    expect(pollBody.device_id).toBe(confirmBody.device_id);
  });

  test("create requires admin: sms key 403, no auth 401", async () => {
    const env = await setup();
    const key = await makeKey(env, ["sms:send"]);
    const res = await call(env, "POST", "/v1/pairings", {
      body: {},
      token: key,
    });
    await expectError(res, 403, "scope_required");
    const noAuth = await call(env, "POST", "/v1/pairings", { body: {} });
    await expectError(noAuth, 401, "unauthorized");
  });

  test("pairing create rate limit: 6th create/minute/IP -> 429 + Retry-After", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    let last: Response | undefined;
    for (let i = 0; i < 6; i++) {
      last = await call(env, "POST", "/v1/pairings", {
        body: {},
        cookie,
        headers: { "x-forwarded-for": "203.0.113.55" },
      });
      if (i < 5) {
        expect(last.status).toBe(201);
      }
    }
    expect(last?.status).toBe(429);
    const retryAfter = Number(last?.headers.get("retry-after") ?? "0");
    expect(retryAfter).toBeGreaterThanOrEqual(1);
    const body = await json<ErrorBodyShape>(last as Response);
    expect(body.error.code).toBe("rate_limited");
  });

  test("pairing complete rate limit: 31st/minute/IP -> 429", async () => {
    const env = await setup();
    let last: Response | undefined;
    for (let i = 0; i < 31; i++) {
      last = await call(env, "POST", "/v1/pairings/pair_whatever/complete", {
        body: DEVICE_INFO_BODY,
        token: "some-secret",
        headers: { "x-forwarded-for": "203.0.113.99" },
      });
      if (i < 30) {
        expect(last.status).toBe(401);
      }
    }
    expect(last?.status).toBe(429);
  });
});

// ---------------------------------------------------------------------- keys

describe("api-keys routes", () => {
  test("create admin-only 201 with key once; list masked; revoke kills auth", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const weakKey = await makeKey(env, ["sms:send"]);
    const forbidden = await call(env, "POST", "/v1/api-keys", {
      body: { name: "x", scopes: ["sms:send"] },
      token: weakKey,
    });
    await expectError(forbidden, 403, "scope_required");

    const created = await call(env, "POST", "/v1/api-keys", {
      body: { name: "ci", scopes: ["sms:send", "sms:read"] },
      cookie,
    });
    expect(created.status).toBe(201);
    const createdBody = await json<{
      id: string;
      key: string;
      prefix: string;
      scopes: string[];
    }>(created);
    expect(createdBody.key).toMatch(/^rt_live_/);
    expect(createdBody.key).not.toBe(createdBody.prefix);

    const list = await call(env, "GET", "/v1/api-keys", { cookie });
    expect(list.status).toBe(200);
    const listText = await list.text();
    expect(listText).not.toContain(createdBody.key);
    expect(listText).toContain(createdBody.prefix);

    const revoked = await call(
      env,
      "DELETE",
      `/v1/api-keys/${createdBody.id}`,
      {
        cookie,
      },
    );
    expect(revoked.status).toBe(200);
    const useRevoked = await call(env, "GET", "/v1/messages", {
      token: createdBody.key,
    });
    await expectError(useRevoked, 401, "unauthorized");
  });
});

// ------------------------------------------------------------------ webhooks

describe("webhook routes", () => {
  test("CRUD: create 201 secret once + encrypted at rest, patch, rotate, delete 204", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const created = await call(env, "POST", "/v1/webhooks", {
      body: { url: "https://93.184.216.1/hook", events: ["message.sent"] },
      cookie,
    });
    expect(created.status).toBe(201);
    const createdBody = await json<{
      webhook: { id: string; url: string; events: string[]; enabled: boolean };
      secret?: string;
    }>(created);
    expect(createdBody.webhook.events).toEqual(["message.sent"]);
    expect(createdBody.secret).toBeTruthy();
    const row = getWebhook(env.db, createdBody.webhook.id);
    expect(row?.secretEnc).not.toContain(createdBody.secret ?? "missing");
    expect(row?.secretEnc).not.toBe(createdBody.secret);

    const list = await call(env, "GET", "/v1/webhooks", { cookie });
    const listBody = await json<{ items: { id: string }[] }>(list);
    expect(listBody.items).toHaveLength(1);
    const listText = await list.text().catch(() => "");
    void listText;

    const patched = await call(
      env,
      "PATCH",
      `/v1/webhooks/${createdBody.webhook.id}`,
      { body: { enabled: false }, cookie },
    );
    expect(patched.status).toBe(200);
    const patchedBody = await json<{
      webhook: { enabled: boolean };
      secret?: string;
    }>(patched);
    expect(patchedBody.webhook.enabled).toBe(false);
    expect(patchedBody.secret).toBeUndefined();

    const rotated = await call(
      env,
      "PATCH",
      `/v1/webhooks/${createdBody.webhook.id}`,
      { body: { rotate_secret: true }, cookie },
    );
    expect(rotated.status).toBe(200);
    const rotatedBody = await json<{ secret?: string }>(rotated);
    expect(rotatedBody.secret).toBeTruthy();
    expect(rotatedBody.secret).not.toBe(createdBody.secret);

    const deleted = await call(
      env,
      "DELETE",
      `/v1/webhooks/${createdBody.webhook.id}`,
      { cookie },
    );
    expect(deleted.status).toBe(204);
    const again = await call(
      env,
      "DELETE",
      `/v1/webhooks/${createdBody.webhook.id}`,
      { cookie },
    );
    await expectError(again, 404, "not_found");
  });

  test("SSRF: private target blocked outside LAN; http blocked outside LAN", async () => {
    const env = await setup({ lanMode: false });
    const cookie = await loginCookie(env);
    const priv = await call(env, "POST", "/v1/webhooks", {
      body: { url: "https://127.0.0.1/hook", events: ["message.sent"] },
      cookie,
    });
    await expectError(priv, 400, "validation_failed");
    const http = await call(env, "POST", "/v1/webhooks", {
      body: { url: "http://93.184.216.1/hook", events: ["message.sent"] },
      cookie,
    });
    await expectError(http, 400, "validation_failed");
    const badEvents = await call(env, "POST", "/v1/webhooks", {
      body: { url: "https://93.184.216.1/hook", events: ["message.exploded"] },
      cookie,
    });
    await expectError(badEvents, 400, "validation_failed");
  });

  test("webhooks scope: sms key 403; client secret <16 chars 400", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const key = await makeKey(env, ["sms:send"]);
    const forbidden = await call(env, "GET", "/v1/webhooks", { token: key });
    await expectError(forbidden, 403, "scope_required");
    const shortSecret = await call(env, "POST", "/v1/webhooks", {
      body: {
        url: "https://93.184.216.1/hook",
        events: ["message.sent"],
        secret: "short",
      },
      cookie,
    });
    await expectError(shortSecret, 400, "validation_failed");
  });
});

// ------------------------------------------------------------------------ WS

describe("websocket endpoints", () => {
  test("unauthorized upgrades -> 401 on both endpoints", async () => {
    const env = await setup();
    const dev = await call(env, "GET", "/v1/device/ws", {
      headers: { upgrade: "websocket" },
    });
    await expectError(dev, 401, "unauthorized");
    const dash = await call(env, "GET", "/v1/events/ws", {
      headers: { upgrade: "websocket" },
    });
    await expectError(dash, 401, "unauthorized");
    const badCred = await call(env, "GET", "/v1/device/ws", {
      headers: { upgrade: "websocket" },
      token: "rt_dev_garbagegarbagegarbagegarbagegarbage1",
    });
    await expectError(badCred, 401, "unauthorized");
  });

  test("authorized upgrade without a live server -> 426 (in-process)", async () => {
    const env = await setup();
    const paired = await pairDevice(env);
    const res = await env.app.fetch(
      new Request("http://test/v1/device/ws", {
        headers: {
          upgrade: "websocket",
          authorization: `Bearer ${paired.credential}`,
        },
      }),
    );
    expect(res?.status).toBe(426);
  });

  test("real Bun.serve upgrade: device ws connects; doorbell publish reaches it", async () => {
    const env = await setup();
    const paired = await pairDevice(env);
    const published: { topic: string; payload: unknown }[] = [];
    const app2 = buildApp({
      version: "0.1.0-test",
      db: env.db,
      config: env.config,
      clock: env.clock,
      publish: (topic, payload) => {
        published.push({ topic, payload });
      },
    });
    const server = Bun.serve({
      port: 0,
      hostname: "127.0.0.1",
      fetch: (req, srv) => app2.fetch(req, srv),
      websocket: app2.websocket,
    });
    try {
      const url = `ws://127.0.0.1:${server.port}/v1/device/ws`;
      const frames: string[] = [];
      const ws = new WebSocket(url, {
        headers: { authorization: `Bearer ${paired.credential}` },
      } as unknown as string[]);
      const opened = new Promise<void>((resolve, reject) => {
        const timer = setTimeout(
          () => reject(new Error("ws open timeout")),
          5000,
        );
        ws.addEventListener("open", () => {
          clearTimeout(timer);
          resolve();
        });
        ws.addEventListener("error", () => {
          clearTimeout(timer);
          reject(new Error("ws error"));
        });
        ws.addEventListener("message", (ev) => {
          frames.push(String(ev.data));
        });
      });
      await opened;
      // publish via a fresh realtime bound to this server
      const realtime = createRealtime(() => server);
      realtime.publishToDevice(paired.deviceId, {
        type: "messages.available",
        ids: ["msg_ws_1"],
      });
      await Bun.sleep(200);
      ws.close();
      // Frozen wire frame: {v:1, type:"messages.available", ...}.
      expect(
        frames.some((f) => {
          try {
            const parsed: unknown = JSON.parse(f);
            return (
              typeof parsed === "object" &&
              parsed !== null &&
              (parsed as Record<string, unknown>)["v"] === 1 &&
              (parsed as Record<string, unknown>)["type"] ===
                "messages.available" &&
              JSON.stringify((parsed as Record<string, unknown>)["ids"]) ===
                JSON.stringify(["msg_ws_1"])
            );
          } catch {
            return false;
          }
        }),
      ).toBe(true);
    } finally {
      await server.stop(true);
    }
  });
});

// ------------------------------------------------------------------ openapi

const EXPECTED_OPENAPI: readonly (readonly [string, string])[] = [
  ["get", "/healthz"],
  ["post", "/v1/messages"],
  ["post", "/v1/messages/bulk"],
  ["get", "/v1/messages"],
  ["get", "/v1/messages/{id}"],
  ["delete", "/v1/messages/{id}"],
  ["post", "/v1/messages/{id}/resolve"],
  ["get", "/v1/devices"],
  ["get", "/v1/devices/{id}"],
  ["delete", "/v1/devices/{id}"],
  ["post", "/v1/devices/{id}/rotate-credential"],
  ["post", "/v1/pairings"],
  ["get", "/v1/pairings/{id}"],
  ["post", "/v1/pairings/{id}/complete"],
  ["post", "/v1/pairings/{id}/sas-confirm"],
  ["post", "/v1/api-keys"],
  ["get", "/v1/api-keys"],
  ["delete", "/v1/api-keys/{id}"],
  ["post", "/v1/webhooks"],
  ["get", "/v1/webhooks"],
  ["patch", "/v1/webhooks/{id}"],
  ["delete", "/v1/webhooks/{id}"],
  ["post", "/v1/device/messages/claim"],
  ["post", "/v1/device/messages/{id}/report"],
  ["post", "/v1/device/heartbeat"],
  ["post", "/v1/device/inbound"],
  ["post", "/v1/device/rotate-credential"],
  ["post", "/v1/auth/login"],
  ["post", "/v1/auth/logout"],
];

describe("openapi + docs", () => {
  test("GET /openapi.json covers every expected route", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/openapi.json");
    expect(res.status).toBe(200);
    const doc = await json<{
      openapi: string;
      paths: Record<string, Record<string, unknown>>;
    }>(res);
    expect(doc.openapi).toStartWith("3.");
    for (const [method, path] of EXPECTED_OPENAPI) {
      expect(doc.paths[path]?.[method], `${method} ${path}`).toBeDefined();
    }
  });

  test("every mounted REST route appears in the spec", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/openapi.json");
    const doc = await json<{
      paths: Record<string, Record<string, unknown>>;
    }>(res);
    // Dashboard HTML/asset routes are intentionally undocumented (HTML
    // pages, not API operations; see routes/dashboard.ts).
    const excluded = new Set([
      "/",
      "/login",
      "/assets/app.js",
      "/assets/style.css",
      "/docs",
      "/docs/scalar-standalone.js",
      "/openapi.json",
    ]);
    for (const route of routeTable) {
      if (excluded.has(route.pattern)) {
        continue;
      }
      const specPath = route.pattern.replace(/:(\w+)/g, "{$1}");
      expect(
        doc.paths[specPath]?.[route.method.toLowerCase()],
        `${route.method} ${route.pattern}`,
      ).toBeDefined();
    }
  });

  test("GET /docs serves Scalar UI page; standalone asset served embedded", async () => {
    const env = await setup();
    const page = await call(env, "GET", "/docs");
    expect(page.status).toBe(200);
    expect(page.headers.get("content-type") ?? "").toContain("text/html");
    const html = await page.text();
    expect(html).toContain("createApiReference");
    expect(html).toContain("/openapi.json");

    const asset = await call(env, "GET", "/docs/scalar-standalone.js");
    expect(asset.status).toBe(200);
    expect(asset.headers.get("content-type") ?? "").toContain("javascript");
    const js = await asset.text();
    expect(js.length).toBeGreaterThan(1_000_000);
  });

  test("fingerprint path consts match the messages service constants", () => {
    expect(SINGLE_SEND_PATH).toBe(SERVICE_SINGLE);
    expect(BULK_SEND_PATH).toBe(SERVICE_BULK);
    expect(SINGLE_SEND_PATH).toBe("POST /v1/messages");
    expect(BULK_SEND_PATH).toBe("POST /v1/messages/bulk");
  });
});
