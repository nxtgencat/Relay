import { afterEach, describe, expect, test } from "bun:test";
import { existsSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Database } from "bun:sqlite";

import { closeDb, openDb, type DbHandle } from "../src/db/client.ts";
import { runMigrations } from "../src/db/migrate.ts";
import {
  claimWebhookDelivery,
  getAccount,
  getDevice,
  getDeviceByCredentialHash,
  getIdempotencyKey,
  getInboundByDedupe,
  getMessage,
  getPairing,
  getSetting,
  getWebhookDelivery,
  insertAccount,
  insertDevice,
  insertIdempotencyKey,
  insertInboundMessage,
  insertMessage,
  insertPairing,
  insertWebhook,
  insertWebhookDelivery,
  listMessageEvents,
  listMessages,
  purgeExpiredIdempotencyKeys,
  setSetting,
  txWithEvent,
  updateDevice,
  updateIdempotencyKey,
  updatePairing,
  deletePairing,
} from "../src/db/repos.ts";
import type {
  AccountInsert,
  DeviceInsert,
  MessageInsert,
  WebhookDeliveryInsert,
} from "../src/db/schema/index.ts";
import { newId } from "../src/lib/ids.ts";

const NOW = 1_735_689_600_000;

let handle: DbHandle | undefined;
let dir: string | undefined;

function tempDbPath(): string {
  dir = mkdtempSync(join(tmpdir(), "relay-store-"));
  return join(dir, "data.db");
}

function freshHandle(): DbHandle {
  handle = openDb(tempDbPath());
  runMigrations(handle);
  return handle;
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

function accountRow(id = "acc_1"): AccountInsert {
  return { id, name: "Primary", createdAt: NOW };
}

function deviceRow(
  id = "dev_1",
  overrides: Partial<DeviceInsert> = {},
): DeviceInsert {
  return {
    id,
    accountId: "acc_1",
    name: "Pixel",
    credentialHash: `hash-${id}`,
    model: "Pixel 8",
    androidVersion: "15",
    appVersion: "0.1.0",
    lastSeenAt: NOW,
    onlineState: 1,
    simsJson: "[]",
    smsPerMinute: 30,
    revokedAt: null,
    createdAt: NOW,
    ...overrides,
  };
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
    body: "hello",
    bodyHash: null,
    subscriptionRef: "default",
    state: "pending",
    clientRef: null,
    scheduledAt: NOW,
    expiresAt: NOW + 3_600_000,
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
    ...overrides,
  };
}

describe("migrations", () => {
  test("fresh migrate is idempotent, also across reopen, and preserves data", () => {
    const path = tempDbPath();
    handle = openDb(path);
    const first = runMigrations(handle);
    expect(first.appliedCount).toBe(2);
    expect(first.backupPath).toBeNull();

    insertAccount(handle.db, accountRow("acc_keep"));
    const second = runMigrations(handle);
    expect(second.appliedCount).toBe(0);
    expect(second.backupPath).toBeNull();

    const journal = handle.sqlite
      .query('SELECT COUNT(*) AS c FROM "__drizzle_migrations"')
      .get() as { c: number };
    expect(journal.c).toBe(2);

    closeDb(handle);
    handle = openDb(path);
    const third = runMigrations(handle);
    expect(third.appliedCount).toBe(0);
    expect(getAccount(handle.db, "acc_keep")?.name).toBe("Primary");
  });

  test("backup file is taken before applying pending migrations", () => {
    const path = tempDbPath();
    handle = openDb(path);
    runMigrations(handle);
    let h = handle;
    insertAccount(h.db, accountRow("acc_bak"));

    // Manufacture a pending migration: drop every schema table and clear the
    // drizzle journal, so the next runMigrations re-applies migration 0000.
    const names = h.sqlite
      .query(
        "SELECT name FROM sqlite_schema WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> '__drizzle_migrations'",
      )
      .all() as { name: string }[];
    h.sqlite.exec("PRAGMA foreign_keys = OFF");
    for (const { name } of names) {
      h.sqlite.exec(`DROP TABLE "${name}"`);
    }
    h.sqlite.exec('DELETE FROM "__drizzle_migrations"');

    // Reopen like a real restart: the file now pre-exists, so the pending
    // re-apply must be preceded by a backup copy.
    closeDb(h);
    handle = openDb(path);
    h = handle;
    const result = runMigrations(h);
    expect(result.appliedCount).toBe(2);
    expect(result.backupPath).not.toBeNull();
    expect(existsSync(result.backupPath as string)).toBe(true);

    const backup = new Database(result.backupPath as string, {
      readonly: true,
    });
    const row = backup
      .query('SELECT COUNT(*) AS c FROM "__drizzle_migrations"')
      .get() as { c: number };
    expect(row.c).toBe(0);
    backup.close();

    h.sqlite.exec("PRAGMA foreign_keys = ON");
    insertAccount(h.db, accountRow("acc_after"));
    expect(getAccount(h.db, "acc_after")?.id).toBe("acc_after");
  });

  test("connection pragmas: journal_mode=wal, foreign_keys=on, busy_timeout, synchronous=NORMAL", () => {
    const h = freshHandle();
    const journal = h.sqlite.query("PRAGMA journal_mode").get() as {
      journal_mode: string;
    };
    expect(journal.journal_mode).toBe("wal");
    const fk = h.sqlite.query("PRAGMA foreign_keys").get() as {
      foreign_keys: number;
    };
    expect(fk.foreign_keys).toBe(1);
    const busy = h.sqlite.query("PRAGMA busy_timeout").get() as {
      timeout: number;
    };
    expect(busy.timeout).toBe(5000);
    const sync = h.sqlite.query("PRAGMA synchronous").get() as {
      synchronous: number;
    };
    // 1 = NORMAL, 2 = FULL
    expect(sync.synchronous).toBe(1);
  });
});

describe("constraints", () => {
  test("foreign key violation is rejected", () => {
    const h = freshHandle();
    expect(() =>
      insertMessage(h.db, messageRow(newId(), { accountId: "acc_missing" })),
    ).toThrow(/FOREIGN KEY/i);
  });

  test("unique (account_id, key) on idempotency_keys rejects duplicates", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow("acc_a"));
    insertAccount(h.db, accountRow("acc_b"));
    const row = {
      accountId: "acc_a",
      key: "idem-1",
      fingerprint: "fp-1",
      messageId: null,
      batchId: null,
      responseJson: null,
      createdAt: NOW,
      expiresAt: null,
    };
    insertIdempotencyKey(h.db, row);
    expect(() =>
      insertIdempotencyKey(h.db, { ...row, fingerprint: "fp-2" }),
    ).toThrow(/UNIQUE/i);
    // Same key under a different account is fine.
    insertIdempotencyKey(h.db, { ...row, accountId: "acc_b" });
    expect(getIdempotencyKey(h.db, "acc_a", "idem-1")?.fingerprint).toBe(
      "fp-1",
    );
  });

  test("unique (device_id, dedupe_key) on inbound_messages rejects duplicates", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertDevice(h.db, deviceRow("dev_1"));
    insertDevice(h.db, deviceRow("dev_2"));
    const base = {
      id: newId(),
      accountId: "acc_1",
      deviceId: "dev_1",
      dedupeKey: "dedupe-1",
      fromAddr: "+14155552671",
      body: "hi",
      receivedAt: NOW,
      createdAt: NOW,
    };
    insertInboundMessage(h.db, base);
    expect(() =>
      insertInboundMessage(h.db, { ...base, id: newId(), body: "again" }),
    ).toThrow(/UNIQUE/i);
    // Same dedupe key from a different device is fine.
    insertInboundMessage(h.db, { ...base, id: newId(), deviceId: "dev_2" });
    expect(getInboundByDedupe(h.db, "dev_1", "dedupe-1")?.body).toBe("hi");
  });

  test("CHECK constraints reject invalid enum values", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    expect(() =>
      insertMessage(h.db, messageRow(newId(), { state: "bogus" as never })),
    ).toThrow(/CHECK/i);
    expect(() =>
      insertMessage(
        h.db,
        messageRow(newId(), { direction: "sideways" as never }),
      ),
    ).toThrow(/CHECK/i);

    insertWebhook(h.db, {
      id: "wh_1",
      accountId: "acc_1",
      url: "https://example.test/hook",
      eventsJson: "[]",
      secretEnc: "enc",
      enabled: 1,
      createdAt: NOW,
    });
    const delivery: WebhookDeliveryInsert = {
      id: "dlv_1",
      webhookId: "wh_1",
      eventType: "message.sent",
      payloadJson: "{}",
      nextAttemptAt: NOW,
      createdAt: NOW,
      status: "bogus" as never,
    };
    expect(() => insertWebhookDelivery(h.db, delivery)).toThrow(/CHECK/i);
  });

  test("devices.credential_hash is nullable-unique (multiple NULLs allowed, duplicates rejected)", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertDevice(h.db, deviceRow("dev_1", { credentialHash: "hash-dup" }));
    expect(() =>
      insertDevice(h.db, deviceRow("dev_2", { credentialHash: "hash-dup" })),
    ).toThrow(/UNIQUE/i);
    insertDevice(h.db, deviceRow("dev_3", { credentialHash: null }));
    insertDevice(h.db, deviceRow("dev_4", { credentialHash: null }));
    expect(getDevice(h.db, "dev_4")?.credentialHash).toBeNull();
  });
});

describe("claim atomicity (two connections, BEGIN IMMEDIATE)", () => {
  test("atomic UPDATE ... WHERE state='pending' RETURNING lets exactly one connection win", () => {
    const path = tempDbPath();
    const connA = openDb(path);
    const connB = openDb(path);
    try {
      runMigrations(connA);
      insertAccount(connA.db, accountRow());
      insertDevice(connA.db, deviceRow("dev_a"));
      insertDevice(connA.db, deviceRow("dev_b"));
      const msgId = newId();
      insertMessage(connA.db, messageRow(msgId));

      const claimSql =
        "UPDATE messages SET state = 'claimed', claimed_by = ?, claimed_at = ?, " +
        "lease_expires_at = ?, updated_at = ? WHERE id = ? AND state = 'pending' RETURNING *";
      const lease = NOW + 900_000;

      connA.sqlite.exec("BEGIN IMMEDIATE");
      const winA = connA.sqlite
        .query(claimSql)
        .get("dev_a", NOW, lease, NOW, msgId) as Record<string, unknown> | null;
      connA.sqlite.exec("COMMIT");
      expect(winA).not.toBeNull();
      expect(winA?.["state"]).toBe("claimed");
      expect(winA?.["claimed_by"]).toBe("dev_a");

      connB.sqlite.exec("BEGIN IMMEDIATE");
      const winB = connB.sqlite
        .query(claimSql)
        .get("dev_b", NOW, lease, NOW, msgId) as Record<string, unknown> | null;
      connB.sqlite.exec("COMMIT");
      expect(winB === null || winB === undefined).toBe(true);

      const final = getMessage(connA.db, msgId);
      expect(final?.state).toBe("claimed");
      expect(final?.claimedBy).toBe("dev_a");
      expect(final?.leaseExpiresAt).toBe(lease);
    } finally {
      closeDb(connA);
      closeDb(connB);
    }
  });
});

describe("repos", () => {
  test("messages: insert/get, txWithEvent transitions state + event atomically, keyset list", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertDevice(h.db, deviceRow("dev_1"));

    const m1 = insertMessage(
      h.db,
      messageRow("msg_1", { createdAt: NOW + 1000, updatedAt: NOW + 1000 }),
    );
    insertMessage(
      h.db,
      messageRow("msg_2", { createdAt: NOW + 2000, updatedAt: NOW + 2000 }),
    );
    insertMessage(
      h.db,
      messageRow("msg_3", { createdAt: NOW + 3000, updatedAt: NOW + 3000 }),
    );
    expect(m1.state).toBe("pending");
    expect(getMessage(h.db, "msg_1")?.body).toBe("hello");

    const updated = txWithEvent(h.db, {
      messageId: "msg_1",
      eventId: newId(),
      toState: "claimed",
      reason: "claim",
      at: NOW + 5000,
      changes: {
        claimedBy: "dev_1",
        claimedAt: NOW + 5000,
        leaseExpiresAt: NOW + 905_000,
      },
    });
    expect(updated.state).toBe("claimed");
    expect(updated.claimedBy).toBe("dev_1");
    expect(updated.updatedAt).toBe(NOW + 5000);

    const events = listMessageEvents(h.db, "msg_1");
    expect(events.length).toBe(1);
    expect(events[0]?.fromState).toBe("pending");
    expect(events[0]?.toState).toBe("claimed");
    expect(events[0]?.reason).toBe("claim");

    expect(() =>
      txWithEvent(h.db, {
        messageId: "msg_missing",
        eventId: newId(),
        toState: "claimed",
        reason: "claim",
        at: NOW,
      }),
    ).toThrow(/not found/i);

    const page1 = listMessages(h.db, { accountId: "acc_1", limit: 2 });
    expect(page1.items.map((m) => m.id)).toEqual(["msg_3", "msg_2"]);
    expect(page1.nextCursor).toEqual({ createdAt: NOW + 2000, id: "msg_2" });
    const page2 = listMessages(h.db, {
      accountId: "acc_1",
      limit: 2,
      cursor: page1.nextCursor ?? undefined,
    });
    expect(page2.items.map((m) => m.id)).toEqual(["msg_1"]);
    expect(page2.nextCursor).toBeNull();

    const inbound = listMessages(h.db, {
      accountId: "acc_1",
      direction: "in",
      limit: 10,
    });
    expect(inbound.items.length).toBe(0);
  });

  test("devices: lookup by credential_hash, revoke clears hash", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertDevice(h.db, deviceRow("dev_1"));
    expect(getDeviceByCredentialHash(h.db, "hash-dev_1")?.id).toBe("dev_1");
    expect(getDeviceByCredentialHash(h.db, "nope")).toBeUndefined();

    updateDevice(h.db, "dev_1", { credentialHash: null, revokedAt: NOW + 1 });
    expect(getDeviceByCredentialHash(h.db, "hash-dev_1")).toBeUndefined();
    expect(getDevice(h.db, "dev_1")?.revokedAt).toBe(NOW + 1);
  });

  test("pairings: insert/get/update/delete", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertDevice(h.db, deviceRow("dev_1"));
    insertPairing(h.db, {
      id: "pair_1",
      accountId: "acc_1",
      secretHash: "sh-1",
      state: "open",
      expiresAt: NOW + 600_000,
      createdAt: NOW,
      deviceId: null,
    });
    expect(getPairing(h.db, "pair_1")?.state).toBe("open");
    const used = updatePairing(h.db, "pair_1", {
      state: "used",
      deviceId: "dev_1",
    });
    expect(used?.state).toBe("used");
    expect(used?.deviceId).toBe("dev_1");
    deletePairing(h.db, "pair_1");
    expect(getPairing(h.db, "pair_1")).toBeUndefined();
  });

  test("webhook deliveries: insert then atomic claim (second claim loses)", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertWebhook(h.db, {
      id: "wh_1",
      accountId: "acc_1",
      url: "https://example.test/hook",
      eventsJson: '["message.sent"]',
      secretEnc: "enc",
      enabled: 1,
      createdAt: NOW,
    });
    insertWebhookDelivery(h.db, {
      id: "dlv_1",
      webhookId: "wh_1",
      eventType: "message.sent",
      payloadJson: "{}",
      nextAttemptAt: NOW,
      createdAt: NOW,
    });
    expect(getWebhookDelivery(h.db, "dlv_1")?.status).toBe("pending");

    // Due revalidation: claiming before next_attempt_at (NOW) loses.
    expect(
      claimWebhookDelivery(h.db, "dlv_1", NOW + 300_000, NOW - 1),
    ).toBeUndefined();
    expect(getWebhookDelivery(h.db, "dlv_1")?.status).toBe("pending");

    const claimed = claimWebhookDelivery(h.db, "dlv_1", NOW + 300_000, NOW);
    expect(claimed?.status).toBe("claimed");
    expect(claimed?.leaseExpiresAt).toBe(NOW + 300_000);
    expect(
      claimWebhookDelivery(h.db, "dlv_1", NOW + 300_000, NOW),
    ).toBeUndefined();
  });

  test("idempotency: update outcome + purge expired", () => {
    const h = freshHandle();
    insertAccount(h.db, accountRow());
    insertIdempotencyKey(h.db, {
      accountId: "acc_1",
      key: "k1",
      fingerprint: "fp",
      messageId: null,
      batchId: null,
      responseJson: null,
      createdAt: NOW,
      expiresAt: null,
    });
    const updated = updateIdempotencyKey(h.db, "acc_1", "k1", {
      responseJson: '{"id":"msg_1"}',
      messageId: null,
      expiresAt: NOW + 1000,
    });
    expect(updated?.responseJson).toBe('{"id":"msg_1"}');

    insertIdempotencyKey(h.db, {
      accountId: "acc_1",
      key: "k2",
      fingerprint: "fp",
      messageId: null,
      batchId: null,
      responseJson: null,
      createdAt: NOW,
      expiresAt: null,
    });
    expect(purgeExpiredIdempotencyKeys(h.db, NOW + 2000)).toBe(1);
    expect(getIdempotencyKey(h.db, "acc_1", "k1")).toBeUndefined();
    expect(getIdempotencyKey(h.db, "acc_1", "k2")).toBeDefined();
  });

  test("settings: set/get/upsert", () => {
    const h = freshHandle();
    expect(getSetting(h.db, "webhook_master_key")).toBeUndefined();
    setSetting(h.db, "webhook_master_key", "aa".repeat(32));
    expect(getSetting(h.db, "webhook_master_key")).toBe("aa".repeat(32));
    setSetting(h.db, "webhook_master_key", "bb".repeat(32));
    expect(getSetting(h.db, "webhook_master_key")).toBe("bb".repeat(32));
  });
});
