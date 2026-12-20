import { HEARTBEAT_INTERVAL_MS } from "../services/sweeper.ts";
import {
  claimRequestSchema,
  emptyBodySchema,
  heartbeatRequestSchema,
  inboundMessageRequestSchema,
  reportMessageRequestSchema,
} from "../protocol/schemas.ts";
import { parseJsonBody } from "../lib/validate.ts";
import { deviceSelfRotate, heartbeat } from "../services/devices.ts";
import {
  claimMessages,
  inboundMessage,
  reportMessage,
} from "../services/messages.ts";
import {
  messageDeps,
  requireConfig,
  requireDb,
  requireDeviceActor,
  type RouteCtx,
  jsonResponse,
} from "./shared.ts";

/**
 * Phone-facing device routes (device credential actor only — 401 without
 * one, 403 for API-key/session actors). Pull-is-truth: the WS doorbell
 * only wakes the phone; all work flows through claim/report REST calls.
 */

export async function claimHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, claimRequestSchema, {
    allowEmpty: true,
  });
  const device = requireDeviceActor(ctx, req);
  const result = claimMessages(
    messageDeps(ctx),
    { accountId: device.accountId, deviceId: device.deviceId },
    body.max ?? 10,
  );
  return jsonResponse({
    messages: result.messages,
    ...(result.retry_after_s !== undefined
      ? { retry_after_s: result.retry_after_s }
      : {}),
  });
}

export async function reportHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const body = await parseJsonBody(req, reportMessageRequestSchema);
  const device = requireDeviceActor(ctx, req);
  const result = reportMessage(
    messageDeps(ctx),
    { accountId: device.accountId, deviceId: device.deviceId },
    params["id"] ?? "",
    body,
  );
  return jsonResponse({
    message: result.message,
    ...(result.deduplicated ? { deduplicated: true as const } : {}),
  });
}

export async function heartbeatHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, heartbeatRequestSchema);
  const device = requireDeviceActor(ctx, req);
  const config = requireConfig(ctx);
  const row = heartbeat(requireDb(ctx), device, body, ctx.clock);
  return jsonResponse({
    server_time: ctx.clock.now(),
    heartbeat_interval_s: Math.round(HEARTBEAT_INTERVAL_MS / 1000),
    sms_per_minute: row.smsPerMinute ?? config.smsPerMinuteDefault,
  });
}

export async function inboundHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const body = await parseJsonBody(req, inboundMessageRequestSchema);
  const device = requireDeviceActor(ctx, req);
  const result = inboundMessage(
    messageDeps(ctx),
    { accountId: device.accountId, deviceId: device.deviceId },
    body,
  );
  return jsonResponse(
    { id: result.id, deduplicated: result.deduplicated },
    result.deduplicated ? 200 : 201,
  );
}

export async function deviceRotateHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  await parseJsonBody(req, emptyBodySchema, { allowEmpty: true });
  const device = requireDeviceActor(ctx, req);
  const rotated = deviceSelfRotate(requireDb(ctx), device);
  return jsonResponse({
    device_id: rotated.deviceId,
    credential: rotated.credential,
  });
}
