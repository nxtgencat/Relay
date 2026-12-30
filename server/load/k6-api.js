/**
 * k6 load script for a running Relay server (M6 Task 4, operator tool).
 * NOT part of any CI gate. Run against a throwaway instance, e.g.:
 *
 *   PORT=18080 HOST=127.0.0.1 RELAY_LAN_MODE=true \
 *     RELAY_ADMIN_PASSWORD=loadtest-password-1 RELAY_DB=/tmp/relay-load.db \
 *     ./dist/relay-server-bun-linux-x64 &
 *   BASE_URL=http://127.0.0.1:18080 \
 *     RELAY_ADMIN_PASSWORD=loadtest-password-1 \
 *     k6 run server/load/k6-api.js
 *
 * Env: BASE_URL (default http://127.0.0.1:8080),
 *      RELAY_ADMIN_PASSWORD (default "loadtest-password-1", must match
 *      the server's dashboard password).
 *
 * Scenarios:
 *  - healthz: constant 10 VUs for 30s hitting GET /healthz.
 *  - send_claim: ramping VUs (staged) running a send -> claim cycle
 *    with a fresh Idempotency-Key per iteration.
 *
 * setup() logs in with the admin password, creates a pairing and
 * completes it (step1 + SAS confirm computed with k6 crypto, same
 * derivation as the phone), and mints a scoped API key -- the same
 * credentials the fake-phone smoke uses, over real HTTP.
 */
/* global __ENV, __VU, __ITER */
import crypto from "k6/crypto";
import http from "k6/http";
import { check, fail } from "k6";

const BASE_URL = (__ENV.BASE_URL || "http://127.0.0.1:8080").replace(/\/$/, "");
const ADMIN_PASSWORD = __ENV.RELAY_ADMIN_PASSWORD || "loadtest-password-1";
const PHONE = "+14155552671";

export const options = {
  scenarios: {
    healthz: {
      executor: "constant-vus",
      vus: 10,
      duration: "30s",
      exec: "healthz",
    },
    send_claim: {
      executor: "ramping-vus",
      startVUs: 0,
      stages: [
        { duration: "10s", target: 2 },
        { duration: "20s", target: 5 },
        { duration: "10s", target: 0 },
      ],
      exec: "sendClaim",
    },
  },
  thresholds: {
    http_req_failed: ["rate<0.01"],
    http_req_duration: ["p(95)<1000"],
  },
};

function jsonBody(res, what) {
  if (res.status < 200 || res.status >= 300) {
    fail(`${what}: HTTP ${res.status}: ${res.body}`);
  }
  return res.json();
}

function sessionCookie(res) {
  const setCookie =
    res.headers["Set-Cookie"] || res.headers["set-cookie"] || "";
  const match = /relay_session=[^;]+/.exec(setCookie);
  if (!match) {
    fail(`login: no relay_session cookie in Set-Cookie: ${setCookie}`);
  }
  return match[0];
}

function computeSasCode(secret, pairingId) {
  // u32be(HMAC-SHA256(key=secret, "relay-sas-v1|<pairing_id>")[0..4]) % 1e6
  const digest = crypto.hmac(
    "sha256",
    secret,
    `relay-sas-v1|${pairingId}`,
    "arraybuffer",
  );
  const code = new DataView(digest).getUint32(0, false) % 1_000_000;
  return String(code).padStart(6, "0");
}

export function setup() {
  const jsonHeaders = { "Content-Type": "application/json" };

  const loginRes = http.post(
    `${BASE_URL}/v1/auth/login`,
    JSON.stringify({ password: ADMIN_PASSWORD }),
    { headers: jsonHeaders },
  );
  jsonBody(loginRes, "login");
  const cookie = sessionCookie(loginRes);
  const authHeaders = { ...jsonHeaders, Cookie: cookie };

  const pairingRes = http.post(`${BASE_URL}/v1/pairings`, "{}", {
    headers: authHeaders,
  });
  const pairing = jsonBody(pairingRes, "create pairing");
  const pairingId = pairing.pairing_id;
  const secret = /[?&]secret=([^&]+)/.exec(pairing.qr_payload)[1];

  const step1Res = http.post(
    `${BASE_URL}/v1/pairings/${pairingId}/complete`,
    JSON.stringify({
      device_name: "k6 load phone",
      model: "Pixel 8",
      android_version: "15",
      app_version: "0.1.0",
      sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
    }),
    { headers: { ...jsonHeaders, Authorization: `Bearer ${secret}` } },
  );
  jsonBody(step1Res, "pairing complete step1");

  const confirmRes = http.post(
    `${BASE_URL}/v1/pairings/${pairingId}/sas-confirm`,
    JSON.stringify({ code: computeSasCode(secret, pairingId) }),
    { headers: { ...jsonHeaders, Authorization: `Bearer ${secret}` } },
  );
  const confirm = jsonBody(confirmRes, "sas-confirm");

  const keyRes = http.post(
    `${BASE_URL}/v1/api-keys`,
    JSON.stringify({ name: "k6-load", scopes: ["sms:send", "sms:read"] }),
    { headers: authHeaders },
  );
  const keyBody = jsonBody(keyRes, "create api key");

  return { apiKey: keyBody.key, deviceCredential: confirm.credential };
}

export function healthz() {
  const res = http.get(`${BASE_URL}/healthz`);
  check(res, { "healthz 200": (r) => r.status === 200 });
}

export function sendClaim(data) {
  const idemKey = `k6-load-${__VU}-${__ITER}-${Date.now()}`;
  const sendRes = http.post(
    `${BASE_URL}/v1/messages`,
    JSON.stringify({ to: PHONE, body: "k6 load message" }),
    {
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${data.apiKey}`,
        "Idempotency-Key": idemKey,
      },
    },
  );
  const sent = check(sendRes, { "send 201": (r) => r.status === 201 });
  if (!sent) {
    return;
  }
  const messageId = sendRes.json().message.id;

  const claimRes = http.post(
    `${BASE_URL}/v1/device/messages/claim`,
    JSON.stringify({ max: 10 }),
    {
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${data.deviceCredential}`,
      },
    },
  );
  check(claimRes, {
    "claim 200": (r) => r.status === 200,
    "claim returns sent message": (r) =>
      r.json().messages.some((m) => m.id === messageId),
  });
}
