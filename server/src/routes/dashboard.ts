import html from "../dashboard/index.html" with { type: "text" };

/**
 * Embedded operator dashboard (units/server-dashboard.md): a single
 * self-contained HTML file (inline style + script) inlined at build time
 * via `with { type: "text" }` (same pattern as the migrations manifest),
 * so the compiled binary serves it from $bunfs. There are no separate
 * /assets/* routes any more — the old app.js/style.css assets were folded
 * into the one file. HTML routes are intentionally undocumented in
 * OpenAPI (see the route coverage test exclusion set in
 * test/routes.test.ts). Same authz as the API: the page is public, every
 * data call goes through /v1 with the session cookie (R-DASH-001) — there
 * is no god-mode bypass.
 *
 * CSP allows 'unsafe-inline' for script-src/style-src because the
 * dashboard is a single-file inline design: its <style> and <script>
 * blocks are part of the served file itself, and there are no external
 * scripts or styles to gate. default-src 'self' still blocks everything
 * else (no external origins, no plugins); connect-src keeps API + WS
 * same-origin only.
 */

const CSP =
  "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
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
