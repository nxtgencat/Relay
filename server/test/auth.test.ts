import { afterEach, describe, expect, test } from "bun:test";

import { closeDb, openDb, type Db, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getAccount,
  getApiKey,
  getSetting,
  insertAccount,
} from "../src/db/repos.ts";
import { bootstrapAccount } from "../src/services/devices.ts";
import {
  authenticateApiKey,
  createApiKey,
  listApiKeys,
  revokeApiKey,
} from "../src/services/keys.ts";
import {
  assertSameAccount,
  buildSessionCookie,
  requireScope,
  resolveSessionSecret,
  SCOPES,
  SESSION_COOKIE_NAME,
  SESSION_TTL_MS,
  signSession,
  verifyAdminPassword,
  verifySession,
  type Actor,
  type Scope,
} from "../src/lib/auth.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig } from "../src/lib/config.ts";
import { AppError } from "../src/lib/errors.ts";
import { hashToken, newToken, secretEquals } from "../src/lib/tokens.ts";

const NOW = 1_735_689_600_000;
const ADMIN_PW = "correct horse battery staple";

let handle: DbHandle | undefined;

function freshDb(): Db {
  handle = openDb(":memory:");
  runMigrations(handle);
  return handle.db;
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
});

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

describe("tokens", () => {
  test("hashToken is SHA-256 hex (known vector for 'abc')", () => {
    expect(hashToken("abc")).toBe(
      "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    );
    expect(hashToken("abc")).toMatch(/^[0-9a-f]{64}$/);
  });

  test("newToken rt_live_: format, hash, prefixDisplay, uniqueness", () => {
    const t = newToken("rt_live_");
    expect(t.plain).toMatch(/^rt_live_[A-Za-z0-9_-]{43}$/);
    expect(t.plain.length).toBe(8 + 43);
    expect(t.hash).toBe(hashToken(t.plain));
    expect(t.prefixDisplay.startsWith("rt_live_")).toBe(true);
    expect(t.prefixDisplay.endsWith(t.plain.slice(-4))).toBe(true);
    expect(t.prefixDisplay).not.toBe(t.plain);
    expect(t.prefixDisplay.includes(t.plain)).toBe(false);
    expect(newToken("rt_live_").plain).not.toBe(t.plain);
  });

  test("newToken rt_dev_: format for device credentials", () => {
    const t = newToken("rt_dev_");
    expect(t.plain).toMatch(/^rt_dev_[A-Za-z0-9_-]{43}$/);
    expect(t.plain.length).toBe(7 + 43);
    expect(t.hash).toBe(hashToken(t.plain));
    expect(t.prefixDisplay.startsWith("rt_dev_")).toBe(true);
    expect(t.prefixDisplay.endsWith(t.plain.slice(-4))).toBe(true);
  });

  test("secretEquals: equal true, different/different-length false", () => {
    expect(secretEquals("abc123", "abc123")).toBe(true);
    expect(secretEquals("abc123", "abc124")).toBe(false);
    expect(secretEquals("abc123", "abc12")).toBe(false);
    expect(secretEquals("abc12", "abc123")).toBe(false);
  });
});

describe("requireScope matrix", () => {
  const sessionActor: Actor = {
    kind: "admin-session",
    accountId: "acc_primary",
  };
  const deviceActor: Actor = {
    kind: "device",
    accountId: "acc_primary",
    deviceId: "dev_1",
  };

  test("admin session passes every frozen scope", () => {
    for (const scope of SCOPES) {
      expect(() => requireScope(sessionActor, scope)).not.toThrow();
    }
  });

  test("api-key passes its own scope and is denied others (403 scope_required)", () => {
    const keyActor: Actor = {
      kind: "api-key",
      accountId: "acc_primary",
      keyId: "key_1",
      scopes: ["sms:send"],
    };
    expect(() => requireScope(keyActor, "sms:send")).not.toThrow();
    const denied: Scope[] = [
      "sms:read",
      "devices:read",
      "webhooks:manage",
      "admin",
    ];
    for (const scope of denied) {
      const err = expectAppError(
        () => requireScope(keyActor, scope),
        403,
        "scope_required",
      );
      expect(err.details?.["scope"]).toBe(scope);
    }
  });

  test("api-key with admin scope passes every scope", () => {
    const adminKey: Actor = {
      kind: "api-key",
      accountId: "acc_primary",
      keyId: "key_2",
      scopes: ["admin"],
    };
    for (const scope of SCOPES) {
      expect(() => requireScope(adminKey, scope)).not.toThrow();
    }
  });

  test("device actor never satisfies API scopes (403), null actor is 401", () => {
    expectAppError(
      () => requireScope(deviceActor, "sms:send"),
      403,
      "scope_required",
    );
    expectAppError(() => requireScope(null, "sms:send"), 401, "unauthorized");
  });

  test("assertSameAccount: same account passes, cross-account is 404 not_found", () => {
    expect(() => assertSameAccount(sessionActor, "acc_primary")).not.toThrow();
    expect(() =>
      assertSameAccount(
        { kind: "device", accountId: "acc_primary", deviceId: "dev_1" },
        "acc_other",
      ),
    ).toThrow();
    const err = expectAppError(
      () =>
        assertSameAccount(
          {
            kind: "api-key",
            accountId: "acc_a",
            keyId: "key_1",
            scopes: ["sms:read"],
          },
          "acc_b",
        ),
      404,
      "not_found",
    );
    expect(err.status).toBe(404);
  });
});

describe("session cookie sign/verify", () => {
  const secret = "s".repeat(48);

  test("roundtrip: sign then verify returns accountId and exp = now + 24h", () => {
    const clock = new FakeClock(NOW);
    const value = signSession("acc_primary", secret, clock);
    const verified = verifySession(value, secret, clock);
    expect(verified).toEqual({
      accountId: "acc_primary",
      exp: NOW + SESSION_TTL_MS,
    });
    expect(SESSION_TTL_MS).toBe(86_400_000);
  });

  test("tampered signature, tampered account, wrong secret, garbage -> null", () => {
    const clock = new FakeClock(NOW);
    const value = signSession("acc_primary", secret, clock);
    const last = value.charAt(value.length - 1);
    const tamperedSig = value.slice(0, -1) + (last === "A" ? "B" : "A");
    expect(verifySession(tamperedSig, secret, clock)).toBeNull();
    expect(
      verifySession(value.replace("acc_primary", "acc_evilxxx"), secret, clock),
    ).toBeNull();
    expect(verifySession(value, "x".repeat(48), clock)).toBeNull();
    expect(verifySession("garbage", secret, clock)).toBeNull();
    expect(verifySession("", secret, clock)).toBeNull();
    expect(verifySession("1.acc_primary", secret, clock)).toBeNull();
  });

  test("expired session -> null at/after exp", () => {
    const clock = new FakeClock(NOW);
    const value = signSession("acc_primary", secret, clock);
    const later = new FakeClock(NOW + SESSION_TTL_MS);
    expect(verifySession(value, secret, later)).toBeNull();
    const justBefore = new FakeClock(NOW + SESSION_TTL_MS - 1);
    expect(verifySession(value, secret, justBefore)?.accountId).toBe(
      "acc_primary",
    );
  });

  test("cookie builders: relay_session, HttpOnly, SameSite=Lax, Path=/, Secure flag", () => {
    expect(SESSION_COOKIE_NAME).toBe("relay_session");
    const plain = buildSessionCookie("v1", { secure: false });
    expect(plain.startsWith("relay_session=v1")).toBe(true);
    expect(plain).toContain("HttpOnly");
    expect(plain).toContain("SameSite=Lax");
    expect(plain).toContain("Path=/");
    expect(plain).not.toContain("Secure");
    const secure = buildSessionCookie("v1", { secure: true });
    expect(secure).toContain("Secure");
  });

  test("resolveSessionSecret: config secret wins and is not stored", () => {
    const db = freshDb();
    const cfg = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_SESSION_SECRET: "c".repeat(40),
    });
    expect(resolveSessionSecret(db, cfg)).toBe("c".repeat(40));
    expect(getSetting(db, "session_secret")).toBeUndefined();
  });

  test("resolveSessionSecret: generated once into settings and stable across calls", () => {
    const db = freshDb();
    const cfg = loadConfig({ RELAY_LAN_MODE: "true" });
    const first = resolveSessionSecret(db, cfg);
    expect(first.length).toBeGreaterThanOrEqual(32);
    expect(getSetting(db, "session_secret")).toBe(first);
    const second = resolveSessionSecret(db, cfg);
    expect(second).toBe(first);
    // A cookie signed with the first resolution verifies with the second.
    const clock = new FakeClock(NOW);
    const value = signSession("acc_primary", first, clock);
    expect(verifySession(value, second, clock)?.accountId).toBe("acc_primary");
  });
});

describe("loadConfig session secret hardening", () => {
  test("RELAY_SESSION_SECRET shorter than 32 chars is rejected naming the variable", () => {
    expect(() =>
      loadConfig({
        RELAY_LAN_MODE: "true",
        RELAY_SESSION_SECRET: "x".repeat(31),
      }),
    ).toThrow(/RELAY_SESSION_SECRET/);
  });

  test("RELAY_SESSION_SECRET of exactly 32 chars is accepted; unset is accepted", () => {
    const cfg = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_SESSION_SECRET: "x".repeat(32),
    });
    expect(cfg.sessionSecret).toBe("x".repeat(32));
    expect(
      loadConfig({ RELAY_LAN_MODE: "true" }).sessionSecret,
    ).toBeUndefined();
  });
});

describe("api keys service", () => {
  function setup(): { db: Db; clock: FakeClock } {
    const db = freshDb();
    insertAccount(db, { id: "acc_primary", name: "Primary", createdAt: NOW });
    return { db, clock: new FakeClock(NOW) };
  }

  test("create: plain once, hash + prefixDisplay at rest, no plain in row", () => {
    const { db, clock } = setup();
    const created = createApiKey(
      db,
      "acc_primary",
      { name: "ci", scopes: ["sms:send", "sms:read"] },
      clock,
    );
    expect(created.plain).toMatch(/^rt_live_[A-Za-z0-9_-]{43}$/);
    expect(created.prefix).toBe(created.prefixDisplay);
    expect(created.prefix.endsWith(created.plain.slice(-4))).toBe(true);
    const row = getApiKey(db, created.id);
    expect(row?.accountId).toBe("acc_primary");
    expect(row?.name).toBe("ci");
    expect(row?.lookupHash).toBe(hashToken(created.plain));
    expect(row?.prefix).toBe(created.prefix);
    expect(JSON.parse(row?.scopesJson ?? "[]")).toEqual([
      "sms:send",
      "sms:read",
    ]);
    expect(JSON.stringify(row).includes(created.plain)).toBe(false);
    expect(row?.revokedAt).toBeNull();
    expect(row?.createdAt).toBe(NOW);
  });

  test("list: masked prefix only (never the plain token), scopes parsed", () => {
    const { db, clock } = setup();
    const created = createApiKey(
      db,
      "acc_primary",
      { name: "phone-gap", scopes: ["devices:read"] },
      clock,
    );
    const listed = listApiKeys(db, "acc_primary");
    expect(listed.length).toBe(1);
    expect(listed[0]?.id).toBe(created.id);
    expect(listed[0]?.prefix).toBe(created.prefix);
    expect(listed[0]?.prefix).not.toBe(created.plain);
    expect(listed[0]?.prefix.endsWith(created.plain.slice(-4))).toBe(true);
    expect(listed[0]?.scopes).toEqual(["devices:read"]);
    expect(JSON.stringify(listed).includes(created.plain)).toBe(false);
  });

  test("authenticate: valid plain -> api-key actor + lastUsedAt; wrong plain -> null", () => {
    const { db, clock } = setup();
    const created = createApiKey(
      db,
      "acc_primary",
      { name: "ci", scopes: ["sms:send"] },
      clock,
    );
    clock.advance(60_000);
    const actor = authenticateApiKey(db, created.plain, clock);
    expect(actor).toEqual({
      kind: "api-key",
      accountId: "acc_primary",
      keyId: created.id,
      scopes: ["sms:send"],
    });
    expect(getApiKey(db, created.id)?.lastUsedAt).toBe(NOW + 60_000);
    expect(
      authenticateApiKey(db, "rt_live_" + "A".repeat(43), clock),
    ).toBeNull();
    expect(authenticateApiKey(db, "not-a-token", clock)).toBeNull();
  });

  test("revoke: authentication fails afterwards; re-revoke is idempotent", () => {
    const { db, clock } = setup();
    const created = createApiKey(
      db,
      "acc_primary",
      { name: "ci", scopes: ["sms:read"] },
      clock,
    );
    clock.advance(1000);
    const revoked = revokeApiKey(db, created.id, clock);
    expect(revoked.revokedAt).toBe(NOW + 1000);
    expect(authenticateApiKey(db, created.plain, clock)).toBeNull();
    clock.advance(5000);
    const again = revokeApiKey(db, created.id, clock);
    expect(again.revokedAt).toBe(NOW + 1000);
  });

  test("validation: bad scope, empty scopes, duplicate scopes, extra keys -> 400; unknown account -> 404", () => {
    const { db, clock } = setup();
    expectAppError(
      () =>
        createApiKey(
          db,
          "acc_primary",
          { name: "x", scopes: ["sms:write"] },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () => createApiKey(db, "acc_primary", { name: "x", scopes: [] }, clock),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        createApiKey(
          db,
          "acc_primary",
          { name: "x", scopes: ["sms:send", "sms:send"] },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        createApiKey(
          db,
          "acc_primary",
          { name: "x", scopes: ["sms:send"], extra: true },
          clock,
        ),
      400,
      "validation_failed",
    );
    expectAppError(
      () =>
        createApiKey(
          db,
          "acc_missing",
          { name: "x", scopes: ["sms:send"] },
          clock,
        ),
      404,
      "not_found",
    );
    expectAppError(
      () => revokeApiKey(db, "key_missing", clock),
      404,
      "not_found",
    );
    expectAppError(() => listApiKeys(db, "acc_missing"), 404, "not_found");
  });
});

describe("bootstrapAccount", () => {
  test("idempotent: run twice -> one acc_primary, admin hash seeded once and unchanged", async () => {
    const db = freshDb();
    const clock = new FakeClock(NOW);
    const cfg = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PW,
    });
    const first = await bootstrapAccount(db, cfg, clock);
    expect(first).toEqual({ accountId: "acc_primary", created: true });
    const hash1 = getSetting(db, "admin_password_hash");
    expect(hash1?.startsWith("$argon2id$")).toBe(true);
    expect(hash1).not.toContain(ADMIN_PW);
    expect(await verifyAdminPassword(db, ADMIN_PW)).toBe(true);
    expect(await verifyAdminPassword(db, "wrong password")).toBe(false);

    clock.advance(10_000);
    const second = await bootstrapAccount(db, cfg, clock);
    expect(second).toEqual({ accountId: "acc_primary", created: false });
    expect(getSetting(db, "admin_password_hash")).toBe(hash1);
    expect(getAccount(db, "acc_primary")?.createdAt).toBe(NOW);

    const count = handle?.sqlite
      .query("SELECT COUNT(*) AS c FROM accounts")
      .get() as { c: number };
    expect(count.c).toBe(1);
  });

  test("changing env password on later boot does NOT overwrite the stored hash", async () => {
    const db = freshDb();
    const clock = new FakeClock(NOW);
    const cfg1 = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PW,
    });
    await bootstrapAccount(db, cfg1, clock);
    const hash1 = getSetting(db, "admin_password_hash");
    const cfg2 = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: "a different horse altogether",
    });
    await bootstrapAccount(db, cfg2, clock);
    expect(getSetting(db, "admin_password_hash")).toBe(hash1);
    expect(await verifyAdminPassword(db, ADMIN_PW)).toBe(true);
    expect(await verifyAdminPassword(db, "a different horse altogether")).toBe(
      false,
    );
  });

  test("LAN mode without password: account created, no hash; later boot with password heals", async () => {
    const db = freshDb();
    const clock = new FakeClock(NOW);
    const lanCfg = loadConfig({ RELAY_LAN_MODE: "true" });
    const first = await bootstrapAccount(db, lanCfg, clock);
    expect(first.created).toBe(true);
    expect(getSetting(db, "admin_password_hash")).toBeUndefined();
    expect(await verifyAdminPassword(db, ADMIN_PW)).toBe(false);

    const cfg = loadConfig({
      RELAY_LAN_MODE: "true",
      RELAY_ADMIN_PASSWORD: ADMIN_PW,
    });
    const healed = await bootstrapAccount(db, cfg, clock);
    expect(healed.created).toBe(false);
    expect(
      getSetting(db, "admin_password_hash")?.startsWith("$argon2id$"),
    ).toBe(true);
    expect(await verifyAdminPassword(db, ADMIN_PW)).toBe(true);
  });
});
