/**
 * Fake-phone smoke (plan Task 6): boots the app in-process over an
 * in-memory DB and drives the full REST lifecycle a real phone would:
 * dashboard login -> create pairing -> complete step1 + SAS confirm ->
 * create API key -> send with Idempotency-Key (twice: fresh + replay) ->
 * fake claim -> report radio_started/sent/delivered -> GET shows
 * delivered. No live socket (WS-less by design; doorbell = REST pull).
 *
 * Run: bun run scripts/smoke-fake-phone.ts   (also wired into ci.sh)
 * Exits 0 on success; prints one log line per step (never secrets/bodies).
 */
import { buildApp } from "../src/app.ts";
import { closeDb, openDb } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import { configureLogger, getLogger } from "../src/lib/logger.ts";
import { loadConfig } from "../src/lib/config.ts";
import { bootstrapAccount, computeSasCode } from "../src/services/devices.ts";

const ADMIN_PASSWORD = "smoke-admin-password-1234";
const PHONE = "+14155552671";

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

async function main(): Promise<void> {
  const handle = openDb(":memory:");
  try {
    runMigrations(handle);
    const config = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
    });
    await bootstrapAccount(handle.db, config);
    const app = buildApp({ version: "smoke", db: handle.db, config });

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
      const res = await app.fetch(
        new Request(`http://smoke${path}`, { method, headers, body }),
      );
      if (res === undefined) {
        throw new Error(`unexpected ws upgrade for ${method} ${path}`);
      }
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

    // 1. Dashboard login -> session cookie.
    const login = await call("POST", "/v1/auth/login", {
      body: { password: ADMIN_PASSWORD },
    });
    assert(login.status === 200, "login 200");
    const cookie = (login.setCookie ?? "").split(";")[0] ?? "";
    assert(cookie.startsWith("relay_session="), "session cookie set");
    step("login");

    // 2. Create pairing (admin session).
    const pairing = await call("POST", "/v1/pairings", { body: {}, cookie });
    assert(pairing.status === 201, "create pairing 201");
    const pairingId = str(pairing.body, "pairing_id");
    const qrPayload = str(pairing.body, "qr_payload");
    const secret = new URL(qrPayload).searchParams.get("secret") ?? "";
    assert(secret !== "", "qr payload carries pairing secret");
    step("create-pairing");

    // 3. Phone completes step 1 with the pairing secret.
    const step1 = await call("POST", `/v1/pairings/${pairingId}/complete`, {
      body: {
        device_name: "Smoke Phone",
        model: "Pixel 8",
        android_version: "15",
        app_version: "0.1.0",
        sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
      },
      token: secret,
    });
    assert(step1.status === 200, "complete step1 200");
    assert(step1.body["sas_required"] === true, "sas_required true");
    step("complete-step1");

    // 4. Phone confirms the SAS code it computes from the QR secret.
    const confirm = await call(
      "POST",
      `/v1/pairings/${pairingId}/sas-confirm`,
      { body: { code: computeSasCode(secret, pairingId) }, token: secret },
    );
    assert(confirm.status === 201, "sas-confirm 201");
    const deviceId = str(confirm.body, "device_id");
    const credential = str(confirm.body, "credential");
    assert(credential.startsWith("rt_dev_"), "device credential minted");
    step("sas-confirm");

    // 5. Dashboard mints an API key for sending.
    const keyRes = await call("POST", "/v1/api-keys", {
      body: { name: "smoke", scopes: ["sms:send", "sms:read"] },
      cookie,
    });
    assert(keyRes.status === 201, "create api key 201");
    const apiKey = str(keyRes.body, "key");
    step("create-api-key");

    // 6. Send with Idempotency-Key; replay is a byte-identical 200.
    const sendOpts = {
      body: { to: PHONE, body: "hello from the fake phone smoke" },
      token: apiKey,
      headers: { "idempotency-key": "smoke-send-0001" },
    };
    const sent = await call("POST", "/v1/messages", sendOpts);
    assert(sent.status === 201, "send fresh 201");
    const sentMessage = sent.body["message"] as Record<string, unknown>;
    const messageId = str(sentMessage, "id");
    const replay = await call("POST", "/v1/messages", sendOpts);
    assert(replay.status === 200, "send replay 200");
    assert(
      str(replay.body["message"] as Record<string, unknown>, "id") ===
        messageId,
      "replay returns same message",
    );
    step("send+replay");

    // 7. Fake phone claims due work (pull-is-truth).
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

    // 8. Reports: radio_started -> sent -> delivered.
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
    await report("delivered", [{ index: 0, result: "ok" }]);
    step("report-delivered");

    // 9. GET shows the terminal delivered state (device <id> assigned).
    const got = await call("GET", `/v1/messages/${messageId}`, {
      token: apiKey,
    });
    assert(got.status === 200, "get message 200");
    const finalMessage = got.body["message"] as Record<string, unknown>;
    assert(finalMessage["state"] === "delivered", "message delivered");
    assert(
      finalMessage["device_id"] === deviceId,
      "device_id assigned at radio start",
    );
    step("get-delivered");

    log.info("smoke complete", { device_id: deviceId });
  } finally {
    closeDb(handle);
  }
}

await main();
