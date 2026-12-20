import { getDevice, listAllDevices, type DeviceRow } from "../db/repos.ts";
import { AppError } from "../lib/errors.ts";
import { deviceTopic } from "../lib/realtime.ts";
import {
  emptyBodySchema,
  simSchema,
  type DeviceDto,
} from "../protocol/schemas.ts";
import { parseJsonBody } from "../lib/validate.ts";
import { revokeDevice, rotateDeviceCredential } from "../services/devices.ts";
import {
  requireDb,
  requireScopeActor,
  type RouteCtx,
  jsonResponse,
} from "./shared.ts";
import { z } from "zod";

/**
 * Dashboard device registry routes (auth: devices:read / admin). Beans:
 * one DTO mapper (`toDeviceDto`, sims parsed defensively — corrupt/NULL
 * inventory surfaces as an empty list, never a 500). Cross-account ids are
 * 404, indistinguishable from missing (no account oracle).
 */

const simsSchema = z.array(simSchema);

export function toDeviceDto(row: DeviceRow): DeviceDto {
  let sims: DeviceDto["sims"] = [];
  if (row.simsJson !== null) {
    try {
      const parsed = simsSchema.safeParse(JSON.parse(row.simsJson) as unknown);
      if (parsed.success) {
        sims = parsed.data;
      }
    } catch {
      sims = [];
    }
  }
  return {
    id: row.id,
    account_id: row.accountId,
    name: row.name,
    model: row.model,
    android_version: row.androidVersion,
    app_version: row.appVersion,
    sims,
    sms_per_minute: row.smsPerMinute,
    online: row.onlineState === 1,
    last_seen_at: row.lastSeenAt,
    revoked_at: row.revokedAt,
    created_at: row.createdAt,
  };
}

function ownDevice(
  ctx: RouteCtx,
  accountId: string,
  deviceId: string,
): DeviceRow {
  const row = getDevice(requireDb(ctx), deviceId);
  if (row === undefined || row.accountId !== accountId) {
    throw AppError.notFound("device not found");
  }
  return row;
}

export async function listDevicesHandler(
  ctx: RouteCtx,
  req: Request,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "devices:read");
  const items = listAllDevices(requireDb(ctx))
    .filter((d) => d.accountId === actor.accountId)
    .map(toDeviceDto);
  return jsonResponse({ items });
}

export async function getDeviceHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "devices:read");
  const row = ownDevice(ctx, actor.accountId, params["id"] ?? "");
  return jsonResponse({ device: toDeviceDto(row) });
}

export async function revokeDeviceHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  const actor = requireScopeActor(ctx, req, "admin");
  const db = requireDb(ctx);
  const deviceId = params["id"] ?? "";
  ownDevice(ctx, actor.accountId, deviceId);
  const revoked = revokeDevice(db, deviceId, ctx.clock);
  // Tell the phone to wipe its credential (WS.cmd-disconnect). The sweeper
  // owns the resulting claimed->pending release; routes do not re-emit
  // message.updated/presence (services already publish those).
  ctx.publish?.(deviceTopic(deviceId), {
    type: "device.revoked",
    device_id: deviceId,
  });
  return jsonResponse({ device: toDeviceDto(revoked) });
}

export async function rotateDeviceCredentialHandler(
  ctx: RouteCtx,
  req: Request,
  params: Readonly<Record<string, string>>,
): Promise<Response> {
  await parseJsonBody(req, emptyBodySchema, { allowEmpty: true });
  const actor = requireScopeActor(ctx, req, "admin");
  const deviceId = params["id"] ?? "";
  ownDevice(ctx, actor.accountId, deviceId);
  const rotated = rotateDeviceCredential(requireDb(ctx), deviceId);
  return jsonResponse({
    device_id: rotated.deviceId,
    credential: rotated.credential,
  });
}
