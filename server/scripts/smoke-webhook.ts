/**
 * Webhook delivery smoke (M5 Task 4): boots the app in-process over a real
 * socket (temp-file DB, LAN mode) with a real loopback receiver, then drives
 * the full lifecycle: login -> create pairing -> phone step1+SAS -> create
 * API key -> create webhook (known secret, message.sent) -> send -> claim
 * -> report radio_started/sent -> drain -> receiver holds a signed
 * message.sent POST and the server message is `sent`.
 *
 * The drain is invoked directly in a poll loop (the 30s tick wiring in
 * src/index.ts is covered by the compiled-binary boot smoke + unit tests;
 * this smoke proves the drain mechanics over real HTTP).
 *
 * Run: bun run scripts/smoke-webhook.ts   (also wired into ci.sh)
 * Exits non-zero on any failure; prints one log line per step.
 */
import { createHmac } from "node:crypto";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { buildApp } from "../src/app.ts";
import { closeDb, openDb, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import { systemClock } from "../src/lib/clock.ts";
import { loadConfig } from "../src/lib/config.ts";
import { configureLogger, getLogger } from "../src/lib/logger.ts";
import { bootstrapAccount, computeSasCode } from "../src/services/devices.ts";
import { drainDueWebhooks } from "../src/services/webhook-delivery.ts";
import {
  WS_BACKPRESSURE_LIMIT,
  WS_MAX_PAYLOAD_LENGTH,
} from "../src/routes/ws.ts";

const ADMIN_PASSWORD = "smoke-admin-password-1234";
const PHONE = "+14155552671";
const WEBHOOK_SECRET = "smoke-secret-0123456789abcdef";

configureLogger("info");
const log = getLogger(["relay", "smoke"]);

function step(name: string): void {
  log.info("smoke step ok", { step: name });
}

function assert(condition: boolean, what: string): void {
  if (!condition) {
    throw new Error(`smoke assertion failed: ${what}`);
  }
}

interface CallResult {
  status: number;
  body: Record<string, unknown>;
  setCookie: string | null;
}

interface RecordedHit {
  readonly headers: Record<string, string>;
  readonly body: string;
  readonly signatureValid: boolean;
}

function parseSignatureHeader(
  header: string | null,
): { t: string; v1: string } | null {
  if (header === null) {
    return null;
  }
  const match = /^t=(\d+),v1=([0-9a-f]{64})$/.exec(header);
  return match === null ? null : { t: match[1]!, v1: match[2]! };
}

/** Independent HMAC-SHA256 recomputation over `<t>.<rawBody>` (node:crypto). */
function expectedV1(secret: string, t: string, body: string): string {
  return createHmac("sha256", secret).update(`${t}.${body}`).digest("hex");
}

function signatureIsValid(header: string | null, body: string): boolean {
  const parsed = parseSignatureHeader(header);
  return (
    parsed !== null && parsed.v1 === expectedV1(WEBHOOK_SECRET, parsed.t, body)
  );
}

async function main(): Promise<void> {
  const hits: RecordedHit[] = [];
  let handle: DbHandle | undefined;
  let tmpDir: string | undefined;
  let receiver: ReturnType<typeof Bun.serve> | undefined;
  let apiServer: ReturnType<typeof Bun.serve> | undefined;
  try {
    // 1. Receiver on an ephemeral loopback port, recording every hit.
    receiver = Bun.serve({
      port: 0,
      hostname: "127.0.0.1",
      async fetch(req) {
        const body = await req.text();
        const headers: Record<string, string> = {};
        req.headers.forEach((value, key) => {
          headers[key] = value;
        });
        hits.push({
          headers,
          body,
          signatureValid: signatureIsValid(
            req.headers.get("x-relay-signature"),
            body,
          ),
        });
        return new Response("ok", { status: 200 });
      },
    });
    const receiverPort = receiver.port ?? 0;
    assert(receiverPort > 0, "receiver bound to an ephemeral port");
    step("receiver-start");

    // 2. Boot the app in-process on an ephemeral port (temp-file DB, LAN).
    tmpDir = mkdtempSync(join(tmpdir(), "relay-webhook-smoke-"));
    handle = openDb(join(tmpDir, "data.db"));
    runMigrations(handle);
    const config = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
    });
    await bootstrapAccount(handle.db, config);
    const app = buildApp({
      version: "smoke",
      db: handle.db,
      config,
      clock: systemClock,
    });
    apiServer = Bun.serve({
      port: 0,
      hostname: "127.0.0.1",
      fetch: (req, srv) => app.fetch(req, srv),
      websocket: {
        ...app.websocket,
        maxPayloadLength: WS_MAX_PAYLOAD_LENGTH,
        backpressureLimit: WS_BACKPRESSURE_LIMIT,
      },
    });
    const apiPort = apiServer.port ?? 0;
    assert(apiPort > 0, "api server bound to an ephemeral port");
    const base = `http://127.0.0.1:${apiPort}`;
    step("server-start");

    const call = async (
      method: string,
      path: string,
      opts: {
        body?: unknown;
        token?: string;
        cookie?: string;
        headers?: Record<string, string>;
      } = {},
    ): Promise<CallResult> => {
      const headers: Record<string, string> = {
        "x-forwarded-for": "127.0.0.1",
        ...(opts.headers ?? {}),
      };
      let body: string | undefined;
      if (opts.body !== undefined) {
        body = JSON.stringify(opts.body);
        headers["content-type"] = "application/json";
      }
      if (opts.token !== undefined) {
        headers["authorization"] = `Bearer ${opts.token}`;
      }
      if (opts.cookie !== undefined) {
        headers["cookie"] = opts.cookie;
      }
      const res = await fetch(`${base}${path}`, { method, headers, body });
      const parsed: unknown = await res.json().catch(() => null);
      return {
        status: res.status,
        body:
          typeof parsed === "object" && parsed !== null
            ? (parsed as Record<string, unknown>)
            : {},
        setCookie: res.headers.get("set-cookie"),
      };
    };

    const str = (body: Record<string, unknown>, key: string): string => {
      const v = body[key];
      if (typeof v !== "string" || v === "") {
        throw new Error(`smoke assertion failed: expected string field ${key}`);
      }
      return v;
    };

    // 3. Dashboard login -> session cookie.
    const login = await call("POST", "/v1/auth/login", {
      body: { password: ADMIN_PASSWORD },
    });
    assert(login.status === 200, "login 200");
    const cookie = (login.setCookie ?? "").split(";")[0] ?? "";
    assert(cookie.startsWith("relay_session="), "session cookie set");
    step("login");

    // 4. Create pairing (admin session).
    const pairing = await call("POST", "/v1/pairings", { body: {}, cookie });
    assert(pairing.status === 201, "create pairing 201");
    const pairingId = str(pairing.body, "pairing_id");
    const qrPayload = str(pairing.body, "qr_payload");
    const pairingSecret = new URL(qrPayload).searchParams.get("secret") ?? "";
    assert(pairingSecret !== "", "qr payload carries pairing secret");
    step("create-pairing");

    // 5. Fake phone completes step 1, then confirms the SAS code.
    const step1 = await call("POST", `/v1/pairings/${pairingId}/complete`, {
      body: {
        device_name: "Smoke Phone",
        model: "Pixel 8",
        android_version: "15",
        app_version: "0.1.0",
        sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
      },
      token: pairingSecret,
    });
    assert(step1.status === 200, "complete step1 200");
    assert(step1.body["sas_required"] === true, "sas_required true");
    step("complete-step1");

    const confirm = await call(
      "POST",
      `/v1/pairings/${pairingId}/sas-confirm`,
      {
        body: { code: computeSasCode(pairingSecret, pairingId) },
        token: pairingSecret,
      },
    );
    assert(confirm.status === 201, "sas-confirm 201");
    const credential = str(confirm.body, "credential");
    assert(credential.startsWith("rt_dev_"), "device credential minted");
    step("sas-confirm");

    // 6. Dashboard mints an API key for sending.
    const keyRes = await call("POST", "/v1/api-keys", {
      body: { name: "smoke", scopes: ["sms:send", "sms:read"] },
      cookie,
    });
    assert(keyRes.status === 201, "create api key 201");
    const apiKey = str(keyRes.body, "key");
    step("create-api-key");

    // 7. Create the webhook pointing at the receiver (LAN http allowed),
    //    with the known test secret so the receiver can verify per hit.
    const webhookRes = await call("POST", "/v1/webhooks", {
      body: {
        url: `http://127.0.0.1:${receiverPort}/hook`,
        events: ["message.sent"],
        secret: WEBHOOK_SECRET,
      },
      cookie,
    });
    assert(webhookRes.status === 201, "create webhook 201");
    const webhook = webhookRes.body["webhook"] as Record<string, unknown>;
    assert(str(webhook, "id") !== "", "webhook id returned");
    step("create-webhook");

    // 8. Send with Idempotency-Key smoke-wh-1.
    const sent = await call("POST", "/v1/messages", {
      body: { to: PHONE, body: "hello from the webhook smoke" },
      token: apiKey,
      headers: { "idempotency-key": "smoke-wh-1" },
    });
    assert(sent.status === 201, "send fresh 201");
    const sentMessage = sent.body["message"] as Record<string, unknown>;
    const messageId = str(sentMessage, "id");
    step("send");

    // 9. Fake phone claims due work (pull-is-truth).
    const claim = await call("POST", "/v1/device/messages/claim", {
      body: { max: 10 },
      token: credential,
    });
    assert(claim.status === 200, "claim 200");
    const claimed = claim.body["messages"] as Record<string, unknown>[];
    assert(
      claimed.some((m) => m["id"] === messageId),
      "claim returns the sent message",
    );
    step("claim");

    // 10. Reports: radio_started -> sent (enqueues message.sent).
    const report = async (event: string, parts: unknown): Promise<void> => {
      const res = await call(
        "POST",
        `/v1/device/messages/${messageId}/report`,
        {
          body: { event, parts, part_count: 1, at: Date.now() },
          token: credential,
        },
      );
      assert(res.status === 200, `report ${event} 200`);
    };
    await report("radio_started", []);
    step("report-radio-started");
    await report("sent", [{ index: 0, result: "ok" }]);
    step("report-sent");

    // 11. Drain poll (up to 35s) until the receiver holds the delivery.
    const deps = { db: handle.db, config, clock: systemClock };
    const deadline = Date.now() + 35_000;
    while (hits.length === 0 && Date.now() < deadline) {
      await drainDueWebhooks(deps, systemClock.now());
      if (hits.length > 0) {
        break;
      }
      await Bun.sleep(200);
    }
    assert(hits.length >= 1, "receiver got at least one webhook hit");
    step("drain-delivered");

    // 12. Assertions on the LAST hit.
    const last = hits[hits.length - 1]!;
    assert(last.signatureValid, "last hit signature valid at receive time");
    const signature = parseSignatureHeader(
      last.headers["x-relay-signature"] ?? null,
    );
    assert(signature !== null, "signature header shape t=...,v1=...");
    assert(
      signature!.v1 === expectedV1(WEBHOOK_SECRET, signature!.t, last.body),
      "last hit signature recomputes from known secret",
    );
    const tSec = Number(signature!.t);
    assert(
      Math.abs(Date.now() / 1000 - tSec) <= 60,
      "signature timestamp within 60s of now",
    );
    assert(
      last.headers["x-relay-timestamp"] === signature!.t,
      "timestamp header matches signature t",
    );
    const deliveryId = last.headers["x-relay-delivery-id"] ?? "";
    assert(deliveryId !== "", "delivery id nonempty");
    assert(
      hits.every(
        (h) => (h.headers["x-relay-delivery-id"] ?? "") === deliveryId,
      ),
      "delivery id stable across hits",
    );
    assert(
      last.headers["x-relay-event"] === "message.sent",
      "event header is message.sent",
    );
    const payload = JSON.parse(last.body) as {
      type?: string;
      data?: { state?: string; id?: string };
    };
    assert(payload.type === "message.sent", "payload type message.sent");
    assert(payload.data?.state === "sent", "payload data.state sent");
    assert(payload.data?.id === messageId, "payload data.id is the message");
    step("receiver-assertions");

    // 13. Server-side state agrees.
    const got = await call("GET", `/v1/messages/${messageId}`, {
      token: apiKey,
    });
    assert(got.status === 200, "get message 200");
    const finalMessage = got.body["message"] as Record<string, unknown>;
    assert(finalMessage["state"] === "sent", "server message state sent");
    step("get-sent");

    log.info("webhook smoke ok", { message_id: messageId });
  } finally {
    await apiServer?.stop(true);
    await receiver?.stop(true);
    if (handle !== undefined) {
      closeDb(handle);
    }
    if (tmpDir !== undefined) {
      rmSync(tmpDir, { recursive: true, force: true });
    }
  }
}

try {
  await main();
} catch (err) {
  log.error("webhook smoke failed", {
    error: err instanceof Error ? err.message : "unknown error",
  });
  process.exit(1);
}
