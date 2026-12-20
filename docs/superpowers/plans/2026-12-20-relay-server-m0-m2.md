# Relay Server (Milestones 0–2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task (sequential, one subagent at a time per user constraint). Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Working Bun server: boot → pair device (fake phone script) → send SMS message through state machine → claim/report lifecycle, with tests and CI gate green.

**Architecture:** One Bun process; `Bun.serve` routes + WS pub/sub; Drizzle over single `bun:sqlite` (WAL); services own decisions/transactions, routes only validate+authorize+delegate; pull-is-truth claim model; SQLite is the queue.

**Tech Stack:** Bun 1.5, TypeScript (strict, `bun check`), Zod, zod-openapi, Drizzle ORM, LogTape, libphonenumber-js, uqr. Tests: `bun test`.

**Spec:** `docs/ARCHITECTURE.md` + `docs/blueprint/` — `catalogs/wire.md` is supreme for wire contracts; `units/server-*.md`, `catalogs/data-model.md`, `decisions/ADR-009-dependencies.md`.

## Global Constraints

- No Google services in any build; never default-SMS-app components (R-GOOGLE-001/002).
- Latest stable at install via CLI (`bun add`), never hand-typed old pins; majors bumped in own change.
- Zod at every boundary, fail-closed; strict objects for mutations. No `any`. No `console.*` outside logger.
- Every retryable mutation idempotent; state transition + event row in same tx; no I/O/publish inside tx.
- Never log bodies/tokens/secrets; phone numbers pseudonymized in logs.
- Timestamps epoch-ms UTC ints (webhook signature `t` = unix seconds per wire.md).
- 30s sweepers = interval timers; `Bun.cron` only ≥1min. Health never 500.
- TDD: failing test first for every invariant; `scripts/ci.sh` green before commit; docs updated same commit.

## Review Focus

- Duplicate/concurrent send with same Idempotency-Key → exactly one message, replay byte-identical stored response.
- Claim race: two devices claim simultaneously → one wins (atomic UPDATE…RETURNING, BEGIN IMMEDIATE).
- Late/duplicate part reports after terminal → 200 deduplicated, zero state change, zero extra webhooks.
- Pairing replay: used/expired secret → 401 pairing_invalid, no device created.
- Oversized/malformed bodies (bad JSON, >64KB, unknown keys) → 400/413, never 500, zero DB writes.

## File Structure

```
server/
  package.json bunfig.toml tsconfig.json .env.example
  scripts/ci.sh smoke-fake-phone.ts
  src/
    index.ts            boot only (config, logger, db, migrate, serve, shutdown)
    app.ts              buildApp(deps) -> {fetch, websocket} (no listen; testable)
    lib/ config.ts logger.ts errors.ts ids.ts clock.ts auth.ts tokens.ts realtime.ts validate.ts
    db/ client.ts schema/*.ts migrate.ts
    domain/ message-state.ts        pure transitions
    services/ messages.ts devices.ts keys.ts webhooks.ts(enqueue only) sweeper.ts
    routes/ messages.ts devices.ts pairings.ts keys.ts webhooks.ts device.ts auth.ts health.ts openapi.ts ws.ts
    protocol/ schemas.ts fixtures.ts (Zod schemas = wire contract source)
  test/ *.test.ts
protocol/v1/*.json      golden fixtures (shared later with Android)
```

---

### Task 1: Skeleton, spikes, CI gate

**Files:** Create server scaffold (`bun init`-style via CLI where possible), `src/lib/{config,logger,errors,ids,clock}.ts`, `src/app.ts` (healthz only), `src/index.ts`, `scripts/ci.sh`, `.env.example`, `test/health.test.ts`, `server/SPIKES.md`.

**Interfaces:**
- Produces: `loadConfig(env: Record<string,string|undefined>): Config` (Zod, fail-fast naming variable); `getLogger(category: string[])` LogTape configured once in `index.ts`; `AppError` class + `errorBody(code,message,details?)`; `newId(): string` (`Bun.randomUUIDv7()`); `Clock` interface `{now(): number}` + `systemClock`.
- Config fields = `CFG.*` in `blueprint/catalogs/config.md` (superseded fcm_* removed).

- [ ] Step 1: Spike (write results to `server/SPIKES.md`): (a) `bun build --compile` with Scalar asset + libphonenumber-js `max` embedded and readable at runtime; (b) drizzle-kit runs against `bun check` toolchain (TS7 peer risk) — record pass/fail + pin choice. Any fail → note fallback in SPIKES.md, do not silently downgrade.
- [ ] Step 2: Write failing test: `GET /healthz` → 200 `{status:"ok",version}` via `app.request`-style direct fetch handler call; config missing `RELAY_ADMIN_PASSWORD` (non-LAN) throws naming the variable.
- [ ] Step 3: Implement minimal scaffold to pass.
- [ ] Step 4: `scripts/ci.sh` = `bun check && bun lint && bun fmt --check && bun test && bun build --compile --outfile /tmp/relay-smoke src/index.ts` (skip compile step if spike (a) fails, with comment).
- [ ] Step 5: Run `bash server/scripts/ci.sh` green. Commit `feat(server): skeleton, config, logger, healthz, ci gate`.

### Task 2: DB schema, migrations, repositories

**Files:** Create `src/db/{client,schema/*.ts,migrate.ts}`, generated migrations, `src/db/repos.ts` (typed repo fns per domain), `test/store.test.ts`.

**Interfaces:**
- Consumes: `loadConfig` (`db_path`), Task 1 logger.
- Produces: `openDb(path): Bun.sqlite Database` with `journal_mode=WAL, foreign_keys=ON, busy_timeout=5000, synchronous=NORMAL`, Drizzle handle `db` with `strict:true` + prepared cache; `runMigrations(db)` (boot migrator, idempotent, backup-before-migrate `data.db.bak-<ts>`); tables exactly `catalogs/data-model.md` (incl. round-2/3 columns: claimed_by/at, lease_expires_at, parts_json, idempotency response_json/batch_id, webhook_deliveries status/lease, devices sims_json/sms_per_minute/online_state).

- [ ] Step 1: Failing tests: migrate fresh file twice (idempotent); FK violation rejected; unique `(account_id, idempotency_key)` and `(device_id, dedupe_key)` constraints reject duplicates; `PRAGMA journal_mode` = wal.
- [ ] Step 2: Run → fail.
- [ ] Step 3: Drizzle schema TS → generate migrations via drizzle-kit CLI → boot migrator. Repos: plain functions taking `db`, sync txs only.
- [ ] Step 4: Tests pass. Commit `feat(server): sqlite schema, migrations, repos`.

### Task 3: Pure state machine + clock-driven transitions

**Files:** Create `src/domain/message-state.ts`, extend `test/state-machine.test.ts`.

**Interfaces:**
- Produces: `type MsgState`, `transition(state, event, ctx): {next: MsgState, effects: Effect[]} | {error: string}` where event = `claim|lease_expired|radio_started|report|timeout_sending|ttl_expired|cancel|resolve|revoked`, ctx = `{attempts,maxAttempts,now,expiresAt,parts?: PartsReport}`. Terminal = delivered/failed/expired/cancelled absorbing (late reports → `deduplicated` effect, no change). Aggregation exact per wire.md Round-2/3 (both dimensions, retryable-all → requeue, sent never times out, unknown 7d expiry via sweeper event).

- [ ] Step 1: Table-driven failing tests covering EVERY row incl. round-3 guards (delivered absorbs late failed-sent; sent→failed on delivery terminal error; retryable requires all parts; mixed parts → failed).
- [ ] Step 2: Run → fail.
- [ ] Step 3: Implement pure function (exhaustive switch, `never` check).
- [ ] Step 4: Pass. Commit `feat(server): pure message state machine`.

### Task 4: Auth, tokens, pairing, devices service

**Files:** Create `src/lib/{auth,tokens}.ts`, `src/services/devices.ts`, `src/services/keys.ts`, `test/{auth,pairing}.test.ts`.

**Interfaces:**
- Produces: `hashToken(tok): string` (SHA-256 hex), `newToken(prefix): {plain, hash}` (`rt_live_`/`rt_dev_` + base64url 32B), `requireScope(actor, scope)` (401/403/404 semantics per wire), `signSession/account cookie` HMAC (`CFG.session_secret` or settings-generated); services: `createPairing()`, `completePairingStep1(secret, deviceInfo)`, `confirmSas(secret, code)` (6-digit, HMAC inputs per wire frozen), `heartbeat(device, payload)`, `revokeDevice(id)`, `rotateDeviceCredential(deviceId, by)`, `deviceSelfRotate(device)`, `createApiKey(account, scopes)`, `revokeApiKey(id)`. Bootstrap: first boot creates `acc_primary` + admin from env (≥12 chars else refuse non-LAN start).

- [ ] Step 1: Failing tests: pairing happy path (secret shown once, hash stored), replay/expired → pairing_invalid, SAS mismatch rejects, rotation invalidates old immediately, revoked device 401s everywhere, scope matrix both directions.
- [ ] Step 2: Run → fail. Step 3: Implement. Step 4: Pass. Commit `feat(server): auth tokens, pairing, devices`.

### Task 5: Messages service + sweeper + webhook enqueue

**Files:** Create `src/services/{messages,webhooks,sweeper}.ts`, `test/messages.test.ts`, `test/sweeper.test.ts`.

**Interfaces:**
- Consumes: Task 3 `transition`, Task 2 repos, Task 4 auth types.
- Produces: `sendMessage(deps, actor, input, idempotencyKey)`, `bulkSend(...)`, `claimMessages(deps, device, max)`, `reportMessage(deps, device, msgId, report)`, `cancelMessage`, `resolveMessage`, `listMessages/getMessage` (keyset, filters per wire); idempotency row insert same tx, fingerprint canonical JSON, replay stored `response_json`, purge on terminal+7d (sweeper); claim atomic `UPDATE…RETURNING` BEGIN IMMEDIATE, pacing per-device bucket (in-memory, capacity=sms_per_minute); `enqueueWebhookEvents` inserts `DB.webhook_deliveries` rows only (delivery drain = later milestone); `sweeperTick(deps, now)`: lease expiry, sending10m→unknown (entry time from message_events), TTL expiry, unknown7d→expired, presence transitions, scheduled doorbell publish (after commit, never inside tx).

- [ ] Step 1: Failing tests: idempotent replay byte-identical + 422 diff-body; concurrent claim race (Promise.all two devices → one winner); report aggregation incl. duplicate_skip/no-op 200; retryable-all requeue resets parts_json; sweeper transitions w/ fake clock; expiry guard (TTL alone expires).
- [ ] Step 2: Run → fail. Step 3: Implement. Step 4: Pass. Commit `feat(server): messages service, idempotency, claim, sweeper`.

### Task 6: Routes, WS, OpenAPI, dashboard-login stub, smoke

**Files:** Create `src/routes/*.ts`, `src/lib/realtime.ts` (topic publish `device:<id>`/`account:<id>`, doorbell uncompressed), `src/protocol/schemas.ts` (Zod = wire source), `protocol/v1/*.json` golden fixtures from schemas, `src/index.ts` wiring (graceful shutdown, interval timers 30s), `scripts/smoke-fake-phone.ts`.

**Interfaces:**
- All `API.*` in `blueprint/catalogs/api.md` + wire contracts; WS `/v1/device/ws` (device token) + `/v1/events/ws` (session); success codes per wire table; `GET /openapi.json` generated from schemas via zod-openapi (assert ⊆ schemas in test); dashboard HTML = later milestone (login endpoints real now).

- [ ] Step 1: Failing route tests: auth matrix per route (401/403/404), validation 400 zero-writes, 413 >64KB, list envelope/pagination bounds, WS unauthorized rejected, openapi contains every mounted route.
- [ ] Step 2: Run → fail. Step 3: Implement routes thin over services (validate→auth→service→mapper). One mapper per entity (Message DTO frozen fields, never serialize claimed_by/lease).
- [ ] Step 4: Smoke: boot binary on temp DB → create pairing via API → fake-phone completes pairing → POST send (idempotency-key) → fake claim → report sent/delivered → GET message shows delivered. Script exits 0.
- [ ] Step 5: `bash server/scripts/ci.sh` green incl. compile smoke. Commit `feat(server): routes, websocket, openapi, fake-phone smoke`.

## Self-review notes

Spec coverage: wire.md contracts (Tasks 4–6), data model (T2), state machine (T3/T5), auth/pairing (T4), sweeper (T5), routes/WS/OpenAPI (T6). Out of scope here (later milestones): webhook *delivery* drain, dashboard UI, retention scrub execution, Android. Every Review-Focus item has a named test above.
