import { getLogger } from "./logger.ts";

/**
 * Realtime publish layer over `Bun.serve` pub/sub (wire.md §Wake path,
 * catalogs/ws-events.md): topics `device:<id>` (doorbells to phones) and
 * `account:<id>` (dashboard events). Services call the injected
 * `PublishFn` after their transactions commit; this module serializes and
 * forwards to `server.publish`. The live server only exists after
 * `Bun.serve` returns, so `createRealtime` takes a late-bound getter —
 * publishing before the server is bound (or never, e.g. in-process tests)
 * is a safe no-op. Publishing never throws into service code.
 *
 * Doorbell payloads (`message.doorbell` / `messages.available`) are small
 * and latency-sensitive, so they are published uncompressed
 * (`server.publish(topic, data, false)` — Bun's server.publish otherwise
 * defaults to compress=true); all other frames keep the default.
 *
 * Wire envelope (catalogs/ws-events.md, frozen): every outgoing frame is
 * `{v:1, type, ...}`. The wrap happens here, at the realtime boundary —
 * services emit payloads without `v` (notably the sweeper doorbell
 * `{type:"messages.available", ids:[...]}`); a legacy internal
 * `message.doorbell` type still maps to `messages.available`. Wrapping is
 * idempotent: a payload already carrying `v:1` is not double-wrapped.
 */

export type PublishFn = (topic: string, payload: unknown) => void;

/** Structural slice of a Bun server used for publishing. */
export interface PublishServer {
  publish(topic: string, data: string, compress?: boolean): number;
}

export function deviceTopic(deviceId: string): string {
  return `device:${deviceId}`;
}

export function accountTopic(accountId: string): string {
  return `account:${accountId}`;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

/** Doorbell frames are the only uncompressed publishes (T6 bun-deep). */
export function isDoorbellPayload(payload: unknown): boolean {
  if (!isRecord(payload)) {
    return false;
  }
  const type = payload["type"];
  return type === "message.doorbell" || type === "messages.available";
}

/**
 * Map an internal publish payload to its frozen wire frame
 * (`{v:1, type, ...}`, catalogs/ws-events.md): `message.doorbell` becomes
 * `messages.available` (remaining fields unchanged); `v:1` is prepended
 * unless already present. Non-object payloads (none in service use) are
 * carried under a `payload` field so the envelope still holds.
 */
export function toWireFrame(payload: unknown): Record<string, unknown> {
  if (!isRecord(payload)) {
    return { v: 1, payload };
  }
  const mapped =
    payload["type"] === "message.doorbell"
      ? { ...payload, type: "messages.available" }
      : payload;
  if (mapped["v"] === 1) {
    return mapped;
  }
  return { v: 1, ...mapped };
}

export interface Realtime {
  readonly publish: PublishFn;
  readonly publishToDevice: (deviceId: string, payload: unknown) => void;
  readonly publishToAccount: (accountId: string, payload: unknown) => void;
}

export function createRealtime(
  getServer: () => PublishServer | null | undefined,
): Realtime {
  const log = getLogger(["relay", "realtime"]);

  const publish: PublishFn = (topic, payload) => {
    const server = getServer();
    if (server === null || server === undefined) {
      return;
    }
    try {
      const frame = toWireFrame(payload);
      const data = JSON.stringify(frame);
      if (isDoorbellPayload(frame)) {
        server.publish(topic, data, false);
      } else {
        server.publish(topic, data);
      }
    } catch (err) {
      log.warn("publish failed", {
        error: err instanceof Error ? err.message : "unknown error",
      });
    }
  };

  return {
    publish,
    publishToDevice: (deviceId, payload) =>
      publish(deviceTopic(deviceId), payload),
    publishToAccount: (accountId, payload) =>
      publish(accountTopic(accountId), payload),
  };
}
