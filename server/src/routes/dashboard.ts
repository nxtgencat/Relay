import html from "../dashboard/index.html" with { type: "text" };
import appJs from "../dashboard/app.js" with { type: "text" };
import styleCss from "../dashboard/style.css" with { type: "text" };

/**
 * Embedded operator dashboard (units/server-dashboard.md): static assets
 * inlined at build time via `with { type: "text" }` (same pattern as the
 * migrations manifest), so the compiled binary serves them from $bunfs.
 * HTML routes are intentionally undocumented in OpenAPI (see the route
 * coverage test exclusion set in test/routes.test.ts). Same authz as the
 * API: assets are public, every data call goes through /v1 with the
 * session cookie (R-DASH-001) — there is no god-mode bypass.
 */

const CSP =
  "default-src 'self'; script-src 'self'; style-src 'self'; " +
  "connect-src 'self' ws: wss:; img-src 'self' data:";

function assetResponse(body: string, contentType: string): Response {
  return new Response(body, {
    headers: {
      "content-type": contentType,
      "cache-control": "no-cache",
      "content-security-policy": CSP,
    },
  });
}

/** GET / and GET /login — dashboard shell (client-side routing). */
export async function dashboardHtmlHandler(): Promise<Response> {
  return assetResponse(html, "text/html; charset=utf-8");
}

/** GET /assets/app.js — vanilla dashboard client. */
export async function dashboardJsHandler(): Promise<Response> {
  return assetResponse(appJs, "text/javascript; charset=utf-8");
}

/** GET /assets/style.css — dashboard styles. */
export async function dashboardCssHandler(): Promise<Response> {
  return assetResponse(styleCss, "text/css; charset=utf-8");
}
