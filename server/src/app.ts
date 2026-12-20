import { AppError, errorResponse } from "./lib/errors.ts";
import { getLogger } from "./lib/logger.ts";

/**
 * HTTP app factory: pure request handler, no listening socket (testable via
 * direct `fetch` calls). Wiring of routes/services grows here per task;
 * `src/index.ts` only boots config → logger → serve → shutdown.
 */
export interface AppDeps {
  readonly version: string;
}

export interface App {
  readonly fetch: (req: Request) => Response | Promise<Response>;
}

export function buildApp(deps: AppDeps): App {
  const log = getLogger(["relay", "http"]);

  async function fetch(req: Request): Promise<Response> {
    try {
      const url = new URL(req.url);
      if (req.method === "GET" && url.pathname === "/healthz") {
        // Health must never 500 and never depends on downstream state.
        return Response.json({ status: "ok", version: deps.version });
      }
      throw AppError.notFound("route not found");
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
      return errorResponse(AppError.internal());
    }
  }

  return { fetch };
}
