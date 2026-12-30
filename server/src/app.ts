import type { Db } from "./db/client.ts";
import { resolveSessionSecret } from "./lib/auth.ts";
import type { Clock } from "./lib/clock.ts";
import type { Config } from "./lib/config.ts";
import { AppError, errorResponse } from "./lib/errors.ts";
import { getLogger } from "./lib/logger.ts";
import type { PublishFn } from "./lib/realtime.ts";
import {
  docsHandler,
  openApiHandler,
  scalarAssetHandler,
} from "./routes/openapi.ts";
import { loginHandler, logoutHandler } from "./routes/auth.ts";
import {
  dashboardCssHandler,
  dashboardHtmlHandler,
  dashboardJsHandler,
} from "./routes/dashboard.ts";
import {
  claimHandler,
  heartbeatHandler,
  inboundHandler,
  deviceRotateHandler,
  reportHandler,
} from "./routes/device.ts";
import {
  getDeviceHandler,
  listDevicesHandler,
  revokeDeviceHandler,
  rotateDeviceCredentialHandler,
} from "./routes/devices.ts";
import { healthHandler } from "./routes/health.ts";
import {
  createApiKeyHandler,
  listApiKeysHandler,
  revokeApiKeyHandler,
} from "./routes/keys.ts";
import {
  bulkSendHandler,
  cancelMessageHandler,
  getMessageHandler,
  listMessagesHandler,
  resolveMessageHandler,
  sendMessageHandler,
} from "./routes/messages.ts";
import {
  completePairingHandler,
  createPairingHandler,
  pollPairingHandler,
  sasConfirmHandler,
} from "./routes/pairings.ts";
import {
  makeCtx,
  type RouteCtx,
  type RouteHandler,
  type UpgradeServer,
} from "./routes/shared.ts";
import {
  createWebhookHandler,
  deleteWebhookHandler,
  listWebhookDeliveriesHandler,
  listWebhooksHandler,
  updateWebhookHandler,
} from "./routes/webhooks.ts";
import {
  deviceWsHandler,
  eventsWsHandler,
  websocketHandler,
  type WsData,
} from "./routes/ws.ts";

/**
 * HTTP app factory: pure request handler, no listening socket (testable via
 * direct `fetch` calls). Dispatch is a flat route table; handlers are thin
 * (validate -> authorize -> service -> mapper) per route module. The
 * returned `websocket` handlers plug into `Bun.serve` alongside `fetch`
 * (fetch receives the live server for WS upgrades).
 */
export interface AppDeps {
  readonly version: string;
  readonly db?: Db;
  readonly config?: Config;
  readonly clock?: Clock;
  readonly publish?: PublishFn;
  /** Override for the per-API-key rate bucket (tests; prod defaults 600/60). */
  readonly apiRateLimit?: {
    readonly perMinute: number;
    readonly burst: number;
  };
}

export interface App {
  readonly fetch: (
    req: Request,
    server?: UpgradeServer,
  ) => Promise<Response | undefined>;
  readonly websocket: typeof websocketHandler & { readonly data?: WsData };
}

export interface RouteDef {
  readonly method: string;
  readonly pattern: string;
  readonly handler: RouteHandler;
}

export const routeTable: readonly RouteDef[] = [
  { method: "GET", pattern: "/", handler: dashboardHtmlHandler },
  { method: "GET", pattern: "/login", handler: dashboardHtmlHandler },
  { method: "GET", pattern: "/assets/app.js", handler: dashboardJsHandler },
  { method: "GET", pattern: "/assets/style.css", handler: dashboardCssHandler },

  { method: "GET", pattern: "/healthz", handler: healthHandler },
  { method: "GET", pattern: "/openapi.json", handler: openApiHandler },
  { method: "GET", pattern: "/docs", handler: docsHandler },
  {
    method: "GET",
    pattern: "/docs/scalar-standalone.js",
    handler: scalarAssetHandler,
  },

  { method: "POST", pattern: "/v1/messages", handler: sendMessageHandler },
  { method: "POST", pattern: "/v1/messages/bulk", handler: bulkSendHandler },
  { method: "GET", pattern: "/v1/messages", handler: listMessagesHandler },
  { method: "GET", pattern: "/v1/messages/:id", handler: getMessageHandler },
  {
    method: "DELETE",
    pattern: "/v1/messages/:id",
    handler: cancelMessageHandler,
  },
  {
    method: "POST",
    pattern: "/v1/messages/:id/resolve",
    handler: resolveMessageHandler,
  },

  { method: "GET", pattern: "/v1/devices", handler: listDevicesHandler },
  { method: "GET", pattern: "/v1/devices/:id", handler: getDeviceHandler },
  {
    method: "DELETE",
    pattern: "/v1/devices/:id",
    handler: revokeDeviceHandler,
  },
  {
    method: "POST",
    pattern: "/v1/devices/:id/rotate-credential",
    handler: rotateDeviceCredentialHandler,
  },

  { method: "POST", pattern: "/v1/pairings", handler: createPairingHandler },
  { method: "GET", pattern: "/v1/pairings/:id", handler: pollPairingHandler },
  {
    method: "POST",
    pattern: "/v1/pairings/:id/complete",
    handler: completePairingHandler,
  },
  {
    method: "POST",
    pattern: "/v1/pairings/:id/sas-confirm",
    handler: sasConfirmHandler,
  },

  { method: "POST", pattern: "/v1/api-keys", handler: createApiKeyHandler },
  { method: "GET", pattern: "/v1/api-keys", handler: listApiKeysHandler },
  {
    method: "DELETE",
    pattern: "/v1/api-keys/:id",
    handler: revokeApiKeyHandler,
  },

  { method: "POST", pattern: "/v1/webhooks", handler: createWebhookHandler },
  { method: "GET", pattern: "/v1/webhooks", handler: listWebhooksHandler },
  {
    method: "PATCH",
    pattern: "/v1/webhooks/:id",
    handler: updateWebhookHandler,
  },
  {
    method: "DELETE",
    pattern: "/v1/webhooks/:id",
    handler: deleteWebhookHandler,
  },
  {
    method: "GET",
    pattern: "/v1/webhooks/:id/deliveries",
    handler: listWebhookDeliveriesHandler,
  },

  {
    method: "POST",
    pattern: "/v1/device/messages/claim",
    handler: claimHandler,
  },
  {
    method: "POST",
    pattern: "/v1/device/messages/:id/report",
    handler: reportHandler,
  },
  {
    method: "POST",
    pattern: "/v1/device/heartbeat",
    handler: heartbeatHandler,
  },
  { method: "POST", pattern: "/v1/device/inbound", handler: inboundHandler },
  {
    method: "POST",
    pattern: "/v1/device/rotate-credential",
    handler: deviceRotateHandler,
  },

  { method: "POST", pattern: "/v1/auth/login", handler: loginHandler },
  { method: "POST", pattern: "/v1/auth/logout", handler: logoutHandler },

  { method: "GET", pattern: "/v1/device/ws", handler: deviceWsHandler },
  { method: "GET", pattern: "/v1/events/ws", handler: eventsWsHandler },
];

/**
 * DB write failures that mean "queue backpressure" (catalogs/errors.md
 * ERR.queue-backpressure): SQLite busy/full/readonly. Walks the cause
 * chain because Drizzle wraps driver errors.
 */
export function isDbWriteBackpressureError(err: unknown): boolean {
  const pattern =
    /SQLITE_BUSY|SQLITE_FULL|SQLITE_READONLY|database is locked|database or disk is full|readonly database/i;
  let current: unknown = err;
  for (
    let depth = 0;
    depth < 5 && current !== null && current !== undefined;
    depth++
  ) {
    if (current instanceof Error) {
      const code = (current as { code?: unknown }).code;
      if (typeof code === "string" && pattern.test(code)) {
        return true;
      }
      if (pattern.test(current.message)) {
        return true;
      }
      current = (current as { cause?: unknown }).cause;
    } else {
      return typeof current === "string" && pattern.test(current);
    }
  }
  return false;
}

function matchRoute(
  method: string,
  pathname: string,
): { route: RouteDef; params: Record<string, string> } | null {
  const pathSegs = pathname.split("/").filter((s) => s !== "");
  for (const route of routeTable) {
    if (route.method !== method) {
      continue;
    }
    const patternSegs = route.pattern.split("/").filter((s) => s !== "");
    if (patternSegs.length !== pathSegs.length) {
      continue;
    }
    const params: Record<string, string> = {};
    let matches = true;
    for (let i = 0; i < patternSegs.length; i++) {
      const patternSeg = patternSegs[i] ?? "";
      const pathSeg = pathSegs[i] ?? "";
      if (patternSeg.startsWith(":")) {
        try {
          params[patternSeg.slice(1)] = decodeURIComponent(pathSeg);
        } catch {
          throw AppError.validation("malformed path escape", {
            field: "path",
          });
        }
      } else if (patternSeg !== pathSeg) {
        matches = false;
        break;
      }
    }
    if (matches) {
      return { route, params };
    }
  }
  return null;
}

export function buildApp(deps: AppDeps): App {
  const log = getLogger(["relay", "http"]);
  const sessionSecret =
    deps.db !== undefined && deps.config !== undefined
      ? resolveSessionSecret(deps.db, deps.config)
      : undefined;
  const ctx: RouteCtx = makeCtx({
    version: deps.version,
    ...(deps.db !== undefined ? { db: deps.db } : {}),
    ...(deps.config !== undefined ? { config: deps.config } : {}),
    ...(deps.clock !== undefined ? { clock: deps.clock } : {}),
    ...(deps.publish !== undefined ? { publish: deps.publish } : {}),
    ...(sessionSecret !== undefined ? { sessionSecret } : {}),
    ...(deps.apiRateLimit !== undefined
      ? { apiRateLimit: deps.apiRateLimit }
      : {}),
  });

  async function fetch(
    req: Request,
    server?: UpgradeServer,
  ): Promise<Response | undefined> {
    try {
      const url = new URL(req.url);
      const matched = matchRoute(req.method, url.pathname);
      if (matched === null) {
        throw AppError.notFound("route not found");
      }
      return await matched.route.handler(ctx, req, matched.params, server);
    } catch (err) {
      if (err instanceof AppError) {
        if (err.status >= 500) {
          log.error("request failed", { error: err.message });
        }
        return errorResponse(err);
      }
      log.error("unhandled request error", {
        error: err instanceof Error ? err.message : "unknown error",
      });
      if (isDbWriteBackpressureError(err)) {
        return errorResponse(AppError.queueBackpressure());
      }
      return errorResponse(AppError.internal());
    }
  }

  return { fetch, websocket: websocketHandler };
}
