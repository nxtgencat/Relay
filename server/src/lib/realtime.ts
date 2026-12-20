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
      const data = JSON.stringify(payload);
      if (isDoorbellPayload(payload)) {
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
