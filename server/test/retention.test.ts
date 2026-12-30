import { afterEach, describe, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import {
  existsSync,
  mkdtempSync,
  readdirSync,
  rmSync,
  statSync,
  utimesSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Database } from "bun:sqlite";

import { closeDb, openDb, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  getMessage as getMessageRow,
  getPairing,
  getSetting,
  getWebhookDelivery,
  insertAccount,
  insertDevice,
  insertInboundMessage,
  insertMessage,
  insertMessageEvent,
  insertPairing,
  insertWebhook,
  insertWebhookDelivery,
  setSetting,
  type MessageInsert,
} from "../src/db/repos.ts";
import { FakeClock } from "../src/lib/clock.ts";
import { loadConfig, type Config } from "../src/lib/config.ts";
import { getLogger } from "../src/lib/logger.ts";
import { newId } from "../src/lib/ids.ts";
import { toMessageDto } from "../src/services/messages.ts";
import {
  backupDb,
  maskPhoneAddress,
  nightlyBackup,
  retentionTick,
  type RetentionDeps,
} from "../src/services/retention.ts";

const NOW = 1_735_689_600_000;
const DAY = 86_400_000;

let handle: DbHandle | undefined;
let dir: string | undefined;
let dbPath = "";

interface Env {
  readonly deps: RetentionDeps;
  readonly clock: FakeClock;
  readonly config: Config;
}

function setup(extraEnv: Record<string, string> = {}): Env {
  dir = mkdtempSync(join(tmpdir(), "relay-retention-"));
  dbPath = join(dir, "data.db");
  handle = openDb(dbPath);
  runMigrations(handle);
  insertAccount(handle.db, { id: "acc_1", name: "Primary", createdAt: NOW });
  insertDevice(handle.db, {
    id: "dev_1",
    accountId: "acc_1",
    name: "Pixel",
    credentialHash: "hash-dev_1",
    model: "Pixel 8",
    androidVersion: "15",
    appVersion: "0.1.0",
    lastSeenAt: NOW,
    onlineState: 1,
    simsJson: "[]",
    smsPerMinute: 30,
    revokedAt: null,
    createdAt: NOW,
  });
  const clock = new FakeClock(NOW);
  const config = loadConfig({
    RELAY_LAN_MODE: "true",
    RELAY_RETENTION_DAYS: "30",
    RELAY_DB: dbPath,
    ...extraEnv,
  });
  const deps: RetentionDeps = {
    db: handle.db,
    sqlite: handle.sqlite,
    config,
    clock,
    logger: getLogger(["relay", "test", "retention"]),
  };
  return { deps, clock, config };
}

afterEach(() => {
  if (handle !== undefined) {
    closeDb(handle);
    handle = undefined;
  }
  if (dir !== undefined) {
    rmSync(dir, { recursive: true, force: true });
    dir = undefined;
  }
});

function sha256Hex(text: string): string {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

function messageRow(
  id: string,
  overrides: Partial<MessageInsert> = {},
): MessageInsert {
  return {
    id,
    accountId: "acc_1",
    deviceId: null,
    direction: "out",
    toAddr: "+14155552671",
    fromAddr: null,
    body: "secret body",
    bodyHash: null,
    subscriptionRef: "default",
    state: "delivered",
    clientRef: null,
    scheduledAt: NOW - 40 * DAY,
    expiresAt: NOW + DAY,
    attempts: 0,
    claimedBy: null,
    claimedAt: null,
    leaseExpiresAt: null,
    partsJson: null,
    sentAt: null,
    deliveredAt: null,
    errorCode: null,
    receivedAt: null,
    createdAt: NOW - 40 * DAY,
    updatedAt: NOW - 40 * DAY,
    ...overrides,
  };
}

/** Terminal message whose entry into `state` happened at `entryAt`. */
function addTerminal(
  env: Env,
  id: string,
  state: MessageInsert["state"],
  entryAt: number,
  body = "secret body",
  withEvent = true,
): void {
  insertMessage(
    env.deps.db,
    messageRow(id, { state, body, updatedAt: entryAt }),
  );
  if (withEvent) {
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: id,
      fromState: state === "delivered" ? "sent" : "pending",
      toState: state,
      reason: "test_terminal",
      at: entryAt,
    });
  }
}

describe("retention scrub", () => {
  test("aged delivered (entry 31d, retention 30d) scrubbed; hash = sha256(original)", () => {
    const env = setup();
    addTerminal(env, "msg_old", "delivered", NOW - 31 * DAY);
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(1);
    const row = getMessageRow(env.deps.db, "msg_old");
    expect(row?.body).toBeNull();
    expect(row?.bodyHash).toBe(sha256Hex("secret body"));
    expect(row?.state).toBe("delivered");
  });

  test("boundary: entry exactly retentionDays ago scrubbed; 29d untouched", () => {
    const env = setup();
    addTerminal(env, "msg_exact", "failed", NOW - 30 * DAY, "exact body");
    addTerminal(env, "msg_fresh", "delivered", NOW - 29 * DAY, "fresh body");
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(1);
    const exact = getMessageRow(env.deps.db, "msg_exact");
    expect(exact?.body).toBeNull();
    expect(exact?.bodyHash).toBe(sha256Hex("exact body"));
    const fresh = getMessageRow(env.deps.db, "msg_fresh");
    expect(fresh?.body).toBe("fresh body");
    expect(fresh?.bodyHash).toBeNull();
  });

  test("pending/sending never scrubbed regardless of age", () => {
    const env = setup();
    addTerminal(env, "msg_pending", "pending", NOW - 100 * DAY, "pending body");
    addTerminal(env, "msg_sending", "sending", NOW - 100 * DAY, "sending body");
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(0);
    expect(getMessageRow(env.deps.db, "msg_pending")?.body).toBe(
      "pending body",
    );
    expect(getMessageRow(env.deps.db, "msg_sending")?.body).toBe(
      "sending body",
    );
  });

  test("terminalEntryAt falls back to updated_at when no terminal event exists", () => {
    const env = setup();
    addTerminal(
      env,
      "msg_fallback",
      "expired",
      NOW - 31 * DAY,
      "fallback",
      false,
    );
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(1);
    expect(getMessageRow(env.deps.db, "msg_fallback")?.body).toBeNull();
    expect(getMessageRow(env.deps.db, "msg_fallback")?.bodyHash).toBe(
      sha256Hex("fallback"),
    );
  });

  test("inbound mirror + inbound_messages row scrubbed for the same id", () => {
    const env = setup();
    const entryAt = NOW - 31 * DAY;
    insertInboundMessage(env.deps.db, {
      id: "msg_in",
      accountId: "acc_1",
      deviceId: "dev_1",
      dedupeKey: "dedupe-1",
      fromAddr: "+14155552671",
      body: "inbound secret",
      receivedAt: entryAt,
      createdAt: entryAt,
    });
    insertMessage(
      env.deps.db,
      messageRow("msg_in", {
        direction: "in",
        toAddr: "",
        fromAddr: "+14155552671",
        deviceId: "dev_1",
        state: "delivered",
        body: "inbound secret",
        receivedAt: entryAt,
        updatedAt: entryAt,
      }),
    );
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: "msg_in",
      fromState: null,
      toState: "delivered",
      reason: "received",
      at: entryAt,
    });

    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(1);

    const mirror = getMessageRow(env.deps.db, "msg_in");
    expect(mirror?.body).toBeNull();
    expect(mirror?.bodyHash).toBe(sha256Hex("inbound secret"));

    const inbound = handle?.sqlite
      .query("SELECT body FROM inbound_messages WHERE id = ?")
      .get("msg_in") as { body: string | null } | undefined;
    expect(inbound?.body).toBeNull();
  });

  test("retentionDays=0 scrubs terminal entries on the next tick", () => {
    const env = setup({ RELAY_RETENTION_DAYS: "0" });
    addTerminal(env, "msg_zero", "cancelled", NOW - 1000, "zero body");
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(1);
    expect(getMessageRow(env.deps.db, "msg_zero")?.body).toBeNull();
    expect(getMessageRow(env.deps.db, "msg_zero")?.bodyHash).toBe(
      sha256Hex("zero body"),
    );
  });

  test("scrub loops batches: 501 aged terminals all scrubbed in ONE tick", () => {
    const env = setup();
    for (let i = 0; i < 501; i++) {
      addTerminal(env, `msg_bulk_${i}`, "delivered", NOW - 31 * DAY);
    }
    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(501);
    const remaining = handle?.sqlite
      .query("SELECT COUNT(*) AS c FROM messages WHERE body IS NOT NULL")
      .get() as { c: number };
    expect(remaining.c).toBe(0);
    expect(getMessageRow(env.deps.db, "msg_bulk_500")?.body).toBeNull();
  });

  test("phone masking: scrubbed rows masked (***last4), fresh rows untouched, DTO serializes", () => {
    expect(maskPhoneAddress("+14155552671")).toBe("***2671");
    expect(maskPhoneAddress("123")).toBe("***");
    expect(maskPhoneAddress("1234")).toBe("***1234");
    const env = setup();
    // Aged outbound with both addresses; aged inbound mirror+record.
    insertMessage(
      env.deps.db,
      messageRow("msg_mask_out", {
        toAddr: "+14155552671",
        fromAddr: "+442071234567",
        updatedAt: NOW - 31 * DAY,
      }),
    );
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: "msg_mask_out",
      fromState: "sent",
      toState: "delivered",
      reason: "test_terminal",
      at: NOW - 31 * DAY,
    });
    insertMessage(
      env.deps.db,
      messageRow("msg_mask_short", {
        toAddr: "123",
        fromAddr: null,
        updatedAt: NOW - 31 * DAY,
      }),
    );
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: "msg_mask_short",
      fromState: "sent",
      toState: "delivered",
      reason: "test_terminal",
      at: NOW - 31 * DAY,
    });
    // Fresh terminal: phones must NOT be masked.
    insertMessage(
      env.deps.db,
      messageRow("msg_mask_fresh", {
        toAddr: "+14155552671",
        updatedAt: NOW - DAY,
      }),
    );
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: "msg_mask_fresh",
      fromState: "sent",
      toState: "delivered",
      reason: "test_terminal",
      at: NOW - DAY,
    });
    const entryAt = NOW - 31 * DAY;
    insertInboundMessage(env.deps.db, {
      id: "msg_mask_in",
      accountId: "acc_1",
      deviceId: "dev_1",
      dedupeKey: "dedupe-mask",
      fromAddr: "+14155552671",
      body: "inbound secret",
      receivedAt: entryAt,
      createdAt: entryAt,
    });
    insertMessage(
      env.deps.db,
      messageRow("msg_mask_in", {
        direction: "in",
        toAddr: "",
        fromAddr: "+14155552671",
        body: "inbound secret",
        receivedAt: entryAt,
        updatedAt: entryAt,
      }),
    );
    insertMessageEvent(env.deps.db, {
      id: newId(),
      messageId: "msg_mask_in",
      fromState: null,
      toState: "delivered",
      reason: "received",
      at: entryAt,
    });

    const res = retentionTick(env.deps, NOW);
    expect(res.scrubbed).toBe(3);

    const out = getMessageRow(env.deps.db, "msg_mask_out");
    expect(out?.body).toBeNull();
    expect(out?.toAddr).toBe("***2671");
    expect(out?.fromAddr).toBe("***4567");
    const dto = toMessageDto(out!);
    expect(dto.to).toBe("***2671");
    expect(dto.from).toBe("***4567");
    expect(dto.body).toBeNull();

    const short = getMessageRow(env.deps.db, "msg_mask_short");
    expect(short?.toAddr).toBe("***");
    expect(short?.fromAddr).toBeNull();

    const fresh = getMessageRow(env.deps.db, "msg_mask_fresh");
    expect(fresh?.body).toBe("secret body");
    expect(fresh?.toAddr).toBe("+14155552671");

    const mirror = getMessageRow(env.deps.db, "msg_mask_in");
    expect(mirror?.body).toBeNull();
    expect(mirror?.fromAddr).toBe("***2671");
    const inbound = handle?.sqlite
      .query("SELECT from_addr, body FROM inbound_messages WHERE id = ?")
      .get("msg_mask_in") as { from_addr: string; body: string | null };
    expect(inbound.body).toBeNull();
    expect(inbound.from_addr).toBe("***2671");
  });

  test("integrity failure skips the whole tick and never throws", () => {
    const env = setup();
    addTerminal(env, "msg_old", "delivered", NOW - 31 * DAY);
    const broken = {
      query: () => {
        throw new Error("boom");
      },
    } as never;
    const deps: RetentionDeps = { ...env.deps, sqlite: broken };
    let res: ReturnType<typeof retentionTick> | undefined;
    expect(() => {
      res = retentionTick(deps, NOW);
    }).not.toThrow();
    expect(res).toEqual({
      scrubbed: 0,
      deliveriesPurged: 0,
      pairingsPurged: 0,
    });
    expect(getMessageRow(env.deps.db, "msg_old")?.body).toBe("secret body");
  });
});

describe("retention purge: webhook deliveries", () => {
  test("delivered/dead older than 90d purged; fresher and pending/claimed kept", () => {
    const env = setup();
    insertWebhook(env.deps.db, {
      id: "wh_1",
      accountId: "acc_1",
      url: "https://example.test/hook",
      eventsJson: "[]",
      secretEnc: "enc",
      enabled: 1,
      createdAt: NOW - 100 * DAY,
    });
    const add = (
      id: string,
      status: "pending" | "claimed" | "delivered" | "dead",
      ageDays: number,
    ) =>
      insertWebhookDelivery(env.deps.db, {
        id,
        webhookId: "wh_1",
        eventType: "message.sent",
        payloadJson: "{}",
        attempts: 1,
        nextAttemptAt: NOW,
        lastStatus: "200",
        status,
        leaseExpiresAt: null,
        createdAt: NOW - ageDays * DAY,
      });
    add("dlv_dead_old", "dead", 91);
    add("dlv_delivered_old", "delivered", 91);
    add("dlv_delivered_fresh", "delivered", 89);
    add("dlv_pending_old", "pending", 91);
    add("dlv_claimed_old", "claimed", 91);

    const res = retentionTick(env.deps, NOW);
    expect(res.deliveriesPurged).toBe(2);
    expect(getWebhookDelivery(env.deps.db, "dlv_dead_old")).toBeUndefined();
    expect(
      getWebhookDelivery(env.deps.db, "dlv_delivered_old"),
    ).toBeUndefined();
    expect(
      getWebhookDelivery(env.deps.db, "dlv_delivered_fresh"),
    ).toBeDefined();
    expect(getWebhookDelivery(env.deps.db, "dlv_pending_old")).toBeDefined();
    expect(getWebhookDelivery(env.deps.db, "dlv_claimed_old")).toBeDefined();
  });
});

describe("retention purge: pairings", () => {
  test("expired/used older than 30d deleted with pairing_pending stash; fresher and open kept", () => {
    const env = setup();
    const addPairing = (
      id: string,
      state: "open" | "used" | "expired",
      ageDays: number,
    ) => {
      insertPairing(env.deps.db, {
        id,
        accountId: "acc_1",
        secretHash: `hash-${id}`,
        state,
        expiresAt: NOW + DAY,
        createdAt: NOW - ageDays * DAY,
        deviceId: null,
      });
      setSetting(env.deps.db, `pairing_pending:${id}`, "{}");
    };
    addPairing("pair_expired_old", "expired", 31);
    addPairing("pair_used_old", "used", 31);
    addPairing("pair_used_fresh", "used", 29);
    addPairing("pair_open_old", "open", 31);

    const res = retentionTick(env.deps, NOW);
    expect(res.pairingsPurged).toBe(2);
    expect(getPairing(env.deps.db, "pair_expired_old")).toBeUndefined();
    expect(getPairing(env.deps.db, "pair_used_old")).toBeUndefined();
    expect(
      getSetting(env.deps.db, "pairing_pending:pair_expired_old"),
    ).toBeUndefined();
    expect(
      getSetting(env.deps.db, "pairing_pending:pair_used_old"),
    ).toBeUndefined();
    expect(getPairing(env.deps.db, "pair_used_fresh")).toBeDefined();
    expect(
      getSetting(env.deps.db, "pairing_pending:pair_used_fresh"),
    ).toBeDefined();
    expect(getPairing(env.deps.db, "pair_open_old")).toBeDefined();
    expect(
      getSetting(env.deps.db, "pairing_pending:pair_open_old"),
    ).toBeDefined();
  });
});

describe("backupDb", () => {
  test("creates parent dirs, file opens readonly with integrity ok and tables queryable", () => {
    const env = setup();
    addTerminal(env, "msg_bak", "delivered", NOW - DAY, "backup body");
    const dest = join(dir as string, "nested", "deep", "copy.db");
    const result = backupDb(env.deps.db, dest);
    expect(result.path).toBe(dest);
    expect(result.bytes).toBeGreaterThan(0);
    expect(result.bytes).toBe(statSync(dest).size);
    expect(existsSync(dest)).toBe(true);

    const copy = new Database(dest, { readonly: true });
    try {
      const integrity = copy.query("PRAGMA integrity_check").all() as Record<
        string,
        string
      >[];
      expect(integrity).toEqual([
        expect.objectContaining({ integrity_check: "ok" }),
      ]);
      const count = copy
        .query("SELECT COUNT(*) AS c FROM messages WHERE id = ?")
        .get("msg_bak") as { c: number };
      expect(count.c).toBe(1);
      const accounts = copy
        .query("SELECT COUNT(*) AS c FROM accounts")
        .get() as { c: number };
      expect(accounts.c).toBe(1);
    } finally {
      copy.close();
    }
  });
});

describe("nightlyBackup", () => {
  test("backs up to <dbPath>.bak-<YYYYMMDD> and prunes siblings to newest 7", () => {
    const env = setup();
    // Nine dummy siblings with strictly increasing old mtimes.
    for (let i = 0; i < 9; i++) {
      const name = `${dbPath}.bak-2025010${i + 1}`;
      writeFileSync(name, `dummy-${i}`);
      const mtime = new Date(NOW - (9 - i) * DAY);
      utimesSync(name, mtime, mtime);
    }
    const result = nightlyBackup(env.deps, NOW);
    expect(result).not.toBeNull();
    // NOW = 2025-01-01T00:00:00Z
    const expectedDest = `${dbPath}.bak-20250101`;
    expect(result?.path).toBe(expectedDest);
    expect(existsSync(expectedDest)).toBe(true);

    const siblings = readdirSync(dir as string).filter((name) =>
      name.startsWith("data.db.bak-"),
    );
    expect(siblings.length).toBe(7);
    expect(siblings).toContain("data.db.bak-20250101");
    // The three oldest dummies (Jan 2..4 by mtime order) are pruned; the
    // six newest dummies survive next to today's backup.
    expect(existsSync(`${dbPath}.bak-20250101`)).toBe(true);
    expect(existsSync(`${dbPath}.bak-20250109`)).toBe(true);
    expect(existsSync(`${dbPath}.bak-20250104`)).toBe(true);
    expect(existsSync(`${dbPath}.bak-20250103`)).toBe(false);
    expect(existsSync(`${dbPath}.bak-20250102`)).toBe(false);
    expect(existsSync(`${dbPath}.bak-20250101`)).toBe(true);
  });

  test("never throws when the backup source is broken", () => {
    const env = setup();
    const broken = {
      query: () => {
        throw new Error("boom");
      },
      exec: () => {
        throw new Error("boom");
      },
    } as never;
    const deps: RetentionDeps = { ...env.deps, sqlite: broken };
    let result: ReturnType<typeof nightlyBackup> | undefined;
    expect(() => {
      result = nightlyBackup(deps, NOW);
    }).not.toThrow();
    expect(result).toBeNull();
  });
});
