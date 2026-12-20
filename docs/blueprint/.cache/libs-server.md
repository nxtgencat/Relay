# T1 — Server library research (Bun SMS gateway)

SHA: n/a (greenfield) · Observed: 2026-12-20 · Researcher: implementer subagent T1
Baseline docs read: `META.md`, `units/server-api.md`, `units/server-store.md`, `catalogs/wire.md`, `.cache/research-versions.md` (Bun 1.5.0, 2026-12-18 [DOC]).

## Method & hard constraints applied

- Versions/licenses/peer-deps/deps taken from the npm registry document for each package
  (`https://registry.npmjs.org/<pkg>`, field `dist-tags.latest` + `time[<latest>]`), read 2026-12-20. No version below is from memory. [DOC]
- Bun built-in behaviour from official docs (`bun.com/docs/...`) fetched/searched 2026-12-20, plus the pinned Bun 1.5.0 notes in `research-versions.md` §11–13. [DOC]
- Constraints: (1) no Google-service libraries (no FCM/Firebase/Google APIs — see §10 caveat on libphonenumber provenance); (2) runtime deps must be Bun-compatible and survive `bun build --compile` (pure JS/TS preferred; native/postinstall flagged); (3) latest **stable** only (no beta/rc/next dist-tags); (4) license stated per lib.
- Verdicts: ADOPT (in the production dependency set now), ADOPT-LATER (right lib, wrong time), REJECT (built-in or ~50-line alternative earns its place instead).
- Rulebook defaults under test: Hono-vs-`Bun.serve`, Drizzle+`bun:sqlite`, Zod at boundaries, LogTape logging (`engineering-rulebook`). Existing blueprint text conflicts resolved explicitly where noted (server-api.md proposed a hand-rolled validator + zero npm deps; server-store.md proposed hand SQL migrations).

## Summary verdict table

| Aspect | Pick | One-line reason |
|---|---|---|
| HTTP framework | `Bun.serve` routes (built-in) ADOPT; Hono REJECT-now | Typed `routes` object + `fetch` fallback covers ~20 routes; Hono 5 is a days-old major |
| Schema validation | Zod 4 ADOPT | Single source for boundary validation, TS types, env, and OpenAPI generation |
| OpenAPI gen + UI | `zod-openapi` + Scalar (standalone asset, locally served) ADOPT | Framework-agnostic Zod→OpenAPI; Scalar renders `openapi.json` without CDN at dashboard runtime |
| DB layer + migrations | Drizzle ORM (`bun-sqlite`, sync) ADOPT runtime; drizzle-kit dev-only; boot migrator hand-rolled over generated SQL | Pure-TS zero-dep runtime driver wrapper; generated migration SQL applied by the server-store boot migrator (blueprint plan preserved) |
| Env/config | Zod schema over `Bun.env` ADOPT | Same library already adopted; envalid adds nothing |
| Logging + redaction | LogTape + `@logtape/redaction` ADOPT | Zero-dep core, Bun/Deno/Node, built-in redaction/pseudonymisation; Pino breaks under `--compile` transports [DOC] |
| IDs | `Bun.randomUUIDv7()` ADOPT | Built-in monotonic RFC 9562 v7, ideal for PK ordering/index locality |
| Crypto/HMAC/AES-GCM/password | Built-ins (`node:crypto`, `Bun.CryptoHasher`, `Bun.password`, WebCrypto) ADOPT | All primitives the wire spec needs exist in-runtime; `jose`/JWT REJECT (opaque tokens per ADR-003) |
| QR (pairing) | `uqr` ADOPT | Zero-dep universal QR → SVG string for the dashboard browser; compile-safe |
| Phone (E.164) | `libphonenumber-js` (`max` metadata for validation) ADOPT | Real numbering-plan validation/normalisation beats a regex; see provenance caveat §10 |
| Rate limiting | Hand token-bucket (~40 lines) ADOPT | Wire spec is a simple per-key bucket (600/min, burst 60); candidate libs are framework-coupled |
| Cron/scheduler | `Bun.cron` ADOPT for ≥1 min jobs + `setInterval` for the 30 s sweepers | Cron expressions are minute-granular — they cannot express 30 s ticks [DOC] |
| WebSocket | `Bun.serve` WS pub/sub (built-in) ADOPT | Native topic pub/sub matches `WS.account-topic`; no `ws` package needed |
| Error types | Hand `AppError` class ADOPT | ~30 lines; envelope `{error:{code,message}}` is already frozen in wire.md |
| Observability | Built-in counters + hand `/metrics` ADOPT now; `@opentelemetry/api` manual spans ADOPT-LATER | Auto-instrumentation patches modules and instruments nothing inside a compiled executable [DOC] |
| Backup/integrity | SQLite `VACUUM INTO` + `PRAGMA integrity_check`, `db.serialize()` ADOPT | In-engine, atomic, no tooling dependency |
| Seeding/fixtures | Hand seed script over store repos + `bun:test` fixtures ADOPT | Seeding must exercise the real repo layer; a faker lib buys nothing |
| Compile (`bun build --compile`) | All adopted runtime deps are pure JS/TS, zero-dep or dep-light | Only flagged natives are dev-only (drizzle-kit/esbuild, TypeScript platform pkgs) or rejected (better-sqlite3, Pino transports) |
| TS tooling | `typescript` (dev) + `@types/bun` ADOPT; Biome ADOPT-LATER (optional devDep) | Strict checking is build-time only; `@types/bun` 1.5.0 matches Bun 1.5.0 |

---

## 1. HTTP framework — `Bun.serve` routes vs Hono

**Built-in.** `Bun.serve({ routes, fetch, websocket, error })`: `routes` object (static `Response`, `:param`, per-method objects, wildcards) requires Bun ≥1.2.3; `fetch` is the fallback; handlers get typed `BunRequest<path>` params; `server.reload()` hot-swaps `fetch/error/routes/websocket` [DOC https://bun.com/docs/runtime/http/server]. Bun version baseline is 1.5.0 (2026-12-18) [DOC research-versions.md §11]. Default idle timeout 10 s (max 255, `server.timeout(req,0)` per request) — relevant to long handlers, set explicitly [DOC same page]. WebSocket `data` typing uses `websocket: { data: {} as MyData }`; the old `Bun.serve<MyData>` generic was removed [DOC https://bun.com/docs/runtime/http/websockets].

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `Bun.serve` routes (built-in) | Bun 1.5.0, 2026-12-18, https://github.com/oven-sh/bun/releases [DOC] | MIT (Bun) | Active; routes API stable since 1.2.3 | Native; zero deps; ideal compile target | **ADOPT** — typed routes + per-method handlers cover the frozen route table; the only framework code needed is a ~30-line auth/error wrapper (already specified in server-api.md). |
| `hono` | 5.0.3, 2026-12-14, https://registry.npmjs.org/hono [DOC] | MIT | Very active, but v5.0.0 shipped 2026-12-08 — days old at research date | Pure JS/ESM, Bun-supported via `app.fetch`/`export default` [DOC https://hono.dev/docs/getting-started/bun]; `engines.node >=22.12.0` (informational under Bun) | **REJECT-now** — earns its place only if middleware/OpenAPI coupling is wanted; unjustified framework risk for a fresh major (ESM-only, runtime adapters split to `@hono/*`, signed-cookie break, removed APIs) [DOC https://hono.dev/docs/guides/migrating-to-v5]. Revisit after v5 soaks. |
| `@hono/bun` | 1.0.2, 2026-12-14, https://registry.npmjs.org/@hono%2fbun [DOC] | MIT | Active (tracks Hono 5) | Bun-only `serveStatic` [DOC hono.dev Bun page] | **ADOPT-LATER** (only if Hono is ever adopted) — static-file serving for the dashboard; with `Bun.serve`, static routes/`Bun.file` cover this. |

Notes: server-api.md already freezes `Bun.serve` routes + `fetch` fallback, device-token → API-key → admin-session auth order, and WS `data={deviceId}` — all still valid against Bun 1.5 docs [DOC]. If Hono is later adopted, note Hono's body-limit middleware interacts with `Bun.serve`'s own request-body limit (413 before Hono sees it) [DOC https://hono.dev/docs/getting-started/bun]. Relay caps bodies at 64 KB in its own layer (wire.md), above both defaults' concern.

## 2. Schema validation — Zod vs Valibot vs Arktype vs hand-rolled

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `zod` | 4.6.7, 2026-10-12, https://registry.npmjs.org/zod [DOC] | MIT | Active (modified 2026-12-12); dominant ecosystem | Zero deps, pure TS. **Compile caveat:** under AOT (`bun compile`, experimental) Zod 4 generates code via `new Function` and Bun docs prescribe `z.config({ jitless: true })` before creating schemas [DOC https://bun.com/docs/compiler/compatibility]; stable `bun build --compile` keeps the JIT and is unaffected [DOC research-versions.md §12]. | **ADOPT** — one schema source drives boundary validation (R-API-002), TS DTO types, env parsing (§5), and OpenAPI generation (§3); a hand combinator set re-implements error paths and drifts from the wire spec. |
| `valibot` | 1.6.0, 2026-12-04, https://registry.npmjs.org/valibot [DOC] | MIT | Active; smaller bundle via modular imports | Zero deps, pure TS; peer `typescript >=5` [DOC registry]. No mature Zod-to-OpenAPI equivalent verified in this pass [UNVERIFIED] | **REJECT** — technically fine, but loses the OpenAPI-generation ecosystem that is half the reason to adopt a schema lib here. |
| `arktype` | 3.0.11, 2026-12-18, https://registry.npmjs.org/arktype [DOC] | MIT | Active, but 3.0.x is a brand-new major (published 2 days before research) | Zero deps, pure TS [DOC registry]; code-generation behaviour under `--compile` not verified [UNVERIFIED] | **REJECT** — fresh-major risk and no verified OpenAPI path beat Zod's incumbency for this project. |
| Hand-rolled combinators (server-api.md §12 proposal) | n/a | n/a | n/a | Trivially compatible | **REJECT** — superseded by Zod ADOPT above; ~20 endpoints × nested bodies/part-report schemas is past the point where hand-rolled `.parse` helpers stay cheaper than the lib. Keep hand-rolled only for the two regex-level checks already frozen in wire.md (E.164 syntax pre-check, Idempotency-Key charset). |

## 3. OpenAPI generation + UI

Requirement from wire/server units: regenerate the spec whenever a route/schema changes (server-api.md §8); dashboard is a browser app, LAN/offline-capable, so the docs UI must be served locally, not from a CDN — the machine running Relay may have no internet. [PROPOSED constraint]

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `zod-openapi` (samchungy) | 6.0.3, 2026-11-24, https://registry.npmjs.org/zod-openapi [DOC] | MIT | Active | Zero deps [DOC registry]; peer `zod ^4.0.0` ✓; `engines.node >=22.14.0` informational | **ADOPT** — framework-agnostic Zod→OpenAPI v3 conversion pairs with `Bun.serve` routes (no Hono coupling). |
| `@asteasolutions/zod-to-openapi` | 9.3.0, 2026-12-15, https://registry.npmjs.org/@asteasolutions%2fzod-to-openapi [DOC] | MIT | Active | Dep `openapi3-ts` only; peer `zod ^4.0.0` ✓ | **ADOPT-LATER / underlying** — this is the engine `@hono/zod-openapi` wraps; pick `zod-openapi` directly unless Hono is adopted. Do not adopt both. |
| `@hono/zod-openapi` | 1.6.4, 2026-12-04, https://registry.npmjs.org/@hono%2fzod-openapi [DOC] | MIT | Active | Deps `@hono/zod-validator`, `@asteasolutions/zod-to-openapi ^9.1.0`, `openapi3-ts`; peers `zod ^4.0.0`, `hono >=4.10.0` [DOC registry] | **REJECT-now** — only earns its place inside a Hono app, which §1 rejects for now. |
| `@scalar/hono-api-reference` | 0.12.34, 2026-12-18, https://registry.npmjs.org/@scalar%2fhono-api-reference [DOC] | MIT | Very active | HTML-only middleware, runs on Bun [DOC https://scalar.com/products/api-references/integrations/html-js family]; peer `hono ^4.12.5 \|\| ^5.0.0` | **REJECT (as packaged)** — Hono-coupled; use the standalone Scalar asset instead (next row). Adopt only if Hono returns. |
| `@scalar/api-reference` (standalone asset) | 1.89.0, 2026-12-18, https://registry.npmjs.org/@scalar%2fapi-reference [DOC] | MIT | Very active | Full package unpacks to ~55 MB (Vue app) [DOC registry `dist.unpackedSize`]; the self-contained `standalone.min.js` browser build (~3.7 MB) can be served as a static asset with no bundler, and Scalar states CDN loading is optional with a pinned-version URL [DOC https://scalar.com/products/api-references/integrations/html-js; GitHub discussion scalar/scalar #9777]. Embedding that one file into a compiled binary needs a spike [UNVERIFIED]. | **ADOPT (asset only)** — serve the pinned standalone build locally next to the generated `openapi.json`; point it at `/openapi.json`. Do not bundle the Vue sources into the server. Alternatives rejected: `@hono/swagger-ui` 0.6.3 (2026-12-04, MIT, https://registry.npmjs.org/@hono%2fswagger-ui [DOC]) — Hono-coupled and Swagger UI's heavier classic UX; `swagger-ui-dist` 5.36.0 (2026-11-23, Apache-2.0 [DOC]) — same asset-serving trick possible but no advantage over Scalar here. |

## 4. DB layer + migrations — Drizzle vs Kysely vs hand SQL on `bun:sqlite`

**Built-in.** `bun:sqlite`: sync API, prepared statements (cached per SQL string), `db.transaction(fn)` (sync fn; nested → savepoints; `.deferred/.immediate/.exclusive`), WAL via `PRAGMA journal_mode=WAL` + `synchronous=NORMAL` recommended, `strict:true` option throws on missing named params, `serialize()/Database.deserialize()`, macOS system-SQLite WAL sidecar cleanup via `fileControl` + checkpoint-truncate [DOC https://bun.com/docs/runtime/sqlite].

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `drizzle-orm` (`drizzle-orm/bun-sqlite`) | 0.45.4, 2026-10-08, https://registry.npmjs.org/drizzle-orm [DOC] | Apache-2.0 | Active (registry modified 2026-12-12) | **Zero runtime deps** [DOC registry]; official Bun SQLite driver page documents sync `.all()/.get()/.values()/.run()` APIs mirroring better-sqlite3 and passing an existing `bun:sqlite` `Database` as `{ client }` [DOC https://orm.drizzle.team/docs/sqlite/connect-bun-sqlite]. Pure TS → compile-safe. | **ADOPT** — typed schema + query builder over the exact `bun:sqlite` handle server-store.md freezes; sync API preserves the single-writer transaction model (R-DB-002). |
| `drizzle-kit` (migrations/schema-diff CLI) | 0.31.11, 2026-09-21, https://registry.npmjs.org/drizzle-kit [DOC] | MIT | Active | Deps include `esbuild` + `tsx` (esbuild ships a native binary via its install script) [DOC registry deps; esbuild postinstall specifics UNVERIFIED]. **Dev-only** — must never enter the compiled server binary. | **ADOPT-LATER (devDep only)** — use it to generate migration SQL + snapshots; the running server applies migrations with its own boot migrator over embedded numbered SQL (server-store.md §5 plan, `PRAGMA user_version` guard, pre-migration backup) instead of shipping drizzle-kit's migrator + folder layout. Spike: confirm generated SQL matches the frozen `DB.*` DDL in catalogs/data-model.md before committing to kit-generated migrations. |
| `kysely` | 0.29.10, 2026-12-17, https://registry.npmjs.org/kysely [DOC] | MIT | Very active | Zero deps, but its **built-in SQLite dialect uses the `better-sqlite3` driver** [DOC https://kysely.dev/docs/getting-started] — a native Node addon, wrong direction for Bun/compile. A Bun dialect exists only as third-party `kysely-bun-sqlite` 0.4.0 (2025-05-12, peer `kysely ^0.28.2` vs latest 0.29.10 — stale peer range) [DOC registry]. | **REJECT** — would need an unmaintained-abstraction dialect to sit on `bun:sqlite`; Drizzle's first-party driver is strictly better supported here. |
| Hand SQL only (prepared statements + repo functions) | n/a (built-in) | n/a | n/a | Native | **ADOPT-LATER (fallback)** — server-store.md's repo-function design works either way; if Drizzle's sync API fights the frozen ergonomics during build, dropping to hand SQL behind the same repo interfaces is a contained change. Keep repo interfaces driver-agnostic from day one. |
| `better-sqlite3` (for contrast) | 13.2.0, 2026-11-14, https://registry.npmjs.org/better-sqlite3 [DOC] | MIT | Active | **Native Node addon** (`node-addon-api` dep; `.node` binary) — Bun can embed `.node` addons under `--compile` [DOC https://bun.com/docs/compiler/executables] but there is no reason to: `bun:sqlite` supersedes it. | **REJECT** — native dep with zero upside over the built-in. |

## 5. Env/config validation

`Bun.env` ≡ `process.env`; Bun auto-loads `.env` files — in a compiled executable, `.env` autoload happens only if enabled at build time, so the compiled server must read real environment variables (or ship `--env-file` handling explicitly) [DOC research-versions.md §12; https://bun.com/docs/compiler/compatibility]. Frozen config keys: `CFG.port/host/tls_*/lan_mode/log_level/db_path/retention_days/auth_admin_password/webhook_master_key/public_url/sms_per_minute_default/message_ttl_seconds/max_send_attempts` (units + wire.md). First boot must refuse to start without a ≥12-char admin password in non-LAN mode (wire.md) — a startup schema check, not a per-request concern.

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| Zod schema over `Bun.env` (already adopted, §2) | `zod` 4.6.7 [DOC §2] | MIT | — | Pure TS | **ADOPT** — parse-and-freeze once at boot, fail loud with field-level errors; ~40 lines of schema. Reuse the same lib as boundary validation. |
| `envalid` | 9.0.0, 2026-10-23, https://registry.npmjs.org/envalid [DOC] | MIT | Active | Zero deps; `engines.node >=22` informational | **REJECT** — duplicates exactly what the adopted Zod schema does; a second validation idiom in one codebase costs more than it saves. |

## 6. Structured logging + redaction — LogTape vs Pino vs consola vs custom

Hard requirement: R-API-003 log redacted; tokens/secrets/bodies must never reach logs (wire.md: webhook secrets, device credentials `rt_dev_…`, pairing secrets). Logs go to stdout/stderr (systemd/journald capture) in production. [PROPOSED deployment shape]

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `@logtape/logtape` | 2.4.3, 2026-11-26, https://registry.npmjs.org/@logtape%2flogtape [DOC] | MIT | Active (2.4.x line current) | **Zero deps** [DOC registry]; explicitly targets Deno/Node/Bun/browsers/edge; `configure()` at entrypoint only, `getLogger(["relay","server"])` at call sites [DOC https://logtape.org/manual/sinks]. Pure TS → compile-safe. | **ADOPT** — hierarchical categories map 1:1 onto Relay units (`relay.db`, `relay.webhooks`, …); built-in console/stream sinks + formatters; zero-dep core keeps the compiled binary honest. |
| `@logtape/redaction` | 2.4.3, 2026-11-26, https://registry.npmjs.org/@logtape%2fredaction [DOC] | MIT | Active (same release train) | Zero deps; peer `@logtape/logtape ^2.4.3` [DOC registry] | **ADOPT** — `redactByField[Async]` + keyed-HMAC `createHmacPseudonymizer` (Web Crypto) gives stable pseudonyms for phone numbers/device ids without ever logging originals [DOC https://logtape.org]. Pair with a field-pattern list (`*token*`, `*secret*`, `*body*`, `authorization`, `to`, `from`). |
| `@logtape/file` / `@logtape/pretty` | 2.4.3 each, 2026-11-26, https://registry.npmjs.org/@logtape%2ffile [DOC] | MIT | Active | Zero deps [DOC registry] | **ADOPT-LATER** — file sink only if logs must land on disk beside stdout; pretty formatter is dev-only convenience. Default production sink: stderr console sink with structured formatter, captured by the service manager. |
| `pino` | 10.4.0, 2026-10-02, https://registry.npmjs.org/pino [DOC] | MIT | Active, fast | Deps include `thread-stream`, `sonic-boom`, `atomic-sleep` (worker-thread transports); **Bun's official compile-compatibility page lists `pino.transport()` worker startup as a known compiled-executable breakage** requiring extra entrypoints or `pino.destination()` [DOC https://bun.com/docs/compiler/compatibility]. | **REJECT** — fastest logger, wrong binary story: worker-file transports fight `bun build --compile`, and Relay's log volume (single-operator SMS gateway) does not need Pino-class throughput. |
| `consola` | 3.4.2, 2025-03-18, https://registry.npmjs.org/consola [DOC] | MIT | Quiet since Mar 2025 | Zero deps, universal | **REJECT** — pretty-console oriented; no structured-JSON sink discipline or redaction story (would hand-roll both anyway). |
| Custom ~60-line JSON logger over `console` | n/a | n/a | n/a | Native | **REJECT** — LogTape core is already near that size of commitment and brings tested category filtering + redaction; custom would be re-implementing §6's adopted row. (Bun itself ships no structured logger [DOC research-versions.md §13].) |

## 7. IDs — UUIDv7 built-in?

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `Bun.randomUUIDv7()` (built-in) | Bun 1.5.0 [DOC §1] | MIT (Bun) | — | Native. Monotonic (12-bit counter reseeded per ms, bumps timestamp on rollover, RFC 9562 §6.2); encodings hex/base64/base64url/Buffer [DOC https://bun.com/docs/runtime/utils; https://bun.com/reference/bun/randomUUIDv7]. | **ADOPT** — sequential PKs give index locality + stable `ORDER BY id` tie-breaking for claim FIFO (`scheduled_at, id`, wire.md); `crypto.randomUUID()` (v4) remains the portable fallback for non-Bun test contexts. |
| `uuid` | 14.0.3, 2026-10-10, https://registry.npmjs.org/uuid [DOC] | MIT | Active | Zero deps, pure TS | **REJECT** — the built-in already does v7 better (monotonic counter semantics); the package earns its place only on runtimes without `Bun.randomUUIDv7`. |
| `nanoid` 6.0.2 (2026-10-05) / `ulid` 3.0.2 (2025-11-30) [DOC registry] | see name col. | MIT | Active | Zero-dep pure TS | **REJECT** — wire.md freezes UUID-text PKs (`DB.messages` PK uuid text; `device_id` server-issued UUID); introducing a second ID format splits every boundary schema for no gain. |

Random tokens/secrets (API keys `rt_live_…` = 32 random bytes b64url, pairing secret 16 B, webhook secret 32 B — wire.md): built-in `crypto.getRandomValues` / `node:crypto` `randomBytes` ADOPT; no library needed. [DOC node:crypto surface, https://bun.com/reference/node/crypto]

## 8. Crypto / HMAC / AES-GCM / passwords — built-in surface

| Primitive | Built-in API | Evidence | Verdict within aspect |
|---|---|---|---|
| SHA-256 hash (token lookup hash, body hash, idempotency fingerprint) | `Bun.CryptoHasher("sha256")` or `node:crypto` `createHash` | Hardware-accelerated (BoringSSL); `Bun.hash` is the non-cryptographic Wyhash — do not confuse [DOC https://bun.com/docs/runtime/hashing] | ADOPT built-in |
| HMAC-SHA256 (webhook `X-Relay-Signature`, session cookie) | `new Bun.CryptoHasher("sha256", key)` HMAC mode, or `node:crypto` `createHmac` | HMAC instance is single-use (throws on reuse after `digest()`); `node:crypto` Hmac implemented natively in Bun ≥1.2.5 [DOC hashing page; Bun 1.2.5 blog via search] | ADOPT built-in; verify against the frozen wire.md test vector (`v1=eb2cb5…`) in a unit test at build time |
| AES-256-GCM (stored webhook secrets `secret_enc`) | `node:crypto` `createCipheriv/createDecipheriv` (Bun Node-compat) / WebCrypto `subtle` | `node:crypto` implemented by Bun [DOC https://bun.com/reference/node/crypto]; exact GCM test in compiled binary [UNVERIFIED — spike at build] | ADOPT built-in |
| Admin password hashing | `Bun.password.hash()` default **argon2id** (PHC), `verify()`; bcrypt also available | [DOC research-versions.md §12; https://bun.com/docs/runtime/hashing] | ADOPT built-in if password-at-rest hashing is introduced; note wire.md currently specifies HMAC session cookies + env-supplied admin password (≥12 chars, refuse-start rule) with no stored password hash — adding `Bun.password` storage is a design change for the auth unit, not a library decision |
| JWT (`jose` 6.3.1, 2026-12-08, MIT, https://registry.npmjs.org/jose [DOC]) | n/a | Zero-dep, pure TS, Bun-fine | **REJECT** — ADR-003 already chose opaque tokens + server-side lookup hash (simpler revocation, matches `lookup_hash` freeze); JWT would re-open a decided ADR for no requirement. |

## 9. QR code generation (dashboard pairing QR)

Requirement: render `qr_payload` (`relay://pair?v=1&…`, wire.md) as a QR the phone camera can scan, inside the dashboard web UI. SVG string injected into the page is the simplest robust path (no canvas, no PNG pipeline). [PROPOSED]

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `uqr` | 0.1.3, 2026-04-03, https://registry.npmjs.org/uqr [DOC] | MIT | Active-ish (UnJS org); pre-1.0 **version maturity risk** — API surface small (`renderSVG(text, options)`, ANSI/Unicode/SVG) [DOC https://github.com/unjs/uqr] | Zero deps, ESM, tree-shakable, universal runtime [DOC registry/readme] | **ADOPT** — zero-dep pure ESM, SVG output drops straight into the dashboard; pin exact version and snapshot-test one known payload→SVG vector to guard the 0.x API. |
| `qrcode` (node-qrcode) | 1.5.4, 2024-08-05, https://registry.npmjs.org/qrcode [DOC] | MIT | **Stale** — no release since Aug 2024 | Deps `pngjs`, `yargs`, `dijkstrajs`; server PNG path typically wants canvas | **REJECT** — dormant + heavier than the job; SVG-via-uqr is strictly less machinery. |
| `qrcode-generator` | 2.0.4, 2025-08-07, https://registry.npmjs.org/qrcode-generator [DOC] | MIT | Quiet since Aug 2025 | Zero deps, pure JS | **ADOPT-LATER (fallback)** — if `uqr` 0.x churn bites, this older stable line is the drop-in alternative behind one `renderPairingQr()` helper. |

## 10. E.164 phone validation / normalisation

Wire.md freezes: server-side zero-dep syntax validator `^\+[1-9]\d{7,14}$` **and** normalisation via libphonenumber (≥9.0) before send; phone `divideMessage` is authoritative for segmentation, server replays `part_count`. So the library's job is: parse national/international input → E.164, validate possibility/validity against numbering plans, format. A regex cannot do national-format normalisation — that is the earn-its-place test.

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `libphonenumber-js` | 1.13.19, 2026-12-17, https://registry.npmjs.org/libphonenumber-js [DOC] | MIT | Very active (released 3 days before research; registry modified same day) | Zero deps, pure JS data+code [DOC registry]; default `min` metadata (~80 kB) lacks precise validation regexes — **validation requires the `max` metadata set** (~145 kB) [DOC https://github.com/catamphetamine/libphonenumber-js readme via search]. Tree-shaking/base64 of metadata under `--compile` needs the usual asset check [UNVERIFIED spike]. | **ADOPT** — use `max` metadata entrypoint for `isValidPhoneNumber`/`parsePhoneNumber`; keep the frozen regex as a cheap pre-check. **Provenance caveat:** the package describes itself as a rewrite of Google's Android libphonenumber and ships derived numbering-plan metadata — it is a pure offline data/code library (no Google service, no network, no telemetry), so it does not violate the no-Google-*services* constraint (R-GOOGLE-001 targets FCM/push/data collection); if the constraint is read as "no Google-derived code at all", fall back to regex-syntax-only + phone-side normalisation and accept weaker national-format handling. Record the reading in the ADR. |
| `google-libphonenumber` | 3.2.49, 2026-12-06, https://registry.npmjs.org/google-libphonenumber [DOC] | (MIT AND Apache-2.0) | Active-ish (Google's Java port, JS build) | Zero deps; `prepare` script present in package metadata (build-time only) [DOC registry] | **REJECT** — same provenance question with a clunkier API and no ecosystem advantage over `libphonenumber-js`; adopting the Google-branded package also risks misreading against the hard constraint. |

## 11. Rate limiting

Frozen behaviour (wire.md): API bucket per key 600/min burst 60 → 429+`Retry-After`; device SMS pacing `sms_per_minute` continuous-refill bucket in-memory (restart resets, documented). No built-in limiter exists in Bun (docs show hand-rolled window examples) [DOC research-versions.md §13].

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| Hand token-bucket (~40 lines, `Map<key,{tokens,updatedAt}>` + refill) | n/a | n/a | n/a | Native | **ADOPT** — the frozen semantics are one bucket algorithm; a library would still need this exact shape wired per-key/per-device. |
| `hono-rate-limiter` | 0.5.5, 2026-12-20, https://registry.npmjs.org/hono-rate-limiter [DOC] | MIT | Active (same-day publish) | Peer `hono ^4.10.8 \|\| ^5.0.0` + dep `unstorage` [DOC registry] — drags a storage abstraction Relay doesn't need | **REJECT** — framework-coupled; earns nothing over the hand bucket on `Bun.serve`. |
| `express-rate-limit` | 8.7.6, 2026-12-10, https://registry.npmjs.org/express-rate-limit [DOC] | MIT | Active | Peer `express >=4.11` [DOC registry] | **REJECT** — Express-only by construction. |

## 12. Cron / scheduler — verifying `Bun.cron`

Fetched in full 2026-12-20 [DOC https://bun.com/docs/runtime/cron]:

- **In-process**: `Bun.cron(expr, handler, {tz})` returns a `CronJob` handle (`stop/ref/unref`, `Disposable`); standard 5-field expressions + nicknames; **no-overlap guarantee** (next fire computed after the handler's promise settles); errors follow `setTimeout` semantics (`uncaughtException`/`unhandledRejection` — attach listeners or the process exits 1).
- **`Bun.cron.parse(expr, relativeDate, {tz})`** → next matching `Date|null` (searches 8 years).
- **OS-level**: `Bun.cron(path, schedule, title)` registers crontab/launchd/Task-Scheduler jobs — **throws inside a standalone compiled executable** (the job would re-run the binary); Windows has a 48-trigger cap and is unsupported in Windows containers.
- **Granularity**: minute field minimum — `*/1 * * * *` is the fastest possible cadence. **30-second ticks are inexpressible.**

Relay's timers (wire.md): sweeper 30 s (lease expiry, `sending`→`unknown`, presence transitions), webhook drain 30 s, retention daily (`EP.retention-tick`). Therefore:

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| `Bun.cron` (in-process) | Bun 1.5.0 [DOC] | MIT (Bun) | — | Native; compile-safe (in-process form) | **ADOPT for ≥1 min schedules** (retention tick, any hourly/daily housekeeping) — no-overlap semantics are exactly right for sweepers. |
| `setInterval` hand scheduler (30 s ticks) | n/a (JS built-in) | n/a | n/a | Native | **ADOPT for the 30 s sweeper/drain** — guard re-entry with an in-flight flag (or chain `setTimeout` after completion) to keep Bun.cron's no-overlap property by hand. |
| `node-cron` 4.6.0 (2026-07-05, ISC, https://registry.npmjs.org/node-cron [DOC]) / `toad-scheduler` 4.2.0 (2026-09-05, MIT, dep `croner`; https://registry.npmjs.org/toad-scheduler [DOC]) / `cron-parser` 5.10.7 (2026-11-25, MIT, dep `luxon`; https://registry.npmjs.org/cron-parser [DOC]) | see name col. | see name col. | Active | Pure JS, Bun-fine | **REJECT all** — every one has the same minute-granularity ceiling for the 30 s jobs, and the ≥1 min jobs are native `Bun.cron`; a dependency here buys nothing. |

Revision required in blueprint text: server-store.md §6 / wire.md say "daily Bun.cron" (fine) but "`EP.sweeper-tick`, Bun.cron 30s" (wire.md) and "webhook drain cron 30s" must be reworded to a 30 s interval timer with `Bun.cron` reserved for minute-plus schedules.

## 13. WebSocket — verifying built-in pub/sub

Fetched [DOC https://bun.com/docs/runtime/http/websockets; https://bun.com/docs/runtime/http/server]: `server.upgrade(req, {data})` in `fetch`; one shared `websocket` handler object per server (`open/message/close/drain/ping/pong/error`, all optional); `ws.subscribe(topic)`, `ws.publish(topic,msg)` (excludes self), `server.publish(topic,msg)` (all subscribers, compress-by-default), `server.subscriberCount(topic)`; `publish` returns send status (0 dropped, -1 backpressure, bytes sent) — map cleanly onto wire.md's "slow consumer → drop + rely on pull"; per-connection `backpressureLimit`/`closeOnBackpressureLimit`, `idleTimeout`, `perMessageDeflate` configurable; upgrade is HTTP/1.1-only (matters only if experimental `http2/http3` were ever enabled) [DOC server page].

| Candidate | Latest stable (date, source) | License | Maintenance | Bun/compile | Verdict |
|---|---|---|---|---|---|
| Built-in `Bun.serve` WebSocket pub/sub | Bun 1.5.0 [DOC] | MIT (Bun) | — | Native | **ADOPT** — native topics match `WS.account-topic` (doorbell `event=+:ids` + `message.updated` DTOs) with zero deps; keep the in-memory `device_id → ws` map only for targeted sends/`subscriberCount` checks, publishes go through topics as server-api.md §6 specifies. |
| `ws` package | not fetched this pass | — | — | Node-API emulation layer | **REJECT without version claim** — the built-in pub/sub removes its raison d'être; no version is asserted here because none was verified [UNVERIFIED by omission, deliberate]. |

## 14. Error types

Frozen envelope: `{error:{code,message}}` with `ERR.*` codes (catalogs/errors.md via server-api.md §4); domain errors are already enumerated as tokens (e.g. `ERR.queue-backpressure`, `ERR.pairing-invalid`, `ERR.payload-too-large`).

| Candidate | Verdict |
|---|---|
| Hand `AppError extends Error { code, httpStatus, details? }` + one `error()` handler in `Bun.serve` mapping `AppError → envelope`, unknown → 500 logged with stack (redacted identifiers) | **ADOPT** — ~30 lines; the envelope freeze means any error library would be wrapped into this exact shape anyway. Keep `instanceof` checks (Bun compile docs warn against matching on `error.message` across compiled boundaries [DOC https://bun.com/docs/compiler/compatibility]). |
| `http-errors` / VError-style packages | **REJECT (no verified version)** — not fetched this pass [UNVERIFIED]; nothing in the frozen spec needs them. |

## 15. Observability — OpenTelemetry / metrics

Bun ships server counters (`server.pendingRequests`, `server.pendingWebSockets`, `server.subscriberCount`) and `process` metrics are reachable without a library [DOC https://bun.com/docs/runtime/http/server]. Bun has no built-in tracing [DOC research-versions.md §13 absence]. On the compile side, Bun's compatibility page states tracers that patch modules (OpenTelemetry's model) **instrument nothing** inside a compiled executable [DOC https://bun.com/docs/compiler/compatibility] — auto-instrumentation is therefore a non-starter for the compiled deployment shape; manual spans via the API are the only honest path, and even those need a compile spike [UNVERIFIED].

| Candidate | Latest stable (date, source) | License | Maintenance signal | Bun / `--compile` compat | Verdict |
|---|---|---|---|---|---|
| Hand `/metrics` (Prometheus text) over built-in counters + store counters (queue depth by state, webhook pending, claim latency) | n/a | n/a | n/a | Native | **ADOPT now** — the operator is single-tenant self-host; counters that answer "is the queue draining" beat a telemetry pipeline nobody runs. |
| `@opentelemetry/api` | 1.10.0, 2026-10-20, https://registry.npmjs.org/@opentelemetry%2fapi [DOC] | Apache-2.0 | Active (CNCF) | API-only, zero-dep; manual spans need an SDK to export anywhere | **ADOPT-LATER** — add manual spans around claim/report/webhook-delivery **when** an exporter target exists; until then the API alone is dead weight. |
| `@opentelemetry/sdk-node` + auto-instrumentations | `sdk-node` 0.303.0, 2026-12-16; `@opentelemetry/auto-instrumentations-node` 0.85.0, 2026-12-16 (https://registry.npmjs.org/@opentelemetry%2fsdk-node [DOC]) | Apache-2.0 | Very active | Node-targeted SDK (resource detectors, `async_hooks` context); runs under `bun run` per third-party compat reports [UNVERIFIED — not a primary source], but module-patching instrumentation does nothing in compiled executables [DOC Bun compat page] | **REJECT-now** — heavyweight, Node-shaped, and its core mechanism is void in the compiled deployment; revisit only for a non-compiled deployment with a real collector. |
| `prom-client` | 15.1.3, 2024-06-27, https://registry.npmjs.org/prom-client [DOC] | Apache-2.0 | **Dormant** — latest stable is 18 months old at research date | Pure JS, Bun-fine | **REJECT** — stale, and the hand `/metrics` above is ~40 lines against frozen counter needs. |

## 16. Backup / integrity tooling

| Approach | Evidence | Verdict |
|---|---|---|
| `VACUUM INTO 'file.db'` (online, transactional copy of a live WAL database) + `PRAGMA integrity_check` / `quick_check` on boot and pre-migration | SQLite docs: `VACUUM INTO` makes a vacuumed copy of a live database, designed for backup/archival [DOC https://sqlite.org/backup.html; https://sqlite.org/lang_vacuum.html] | **ADOPT** — pre-migration backup (server-store.md §5) becomes one `VACUUM INTO` call; keep N timestamped backups beside `CFG.db_path`. |
| `db.serialize()` / `Database.deserialize()` | Transfers DB contents to/from memory via `sqlite3_serialize` [DOC https://bun.com/docs/runtime/sqlite] | **ADOPT (secondary)** — useful for test snapshots/clone-in-memory; not the backup mechanism (whole DB in RAM). |
| External backup tooling (`sqlite3` CLI `.backup`, litestream-rs, etc.) | not fetched this pass | **ADOPT-LATER [UNVERIFIED]** — operator-run cron + `VACUUM INTO` covers MVP; revisit if off-site replication becomes a requirement. No version asserted. |

## 17. Seeding / fixtures

| Approach | Verdict |
|---|---|
| Hand `seed.ts` (run under `bun run`, exercises the same repo functions as production, deterministic IDs/timestamps injected) + `bun:test` fixtures building in-memory DBs per suite | **ADOPT** — fixtures must prove the *real* store layer (constraints, claim race, migration up/down per server-store.md §10); a data-faker would only generate rows the repos might reject. `bun test` is the built-in Jest-compatible runner (5 s default per-test timeout, `--check` type-checks from 1.4.3) [DOC research-versions.md §12]. |
| `@faker-js/faker` et al. | **REJECT (no verified version)** — not fetched [UNVERIFIED]; phone numbers in fixtures must be valid numbering-plan numbers anyway (use libphonenumber-valid test vectors). |

## 18. Bundle/compile implications — `bun build --compile`

Official position [DOC https://bun.com/docs/compiler/executables; https://bun.com/docs/compiler/compatibility; research-versions.md §12]:

- `bun build --compile` bundles all imported files/packages **plus the Bun runtime** into one binary; all built-in `bun:`/`node:` APIs supported. Cross-compile targets exist (linux/windows/darwin × x64/arm64, musl variants).
- **Native addons can be embedded** (`.node` via constant `require`, `--asset` for sibling shared libs) — so "native deps break compile" is too strong as a blanket claim; the real cost is fragility (platform-pinned binaries, files the build cannot see). Relay's adopted runtime set avoids natives entirely, which remains the right policy.
- Pitfalls that apply to Relay specifically:
  1. Files read via `Bun.file()`/`node:fs` next to source are **not** auto-embedded — migrations SQL, Scalar's `standalone.min.js`, and `libphonenumber-js` metadata must be imported (text/file attributes) or passed via `--asset`; embedded files are read-only (DB must live outside the binary, e.g. `CFG.db_path` in the working dir) [DOC].
  2. `Bun.cron(path,...)` OS-level form throws in standalone executables — in-process form only (already the plan, §12).
  3. AOT variant (`bun compile`, **experimental** — do not base the blueprint on it [DOC research-versions.md §12]): no JIT, built-ins read-only, Zod 4 needs `z.config({jitless:true})`, module-patching tracers instrument nothing. The stable target is plain `bun build --compile` (JIT retained); record the Zod jitless line as a one-line safeguard if AOT is ever trialled.
  4. Dynamic `import()`/computed paths may not bundle — Relay's routing/validation is static, fine.
- Per-adopted-dep native audit (registry `scripts`/`dependencies` fields, 2026-12-20) [DOC]: `zod` (no deps), `logtape` core + redaction (no deps), `drizzle-orm` (no deps), `zod-openapi` (no deps), `uqr` (no deps), `libphonenumber-js` (no deps) — all pure JS/TS, no install scripts in the runtime set. Flagged natives exist only outside the runtime set: `drizzle-kit`→esbuild (devDep), `typescript` platform binary packages (devDep, §19), rejected `better-sqlite3` and Pino's `thread-stream` worker transports.

## 19. TypeScript strict tooling (build-time only — never in the binary)

| Candidate | Latest stable (date, source) | License | Notes | Verdict |
|---|---|---|---|---|
| `typescript` | 7.1.2, 2026-12-17, https://registry.npmjs.org/typescript [DOC] | Apache-2.0 | Registry shows platform-specific binary packages (`@typescript/typescript-linux-x64`, …) as deps — the 7.x line ships native binaries [DOC registry]. Tool-ecosystem compatibility (drizzle-kit, `@hono/zod-openapi` peers declaring `typescript >=5` elsewhere) at 7.1.2 is **[UNVERIFIED]** — spike `tsc --noEmit` + drizzle-kit generate before pinning. DevDep only; does not affect the compiled binary beyond type-checking. | **ADOPT (devDep, gated on spike)** — strict mode + `noUncheckedIndexedAccess` etc. as tsconfig defaults; if the 7.x line breaks a tool in the chain, pin the newest 6.x/5.x the spike proves (exact pin decided by spike evidence, not here). |
| `@types/bun` | 1.5.0, 2026-12-19, https://registry.npmjs.org/@types%2fbun [DOC] | MIT | Tracks Bun 1.5.0 exactly; wraps `bun-types` 1.5.0 (2026-12-18) [DOC registry] | **ADOPT (devDep)** — type surface for `Bun.serve` routes/`BunRequest<path>`/`bun:sqlite`. |
| `@biomejs/biome` | 2.6.11, 2026-12-12, https://registry.npmjs.org/@biomejs%2fbiome [DOC] | MIT OR Apache-2.0 | Single-binary formatter+linter, devDep only | **ADOPT-LATER (optional devDep)** — one tool instead of ESLint+Prettier pair; purely a DX choice, no runtime consequence. (`oxlint` 1.98.0, 2026-12-14 [DOC registry] exists as an alternative linter; not needed alongside Biome.) |

## Open verifications / spikes (ranked)

1. **30 s timers** — blueprint text ("Bun.cron 30s") must be revised: interval timers for sweeper/drain, `Bun.cron` only ≥1 min (§12). *Spec-fix, not a spike.*
2. **Scalar standalone asset embedding** — prove `standalone.min.js` (pinned 1.89.0 line) serves from the compiled binary (import-with-attribute or `--asset`) with no CDN fetch at runtime (§3). [UNVERIFIED]
3. **libphonenumber-js `max` metadata under `--compile`** — bundle size + whether metadata loads from the embedded graph or needs `--asset` (§10, §18). [UNVERIFIED]
4. **TypeScript 7.1.2 tool chain** — `tsc` strict + drizzle-kit 0.31.11 + `@types/bun` 1.5.0 together; fall back a major if broken (§19). [UNVERIFIED]
5. **drizzle-kit-generated SQL vs frozen DDL** — generate from a TS schema mirroring catalogs/data-model.md and diff; else hand-write migrations and demote drizzle-kit to optional (§4).
6. **AES-256-GCM + HMAC in compiled binary** — run the wire.md webhook test vector and a GCM round-trip inside a `bun build --compile` artefact (§8, §18). [UNVERIFIED]
7. **Hono 5 soak** — if §1's REJECT-now is ever revisited, check `@hono/bun` static-serving + `@hono/zod-openapi` against the wire auth matrix; do not adopt on a days-old major (§1, §3).
8. **uqr 0.x pin** — snapshot one payload→SVG vector in tests; bump deliberately (§9).
