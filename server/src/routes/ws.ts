import {
  requireDeviceActor,
  requireSessionActor,
  type RouteCtx,
  type UpgradeServer,
} from "./shared.ts";

/**
 * WebSocket endpoints (catalogs/ws-events.md): `GET /v1/device/ws`
 * (device credential, topic `device:<id>` — doorbell frames only, the
 * phone pulls work via REST claim) and `GET /v1/events/ws` (dashboard
 * session, topic `account:<id>`). Unauthorized upgrades are 401 JSON.
 * Phone->server frames are ping/pong only (pull-is-truth).
 */

export interface WsData {
  readonly kind: "device" | "account";
  readonly topic: string;
  readonly accountId: string;
  readonly deviceId?: string;
}

/** Frames are tiny (ping/pong in, doorbell/events out): cap payloads. */
export const WS_MAX_PAYLOAD_LENGTH = 1024;
/** Bounded buffering; slow consumers drop and rely on REST pull. */
export const WS_BACKPRESSURE_LIMIT = 1024 * 1024;

export const websocketHandler = {
  open(ws: { subscribe(topic: string): void; data: WsData }): void {
    ws.subscribe(ws.data.topic);
  },
  message(
    ws: { send(data: string): unknown; data: WsData },
    message: string | Buffer,
  ): void {
    if (message === "ping") {
      ws.send("pong");
      return;
    }
    if (typeof message === "string") {
      try {
        const parsed: unknown = JSON.parse(message);
        if (
          typeof parsed === "object" &&
          parsed !== null &&
          (parsed as Record<string, unknown>)["type"] === "ping"
        ) {
          ws.send("pong");
        }
      } catch {
        // Non-JSON frames are ignored (phone->server is ping/pong only).
      }
    }
  },
};

function upgrade(
  req: Request,
  server: UpgradeServer | undefined,
  data: WsData,
): Response | undefined {
  if (server === undefined) {
    // In-process fetch without a live Bun server cannot upgrade.
    return Response.json(
      {
        error: {
          code: "upgrade_required",
          message: "websocket upgrade requires a live server",
        },
      },
      { status: 426 },
    );
  }
  if (!server.upgrade(req, { data })) {
    return Response.json(
      {
        error: {
          code: "upgrade_required",
          message: "websocket upgrade required",
        },
      },
      { status: 426 },
    );
  }
  // Upgraded: Bun.serve takes over the connection (fetch returns void).
  return undefined;
}

export async function deviceWsHandler(
  ctx: RouteCtx,
  req: Request,
  _params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response | undefined> {
  const device = requireDeviceActor(ctx, req);
  return upgrade(req, server, {
    kind: "device",
    topic: `device:${device.deviceId}`,
    accountId: device.accountId,
    deviceId: device.deviceId,
  });
}

export async function eventsWsHandler(
  ctx: RouteCtx,
  req: Request,
  _params: Readonly<Record<string, string>>,
  server?: UpgradeServer,
): Promise<Response | undefined> {
  const session = requireSessionActor(ctx, req);
  return upgrade(req, server, {
    kind: "account",
    topic: `account:${session.accountId}`,
    accountId: session.accountId,
  });
}
