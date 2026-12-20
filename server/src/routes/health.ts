import { healthResponseSchema } from "../protocol/schemas.ts";
import { type RouteCtx, jsonResponse } from "./shared.ts";

/** GET /healthz — never depends on downstream state, never 500s. */
export async function healthHandler(ctx: RouteCtx): Promise<Response> {
  const body = healthResponseSchema.parse({
    status: "ok",
    version: ctx.version,
  });
  return jsonResponse(body);
}
