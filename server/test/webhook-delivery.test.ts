import { createHmac } from "node:crypto";
import { afterEach, describe, expect, test } from "bun:test";

import { buildApp, type App } from "../src/app.ts";
import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getWebhookDelivery,
  insertAccount,
  insertWebhook,
  insertWebhookDelivery,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { getLogger } from "../src/lib/logger.ts";
import { bootstrapAccount } from "../src/services/devices.ts";
import { createApiKey } from "../src/services/keys.ts";
import {
  drainDueWebhooks,
  signWebhookPayload,
  type WebhookDeliveryDeps,
} from "../src/services/webhook-delivery.ts";
import {
  encryptWebhookSecret,
  isBlockedAddress,
} from "../src/services/webhooks.ts";

const NOW = 1_735_689_600_000;
const ADMIN_PASSWORD = "correct horse battery staple";
const SECRET = "test-secret-0123456789abcdef0123456789ab";
const OFFSETS = [
  0, 30_000, 120_000, 600_000, 2_700_000, 7_200_000, 21_600_000, 43_200_000,
  86_400_000, 172_800_000,
];

let handle: DbHandle | undefined;
let server: ReturnType<typeof Bun.serve> | undefined;

interface Env {
  readonly db: Db;
  readonly clock: FakeClock;
  readonly config: Config;
  readonly deps: WebhookDeliveryDeps;
}

async function setup(opts: { lanMode?: boolean } = {}): Promise<Env> {
  handle = openDb(":memory:");
  runMigrations(handle);
  const clock = new FakeClock(NOW);
  const env: Record<string, string> = {
    RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
  };
  if (opts.lanMode !== false) {
    env["RELAY_LAN_MODE"] = "true";
  }
  const config = loadConfig(env);
  await bootstrapAccount(handle.db, config, clock);
  const deps: WebhookDeliveryDeps = {
    db: handle.db,
    config,
    clock,
    logger: getLogger(["relay", "test", "webhook-delivery"]),
  };
  return { db: handle.db, clock, config, deps };
}

afterEach(async () => {
  if (server !== undefined) {
    await server.stop(true);
    server = undefined;
  }
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

// --------------------------------------------------------------- receiver

interface Recorded {
  readonly signature: string | null;
  readonly event: string | null;
  readonly deliveryId: string | null;
  readonly timestamp: string | null;
  readonly contentType: string | null;
  readonly host: string | null;
  readonly body: string;
}

let recorded: Recorded[] = [];
let responder: (n: number) => Response = () =>
  new Response("ok", { status: 200 });

async function startReceiver(): Promise<number> {
  recorded = [];
  responder = () => new Response("ok", { status: 200 });
  server = Bun.serve({
    port: 0,
    hostname: "127.0.0.1",
    async fetch(req) {
      const body = await req.text();
      recorded.push({
        signature: req.headers.get("x-relay-signature"),
        event: req.headers.get("x-relay-event"),
        deliveryId: req.headers.get("x-relay-delivery-id"),
        timestamp: req.headers.get("x-relay-timestamp"),
        contentType: req.headers.get("content-type"),
        host: req.headers.get("host"),
        body,
      });
      return responder(recorded.length);
    },
  });
  return server.port ?? 0;
}

// ---------------------------------------------------------------- helpers

function addWebhook(
  env: Env,
  over: { url: string; enabled?: number; secretEnc?: string; id?: string } = {
    url: "https://127.0.0.1:9/hook",
  },
): void {
  insertWebhook(env.db, {
    id: over.id ?? "wh_1",
    accountId: "acc_primary",
    url: over.url,
    eventsJson: JSON.stringify(["message.sent"]),
    secretEnc:
      over.secretEnc ?? encryptWebhookSecret(env.db, env.config, SECRET),
    enabled: over.enabled ?? 1,
    createdAt: NOW,
  });
}

const PAYLOAD = JSON.stringify({
  type: "message.sent",
  at: NOW,
  data: { id: "msg_1" },
});

function addDelivery(
  env: Env,
  over: {
    id?: string;
    webhookId?: string;
    payloadJson?: string;
    attempts?: number;
    nextAttemptAt?: number;
    lastStatus?: string | null;
    status?: "pending" | "claimed" | "delivered" | "dead";
    leaseExpiresAt?: number | null;
  } = {},
): void {
  insertWebhookDelivery(env.db, {
    id: over.id ?? "del_1",
    webhookId: over.webhookId ?? "wh_1",
    eventType: "message.sent",
    payloadJson: over.payloadJson ?? PAYLOAD,
    attempts: over.attempts ?? 0,
    nextAttemptAt: over.nextAttemptAt ?? NOW,
    lastStatus: over.lastStatus ?? null,
    status: over.status ?? "pending",
    leaseExpiresAt: over.leaseExpiresAt ?? null,
    createdAt: NOW,
  });
}

async function drainAt(env: Env, t: number) {
  env.clock.set(t);
  return drainDueWebhooks(env.deps, t);
}

function expectedSignature(secret: string, t: string, body: string): string {
  return createHmac("sha256", secret).update(`${t}.${body}`).digest("hex");
}

describe("isBlockedAddress IPv4-mapped IPv6", () => {
  test("hex mapped forms classified by embedded IPv4", () => {
    expect(isBlockedAddress("::ffff:7f00:1")).toBe(true); // 127.0.0.1
    expect(isBlockedAddress("::FFFF:7F00:0001")).toBe(true); // case + leading zeros
    expect(isBlockedAddress("::ffff:a00:1")).toBe(true); // 10.0.0.1
    expect(isBlockedAddress("::ffff:808:808")).toBe(false); // 8.8.8.8
    expect(isBlockedAddress("::ffff:127.0.0.1")).toBe(true); // dotted still blocked
    expect(isBlockedAddress("::ffff:8.8.8.8")).toBe(false);
  });
});

describe("frozen wire signature vector", () => {
  test("wire.md test vector passes via exported signing helper", () => {
    const header = signWebhookPayload(
      "test-secret-0123456789abcdef0123456789ab",
      1735689600,
      '{"type":"message.sent","data":{"id":"msg_1"}}',
    );
    expect(header).toBe(
      "t=1735689600,v1=eb2cb597cb2cb7b554a79bd455804ec3caa0c8796c65c16827544e422324828c",
    );
  });
});

// ------------------------------------------------------------------- cases

describe("webhook delivery drain", () => {
  test("signature + headers + payload verbatim; stable delivery id across retry", async () => {
    const env = await setup();
    const port = await startReceiver();
    responder = (n) =>
      new Response(n === 1 ? "err" : "ok", { status: n === 1 ? 500 : 200 });
    addWebhook(env, { url: `http://127.0.0.1:${port}/hook?x=1` });
    addDelivery(env);

    const first = await drainAt(env, NOW);
    expect(first).toEqual({ claimed: 1, delivered: 0, retried: 1, dead: 0 });
    expect(recorded).toHaveLength(1);
    const hit1 = recorded[0]!;
    expect(hit1.body).toBe(PAYLOAD);
    expect(hit1.event).toBe("message.sent");
    expect(hit1.deliveryId).toBe("del_1");
    expect(hit1.contentType).toContain("application/json");
    expect(hit1.host).toBe(`127.0.0.1:${port}`);
    expect(hit1.timestamp).toBe(String(Math.floor(NOW / 1000)));
    const m1 = /^t=(\d+),v1=([0-9a-f]{64})$/.exec(hit1.signature ?? "");
    expect(m1).not.toBeNull();
    expect(m1![2]).toBe(expectedSignature(SECRET, m1![1]!, hit1.body));
    let row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("pending");
    expect(row?.attempts).toBe(1);
    expect(row?.lastStatus).toBe("500");
    expect(row?.leaseExpiresAt).toBeNull();

    const second = await drainAt(env, NOW + OFFSETS[1]!);
    expect(second).toEqual({ claimed: 1, delivered: 1, retried: 0, dead: 0 });
    expect(recorded).toHaveLength(2);
    const hit2 = recorded[1]!;
    expect(hit2.body).toBe(PAYLOAD);
    expect(hit2.deliveryId).toBe("del_1");
    expect(hit2.timestamp).toBe(String(Math.floor((NOW + OFFSETS[1]!) / 1000)));
    const m2 = /^t=(\d+),v1=([0-9a-f]{64})$/.exec(hit2.signature ?? "");
    expect(m2).not.toBeNull();
    expect(m2![2]).toBe(expectedSignature(SECRET, m2![1]!, hit2.body));
    row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("delivered");
    expect(row?.attempts).toBe(2);
    expect(row?.lastStatus).toBe("200");
    expect(row?.leaseExpiresAt).toBeNull();
  });

  test("500 retry offsets from created_at; dead after 10th POST", async () => {
    const env = await setup();
    await startReceiver();
    responder = () => new Response("err", { status: 500 });
    addWebhook(env, { url: `http://127.0.0.1:${server!.port}/hook` });
    addDelivery(env);

    const first = await drainAt(env, NOW);
    expect(first.retried).toBe(1);
    let row = getWebhookDelivery(env.db, "del_1");
    expect(row?.attempts).toBe(1);
    expect(row?.nextAttemptAt).toBe(NOW + OFFSETS[1]!);

    // Not due yet: a drain 1ms before the offset claims nothing.
    const early = await drainAt(env, NOW + OFFSETS[1]! - 1);
    expect(early.claimed).toBe(0);
    expect(recorded).toHaveLength(1);

    for (let attempt = 2; attempt <= 9; attempt++) {
      const res = await drainAt(env, NOW + OFFSETS[attempt - 1]!);
      expect(res.retried).toBe(1);
      row = getWebhookDelivery(env.db, "del_1");
      expect(row?.status).toBe("pending");
      expect(row?.attempts).toBe(attempt);
      expect(row?.lastStatus).toBe("500");
      expect(row?.nextAttemptAt).toBe(NOW + OFFSETS[attempt]!);
    }
    const last = await drainAt(env, NOW + OFFSETS[9]!);
    expect(last).toEqual({ claimed: 1, delivered: 0, retried: 0, dead: 1 });
    row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("dead");
    expect(row?.attempts).toBe(10);
    expect(row?.lastStatus).toBe("500");
    expect(recorded).toHaveLength(10);
  });

  test("400 -> dead after 4th POST", async () => {
    const env = await setup();
    await startReceiver();
    responder = () => new Response("bad", { status: 400 });
    addWebhook(env, { url: `http://127.0.0.1:${server!.port}/hook` });
    addDelivery(env);

    for (let attempt = 1; attempt <= 3; attempt++) {
      const res = await drainAt(env, NOW + OFFSETS[attempt - 1]!);
      expect(res.retried).toBe(1);
      const row = getWebhookDelivery(env.db, "del_1");
      expect(row?.status).toBe("pending");
      expect(row?.attempts).toBe(attempt);
      expect(row?.lastStatus).toBe("400");
      expect(row?.nextAttemptAt).toBe(NOW + OFFSETS[attempt]!);
    }
    const fourth = await drainAt(env, NOW + OFFSETS[3]!);
    expect(fourth.dead).toBe(1);
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("dead");
    expect(row?.attempts).toBe(4);
    expect(row?.lastStatus).toBe("400");
    expect(recorded).toHaveLength(4);
  });

  test("429 Retry-After: 120 floors next attempt; dead after 10", async () => {
    const env = await setup();
    await startReceiver();
    responder = () =>
      new Response("busy", { status: 429, headers: { "retry-after": "120" } });
    addWebhook(env, { url: `http://127.0.0.1:${server!.port}/hook` });
    addDelivery(env);

    const first = await drainAt(env, NOW);
    expect(first.retried).toBe(1);
    let row = getWebhookDelivery(env.db, "del_1");
    expect(row?.attempts).toBe(1);
    expect(row?.lastStatus).toBe("429");
    expect(row?.nextAttemptAt).toBeGreaterThanOrEqual(NOW + 120_000);
    expect(row?.nextAttemptAt).toBeLessThanOrEqual(NOW + 121_000);

    let guard = 0;
    while (row?.status === "pending" && guard < 20) {
      guard += 1;
      await drainAt(env, row.nextAttemptAt);
      row = getWebhookDelivery(env.db, "del_1");
    }
    expect(row?.status).toBe("dead");
    expect(row?.attempts).toBe(10);
    expect(row?.lastStatus).toBe("429");
    expect(recorded).toHaveLength(10);
  });

  test("429 Retry-After HTTP-date is honored", async () => {
    const env = await setup();
    await startReceiver();
    responder = () =>
      new Response("busy", {
        status: 429,
        headers: { "retry-after": new Date(NOW + 90_000).toUTCString() },
      });
    addWebhook(env, { url: `http://127.0.0.1:${server!.port}/hook` });
    addDelivery(env);

    await drainAt(env, NOW);
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("pending");
    expect(row?.attempts).toBe(1);
    expect(row?.nextAttemptAt).toBe(NOW + 90_000);
  });

  test("SSRF: loopback target dead ssrf_blocked with zero attempts (non-LAN)", async () => {
    const env = await setup({ lanMode: false });
    addWebhook(env, { url: "https://127.0.0.1:9/hook" });
    addDelivery(env);

    const res = await drainAt(env, NOW);
    expect(res).toEqual({ claimed: 1, delivered: 0, retried: 0, dead: 1 });
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("dead");
    expect(row?.lastStatus).toBe("ssrf_blocked");
    expect(row?.attempts).toBe(0);
    expect(row?.leaseExpiresAt).toBeNull();
  });

  test("disabled webhook: delivery retained pending untouched", async () => {
    const env = await setup();
    const port = await startReceiver();
    addWebhook(env, { url: `http://127.0.0.1:${port}/hook`, enabled: 0 });
    addDelivery(env);

    const res = await drainAt(env, NOW);
    expect(res.claimed).toBe(0);
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("pending");
    expect(row?.attempts).toBe(0);
    expect(row?.lastStatus).toBeNull();
    expect(row?.leaseExpiresAt).toBeNull();
    expect(recorded).toHaveLength(0);
  });

  test("expired claimed lease is reclaimed and redelivered; live lease untouched", async () => {
    const env = await setup();
    const port = await startReceiver();
    addWebhook(env, { url: `http://127.0.0.1:${port}/hook` });
    addDelivery(env, {
      status: "claimed",
      leaseExpiresAt: NOW - 1,
      nextAttemptAt: NOW - 60_000,
    });
    addDelivery(env, {
      id: "del_2",
      status: "claimed",
      leaseExpiresAt: NOW + 60_000,
      nextAttemptAt: NOW,
    });

    const res = await drainAt(env, NOW);
    expect(res).toEqual({ claimed: 1, delivered: 1, retried: 0, dead: 0 });
    expect(recorded).toHaveLength(1);
    expect(recorded[0]!.deliveryId).toBe("del_1");
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("delivered");
    expect(row?.attempts).toBe(1);
    const live = getWebhookDelivery(env.db, "del_2");
    expect(live?.status).toBe("claimed");
    expect(live?.attempts).toBe(0);
  });

  test("secret decrypt failure -> dead secret_error, no HTTP attempt", async () => {
    const env = await setup();
    const port = await startReceiver();
    addWebhook(env, {
      url: `http://127.0.0.1:${port}/hook`,
      secretEnc: "!!!not-valid-gcm!!!",
    });
    addDelivery(env);

    const res = await drainAt(env, NOW);
    expect(res.dead).toBe(1);
    const row = getWebhookDelivery(env.db, "del_1");
    expect(row?.status).toBe("dead");
    expect(row?.lastStatus).toBe("secret_error");
    expect(row?.attempts).toBe(0);
    expect(recorded).toHaveLength(0);
  });

  test("route: list deliveries shape excludes payload; cross-account 404", async () => {
    const env = await setup();
    const port = await startReceiver();
    const app: App = buildApp({
      version: "0.1.0-test",
      db: env.db,
      config: env.config,
      clock: env.clock,
    });
    const login = await app.fetch(
      new Request("http://test/v1/auth/login", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ password: ADMIN_PASSWORD }),
      }),
    );
    expect(login?.status).toBe(200);
    const cookie = (login?.headers.get("set-cookie") ?? "").split(";")[0] ?? "";

    addWebhook(env, { url: `http://127.0.0.1:${port}/hook` });
    addDelivery(env, {
      payloadJson: JSON.stringify({
        type: "message.received",
        at: NOW,
        data: { id: "msg_9", body: "should-not-appear" },
      }),
      attempts: 1,
      lastStatus: "500",
      nextAttemptAt: NOW + 30_000,
    });

    const list = await app.fetch(
      new Request("http://test/v1/webhooks/wh_1/deliveries", {
        headers: { cookie },
      }),
    );
    expect(list?.status).toBe(200);
    const text = await list!.text();
    expect(text).not.toContain("should-not-appear");
    expect(text).not.toContain("payload");
    const body = JSON.parse(text) as {
      items: Record<string, unknown>[];
    };
    expect(body.items).toHaveLength(1);
    const item = body.items[0]!;
    expect(Object.keys(item).sort()).toEqual([
      "attempts",
      "created_at",
      "event_type",
      "id",
      "last_status",
      "next_attempt_at",
      "status",
    ]);
    expect(item).toEqual({
      id: "del_1",
      event_type: "message.sent",
      attempts: 1,
      last_status: "500",
      status: "pending",
      next_attempt_at: NOW + 30_000,
      created_at: NOW,
    });

    // Cross-account: another account's key must not see wh_1 (404).
    insertAccount(env.db, { id: "acc_other", name: "Other", createdAt: NOW });
    const otherKey = createApiKey(
      env.db,
      "acc_other",
      { name: "other", scopes: ["webhooks:manage"] },
      env.clock,
    );
    const cross = await app.fetch(
      new Request("http://test/v1/webhooks/wh_1/deliveries", {
        headers: { authorization: `Bearer ${otherKey.plain}` },
      }),
    );
    expect(cross?.status).toBe(404);

    const missing = await app.fetch(
      new Request("http://test/v1/webhooks/wh_missing/deliveries", {
        headers: { cookie },
      }),
    );
    expect(missing?.status).toBe(404);

    const smsKey = createApiKey(
      env.db,
      "acc_primary",
      { name: "sms", scopes: ["sms:send"] },
      env.clock,
    );
    const forbidden = await app.fetch(
      new Request("http://test/v1/webhooks/wh_1/deliveries", {
        headers: { authorization: `Bearer ${smsKey.plain}` },
      }),
    );
    expect(forbidden?.status).toBe(403);
  });
});
