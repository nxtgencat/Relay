# Relay Server M5 (webhook delivery + retention + dashboard) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (sequential, one subagent at a time). Steps use checkbox (`- [ ]`) syntax.

**Goal:** Webhooks actually deliver (signed, SSRF-safe, retried), retention scrubs old content + backups, embedded operator dashboard works in the compiled binary.

**Architecture:** Delivery drain in `services/webhook-delivery.ts` (30s interval co-located with sweeper tick in `index.ts`, lease-claimed rows); retention in `services/retention.ts` (daily `Bun.cron`); dashboard as embedded text assets served by `routes/dashboard.ts`, vanilla JS calling the same `/v1` API with the session cookie.

**Tech Stack:** As M2 + embedded assets (`with {type:"text"}`), `Bun.FetchSession` (verify in @types/bun; fallback plain fetch), `node:dns/promises` lookup, `node:crypto` HMAC.

**Spec:** `docs/blueprint/catalogs/wire.md` §Webhooks + Round-2/3 freezes (supreme), `units/server-webhooks.md`, `units/server-store.md` §6, `units/server-dashboard.md`, `catalogs/data-model.md`.

## Global Constraints

- Signing string `"<unix-seconds>.<rawBody>"`, header `X-Relay-Signature: t=...,v1=<hex>` (+ Event/Delivery-Id/Timestamp headers). Test vector in wire.md must pass.
- SSRF: delivery-time pin-IP fetch (IP in URL + `Host` + `tls.serverName` + `proxy:false`, manual redirects); blocked → `dead`/`ssrf_blocked` immediately. LAN mode: http+private allowed.
- Retry: cumulative offsets 0,30s,2m,10m,45m,2h,6h,12h,24h,48h (from first attempt `created_at`); 3xx/4xx(≠429) dead after 4th POST; 429 `Retry-After` floor capped 1h; max 10 attempts. Drain lease 5m; disabled webhooks skipped (rows retained).
- Retention: terminal messages scrubbed at terminal-entry + `CFG.retention_days` (body→NULL, body_hash=SHA256 hex); queued webhook payloads are snapshots (never altered). Deliveries purge >90d. Never log bodies/phones/tokens.
- Dashboard: CSP `default-src 'self'` (+ ws connect-src same-origin), no third-party scripts, <100KB JS, same authz as API (session cookie, no god mode).

## Review Focus

- Receiver verifies HMAC with wrong secret → rejects; correct secret + frozen vector passes.
- SSRF rebinding: hostname resolving to 127.0.0.1 at delivery → `dead/ssrf_blocked`, zero HTTP hits to target.
- Retry storm safety: 500-endpoint gets exactly offsets schedule, dead after 10th; 400-endpoint dead after 4th.
- Scrubbed message DTO shows `body:null, body_hash:<sha256>` and list still works; non-terminal never scrubbed.
- Dashboard session expiry mid-use → login screen, no blank page; compiled binary serves dashboard (curl proves embedding).

---

### Task 1: Webhook delivery drain

**Files:** Create `server/src/services/webhook-delivery.ts`; extend `server/src/db/repos.ts` (due-list, reclaim-expired-lease claim, delivery outcome update, list-by-webhook); wire drain into `server/src/index.ts` tick (sweeper 30s interval calls `drainDueWebhooks` after `sweeperTick`); tests `server/test/webhook-delivery.test.ts`.

**Interfaces:**
- `drainDueWebhooks(deps: {db, config, clock, logger?}, now, limit=50): Promise<{claimed, delivered, retried, dead}>` — never throws.
- Claim: tx select due ids (status pending & next_attempt_at<=now, OR status claimed & lease_expires_at<=now; join enabled webhook) order next_attempt_at,id limit; per row atomic claim→claimed lease now+5m (skip if lost race).
- Per claimed row: load webhook (missing/disabled → back to pending lease-null, skip), decrypt secret (fail → dead `secret_error`), delivery-time URL validation (scheme/https-unless-LAN, own-host, resolve-all + block-any → dead `ssrf_blocked`), pin-IP POST via `Bun.FetchSession` if available (verify type in @types/bun 1.5; else plain fetch — either way `proxy:false`, `redirect:"manual"`, `AbortSignal.timeout(config.webhookTimeoutMs)`), headers per wire, body = payload_json verbatim.
- Outcome update in tx (attempts incremented only when HTTP attempted): 2xx→delivered; 429/5xx/network/timeout→retryable schedule (dead at attempts>=10); 3xx/other-4xx→dead at attempts>=4th POST else schedule. `last_status`: status code string, or `ssrf_blocked`/`secret_error`/`network_error` tokens. Response body never read to memory beyond cancel (discard).
- New API (for dashboard): `listWebhookDeliveries(db, accountId, webhookId, limit)` service fn + route `GET /v1/webhooks/:id/deliveries` (webhooks:manage) returning `{items:[{id,event_type,attempts,last_status,status,next_attempt_at,created_at}]}` — payload NOT included (contains body for received events; exclude deliberately).

- [ ] Step 1: Failing tests: local Bun.serve receiver (lanMode config) asserts signature vector + headers + payload verbatim; 500→retry offsets [30s,2m,...] via fake clock advances; 400→dead after 4; 429 Retry-After: 120 floor; SSRF blocked host (insert webhook row directly bypassing create-validation, url https://127.0.0.1:9/hook, lanMode=false) → dead ssrf_blocked + receiver-hit-count 0; disabled webhook skipped; expired-lease reclaim redelivers; secret decrypt failure → dead.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green. Commit `feat(server): webhook delivery drain with signing, SSRF pin-IP, retries`.

### Task 2: Retention scrub, delivery purge, backup job

**Files:** Create `server/src/services/retention.ts`; extend repos (scrub candidates by terminal entry, purge deliveries); wire daily `Bun.cron("17 3 * * *")` in `index.ts` (+ stop on shutdown); tests `test/retention.test.ts`.

**Interfaces:**
- `retentionTick(deps, now): {scrubbed, deliveriesPurged, pairingsPurged}` never throws: (a) integrity quick check first (fail → log error, skip tick); (b) scrub terminal messages batch 500: entry-to-terminal from `message_events` (fallback updated_at) + retentionDays <= now AND body NOT NULL → body=NULL, body_hash=sha256(body); mirror inbound rows scrub both `messages` and `inbound_messages` body (inbound keeps no hash col — verify schema; mirror row keeps body_hash); (c) purge webhook_deliveries status delivered/dead created_at < now-90d batch; (d) delete pairings state expired/used older than 30d (+ their pairing_pending settings — sweeper handles stash for recent; retention deletes stash for deleted pairings).
- `backupDb(db, destPath): {path, bytes}` via `VACUUM INTO '<escaped>'` then integrity_check on the copy via second connection (readonly); nightly cron: retention tick then backup to `<dbPath>.bak-<YYYYMMDD>` keep newest 7 (delete older `*.bak-*` siblings), failures log error only.
- Register cron in index.ts boot (in-process form only), stop handle on shutdown.

- [ ] Step 1: Failing tests: aged terminal (delivered 31d, retention 30d) scrubbed + hash equals sha256(original) computed in test; fresh terminal + non-terminal untouched; inbound mirror+record scrubbed; deliveries 91d purged / 89d kept; backup file opens, tables present, integrity ok; retentionDays=0 scrubs immediately-after-terminal entries.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green. Commit `feat(server): retention scrub, delivery purge, nightly backup`.

### Task 3: Embedded dashboard + pairing QR endpoint

**Files:** Create `server/src/dashboard/{index.html,app.js,style.css}`, `server/src/routes/dashboard.ts`, pairing QR route in `server/src/routes/pairings.ts` (or dashboard.ts); register routes in `server/src/app.ts`; tests `test/dashboard.test.ts`.

**Interfaces:**
- Assets embedded via `import html from "../dashboard/index.html" with { type: "text" }` (same pattern as migrations manifest).
- Routes: `GET /` → index.html, `GET /login` → index.html (client-side routing), `GET /assets/app.js`, `GET /assets/style.css` — all `text/html|javascript|css`, `Cache-Control: no-cache`, CSP `default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self' ws: wss:; img-src 'self' data:`. Dashboard routes excluded from OpenAPI spec with named exclusion in the coverage test (update test comment).
- `GET /v1/pairings/:id/qr.svg` (admin session/api-key admin scope): loads pairing (404 cross-account/nonexistent), builds QR payload identically to createPairing (server needs stored secret to rebuild payload — secret is hash-only at rest! Therefore: createPairing response must ALSO return `qr_svg` rendered server-side at creation (uqr renderSVG) — extend create response `{..., qr_svg}`; dashboard uses it. The standalone qr.svg route is therefore DROPPED — do not build it; extend create response instead. Update schemas + openapi + tests.)
- app.js vanilla (<100KB): login view (POST /v1/auth/login), session probe (GET /v1/devices → 401 ⇒ login view), tabs: Devices (list, online, last_seen relative; Pair button → POST /v1/pairings → QR svg img + SAS code shown + poll GET /v1/pairings/:id 2s until used → refresh), Send (to/body/device select from devices, Idempotency-Key crypto.randomUUID, result banner), Messages (table limit 50, state pills, body shown truncated, Refresh + 10s auto-poll + WS /v1/events/ws message.updated prepend with reconnect backoff), API keys (list masked, create name+scopes → show plain once + copy, revoke), Webhooks (list, create url+event checkboxes → secret once, deliveries expand via new list API, enable toggle PATCH, delete confirm).
- All fetch `credentials:"same-origin"`; 401 anywhere → login view.

- [ ] Step 1: Failing tests: GET / 200 text/html contains "Relay"; assets content-types; CSP header exact-ish; createPairing response contains qr_svg starting `<svg`; dashboard routes absent from openapi.json; unauthenticated /v1/devices still 401 (no god mode).
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: compiled-binary smoke in ci.sh boot block: curl / contains Relay, /assets/app.js 200. ci green. Commit `feat(server): embedded dashboard + pairing QR svg`.

### Task 4: E2E webhook smoke + hardening

**Files:** Create `server/scripts/smoke-webhook.mjs` (or .ts run by bun): boots compiled-or-dev server LAN mode temp DB, starts receiver Bun.serve on 127.0.0.1:18099 verifying HMAC + recording, logs in, creates webhook (lan http allowed) for message.sent, pairs fake phone (reuse smoke-fake-phone flow pieces), sends message, report sent via fake phone, assert receiver got message.sent with valid signature within 35s (drain tick). Wire into ci.sh as final step (skip only if smoke itself fails to boot env — then BLOCKED report, no fake pass). Update `server/SPIKES.md` if FetchSession unavailable.

- [ ] Step 1: Write smoke, run standalone green. Step 2: ci.sh includes it; full ci green. Step 3: Commit `test(server): webhook delivery smoke`.

## Self-review

Coverage: wire §Webhooks (T1), retention (T2), dashboard unit incl QR (T3 — qr_svg in create response replaces client-side rendering; documented deviation), EP.webhook-tick + EP.retention-tick + EP.dashboard traced. Immediate-drain-on-enqueue simplified to 30s tick co-location (documented deviation, update unit text in docs commit by controller).
