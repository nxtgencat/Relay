import { afterEach, describe, expect, test } from "bun:test";

import { buildApp, type App } from "../src/app.ts";
import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { bootstrapAccount } from "../src/services/devices.ts";

const NOW = 1_735_689_600_000;
const ADMIN_PASSWORD = "correct horse battery staple";

let handle: DbHandle | undefined;

interface Env {
  readonly app: App;
  readonly db: Db;
  readonly clock: FakeClock;
  readonly config: Config;
}

async function setup(): Promise<Env> {
  handle = openDb(":memory:");
  runMigrations(handle);
  const clock = new FakeClock(NOW);
  const config = loadConfig({
    RELAY_ADMIN_PASSWORD: ADMIN_PASSWORD,
    RELAY_LAN_MODE: "true",
  });
  await bootstrapAccount(handle.db, config, clock);
  const app = buildApp({ version: "0.1.0-test", db: handle.db, config, clock });
  return { app, db: handle.db, clock, config };
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

interface CallOpts {
  readonly body?: unknown;
  readonly headers?: Record<string, string>;
  readonly cookie?: string;
}

async function call(
  env: Env,
  method: string,
  path: string,
  opts: CallOpts = {},
): Promise<Response> {
  const headers: Record<string, string> = { ...(opts.headers ?? {}) };
  let body: string | undefined;
  if (opts.body !== undefined) {
    body = JSON.stringify(opts.body);
    headers["content-type"] = "application/json";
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

async function loginCookie(env: Env): Promise<string> {
  const res = await call(env, "POST", "/v1/auth/login", {
    body: { password: ADMIN_PASSWORD },
  });
  expect(res.status).toBe(200);
  const pair = (res.headers.get("set-cookie") ?? "").split(";")[0] ?? "";
  expect(pair.startsWith("relay_session=")).toBe(true);
  return pair;
}

describe("dashboard assets", () => {
  test("GET / serves Relay html with dashboard CSP, no-cache", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/");
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type") ?? "").toContain("text/html");
    expect(res.headers.get("cache-control") ?? "").toContain("no-cache");
    const csp = res.headers.get("content-security-policy") ?? "";
    expect(csp).toContain("default-src 'self'");
    expect(csp).toContain("script-src 'self'");
    expect(csp).toContain("style-src 'self'");
    expect(csp).toContain("connect-src 'self' ws: wss:");
    const html = await res.text();
    expect(html).toContain("Relay");
    expect(html).toContain("/assets/app.js");
    expect(html).toContain("/assets/style.css");
  });

  test("GET /login serves same dashboard html", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/login");
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type") ?? "").toContain("text/html");
    expect(res.headers.get("content-security-policy") ?? "").toContain(
      "default-src 'self'",
    );
    expect(await res.text()).toContain("Relay");
  });

  test("GET /assets/app.js is javascript containing the login call", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/assets/app.js");
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type") ?? "").toContain("javascript");
    expect(res.headers.get("cache-control") ?? "").toContain("no-cache");
    const js = await res.text();
    expect(js).toContain("/v1/auth/login");
    expect(js.length).toBeLessThan(100_000);
  });

  test("GET /assets/style.css is css", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/assets/style.css");
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type") ?? "").toContain("text/css");
    expect((await res.text()).length).toBeGreaterThan(0);
  });

  test("GET /assets traversal attempts -> 404 (route table only, no static serving by path)", async () => {
    const env = await setup();
    const encoded = await call(env, "GET", "/assets/%2e%2e%2fapp.js");
    expect(encoded.status).toBe(404);
    const plain = await call(env, "GET", "/assets/../app.js");
    expect(plain.status).toBe(404);
  });

  test("unauthenticated /v1/devices still 401 (no god mode)", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/v1/devices");
    expect(res.status).toBe(401);
  });
});

describe("pairing QR svg in create response", () => {
  test("POST /v1/pairings (admin session) returns qr_svg <svg and 6-digit sas_code", async () => {
    const env = await setup();
    const cookie = await loginCookie(env);
    const res = await call(env, "POST", "/v1/pairings", {
      body: {},
      cookie,
    });
    expect(res.status).toBe(201);
    const body = (await res.json()) as {
      pairing_id?: string;
      qr_payload?: string;
      expires_at?: number;
      sas_code?: string;
      qr_svg?: string;
    };
    expect(body.pairing_id).toBeTruthy();
    expect(body.qr_payload).toContain("relay://pair");
    expect(typeof body.qr_svg).toBe("string");
    expect(body.qr_svg?.startsWith("<svg")).toBe(true);
    expect(body.sas_code).toMatch(/^\d{6}$/);
  });
});

describe("dashboard routes excluded from openapi", () => {
  test("dashboard paths absent; /v1/pairings response schema includes qr_svg", async () => {
    const env = await setup();
    const res = await call(env, "GET", "/openapi.json");
    expect(res.status).toBe(200);
    const doc = (await res.json()) as {
      paths: Record<string, unknown>;
      components?: {
        schemas?: Record<string, { properties?: Record<string, unknown> }>;
      };
    };
    for (const p of ["/", "/login", "/assets/app.js", "/assets/style.css"]) {
      expect(doc.paths[p], p).toBeUndefined();
    }
    expect(doc.paths["/v1/pairings"]).toBeDefined();
    const serialized = JSON.stringify(doc);
    expect(serialized).toContain("qr_svg");
    const schemaProps =
      doc.components?.schemas?.["CreatePairingResponse"]?.properties;
    // zod-openapi may inline or reference; either way qr_svg must appear in
    // the serialized doc tied to the pairings schema. Prefer the named schema.
    if (schemaProps !== undefined) {
      expect(Object.keys(schemaProps)).toContain("qr_svg");
    }
  });
});
