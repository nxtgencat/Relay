import { describe, expect, test } from "bun:test";

import { buildApp } from "../src/app.ts";
import { loadConfig } from "../src/lib/config.ts";

describe("GET /healthz", () => {
  test("returns 200 {status:'ok', version}", async () => {
    const app = buildApp({ version: "0.1.0-test" });
    const res = await app.fetch(new Request("http://test/healthz"));
    expect(res?.status).toBe(200);
    const body: unknown = await res?.json();
    expect(body).toEqual({ status: "ok", version: "0.1.0-test" });
  });

  test("unknown route returns 404 error envelope, never 500", async () => {
    const app = buildApp({ version: "0.1.0-test" });
    const res = await app.fetch(new Request("http://test/nope"));
    expect(res?.status).toBe(404);
    const body: unknown = await res?.json();
    expect(body).toEqual({
      error: { code: "not_found", message: "route not found" },
    });
  });
});

describe("loadConfig", () => {
  test("missing RELAY_ADMIN_PASSWORD (non-LAN) throws naming the variable", () => {
    expect(() => loadConfig({})).toThrow(/RELAY_ADMIN_PASSWORD/);
  });

  test("short RELAY_ADMIN_PASSWORD throws naming the variable", () => {
    expect(() => loadConfig({ RELAY_ADMIN_PASSWORD: "short" })).toThrow(
      /RELAY_ADMIN_PASSWORD/,
    );
  });

  test("LAN mode allows missing admin password and applies defaults", () => {
    const cfg = loadConfig({ RELAY_LAN_MODE: "true" });
    expect(cfg.lanMode).toBe(true);
    expect(cfg.port).toBe(8080);
    expect(cfg.host).toBe("0.0.0.0");
    expect(cfg.dbPath).toBe("./data.db");
    expect(cfg.retentionDays).toBe(30);
    expect(cfg.messageTtlSeconds).toBe(3600);
    expect(cfg.maxSendAttempts).toBe(3);
    expect(cfg.webhookTimeoutMs).toBe(10000);
    expect(cfg.logLevel).toBe("info");
    expect(cfg.smsPerMinuteDefault).toBe(30);
    expect(cfg.apiRateLimitPerMinute).toBe(600);
    expect(cfg.apiRateLimitBurst).toBe(60);
  });

  test("valid env overrides are parsed to typed values", () => {
    const cfg = loadConfig({
      RELAY_ADMIN_PASSWORD: "correct horse battery staple",
      PORT: "9090",
      RELAY_LOG_LEVEL: "debug",
      RELAY_MSG_TTL: "7200",
    });
    expect(cfg.port).toBe(9090);
    expect(cfg.logLevel).toBe("debug");
    expect(cfg.messageTtlSeconds).toBe(7200);
    expect(cfg.adminPassword).toBe("correct horse battery staple");
  });
});
