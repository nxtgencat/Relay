/**
 * Perf probe (M6 Task 4): measured numbers against docs/ARCHITECTURE.md
 * section 6 budgets. Manual/report tool only -- NOT wired into ci.sh
 * (budgets are targets; regressions are visible, not gate-blocking).
 *
 * Measures, all on this machine, all real runs (no estimates):
 *  (a) server cold start x5: spawn (compiled binary if present, else
 *      `bun run src/index.ts`) -> first /healthz 200, fresh temp DB per
 *      run, ports 18101..18105, killed with SIGTERM after.
 *  (b) API latency in-process via `app.fetch` (NO socket): /healthz,
 *      GET /v1/messages?limit=50 (admin session cookie), POST
 *      /v1/messages (scoped API key, unique Idempotency-Key, assert
 *      201), POST /v1/device/messages/claim (device credential) --
 *      n=200 each, p50/p95 reported. The claim loop consumes the due
 *      pending messages created by the send loop (asserted 1 per
 *      claim). The API-key limiter is overridden (100000/min, burst
 *      100000) and RELAY_SMS_PER_MINUTE=10000 so 429s / pacing
 *      allowances do not distort latency; this is labelled in the
 *      output JSON `notes`.
 *  (c) server->phone claim path at service level (sendMessage ->
 *      claimMessages, injected publish is a no-op: doorbell-less,
 *      no WS socket) n=100.
 *
 * Seed (before any measurement): bootstrapAccount + the HTTP pairing
 * flow from scripts/smoke-fake-phone.ts for device/API-key credentials;
 * volume rows are raw `repos.insertMessage` inserts (no events):
 * 800 delivered terminal aged now-1d with bodies intact (retention
 * scrub is cron-only and never fires here), 200 pending with future
 * scheduled_at. Total 1000 rows.
 *
 * Output: a single JSON object on stdout (hard numbers only, no
 * PASS/FAIL verdicts -- those live in docs/PERF.md).
 *
 * Run: bun server/scripts/perf-probe.ts [path-to-compiled-binary]
 */
import {
  closeSync,
  existsSync,
  mkdtempSync,
  openSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
} from "node:fs";
import { arch, cpus, platform, release, tmpdir, totalmem } from "node:os";
import { join } from "node:path";

import { buildApp } from "../src/app.ts";
import { closeDb, openDb } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import { insertMessage } from "../src/db/repos.ts";
import { systemClock } from "../src/lib/clock.ts";
import { loadConfig } from "../src/lib/config.ts";
import { configureLogger } from "../src/lib/logger.ts";
import { newId } from "../src/lib/ids.ts";
import {
  bootstrapAccount,
  computeSasCode,
  PRIMARY_ACCOUNT_ID,
} from "../src/services/devices.ts";
import {
  claimMessages,
  sendMessage,
  type MessageDeps,
} from "../src/services/messages.ts";

const ADMIN_PASSWORD = "perf-probe-password-1";
const PHONE = "+14155552671";
const SERVER_ROOT = join(import.meta.dir, "..");
const REPO_ROOT = join(SERVER_ROOT, "..");
const N_API = 200;
const N_CLAIM_PATH = 100;
const N_COLD = 5;

// Logger to stderr at error level only: stdout carries the JSON result.
configureLogger("error");

// --------------------------------------------------------------------- stats

function percentile(samples: readonly number[], p: number): number {
  if (samples.length === 0) {
    return 0;
  }
  const sorted = [...samples].sort((a, b) => a - b);
  const idx = Math.min(
    sorted.length - 1,
    Math.max(0, Math.ceil((p / 100) * sorted.length) - 1),
  );
  return sorted[idx] ?? 0;
}

function round3(v: number): number {
  return Math.round(v * 1000) / 1000;
}

function summarize(samples: readonly number[]): {
  p50: number;
  p95: number;
  n: number;
} {
  return {
    p50: round3(percentile(samples, 50)),
    p95: round3(percentile(samples, 95)),
    n: samples.length,
  };
}

// ---------------------------------------------------------------- cold start

interface ColdResult {
  readonly ms: number[];
  readonly source: string;
}

async function coldOnce(
  cmd: readonly string[],
  port: number,
  idx: number,
): Promise<number> {
  const dir = mkdtempSync(join(tmpdir(), `relay-perf-cold-${idx}-`));
  const logFd = openSync(join(dir, "boot.log"), "w");
  let proc: ReturnType<typeof Bun.spawn> | undefined;
  try {
    const t0 = performance.now();
    proc = Bun.spawn([...cmd], {
      cwd: SERVER_ROOT,
      env: {
        PATH: process.env["PATH"] ?? "",
        HOME: process.env["HOME"] ?? "",
        PORT: String(port),
        HOST: "127.0.0.1",
        RELAY_DB: join(dir, "data.db"),
        RELAY_LAN_MODE: "true",
        RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
      },
      stdout: logFd,
      stderr: logFd,
    });
    const deadline = t0 + 15_000;
    for (;;) {
      if (proc.exitCode !== null) {
        const log = readFileSync(join(dir, "boot.log"), "utf8");
        throw new Error(
          `cold start ${idx}: server exited (${proc.exitCode}) before /healthz:\n${log}`,
        );
      }
      try {
        const res = await fetch(`http://127.0.0.1:${port}/healthz`);
        await res.text();
        if (res.status === 200) {
          return performance.now() - t0;
        }
      } catch {
        // Not listening yet; keep polling.
      }
      if (performance.now() > deadline) {
        throw new Error(`cold start ${idx}: no /healthz 200 within 15s`);
      }
      await Bun.sleep(10);
    }
  } finally {
    if (proc !== undefined && proc.exitCode === null) {
      proc.kill("SIGTERM");
      await proc.exited.catch(() => undefined);
    }
    closeSync(logFd);
    rmSync(dir, { recursive: true, force: true });
  }
}

async function measureColdStart(): Promise<ColdResult> {
  const argBinary = Bun.argv[2];
  const distBinary = join(REPO_ROOT, "dist", "relay-server-bun-linux-x64");
  const serverDistBinary = join(
    SERVER_ROOT,
    "dist",
    "relay-server-bun-linux-x64",
  );
  let cmd: readonly string[];
  let source: string;
  if (argBinary !== undefined && argBinary !== "") {
    cmd = [argBinary];
    source = `argv binary: ${argBinary}`;
  } else if (existsSync(distBinary)) {
    cmd = [distBinary];
    source = "compiled binary: dist/relay-server-bun-linux-x64";
  } else if (existsSync(serverDistBinary)) {
    cmd = [serverDistBinary];
    source = "compiled binary: server/dist/relay-server-bun-linux-x64";
  } else {
    const bunBin = Bun.which("bun") ?? process.execPath;
    cmd = [bunBin, join(SERVER_ROOT, "src/index.ts")];
    source = "fallback: bun server/src/index.ts (no dist binary present)";
  }
  const ms: number[] = [];
  for (let i = 0; i < N_COLD; i++) {
    ms.push(round3(await coldOnce(cmd, 18101 + i, i)));
  }
  return { ms, source };
}

// --------------------------------------------------------------------- sizes

function gatherSizes(): { path: string; size_bytes: number }[] {
  const out: { path: string; size_bytes: number }[] = [];
  for (const [root, prefix] of [
    [REPO_ROOT, "dist"],
    [SERVER_ROOT, "server/dist"],
  ] as const) {
    const distDir = join(root, "dist");
    if (!existsSync(distDir)) {
      continue;
    }
    for (const name of readdirSync(distDir).sort()) {
      if (name.startsWith("relay-server-") && !name.endsWith(".map")) {
        out.push({
          path: `${prefix}/${name}`,
          size_bytes: statSync(join(distDir, name)).size,
        });
      }
    }
  }
  for (const flavor of ["direct", "fdroid"]) {
    for (const variant of ["debug", "release"]) {
      const dir = join(
        REPO_ROOT,
        "android",
        "app",
        "build",
        "outputs",
        "apk",
        flavor,
        variant,
      );
      if (!existsSync(dir)) {
        continue;
      }
      for (const name of readdirSync(dir).sort()) {
        if (name.endsWith(".apk")) {
          out.push({
            path: `android/app/build/outputs/apk/${flavor}/${variant}/${name}`,
            size_bytes: statSync(join(dir, name)).size,
          });
        }
      }
    }
  }
  return out;
}

// ------------------------------------------------------------ in-process API

interface CallResult {
  status: number;
  body: Record<string, unknown>;
  setCookie: string | null;
}

function assert(condition: boolean, what: string): void {
  if (!condition) {
    throw new Error(`perf probe assertion failed: ${what}`);
  }
}

async function measureApiAndClaimPath(): Promise<{
  api: {
    healthz: ReturnType<typeof summarize>;
    list: ReturnType<typeof summarize>;
    send: ReturnType<typeof summarize>;
    claim: ReturnType<typeof summarize>;
  };
  claimPath: ReturnType<typeof summarize>;
}> {
  const handle = openDb(":memory:");
  try {
    runMigrations(handle);
    const config = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
      // Labelled override: pacing must not starve the claim loops.
      RELAY_SMS_PER_MINUTE: "10000",
    });
    await bootstrapAccount(handle.db, config);
    const { accountId } = { accountId: PRIMARY_ACCOUNT_ID };

    // Seed 1000 rows via raw repo inserts (no message_events rows):
    // 800 delivered terminal aged 1 day (bodies intact; retention
    // scrub is a cron job and never runs here), 200 pending future.
    const now = Date.now();
    const DAY = 86_400_000;
    handle.db.transaction((tx) => {
      for (let i = 0; i < 800; i++) {
        const created = now - DAY - i * 1000;
        insertMessage(tx, {
          id: newId(),
          accountId,
          deviceId: null,
          direction: "out",
          toAddr: PHONE,
          fromAddr: null,
          body: "perf probe seeded delivered body",
          bodyHash: null,
          subscriptionRef: null,
          state: "delivered",
          clientRef: null,
          scheduledAt: created,
          expiresAt: created + 3_600_000,
          attempts: 1,
          claimedBy: null,
          claimedAt: null,
          leaseExpiresAt: null,
          partsJson: null,
          sentAt: created + 1000,
          deliveredAt: created + 2000,
          errorCode: null,
          receivedAt: null,
          createdAt: created,
          updatedAt: created,
        });
      }
      for (let i = 0; i < 200; i++) {
        const created = now - i * 1000;
        insertMessage(tx, {
          id: newId(),
          accountId,
          deviceId: null,
          direction: "out",
          toAddr: PHONE,
          fromAddr: null,
          body: "perf probe seeded future pending body",
          bodyHash: null,
          subscriptionRef: null,
          state: "pending",
          clientRef: null,
          scheduledAt: now + 3_600_000,
          expiresAt: now + 7_200_000,
          attempts: 0,
          claimedBy: null,
          claimedAt: null,
          leaseExpiresAt: null,
          partsJson: null,
          sentAt: null,
          deliveredAt: null,
          errorCode: null,
          receivedAt: null,
          createdAt: created,
          updatedAt: created,
        });
      }
    });

    const app = buildApp({
      version: "perf-probe",
      db: handle.db,
      config,
      clock: systemClock,
      publish: () => {},
      // Labelled override: production bucket (600/min, burst 60) would
      // 429 the send loop and measure the limiter, not the handler.
      apiRateLimit: { perMinute: 100_000, burst: 100_000 },
    });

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
        new Request(`http://perf${path}`, { method, headers, body }),
      );
      if (res === undefined) {
        throw new Error(`unexpected ws upgrade for ${method} ${path}`);
      }
      const text = await res.text();
      let parsed: unknown;
      try {
        parsed = JSON.parse(text) as unknown;
      } catch {
        parsed = null;
      }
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
        throw new Error(`perf probe assertion failed: expected string ${key}`);
      }
      return v;
    };

    // Setup (mirrors scripts/smoke-fake-phone.ts): session login,
    // pairing flow for a device credential + device id, scoped API key.
    const login = await call("POST", "/v1/auth/login", {
      body: { password: ADMIN_PASSWORD },
    });
    assert(login.status === 200, "login 200");
    const cookie = (login.setCookie ?? "").split(";")[0] ?? "";
    assert(cookie.startsWith("relay_session="), "session cookie set");

    const pairing = await call("POST", "/v1/pairings", { body: {}, cookie });
    assert(pairing.status === 201, "create pairing 201");
    const pairingId = str(pairing.body, "pairing_id");
    const secret =
      new URL(str(pairing.body, "qr_payload")).searchParams.get("secret") ?? "";
    assert(secret !== "", "qr payload carries pairing secret");

    const step1 = await call("POST", `/v1/pairings/${pairingId}/complete`, {
      body: {
        device_name: "Perf Probe Phone",
        model: "Pixel 8",
        android_version: "15",
        app_version: "0.1.0",
        sims: [{ slot: 0, sub_id: 101, carrier: "Example Mobile" }],
      },
      token: secret,
    });
    assert(step1.status === 200, "complete step1 200");

    const confirm = await call(
      "POST",
      `/v1/pairings/${pairingId}/sas-confirm`,
      { body: { code: computeSasCode(secret, pairingId) }, token: secret },
    );
    assert(confirm.status === 201, "sas-confirm 201");
    const deviceId = str(confirm.body, "device_id");
    const credential = str(confirm.body, "credential");

    const keyRes = await call("POST", "/v1/api-keys", {
      body: { name: "perf-probe", scopes: ["sms:send", "sms:read"] },
      cookie,
    });
    assert(keyRes.status === 201, "create api key 201");
    const apiKey = str(keyRes.body, "key");

    const loop = async (
      n: number,
      fn: (i: number) => Promise<void>,
    ): Promise<number[]> => {
      const samples: number[] = [];
      for (let i = 0; i < n; i++) {
        const t0 = performance.now();
        await fn(i);
        samples.push(performance.now() - t0);
      }
      return samples;
    };

    const healthz = await loop(N_API, async () => {
      const res = await call("GET", "/healthz");
      assert(res.status === 200, "healthz 200");
    });

    const list = await loop(N_API, async () => {
      const res = await call("GET", "/v1/messages?limit=50", { cookie });
      assert(res.status === 200, "list 200");
      const items = res.body["items"] as unknown[];
      assert(Array.isArray(items) && items.length === 50, "list page 50");
    });

    // Send loop creates exactly the due pending pool the claim loop
    // then consumes (seeded pending rows are future-scheduled).
    const send = await loop(N_API, async (i) => {
      const res = await call("POST", "/v1/messages", {
        body: { to: PHONE, body: "perf probe send" },
        token: apiKey,
        headers: { "idempotency-key": `perf-probe-send-${i}` },
      });
      assert(res.status === 201, `send ${i} 201 (got ${res.status})`);
    });

    const claim = await loop(N_API, async (i) => {
      const res = await call("POST", "/v1/device/messages/claim", {
        body: { max: 1 },
        token: credential,
      });
      assert(res.status === 200, `claim ${i} 200`);
      const messages = res.body["messages"] as unknown[];
      assert(
        Array.isArray(messages) && messages.length === 1,
        `claim ${i} returns the 1 sent message (got ${messages?.length})`,
      );
    });

    // Service-level claim path: doorbell-less (publish is a no-op),
    // no WS socket. Each sample = sendMessage + claimMessages.
    const svcDeps: MessageDeps = {
      db: handle.db,
      clock: systemClock,
      config,
      publish: () => {},
    };
    const claimPath = await loop(N_CLAIM_PATH, async (i) => {
      const sent = sendMessage(
        svcDeps,
        { accountId },
        { to: PHONE, body: `perf probe claim path ${i}` },
        `perf-probe-claimpath-${i}`,
      );
      const claimed = claimMessages(svcDeps, { accountId, deviceId }, 10);
      assert(
        claimed.messages.some((m) => m.id === sent.message.id),
        `claim_path ${i} claimed its own message`,
      );
    });

    return {
      api: {
        healthz: summarize(healthz),
        list: summarize(list),
        send: summarize(send),
        claim: summarize(claim),
      },
      claimPath: summarize(claimPath),
    };
  } finally {
    closeDb(handle);
  }
}

// ----------------------------------------------------------------------- main

const cold = await measureColdStart();
const { api, claimPath } = await measureApiAndClaimPath();

const result = {
  measured_at: new Date().toISOString(),
  host: {
    cpus: cpus().length,
    cpu_model: cpus()[0]?.model ?? "unknown",
    mem: totalmem(),
    os: `${platform()} ${arch()} kernel ${release()}`,
  },
  bun: Bun.version,
  cold_start_ms: cold.ms,
  cold_start_median_ms: round3(percentile(cold.ms, 50)),
  cold_start_source: cold.source,
  api,
  claim_path: claimPath,
  sizes: gatherSizes(),
  seed: {
    delivered_terminal_aged_1d_bodies_intact: 800,
    pending_future_scheduled: 200,
    total_before_measurements: 1000,
    method:
      "bootstrapAccount + HTTP pairing flow for device/api-key; volume rows via repos.insertMessage raw inserts (no message_events)",
  },
  notes: [
    "cold start: spawn -> first /healthz 200 over real socket, poll every 10ms, fresh temp DB per run, ports 18101..18105, SIGTERM after; source=" +
      cold.source,
    "api: in-process app.fetch, no socket (healthz/list/send/claim over real HTTP handlers + services on :memory: migrated DB)",
    "api overrides: apiKeyLimiter 100000/min burst 100000 (buildApp test seam) and RELAY_SMS_PER_MINUTE=10000, so 429/pacing do not distort latency",
    "api claim loop consumes the 200 due pending messages created by the send loop (asserted exactly 1 claimed per iteration)",
    "claim_path: service-level doorbell-less claim path (sendMessage->claimMessages, publish no-op, no WS socket)",
  ],
};

console.log(JSON.stringify(result, null, 2));
