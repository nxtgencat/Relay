import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";
import { lookup } from "node:dns/promises";
import { isIP } from "node:net";

import type { Db } from "../db/client.ts";
import type { DbOrTx, WebhookDeliveryRow, WebhookRow } from "../db/repos.ts";
import {
  deleteWebhook,
  deleteWebhookDeliveries,
  getAccount,
  getDevice,
  getMessage,
  getSetting,
  getWebhook,
  insertWebhook,
  insertWebhookDelivery,
  listWebhooksByAccount,
  retireWebhookDeliveries,
  setSetting,
  updateWebhook as updateWebhookRow,
} from "../db/repos.ts";
import type { Clock } from "../lib/clock.ts";
import type { Config } from "../lib/config.ts";
import { AppError } from "../lib/errors.ts";
import { newId } from "../lib/ids.ts";

/**
 * Webhook enqueue only (wire.md §Webhooks frozen): inserts one
 * `webhook_deliveries` row per enabled account webhook whose event list
 * contains the event type. Delivery (HTTP drain, signing, SSRF checks) is
 * a later milestone — nothing is sent from here.
 *
 * Payloads are snapshots taken at enqueue time: callers pass a prebuilt
 * `data` snapshot (built from the DTO inside the same transaction) so a
 * later body scrub cannot alter a queued payload. When `data` is omitted
 * the enqueuer loads the message/device row itself and builds the frozen
 * wire `data` shape from it.
 */

export const WEBHOOK_EVENT_TYPES = [
  "message.sent",
  "message.delivered",
  "message.failed",
  "message.expired",
  "message.unknown",
  "message.cancelled",
  "message.received",
  "device.online",
  "device.offline",
  "device.revoked",
] as const;
export type WebhookEventType = (typeof WEBHOOK_EVENT_TYPES)[number];

export interface WebhookEventInput {
  readonly type: WebhookEventType;
  /** Event time (epoch-ms); used for the envelope `at` and row timestamps. */
  readonly at: number;
  readonly messageId?: string;
  readonly deviceId?: string;
  /** Prebuilt payload `data` snapshot; built from rows when omitted. */
  readonly data?: Readonly<Record<string, unknown>>;
}

function parseEventTypes(eventsJson: string): string[] {
  try {
    const parsed: unknown = JSON.parse(eventsJson);
    if (!Array.isArray(parsed)) {
      return [];
    }
    return parsed.filter((v): v is string => typeof v === "string");
  } catch {
    return [];
  }
}

function buildData(
  db: DbOrTx,
  event: WebhookEventInput,
): Record<string, unknown> {
  if (event.data !== undefined) {
    return { ...event.data };
  }
  if (event.type.startsWith("device.") && event.deviceId !== undefined) {
    const device = getDevice(db, event.deviceId);
    if (device !== undefined) {
      return {
        device_id: device.id,
        name: device.name,
        online: device.onlineState === 1,
        last_seen_at: device.lastSeenAt,
      };
    }
  }
  if (event.messageId !== undefined) {
    const row = getMessage(db, event.messageId);
    if (row !== undefined) {
      const data: Record<string, unknown> = {
        id: row.id,
        to: row.direction === "in" && row.toAddr === "" ? null : row.toAddr,
        direction: row.direction,
        state: row.state,
        at: event.at,
      };
      if (row.fromAddr !== null) {
        data["from"] = row.fromAddr;
      }
      if (row.deviceId !== null) {
        data["device_id"] = row.deviceId;
      }
      if (row.errorCode !== null) {
        data["error"] = row.errorCode;
      }
      // Body is included only for received messages (frozen wire rule).
      if (event.type === "message.received" && row.body !== null) {
        data["body"] = row.body;
      }
      return data;
    }
  }
  return {};
}

/**
 * Insert one pending delivery row per matching enabled webhook.
 * The delivery id is the row id (`X-Relay-Delivery-Id`). Returns the
 * inserted rows (empty when no webhook matches).
 */
export function enqueueEvents(
  db: DbOrTx,
  accountId: string,
  events: readonly WebhookEventInput[],
): WebhookDeliveryRow[] {
  if (events.length === 0) {
    return [];
  }
  const webhooks = listWebhooksByAccount(db, accountId);
  if (webhooks.length === 0) {
    return [];
  }
  const inserted: WebhookDeliveryRow[] = [];
  for (const event of events) {
    const matching = webhooks.filter(
      (w) =>
        w.enabled === 1 && parseEventTypes(w.eventsJson).includes(event.type),
    );
    if (matching.length === 0) {
      continue;
    }
    const payloadJson = JSON.stringify({
      type: event.type,
      at: event.at,
      data: buildData(db, event),
    });
    for (const webhook of matching) {
      inserted.push(
        insertWebhookDelivery(db, {
          id: newId(),
          webhookId: webhook.id,
          eventType: event.type,
          payloadJson,
          attempts: 0,
          nextAttemptAt: event.at,
          lastStatus: null,
          status: "pending",
          leaseExpiresAt: null,
          createdAt: event.at,
        }),
      );
    }
  }
  return inserted;
}

// ------------------------------------------------------------ CRUD (routes)

const WEBHOOK_MASTER_KEY_SETTING = "webhook_master_key";
const EVENT_TYPE_SET: ReadonlySet<string> = new Set(WEBHOOK_EVENT_TYPES);

/**
 * Webhook master key (wire.md §Webhooks): `CFG.webhook_master_key` (hex)
 * when configured, else generated on first use and persisted in
 * DB.settings. Secret storage is base64(iv12 || ct || tag16) AES-256-GCM.
 */
export function resolveWebhookMasterKey(db: Db, config: Config): Buffer {
  if (config.webhookMasterKey !== undefined) {
    return Buffer.from(config.webhookMasterKey, "hex");
  }
  const stored = getSetting(db, WEBHOOK_MASTER_KEY_SETTING);
  if (stored !== undefined) {
    return Buffer.from(stored, "hex");
  }
  const generated = randomBytes(32).toString("hex");
  setSetting(db, WEBHOOK_MASTER_KEY_SETTING, generated);
  return Buffer.from(generated, "hex");
}

export function encryptWebhookSecret(
  db: Db,
  config: Config,
  plain: string,
): string {
  const iv = randomBytes(12);
  const cipher = createCipheriv(
    "aes-256-gcm",
    resolveWebhookMasterKey(db, config),
    iv,
  );
  const ct = Buffer.concat([cipher.update(plain, "utf8"), cipher.final()]);
  const blob = Buffer.concat([iv, ct, cipher.getAuthTag()]);
  return blob.toString("base64");
}

export function decryptWebhookSecret(
  db: Db,
  config: Config,
  encrypted: string,
): string {
  const blob = Buffer.from(encrypted, "base64");
  const iv = blob.subarray(0, 12);
  const tag = blob.subarray(blob.length - 16);
  const ct = blob.subarray(12, blob.length - 16);
  const decipher = createDecipheriv(
    "aes-256-gcm",
    resolveWebhookMasterKey(db, config),
    iv,
  );
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ct), decipher.final()]).toString(
    "utf8",
  );
}

function parseEventTypesStrict(eventsJson: string): WebhookEventType[] {
  try {
    const parsed: unknown = JSON.parse(eventsJson);
    if (!Array.isArray(parsed)) {
      return [];
    }
    return parsed.filter(
      (v): v is WebhookEventType =>
        typeof v === "string" && EVENT_TYPE_SET.has(v),
    );
  } catch {
    return [];
  }
}

/**
 * SSRF block check for one resolved address (wire.md §Webhooks): private,
 * reserved, link-local, multicast, loopback, documentation and
 * benchmarking ranges are blocked on both families.
 */
export function isBlockedAddress(address: string): boolean {
  const ip = address.trim().toLowerCase();
  const v4 = isIP(ip) === 4 ? ip : undefined;
  if (v4 !== undefined) {
    const parts = v4.split(".").map((p) => Number(p));
    const [a, b, c] = parts as [number, number, number, number];
    if (a === 0 || a === 10 || a === 127) return true;
    if (a === 100 && b >= 64 && b <= 127) return true; // CGNAT 100.64/10
    if (a === 169 && b === 254) return true; // link-local
    if (a === 172 && b >= 16 && b <= 31) return true;
    if (a === 192 && b === 0 && c === 0) return true; // 192.0.0.0/24
    if (a === 192 && b === 0 && c === 2) return true; // TEST-NET-1
    if (a === 192 && b === 31) return true; // 192.31.196/24 + 192.52.193/24 approx
    if (a === 192 && b === 52) return true;
    if (a === 192 && b === 88 && c === 99) return true;
    if (a === 192 && b === 168) return true;
    if (a === 198 && (b === 18 || b === 19)) return true; // benchmarking
    if (a === 198 && b === 51 && c === 100) return true; // TEST-NET-2
    if (a === 203 && b === 0 && c === 113) return true; // TEST-NET-3
    if (a >= 224) return true; // multicast + reserved + broadcast
    return false;
  }
  // IPv6
  const bare = ip.split("%")[0] ?? ip;
  if (bare === "::" || bare === "::1") return true;
  const mapped = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/.exec(bare);
  if (mapped?.[1] !== undefined) {
    return isBlockedAddress(mapped[1]);
  }
  // Hex IPv4-mapped form (::ffff:7f00:1 == 127.0.0.1): reconstruct the
  // dotted quad from the two 16-bit groups and classify recursively —
  // fetch would otherwise connect to the embedded IPv4 address. `bare`
  // is already lowercased, so this is case-insensitive; leading zeros in
  // each hextet parse fine via parseInt(..., 16).
  const mappedHex = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(bare);
  if (mappedHex?.[1] !== undefined && mappedHex[2] !== undefined) {
    const hi = Number.parseInt(mappedHex[1], 16);
    const lo = Number.parseInt(mappedHex[2], 16);
    return isBlockedAddress(`${hi >> 8}.${hi & 255}.${lo >> 8}.${lo & 255}`);
  }
  const firstHextet = bare.startsWith(":")
    ? 0
    : Number.parseInt(bare.split(":")[0] ?? "0", 16);
  if (Number.isNaN(firstHextet)) {
    return true; // unparsable -> fail closed
  }
  if (firstHextet >= 0xfe80 && firstHextet <= 0xfebf) return true; // link-local fe80::/10
  if (firstHextet >= 0xfc00 && firstHextet <= 0xfdff) return true; // unique-local fc00::/7
  if (firstHextet >= 0xff00) return true; // multicast
  if (bare.startsWith("2001:db8:") || bare === "2001:db8::") return true; // documentation
  if (bare.startsWith("2001:0000:") || bare.startsWith("2001::")) return true; // Teredo/6to4-ish legacy
  return false;
}

/**
 * Create/update-time URL validation (wire.md R3 SSRF): syntax + https
 * (unless LAN mode) + own-host rejection + one DNS resolve block-check.
 * Delivery-time checks are authoritative later; this gate fails closed.
 * In LAN mode private/LAN targets are allowed (trusted networks) and only
 * syntax/scheme/own-host are enforced.
 */
export async function validateWebhookUrl(
  rawUrl: string,
  config: Config,
  ownHost?: string,
): Promise<URL> {
  const fail = (message: string): AppError =>
    AppError.validation(message, { field: "url" });
  let url: URL;
  try {
    url = new URL(rawUrl);
  } catch {
    throw fail("url must be a valid URL");
  }
  if (url.username !== "" || url.password !== "") {
    throw fail("url must not contain credentials");
  }
  const schemeOk = config.lanMode
    ? url.protocol === "http:" || url.protocol === "https:"
    : url.protocol === "https:";
  if (!schemeOk) {
    throw fail(
      config.lanMode
        ? "url scheme must be http or https"
        : "url scheme must be https",
    );
  }
  if (url.hostname === "") {
    throw fail("url host is required");
  }
  if (
    ownHost !== undefined &&
    url.host.toLowerCase() === ownHost.toLowerCase()
  ) {
    throw fail("url must not point at this server");
  }
  if (config.lanMode) {
    return url;
  }
  const host = url.hostname.replace(/^\[|\]$/g, "");
  let addresses: string[];
  if (isIP(host) !== 0) {
    addresses = [host];
  } else {
    try {
      const resolved = await lookup(host, { all: true, verbatim: true });
      addresses = resolved.map((r) => r.address);
    } catch {
      throw fail("url host does not resolve");
    }
    if (addresses.length === 0) {
      throw fail("url host does not resolve");
    }
  }
  if (addresses.some((addr) => isBlockedAddress(addr))) {
    throw fail("url host resolves to a blocked address");
  }
  return url;
}

export interface WebhookDto {
  readonly id: string;
  readonly url: string;
  readonly events: readonly WebhookEventType[];
  readonly enabled: boolean;
  readonly created_at: number;
}

export function toWebhookDto(row: WebhookRow): WebhookDto {
  return {
    id: row.id,
    url: row.url,
    events: parseEventTypesStrict(row.eventsJson),
    enabled: row.enabled === 1,
    created_at: row.createdAt,
  };
}

function assertAccount(db: Db, accountId: string): void {
  if (getAccount(db, accountId) === undefined) {
    throw AppError.notFound("account not found");
  }
}

function assertEvents(
  events: readonly string[],
): asserts events is WebhookEventType[] {
  if (
    events.length === 0 ||
    !events.every((e) => EVENT_TYPE_SET.has(e)) ||
    new Set(events).size !== events.length
  ) {
    throw AppError.validation(
      "events must be a nonempty subset of known event types",
      {
        field: "events",
      },
    );
  }
}

export interface WebhookSecretResult {
  readonly webhook: WebhookDto;
  /** Plaintext secret — present only when generated/rotated here. */
  readonly secret?: string;
}

export async function createWebhook(
  db: Db,
  config: Config,
  accountId: string,
  input: {
    readonly url: string;
    readonly events: readonly string[];
    readonly secret?: string;
  },
  clock: Clock,
  ownHost?: string,
): Promise<WebhookSecretResult> {
  assertAccount(db, accountId);
  assertEvents(input.events);
  const url = await validateWebhookUrl(input.url, config, ownHost);
  let secret = input.secret;
  let generated = false;
  if (secret === undefined) {
    secret = randomBytes(32).toString("base64url");
    generated = true;
  } else if (secret.length < 16) {
    throw AppError.validation("secret must be at least 16 characters", {
      field: "secret",
    });
  }
  const row = insertWebhook(db, {
    id: newId(),
    accountId,
    url: url.toString(),
    eventsJson: JSON.stringify([...input.events]),
    secretEnc: encryptWebhookSecret(db, config, secret),
    enabled: 1,
    createdAt: clock.now(),
  });
  return generated
    ? { webhook: toWebhookDto(row), secret }
    : { webhook: toWebhookDto(row) };
}

export function listWebhooks(db: Db, accountId: string): WebhookDto[] {
  assertAccount(db, accountId);
  return listWebhooksByAccount(db, accountId).map(toWebhookDto);
}

export async function updateWebhook(
  db: Db,
  config: Config,
  accountId: string,
  webhookId: string,
  patch: {
    readonly url?: string;
    readonly events?: readonly string[];
    readonly enabled?: boolean;
    readonly rotate_secret?: boolean;
  },
  ownHost?: string,
): Promise<WebhookSecretResult> {
  const row = getWebhook(db, webhookId);
  if (row === undefined || row.accountId !== accountId) {
    throw AppError.notFound("webhook not found");
  }
  const fields: Partial<Omit<WebhookRow, "id">> = {};
  if (patch.url !== undefined) {
    fields.url = (
      await validateWebhookUrl(patch.url, config, ownHost)
    ).toString();
  }
  if (patch.events !== undefined) {
    assertEvents(patch.events);
    fields.eventsJson = JSON.stringify([...patch.events]);
  }
  if (patch.enabled !== undefined) {
    fields.enabled = patch.enabled ? 1 : 0;
  }
  let secret: string | undefined;
  if (patch.rotate_secret === true) {
    secret = randomBytes(32).toString("base64url");
    fields.secretEnc = encryptWebhookSecret(db, config, secret);
  }
  const updated =
    Object.keys(fields).length > 0
      ? (updateWebhookRow(db, webhookId, fields) ?? row)
      : row;
  return secret !== undefined
    ? { webhook: toWebhookDto(updated), secret }
    : { webhook: toWebhookDto(updated) };
}

/**
 * Delete a webhook: pending/claimed deliveries are retired to `dead`
 * (wire.md), then delivery rows are removed (the FK is ON DELETE
 * RESTRICT), then the webhook row itself — all in one transaction.
 */
export function deleteWebhookRecord(
  db: Db,
  accountId: string,
  webhookId: string,
): void {
  const row = getWebhook(db, webhookId);
  if (row === undefined || row.accountId !== accountId) {
    throw AppError.notFound("webhook not found");
  }
  db.transaction(
    (tx) => {
      retireWebhookDeliveries(tx, webhookId);
      deleteWebhookDeliveries(tx, webhookId);
      deleteWebhook(tx, webhookId);
    },
    { behavior: "immediate" },
  );
}
