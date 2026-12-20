import type { DbOrTx, WebhookDeliveryRow } from "../db/repos.ts";
import {
  getDevice,
  getMessage,
  insertWebhookDelivery,
  listWebhooksByAccount,
} from "../db/repos.ts";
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
