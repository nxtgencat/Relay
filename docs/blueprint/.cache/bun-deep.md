# T6 — Exhaustive Bun feature audit for the Relay server (Bun 1.5.0)

SHA: n/a (greenfield) · Observed: 2026-12-20 · Researcher: implementer subagent T6
Baseline read first: `META.md` (Bun 1.5.0, 2026-12-18), `decisions/ADR-009-dependencies.md`,
`units/server-*.md` (6 units, skimmed in full — they are short), `catalogs/wire.md` (skimmed),
`.cache/libs-server.md` (prior Bun claims), `.cache/research-versions.md` §11–13.

## Method (primary sources only)

- **Docs tree enumeration**: `https://bun.sh/docs/llms.txt` fetched 2026-12-20 [DOC] — the full
  index (~200 pages: runtime, pm, bundler, test, guides). Every area named in the task and every
  llms.txt section is covered below (§1–§20); the guides-only rows are grouped in §20.
- **Feature pages fetched 2026-12-20** [DOC]: `runtime/http/{server,websockets,routing,tls,metrics}`,
  `runtime/{sqlite,sql,redis,s3,cron,environment-variables,bunfig,file-io,streams,glob,hashing,utils,
  shell,child-process,watch-mode,transpiler,ffi,workers,archive,cookies,csrf,secrets,web-apis,bun-apis,
  globals,nodejs-compat,debugger,networking/{tcp,udp,dns,fetch}}`, `bundler/{index,executables,plugins}`,
  `compiler/{executables,compatibility}`, `pm/{workspaces,catalogs,bunx}`, `test/{index,code-coverage,parallel}`,
  `guides/{process/argv,process/os-signals,runtime/codesign-macos-executable}`, `runtime/templating/init`.
  (Docs now also serve under bun.com; bun.sh URLs below redirect/alias to the same pages.)
- **Blog/release timeline**: `https://bun.sh/blog` index fetched 2026-12-20 [DOC] — per-version
  one-line summaries for 1.2–1.5 used for "introduced-in" claims; `https://bun.sh/blog/bun-v1.5.md`
  fetched in full [DOC, frontmatter date 2026-12-18]; `https://github.com/oven-sh/bun/releases`
  fetched [DOC] — Bun v1.5.0 "18 Dec", commit `9749a87`, assets dated 2026-12-18T12:16Z.
- **Local binary spot-checks** [DOC `bun --help` / `bun build --help` / `bun test --help` / `bun -e` on the
  installed Bun 1.5.0, 2026-12-20]: version `1.5.0+9749a871a`; `typeof Intl === "object"`,
  `Bun.{SQL,redis,s3,Archive,CSRF,secrets,cron,password}` present; SQLite `Bun.SQL` query returns
  `{x:1}` with `count/command` metadata. Local checks are used only for presence/flags, never for
  semantics ([UNVERIFIED] where a docs page was not fetched).
- Tags: `[DOC]` = stated on a primary page above; `[UNVERIFIED]` = could not verify from a primary
  source this pass (reason stated). Dates given as "checked 2026-12-20" are the observation date;
  release dates are given only where a primary source stated them.
- Verdicts: `ALREADY-USED` = in the blueprint units/ADR-009 already; `ADOPT-NOW` = add to blueprint
  now; `ADOPT-LATER` = right feature, gated on a spike/trigger; `REJECT` = do not adopt (reason;
  includes experimental/deprecated traps).

## Relay context (what each verdict is judged against)

Single compiled binary (`bun build --compile`), `Bun.serve` HTTP routes + WS doorbell
(`WS.account-topic`, phone pull-is-truth), `bun:sqlite` single-writer store with atomic claim
(`UPDATE…RETURNING`, poll/doorbell, lease), server-side signed webhooks (SSRF-guarded `fetch`,
30 s drain), embedded dashboard + Scalar asset, no Google services (R-GOOGLE-001), Linux-first
self-host (systemd), sync transactions (ADR-009 Drizzle `bun-sqlite`, R-DB-002).

## Headline findings (detail in §1–§20)

1. **`Bun.SQL` unified client exists in 1.5** [DOC sql.md] — PostgreSQL + MySQL/MariaDB + **SQLite**
   adapter, tagged templates, pooling, prepared statements. It does **not** overturn ADR-009's
   Drizzle-over-`bun:sqlite` decision yet: it is async/Promise-based, which fights the frozen
   sync-transaction claim model, and its SQLite pooling semantics are [UNVERIFIED]. → spike only (§4).
2. **HTTP/2 AND HTTP/3 in `Bun.serve` are both labelled experimental** [DOC server.md, checked
   2026-12-20]; WS upgrade stays HTTP/1.1-only, no h2 push/trailers. HTTP/2 shipped in 1.4.1 and
   HTTP/3 in 1.3.14 per the blog index [DOC blog]. → REJECT-now for the phone link (§1).
3. **`bun compile` (AOT) is still marked experimental in the docs** [DOC compiler/compatibility.md:
   "Ahead-of-time compilation is experimental"] even though the 1.5.0 blog post says it is "already
   in production" for Claude Code [DOC bun-v1.5.md]. Relay stays on stable `bun build --compile`
   (JIT retained) → REJECT AOT-now, spike-later (§14).
4. **New in 1.5: built-in `bun check` / `bun lint` / `bun fmt`** [DOC bun-v1.5.md; local `--help`].
   `bun check` (since 1.4.3, improved 1.5) is a candidate to close the libs-server §19 TypeScript-7
   spike; `bun lint`/`bun fmt` are day-two tools vs Biome — both ADOPT-LATER spikes, **no ADR-009
   overturn** (§13, §17).
5. **SSRF pin-IP is now a documented `fetch` pattern** [DOC fetch.md "Connecting to a specific
   address"]: resolve+blocklist locally, then `fetch(https://<ip>/…, {headers:{Host}, tls:{serverName},
   proxy:false, redirect:"manual"})`. This closes wire.md's documented TOCTOU residual. → ADOPT-NOW (§12).
6. **Compile embedding is first-class**: `with {type:"file"|"text"}`, `--asset` directories,
   `Bun.embeddedFiles`, `Bun.isStandaloneExecutable`, HTML-import full-stack executables [DOC
   compiler/executables.md]. Scalar standalone, migration SQL and dashboard assets all have a
   proven embedding path (spike still required per libs-server §18) → ADOPT-NOW (§14).

---

## §1 HTTP server — `Bun.serve`

Source: https://bun.sh/docs/runtime/http/server.md + routing.md + tls.md (checked 2026-12-20) [DOC]

- **Routes object + `fetch` fallback** — stable (requires ≥1.2.3) [DOC server.md]. `ALREADY-USED` — frozen in server-api.md (typed `BunRequest<path>`, per-method objects, wildcards, fetch fallback for WS upgrade).
- **Static `Response` routes** (zero-allocation, cached for server lifetime) [DOC routing.md]. `ADOPT-NOW` — use for `/health`, `/ready`, and the generated `/openapi.json` (static until spec regen; reload via `server.reload()` in dev only).
- **Directory routes `{dir}`** (`"/static/*": {dir:"./public"}`) [DOC routing.md]. `REJECT` — serves from disk per request and **does not filter dotfiles** (`.env`, `.git` under `dir` are served) [DOC routing.md]; conflicts with embedded-assets-only single binary and R-DASH-002. Keep access-controlled content out of any disk-served dir.
- **`Bun.file` file routes / `sendfile` zero-copy** [DOC routing.md, file-io.md]. `ALREADY-USED` — dashboard asset serving from embedded files; Range/ETag/Last-Modified handling comes free.
- **TLS (`tls:{key,cert}` contents, not paths; BoringSSL)** [DOC tls.md]. `ALREADY-USED` — `CFG.tls_*` in server-api.md; SPA/dev certs provisioned externally (no ACME issuance documented [DOC tls.md absence]).
- **mTLS `requestCert` + `ca` + `rejectUnauthorized`** [DOC tls.md]. `ADOPT-LATER` — optional per-device client-cert auth is possible without code changes to `Bun.serve`, but wire.md freezes opaque `rt_dev_…` bearer tokens (ADR-003); mTLS would be a new ADR + Android Keystore client-cert enrolment. Trigger: LAN-mode threat model demands possession-bound device identity.
- **SNI multi-cert (`tls` array + `serverName`)** [DOC tls.md]. `ADOPT-LATER` — one binary serving operator domain + LAN name; low value for single-operator self-host, zero cost to enable later.
- **CRL (`crl`)** [DOC tls.md]. `REJECT` — only meaningful with mTLS above; revocation is already handled by credential delete/rotate (wire.md). Revisit only inside an mTLS ADR.
- **HTTP/2 `http2:true`** — **experimental** [DOC server.md Note; blog 1.4.1 "HTTP/2 in Bun.serve" [DOC blog/index]]. `REJECT` (now) — multiplexing for the phone link is attractive (claim+report+heartbeat over one connection), but: experimental status, and **`http1:false` disables WebSocket entirely** (`server.upgrade()` is HTTP/1.1-only) [DOC server.md]; keeping h1+h2 on one port buys little while the doorbell is WS. Revisit when h2 leaves experimental AND OkHttp h2 is proven against the claim path.
- **HTTP/3 `http3:true` (QUIC, needs TLS, Alt-Svc advert)** — **experimental** [DOC server.md; blog 1.3.14 [DOC blog/index]]. `REJECT` — UDP/QUIC through home routers/NAT is the worst path for a persistent phone link; same WS/h1 caveat. Local 1.5.0 even had `http3+port 0` UDP-port bug fixed in 1.5 [DOC bun-v1.5.md fixes].
- **Unix-domain / abstract sockets (`unix:"/path"`, `"\0name"` Linux)** [DOC server.md]. `ADOPT-LATER` — systemd socket-activation-style local admin socket or reverse-proxy front door; not needed for LAN MVP. Note `server.requestIP()` returns `null` on unix sockets [DOC server.md].
- **`idleTimeout` (default 10 s, max 255, `0`=off) + `server.timeout(req,s)`** [DOC server.md]. `ALREADY-USED` — must be set explicitly (libs-server §1): raise global for slow claim handlers behind proxies; `server.timeout(req,0)` per-request for any long-lived dashboard stream. 4 s sweep granularity documented [DOC server.md].
- **Lifecycle `stop()` / `stop(true)` / `closeIdleConnections()` / `reload()` / `ref/unref`** [DOC server.md]. `ALREADY-USED` (stop) — graceful shutdown: `await server.stop()` drains in-flight, WS close code 1001 on force-stop [DOC server.md]; pair with SIGTERM handler (§9) + WAL checkpoint (server-store R-DB-003). `reload()` (fetch/error/routes/websocket only) is dev-grade — do not hot-swap routes in prod around migrations.
- **Built-in counters `pendingRequests` / `pendingWebSockets` / `subscriberCount(topic)`** [DOC metrics.md]. `ALREADY-USED` — feed the hand `/metrics` (ADR-009/libs-server §15) + presence checks.
- **`export default` server object** [DOC server.md]. `REJECT` — explicit `Bun.serve({...})` call site is clearer for the one-binary entrypoint and boot-time config validation ordering.
- **HTML imports / full-stack dev server** (`import index from "./index.html"`, HMR in `--hot`, manifest in prod) [DOC server.md, bundler/fullstack in llms.txt]. `ADOPT-LATER` — viable dashboard build path (frontend bundled at build, embedded in `--compile` since 1.2.17 [DOC compiler/executables.md]), but server-dashboard.md freezes vanilla HTML/JS <100 KB with no framework; HTML-import adoption is a dashboard-unit decision, not a server requirement. Spike only if dashboard grows a framework.
- **SSE via async-generator `Response` + `server.timeout(req,0)`** [DOC server.md streaming note]. `ADOPT-LATER` — dashboard live updates already ride WS `WS.account-topic` with 10 s poll fallback (server-dashboard.md §7); SSE is the fallback-of-fallback, no new code now.

## §2 WebSocket (server + client)

Source: https://bun.sh/docs/runtime/http/websockets.md (checked 2026-12-20) [DOC]

- **Native pub/sub** (`ws.subscribe`, `ws.publish` excl. self, `server.publish` all, auto-unsubscribe on close) [DOC websockets.md]. `ALREADY-USED` — `WS.account-topic` doorbell + `message.updated`; pool messages publish to all account topics (wire.md nit-fixes #4).
- **`websocket.data` typing; `Bun.serve<MyData>` generic REMOVED** [DOC websockets.md Info box]. `ALREADY-USED` — use `websocket:{data:{} as {deviceId:string}}` exactly as server-api.md §5 freezes. Trap for anyone copying old examples.
- **`perMessageDeflate`** (bool or per-direction `"shared"|"16KB"|"dedicated"|"disable"`; `server.publish` compresses **by default**) [DOC websockets.md Compression]. `ADOPT-NOW` — configure explicitly: doorbell frames are tiny (`event=+:ids`) and compression makes short messages *larger*; publish doorbells with `server.publish(topic,msg,false)` and leave deflate off/shared for `message.updated` DTOs until measured. OkHttp client deflate support on the phone: [UNVERIFIED] this pass (Android unit owns it).
- **Backpressure semantics** (`send()` → `-1` backpressured / `0` dropped / bytes; `backpressureLimit`, `closeOnBackpressureLimit`, `drain`, `ws.pause()/resume()`) [DOC websockets.md]. `ALREADY-USED` — maps 1:1 onto "slow consumer → drop + rely on pull" (server-api.md §10); set a small `backpressureLimit` (default 16 MB is far above a doorbell) so a stuck phone cannot buffer unbounded DTOs.
- **`maxPayloadLength` (default 16 MB) / `idleTimeout` (default 120 s, `sendPings`)** [DOC websockets.md Timeouts]. `ADOPT-NOW` — set `maxPayloadLength` to a Relay-sized cap (phone→server WS frames are heartbeats/reports ≪64 KB; REST carries bodies) and keep `sendPings` for presence. Defaults are traps at SMS-gateway scale.
- **WS client (global `WebSocket`, Bun 2nd-arg options `{headers,protocols,tls,proxy,perMessageDeflate}`, `ping/pong/terminate`, `pause/resume`)** [DOC websockets.md]. `ADOPT-NOW` — for integration/contract tests only (auth-header upgrade, doorbell assertion). Production phone is OkHttp (ADR-009), not Bun's client.
- **Client proxy/TLS split (`proxy.tls` vs `tls`)** [DOC websockets.md]. `REJECT` — server-side only; tests run on loopback.

## §3 `bun:sqlite` (sync driver)

Source: https://bun.sh/docs/runtime/sqlite.md (checked 2026-12-20) [DOC]

- **Core sync API** (`Database`, cached prepared `query()` — cache holds 20 statements [DOC sqlite.md], `prepare()` uncached, `.all/.get/.run/.values/.iterate`, transactions must be **sync** — `async` fn commits at first `await`) [DOC sqlite.md]. `ALREADY-USED` — frozen store (server-store.md). The async-transaction footgun is why §4's async client cannot replace it for claim txs without a redesign.
- **WAL + `synchronous=NORMAL`; macOS system-SQLite sidecar persistence** (`fileControl(SQLITE_FCNTL_PERSIST_WAL,0)` + `wal_checkpoint(TRUNCATE)`) [DOC sqlite.md]. `ALREADY-USED` — R-DB-003 shutdown cleanup (server-store.md §8); Linux/Windows statically-linked SQLite typically removes sidecars [DOC sqlite.md].
- **`strict:true`** (throw on missing named param instead of binding NULL) [DOC sqlite.md]. `ADOPT-NOW` — cheap guard against typo'd bind objects in repo code; one constructor flag.
- **`.transaction().immediate()` for claim** [DOC sqlite.md]. `ALREADY-USED` — single-writer atomic claim (`busy_timeout=5000`, server-store.md §9); `BEGIN IMMEDIATE` acquires the write lock up front, avoiding deferred-tx upgrade retries.
- **`serialize()` / `Database.deserialize()`** [DOC sqlite.md]. `ALREADY-USED` — test snapshots / clone-in-memory DBs (libs-server §16); not the backup mechanism.
- **User-defined functions / aggregates (`db.function`, `db.aggregate`, window `inverse`)** [DOC sqlite.md]. `REJECT` — no Relay query needs JS-in-SQL; every extra callable inside a statement is a "database busy" re-entrancy hazard (documented [DOC sqlite.md]) and complicates the frozen DDL. Segmentation counting lives in app code (wire.md).
- **Update hooks (`db.onInsert/onUpdate/onDelete`)** [DOC sqlite.md]. `ADOPT-LATER` — tempting for `message_events` emission, but hooks fire pre-commit (rolled-back rows are reported), cannot touch the DB, and cannot stop the statement [DOC sqlite.md]. Current design (explicit event insert in the same tx, R-DB-002) is safer; hooks only if event-emission duplication becomes a proven bug source.
- **`.as(Class)` row mapping; `.loadExtension()` / `Database.setCustomSQLite()`** [DOC sqlite.md]. `REJECT` — DTO freeze wants plain objects; extensions need a vanilla SQLite build on macOS (system dylib lacks them) [DOC sqlite.md] — no extension is in the data model.

## §4 `Bun.SQL` unified client — NEW, verification requested by task

Source: https://bun.sh/docs/runtime/sql.md (checked 2026-12-20) [DOC]; introduced PG in 1.2,
unified MySQL+SQLite in 1.2.21, headline feature of 1.3 [DOC blog/index summaries]; 1.4.4 added
`query.cancel()`, COPY streams, column transforms, "up to 48% less CPU per query" [DOC blog/index].

- **PostgreSQL adapter** (default; SASL SCRAM, LISTEN/NOTIFY, COPY-as-streams, binary protocol) [DOC sql.md]. `REJECT` — Relay freezes SQLite (single-file self-host, ADR-009/ADR-004). No PG deployment exists to adopt.
- **MySQL/MariaDB adapter** (prepared statements, binary protocol, multiple result sets, unix socket) [DOC sql.md]. `REJECT` — same as above.
- **SQLite adapter** (`new SQL("sqlite://app.db")`, `:memory:`, `?mode=ro|rw|rwc`, same tagged-template API, async) [DOC sql.md; local 1.5.0 eval returns rows]. `ADOPT-LATER` — **spike only**: benchmark the claim query (`UPDATE…RETURNING` FIFO) under `Bun.SQL` SQLite vs `bun:sqlite`+Drizzle. Blocking unknowns: (a) async API cannot hold the frozen sync-tx shape — every repo call becomes `await`, changing R-DB-002 ergonomics; (b) SQLite pooling behaviour (pool size 1? per-connection WAL?) [UNVERIFIED — sql.md describes pooling generally, SQLite-specific pool semantics not stated on the fetched page]; (c) no migration story (Drizzle-kit still needed). **ADR-009 NOT overturned** (see §21).
- **`query.cancel()` / `.simple()` / `.values()` / `.raw()`** [DOC sql.md; cancel in 1.4.4 blog]. `REJECT` — only relevant if the SQLite-adapter spike above is adopted; `raw()` Buffer rows fight the DTO freeze.
- **Column-name transforms (`SQL.camel` etc.)** [DOC sql.md]. `REJECT` — DB columns are frozen snake_case (catalogs/data-model.md via server-store.md); a transform layer is a second naming system to keep in sync with Zod DTOs.
- **Env auto-configuration (`DATABASE_URL` etc. selects adapter for the default `sql` global)** [DOC sql.md, environment-variables.md]. `REJECT` — trap: importing the default client makes deployment behaviour depend on ambient env; Relay config is a frozen Zod schema over `CFG.*` (ADR-009). If `Bun.SQL` is ever spiked, construct explicit clients only.

## §5 Redis client

Source: https://bun.sh/docs/runtime/redis.md (checked 2026-12-20) [DOC]; client added 1.2.9,
Pub/Sub 1.2.23 [DOC blog/index].

- **`RedisClient` / `redis` global** (RESP3, auto-pipelining, TLS, unix sockets, requires Redis ≥7.2) [DOC redis.md]. `REJECT` — single-process SQLite server has no Redis to talk to; adding one breaks the one-binary self-host shape for zero frozen-requirement gain. (Docs' own rate-limit example is `INCR+EXPIRE` [DOC redis.md] — Relay's frozen bucket is in-memory per-key, ADR-009.)
- **Redis Pub/Sub** — **experimental** ("We expect it to be stable, but we're still looking for feedback") [DOC redis.md Warning]. `REJECT` — doubly disqualified: experimental + unnecessary (WS topics in-process, §2).
- **`getBuffer()` deprecated as of Bun 1.5** → `get(key,{buffer:true})` [DOC redis.md]. `REJECT` (noted as the canonical 1.5 deprecation trap in this area; irrelevant unless Redis is adopted).
- **Limitations: no Sentinel, no Cluster; MULTI/EXEC needs raw `send()`** [DOC redis.md]. `REJECT` — recorded so a future multi-node design does not assume drop-in HA.

## §6 S3 client

Source: https://bun.sh/docs/runtime/s3.md (checked 2026-12-20) [DOC]; first-class in 1.1.43 [DOC blog/index].

- **`S3Client` / `s3` global, `S3File` Blob API, multipart writer, presign, `s3://` fetch/file** [DOC s3.md]. `REJECT` for runtime storage — Relay persists to one local SQLite file + `VACUUM INTO` backups (ADR-009); no object store in the deployment shape.
- **Offsite backup target** (write `VACUUM INTO` output via `S3File.write`/`Bun.write`) [DOC s3.md]. `ADOPT-LATER` — only as an *operator-run* backup script behind a spike (libs-server §16 already defers external backup tooling); never a runtime dependency of the server binary.
- **`S3File.size` deprecated → `stat()`** [DOC s3.md type reference]. `REJECT` (deprecation noted; moot under the runtime-storage rejection above).

## §7 Cron, timers, sleep

Source: https://bun.sh/docs/runtime/cron.md + utils.md (checked 2026-12-20) [DOC]; in-process cron 1.3.12, x64 OS-cron 1.3.11 [DOC blog/index].

- **`Bun.cron(expr, handler,{tz})` in-process** — minute-granular 5-field, no-overlap (next fire computed after handler settles), `CronJob` Disposable handle, errors = `uncaughtException/unhandledRejection` semantics (process exits 1 without a listener) [DOC cron.md]. `ALREADY-USED` — retention tick (daily, server-store.md §6) and any ≥1 min housekeeping. **30 s sweepers remain impossible here** — ADR-009's interval-timer ruling is confirmed unchanged (see §21).
- **OS-level `Bun.cron(path,schedule,title)`** (crontab/launchd/Task Scheduler; **throws in standalone executables**; Windows 48-trigger cap, unsupported in Windows containers) [DOC cron.md]. `REJECT` — compiled binary + in-process jobs cover every frozen schedule; a second persistence mechanism (user crontab) is an ops liability.
- **`Bun.cron.parse()`** (next fire, 8-year search, tz) [DOC cron.md]. `ADOPT-NOW` — test-only: assert retention/housekeeping schedules and drive fake-timer sweeper tests without wall-clock waits.
- **30 s sweeper/drain via `setInterval` + in-flight guard** [DOC cron.md granularity; wire.md]. `ALREADY-USED` — lease expiry, presence transitions, webhook drain (server-webhooks.md §11).
- **`Bun.sleep(ms|Date)`** [DOC utils.md]. `ADOPT-NOW` — webhook retry backoff and drain-loop pauses as readable `await` instead of hand-rolled `new Promise(setTimeout)`; `Bun.sleepSync` stays out of server code (blocks the event loop — documented [DOC utils.md]).
- **Fake timers honoured by `Bun.cron` (`jest.useFakeTimers/setSystemTime`)** [DOC cron.md]. `ALREADY-USED` — sweeper/state-machine tests with a fake clock (server-store.md §10 test plan).

## §8 Env / `.env` / `bunfig.toml`

Source: https://bun.sh/docs/runtime/environment-variables.md + bunfig.md (checked 2026-12-20) [DOC]

- **`Bun.env` ≡ `process.env` ≡ `import.meta.env`; autoload order `.env` → `.env.<NODE_ENV>` → `.env.local`…** [DOC environment-variables.md]. `ALREADY-USED` — Zod-parsed once at boot, fail-closed (ADR-009 §5 of libs-server). server-store/api units freeze `CFG.*` keys.
- **Compiled-exe autoload default: `.env`+`bunfig.toml` ON, `tsconfig`/`package.json` OFF; docs warn defaults "may also be disabled" in a future version** [DOC compiler/executables.md Automatic config loading]. `ADOPT-NOW` — build the release binary with `--no-compile-autoload-dotenv --no-compile-autoload-bunfig` and inject config via real env (systemd `EnvironmentFile`/service env): deterministic behaviour today, immune to the announced future flip. This is the `.env` trap libs-server §5/§18 flagged, now with an explicit off-switch.
- **`--env-file` (incl. pipes/FIFOs, e.g. `<(fetch-secrets.sh)`) / `--no-env-file`** [DOC environment-variables.md]. `ADOPT-LATER` — pipe-fed secrets are attractive for operators with an external secret manager; MVP stays `CFG.*` env + first-boot generated `webhook_master_key` (wire.md). Note: pipe env-files are read once at start; `--watch`/fork children re-read [DOC environment-variables.md].
- **`bunfig.toml` runtime keys (`preload`, `jsx`, `smol`, `logLevel`, `define`, `loader`, `telemetry`, `env`, `console.depth`)** [DOC bunfig.md]. `REJECT` (as product config) — Relay config is one Zod schema, not TOML; split-brain config sources violate the fail-closed boot rule. `telemetry=false` in a *dev* bunfig is fine (see next row).
- **`DO_NOT_TRACK` / `telemetry=false` (crash-report upload opt-out; macOS/Windows on by default)** [DOC environment-variables.md, bunfig.md]. `ADOPT-NOW` — set in dev/CI environments (and document for operators): a privacy-sensitive SMS gateway should not phone home crash reports by default. Server binary itself loads no bunfig (row above), so this binds builders/CI, not the shipped process.
- **`BUN_OPTIONS`** (prepend flags to any execution; compiled exes honour it: `--cpu-prof`, `--heap-prof-md`, `--smol` examples) [DOC compiler/executables.md]. `ADOPT-NOW` — operator diagnostics without recompiling (see §19); document the AOT caveat (`--inspect` needs `--compile-inspector` under AOT [DOC compiler/compatibility.md]) as another reason to stay on JIT `--compile`.
- **`BUN_CONFIG_*` knobs (`MAX_HTTP_REQUESTS=256`, `HTTP_IDLE_TIMEOUT=300`, `CONNECT_ATTEMPT_DELAY_MS=250`, DNS TTL env)** [DOC environment-variables.md, networking/dns.md]. `ADOPT-NOW` (document, tune only on evidence) — webhook `fetch` concurrency ceiling (256) and idle timeout bound the drain loop's worst case; leave defaults in MVP, expose in runbook when queue metrics demand it.

## §9 CLI parsing, shell, spawn, signals

Sources: guides/process/argv.md, guides/process/os-signals.md, runtime/child-process.md,
runtime/shell.md (checked 2026-12-20) [DOC]

- **`Bun.argv` + `util.parseArgs`** [DOC guides/process/argv.md]. `ADOPT-LATER` — the server entrypoint needs almost no CLI surface (config is env); reserve `parseArgs` for future operator subcommands (`seed`, `backup`, `reset-password`) in the compiled binary's argv dispatch. No CLI framework dependency either way.
- **Bun Shell `$`** (cross-platform, injection-safe interpolation, builtins) [DOC runtime/shell.md]. `REJECT` (runtime) — server code must never shell out on request data; `$` is for build/CI scripts only. The documented unsafe pattern (`bash -c` with interpolated input) [DOC shell.md] is exactly the surface Relay must not grow.
- **`Bun.spawn` / `spawnSync`** (+ IPC, PTY `Bun.Terminal`, Linux cgroups, `timeout/maxBuffer/signal`) [DOC runtime/child-process.md]. `ADOPT-LATER` — conceivable use: operator backup script spawning `restic` (ADR-009 adopt-later list); the server itself spawns nothing (all storage is in-process SQLite). PTY/cgroup rows: `REJECT` (no interactive child ever).
- **Graceful shutdown via `process.on("SIGTERM"/"SIGINT")` → `server.stop()` → WAL checkpoint → `db.close(true)`** [DOC os-signals.md; server.md stop semantics]. `ALREADY-USED` (design) — note the documented trap: `beforeExit`/`exit` are **not** emitted on unhandled signals, so cleanup must live in the signal listener and call `process.exit()` itself [DOC os-signals.md]. systemd `TimeoutStopSec` must exceed drain time (runbook item).
- **`--no-orphans`** (exit when parent dies; kill descendants) [DOC bunfig.md run.noOrphans; blog 1.3.14]. `REJECT` — the server *is* the daemon; orphan semantics belong to the supervisor (systemd), and hiding parent-death behaviour in a flag obscures the service contract.

## §10 File I/O, streams, Glob, Archive

Sources: runtime/file-io.md, streams.md, glob.md, archive.md (checked 2026-12-20) [DOC]

- **`Bun.file()` / `Bun.write()` / `FileSink.writer()`** (zero-copy syscalls per platform table) [DOC file-io.md]. `ALREADY-USED` — TLS contents, embedded assets, cert/key reads; `Bun.write(Bun.stdout,…)` for any future CLI subcommand output.
- **`Bun.Glob`** (`scan/scanSync/match`, full pattern syntax incl. extglob/brace ranges added 1.4.4 [DOC blog/index]) [DOC glob.md]. `ADOPT-NOW` — build-time/migration tooling: enumerate `migrations/*.sql` and test fixtures without a `glob` dependency; runtime server code does not glob.
- **`node:fs` `glob/globSync/promises.glob`** [DOC glob.md Node compat]. `REJECT` — duplicate API on the same engine; one glob idiom per codebase.
- **Web streams** (`ReadableStream` incl. Bun's direct `type:"direct"` streams + async-generator bodies, `TransformStream`, `pipeThrough` e.g. `DecompressionStream`) [DOC streams.md; fetch.md incomplete-compression note]. `ALREADY-USED` (async-generator responses for any streaming route) / `ADOPT-LATER` (`TransformStream` to discard webhook response bodies >64 KB incrementally instead of buffering — server-webhooks.md §9 edge case; only if bodies grow past MVP).
- **`Bun.ArrayBufferSink`** [DOC streams.md]. `REJECT` — no incremental-binary-assmbly hot path in Relay (bodies are ≤64 KB JSON per wire.md).
- **`Bun.Archive` tar/tar.gz create/extract** (added 1.3.6 [DOC blog/index]) [DOC archive.md]. `ADOPT-LATER` — operator backup bundles (`VACUUM INTO` output + manifest) without a `tar` dependency; extraction safety rules (symlink containment, `openat2`) are documented [DOC archive.md]. Not a runtime path.
- **`Bun.Archive` zip (new in 1.5.0)** [DOC bun-v1.5.md feature list; archive.md zip section]. `REJECT` (now) — zip `zstd` entries are unreadable by many tools [DOC archive.md]; tar.gz covers the backup use-case above with wider compat.
- **`HTMLRewriter`** [DOC globals/bun-apis]. `REJECT` — dashboard is served as-is with CSP `default-src 'self'` (server-dashboard.md R-DASH-002); server-side HTML rewriting is a scraping tool, not a gateway need.

## §11 Hashing, crypto, cookies, CSRF, secrets

Source: runtime/hashing.md, cookies.md, csrf.md, secrets.md, utils.md (checked 2026-12-20) [DOC]

- **`Bun.CryptoHasher` SHA-256 + HMAC mode** (HMAC instance is single-use after `digest()`) [DOC hashing.md]. `ALREADY-USED` — token `lookup_hash`, idempotency fingerprint, webhook `X-Relay-Signature` (wire.md test vector must pass in a unit test, libs-server §8).
- **`Bun.password` argon2id default (PHC), bcrypt MCF option; `hashSync/verifySync`** [DOC hashing.md]. `ALREADY-USED` — dashboard login verify vs `CFG.auth_admin_password` (server-dashboard.md §5); async forms only (sync hashing blocks the event loop — documented cost [DOC hashing.md]). **Trap: no scrypt in `Bun.password`** (argon2 family + bcrypt only [DOC hashing.md]); `node:crypto` gained `argon2()` in 1.4.1 [DOC blog/index] — either path is argon2id, pick `Bun.password` and freeze it.
- **`Bun.hash` family (Wyhash/crc32/xxHash…)** — explicitly **non-cryptographic** [DOC hashing.md]. `REJECT` for any token/fingerprint use (the naming trap); no Relay hot path needs a fast non-crypto hash either.
- **`node:crypto` AES-256-GCM + WebCrypto `SubtleCrypto`** [DOC hashing.md note; nodejs-compat.md crypto row]. `ALREADY-USED` — `secret_enc` AES-GCM at rest (wire.md), LogTape HMAC pseudonymizer (ADR-009). [UNVERIFIED] GCM round-trip *inside the compiled binary* — libs-server §18 spike #6 still stands.
- **`Bun.CSRF.generate/verify`** (HMAC tokens; **`sessionId` binding is mandatory in practice** — unbound tokens validate for every user; default secret is per-thread random) [DOC csrf.md Warning]. `ADOPT-NOW` — dashboard form posts (`/login`, API-key/webhook CRUD via session) get CSRF defence with zero dependencies: bind to the session-cookie value, explicit `CFG`-derived secret, short `expiresIn`. API-key/device-bearer routes are not cookie-authenticated and are unaffected.
- **`Bun.Cookie` / `CookieMap` + `req.cookies` auto-apply in `Bun.serve`** [DOC cookies.md]. `ADOPT-NOW` — replaces hand-rolled `Cookie` header parsing for `relay_session` (defaults `SameSite=Lax`, `Path=/` match wire.md; set `HttpOnly`, `Secure` iff TLS, `MaxAge` 24 h explicitly).
- **`crypto.randomUUID()` (v4) vs `Bun.randomUUIDv7()`** [DOC utils.md]. `ALREADY-USED` — v7 monotonic PKs for claim FIFO ordering (ADR-009); v4 remains the portable fallback in non-Bun test contexts (libs-server §7).
- **`Bun.secrets`** (OS keychain/libsecret/Credential Manager) — **new and experimental**; docs steer it to local dev tools, "not very useful for deployment secrets" [DOC secrets.md]. `REJECT` — server secrets come from env/first-boot DB generation (wire.md); a headless server may have no secret-service daemon at all (Linux requirement [DOC secrets.md]).

## §12 Networking: TCP/UDP/DNS/`fetch`

Sources: runtime/networking/{tcp,udp,dns,fetch}.md (checked 2026-12-20) [DOC]

- **`Bun.listen` / `Bun.connect` TCP** (`socket` handlers, optional TLS, `reload()`) — positioned by Bun itself for "library authors and advanced use cases" [DOC tcp.md]. `REJECT` — `Bun.serve` covers all Relay protocols; a raw-TCP listener would be a second unauthenticated edge.
- **`Bun.udpSocket()`** (connected/unconnected, `sendMany`, multicast) [DOC udp.md — fetched via bun.com mirror]. `REJECT` — no UDP protocol in wire.md (phone link is WS+HTTPS over TCP; WorkManager pull fallback). Multicast discovery is a future LAN-pairing idea at most [UNVERIFIED — not in blueprint].
- **`Bun.dns.resolve*` / `node:dns`** (A/AAAA/ANY/CNAME/MX/…, TTLs returned; backends `c-ares|system|getaddrinfo`) [DOC dns.md]. `ADOPT-NOW` — webhook SSRF: resolve **all** A/AAAA and blocklist private/reserved/link-local/multicast per wire.md (which left resolver choice open: "resolve via `Bun.dns`??" — now answered: use `Bun.dns.resolve` for TTL'd answers + `node:dns/promises.lookup` where getaddrinfo semantics are wanted; document the backend choice in server-webhooks.md).
- **`dns.prefetch` / `dns.getCacheStats`** — **experimental** [DOC dns.md Warnings]. `REJECT` — webhook hosts are operator-supplied per subscription; prefetching them is unpredictably wrong, and cache stats duplicate `/metrics`.
- **Happy Eyeballs (RFC 8305) in `fetch`/WS/`Bun.connect`/`Bun.SQL`/Redis/S3**: alternates v6/v4, next attempt after 250 ms (`BUN_CONFIG_CONNECT_ATTEMPT_DELAY_MS`, `0` = first four at once), ≤6 attempts [DOC dns.md]. `ALREADY-USED` (by default) — webhook delivery latency on dual-stack hosts improves for free; note `node:net` follows `autoSelectFamily` instead [DOC dns.md] if `node:http` is ever used for delivery.
- **`fetch` proxy (explicit `proxy`, env `HTTP(S)_PROXY`/`ALL_PROXY`, `NO_PROXY` incl. CIDR, `ERR_PROXY_TUNNEL`)** [DOC fetch.md Proxying]. `ADOPT-NOW` (defensively) — webhook delivery must pass `proxy:false` explicitly so ambient operator-shell proxy env can never reroute signed webhooks (SSRF hardening, §12 pin-IP row). SIP/explicit-proxy support itself: `REJECT` (no proxied deployment in blueprint).
- **Pin-IP fetch pattern** (`fetch("https://<checked-ip>/…", {headers:{Host}, tls:{serverName}, proxy:false, redirect:"manual"})`, per-`serverName` TLS contexts cached ≤60) [DOC fetch.md "Connecting to a specific address"]. `ADOPT-NOW` — **top improvement**: closes wire.md's documented DNS-TOCTOU residual ("Bun fetch cannot pin IP") — it can, via this documented pattern. Caveats from the same page [DOC fetch.md]: no fallback across addresses (try each yourself), redirects must be manual (already frozen), relative `Location` resolves against the IP.
- **`Bun.FetchSession`** (per-session TLS/proxy/keep-alive pool; `checkServerIdentity` once per connection; `maxIdleSockets`) — added 1.4.3 [DOC blog/index; fetch.md]. `ADOPT-NOW` — webhook delivery gets a dedicated session: bounded idle sockets, one TLS-validation callback per connection, clean `session.close()` on shutdown. (Global `fetch` pooling — 64-conn pool, ~5 min idle [DOC fetch.md — is fine for MVP; session is a hardening, not a prerequisite.)
- **`fetch.preconnect` / `--fetch-preconnect`** (not implemented on Windows) [DOC fetch.md]. `REJECT` — server knows webhook hosts only at subscription time; no startup win, Windows gap.
- **`fetch` unix sockets (`unix:` option; redirect-to-other-origin leaves the socket)** [DOC fetch.md]. `ADOPT-LATER` — pairs with §1 unix-socket server for a local-only admin channel; not in MVP.
- **Experimental HTTP/2/3 `fetch` clients** (`--experimental-http2-fetch` / `--experimental-http3-fetch`, env-flag equivalents) [DOC local `bun --help`; blog 1.3.14 "experimental HTTP/2 and HTTP/3 clients" [DOC blog/index]]. `REJECT` — webhook receivers are arbitrary internet HTTPS; h1.1 keep-alive via FetchSession is sufficient and interoperable.

## §13 Transpiler, bundler, build-time defines

Sources: runtime/transpiler.md, bundler/index.md (checked 2026-12-20) [DOC]

- **`Bun.Transpiler`** (`transform/transformSync/scan/scanImports`, threadpool async variant) [DOC transpiler.md]. `REJECT` — Relay ships source to the bundler, never transpiles strings at runtime; `scanImports` only earns a place inside a future build plugin (§13 plugins row).
- **`Bun.build` / `bun build`** (targets `browser|bun|node`, `--watch`, `files:` virtual modules, metafile) [DOC bundler/index.md]. `ALREADY-USED` — the `--compile` pipeline itself; `target:"bun"` for the server entry, browser bundle only if the dashboard adopts HTML imports (§1).
- **`format:"cjs"|"iife"`** — **experimental** [DOC bundler/index.md]. `REJECT` — ESM default; no CJS artifact ships.
- **Code splitting (`--splitting`, chunk tree-shaking of `import()`/`require()`)** [DOC bundler/index.md]. `REJECT` — single-entry server; splitting exists to serve browsers, and `--compile` bundles the whole graph anyway.
- **Minifier (`--minify` + granular whitespace/syntax/identifiers/restructure)** [DOC bundler/index.md, compiler/executables.md]. `ADOPT-NOW` — release binary: `--minify --sourcemap=linked` per Bun's own production recipe [DOC compiler/executables.md]; skip `--minify-restructure` (changes `fn.toString()`, not part of `--minify` [DOC bundler/index.md]) unless binary size becomes a distribution problem.
- **Sourcemaps (`linked|inline|external`)** [DOC bundler/index.md]. `ADOPT-NOW` — `linked` embeds a zstd-compressed map so prod stacks point at TS originals [DOC compiler/executables.md]; under AOT only `external` has effect (another AOT divergence, §14).
- **Build-time defines/features/drop** (`--define`, `--feature`, `--drop=console` etc.; `bunfig [define]` equivalent) [DOC bundler/index.md; local `--help`]. `ADOPT-NOW` — bake `BUILD_VERSION` (and nothing secret-shaped) via `--define`; `--feature` gates for dev-only routes are *not* adopted (dead-code-eliminated code still implies a second configuration to test).
- **Loaders** (`text`, `file`, `wasm`, `napi`, `json/toml/yaml/css/html…`) [DOC bundler/index.md content-types table]. `ALREADY-USED` — `text` for migration SQL, `file` for Scalar/dashboard assets (server-store.md §5 pattern, now §14-verified); `napi`/`wasm` loaders: `REJECT` (no native/wasm deps policy).
- **Plugins (`onResolve/onLoad/onBeforeParse…`, runtime + bundler)** [DOC bundler/plugins.md]. `ADOPT-LATER` — candidate use: a build plugin that inlines the Scalar standalone asset or validates migration numbering at build time. Note AOT/compiled executables restrict loader hooks (hooks see only dynamic paths under AOT [DOC compiler/compatibility.md]) — another reason plugins stay build-time-only in Relay.
- **Macros ("macro" imports)** [DOC llms.txt bundler/macros; compiler/compatibility.md "Not supported" under AOT]. `REJECT` — build-time code execution with AOT incompatibility; Relay has no codegen-shaped need.
- **`--bytecode` + `--bytecode-depth` + `--no-optimize-bytecode`** (ESM bytecode requires `--compile`; CJS works standalone) [DOC bundler/index.md; compiler/executables.md]. `ADOPT-NOW` — production recipe is `--compile --bytecode` (faster cold start, moves parse cost to build [DOC compiler/executables.md]); measure startup on the target host class before/after (Raspberry-Pi-class operators exist in this product).
- **Profile-guided layout `--bytecode-order` / `BUN_BYTECODE_ORDER_OUT`** (1.4.3 [DOC blog/index]) [DOC compiler/executables.md]. `ADOPT-LATER` — record one representative profile (`./server` boot + first claim) in release CI like Bun's own workflow example [DOC compiler/executables.md]; adopt when cold-start on low-end hardware is a measured complaint, not by default.
- **`--compile-jit-policy` / `Bun.unsafe.setJITPolicy(1)`** [DOC compiler/executables.md]. `ADOPT-LATER` — startup-tiering knob (default 1 = normal); only with a bytecode-order-style measurement story. `Bun.unsafe.*` surface in product code needs an ADR note if ever used.
- **`--check` on `bun run/build/test` + standalone `bun check`** (1.4.3; incremental `-i`, `--no-follow-imports`, TS 7.1 features in 1.5) [DOC bun-v1.5.md `bun check` section; local `--help`]. `ADOPT-NOW` (spike-gated, see §21) — run `bun check` in CI alongside/instead of `tsc` per the libs-server §19 spike: it type-checks without the `typescript` package and resolves the TS 7.1.2 tool-chain uncertainty in T1's findings. Caveat: no language server (editor still uses TypeScript [DOC bun-v1.5.md]) — `typescript` stays a devDependency for editors regardless.
- **React Compiler / `--react-compiler`** — experimental [DOC bundler/index.md]. `REJECT` — no React in the server or (frozen) dashboard.

## §14 `bun build --compile` — single binary (the deployment shape)

Source: https://bun.sh/docs/compiler/executables.md + compatibility.md (checked 2026-12-20) [DOC]

- **Cross-compile targets** (`bun-linux-{x64,arm64}`, `-musl` variants, darwin/windows ×64/arm64; `-baseline/-modern` suffixes accepted, resolve to the same x64 binary) [DOC compiler/executables.md]. `ALREADY-USED` — release matrix is `bun-linux-x64` (+`arm64` for Pi-class hosts); musl targets exist if an Alpine deployment ever appears (container recipe in docs [DOC compiler/executables.md]).
- **Embed files `with {type:"file"}`** → `/$bunfs/root/…` paths, readable via `Bun.file`/`node:fs`, listed in `Bun.embeddedFiles` [DOC compiler/executables.md]. `ADOPT-NOW` — Scalar `standalone.min.js` (pinned asset, libs-server §3) and dashboard assets embed this way; this closes libs-server spike #2's "needs a spike" into "spike to confirm, mechanism proven".
- **Embed text `with {type:"text"}`** (`.txt` default; stored in engine string format, zero-copy read; not listed in `embeddedFiles`) [DOC compiler/executables.md]. `ALREADY-USED` — migration SQL (`migrations/0001…sql` imported as text, applied by boot migrator under `PRAGMA user_version`, server-store.md §5).
- **Embed directories `--asset ./public`** (real files only; symlinks/empty dirs skipped; read-only `EROFS` on write; paths under `import.meta.dir`; AOT keeps on-disk layout instead) [DOC compiler/executables.md]. `ADOPT-NOW` — preferred for the dashboard `public/` tree and any `libphonenumber-js` data files/packages that read sibling files at runtime (compatibility table lists `typescript`-style packages needing `--asset` [DOC compiler/compatibility.md]; libphonenumber's metadata is a JS import, expected to bundle normally — libs-server spike #3 stands for size/load confirmation).
- **`Bun.isStandaloneExecutable`** (allocation-free check vs `embeddedFiles.length`) [DOC compiler/executables.md]. `ADOPT-NOW` — use to branch DB-path defaults (dev: cwd-relative; exe: `CFG.db_path` beside the binary/`process.execPath` dir per compatibility guidance [DOC compiler/compatibility.md "Files for other programs"]).
- **Full-stack HTML executables** (`--compile` with HTML imports embeds frontend assets; new in 1.2.17) [DOC compiler/executables.md]. `ADOPT-LATER` — same trigger as §1 HTML imports (dashboard framework adoption); vanilla `type:"file"` assets already achieve the single-binary goal without the bundler's HTML pipeline.
- **Embedded SQLite `with {type:"sqlite", embed:"true"}`** — read-write but **volatile: all changes lost on exit** (in-memory copy) [DOC compiler/executables.md]. `REJECT` (trap) — Relay DB must be an external file (`CFG.db_path`); the non-embed `type:"sqlite"` import resolves relative to **cwd**, not the binary [DOC compiler/executables.md] — also a trap if copied from examples.
- **Worker entrypoints in `--compile`** (add worker file as extra entrypoint) [DOC compiler/executables.md]. `REJECT` — no workers in prod (§18); note for test-parallel only.
- **Embed `.node` N-API addons / `--asset` shared libs** [DOC compiler/executables.md]. `REJECT` — ADR-009 pure-JS runtime policy stands (native embedding is possible, which *weakens* the old blanket claim, but fragility/platform-pinning remains the cost — libs-server §18).
- **Autoload traps** (`.env`/`bunfig.toml` on by default; `tsconfig`/`package.json` off; opt-outs `--no-compile-autoload-dotenv|bunfig`, opt-ins `--compile-autoload-tsconfig|package-json`; AOT/trim change defaults) [DOC compiler/executables.md]. `ADOPT-NOW` — ship `--no-compile-autoload-dotenv --no-compile-autoload-bunfig` (see §8); never `--compile-autoload-package-json` (runtime `package.json` reads are a dev-only smell in a compiled server).
- **`--compile-exec-argv`** (bake flags into `process.execArgv`) [DOC compiler/executables.md]. `ADOPT-NOW` — bake only deployment-invariant flags if any (e.g. none by default); prefer runtime `BUN_OPTIONS` (§8) for operator-tunable flags. AOT caveat: some flags (`--unhandled-rejections`, `--sql-preconnect`) are build-time-only under AOT [DOC compiler/compatibility.md].
- **`--disallow-code-generation-from-strings` (`=strict`)** (eval/`new Function` throw `EvalError`) [DOC compiler/executables.md]. `REJECT` — would break Zod 4's JIT codegen paths in the JIT-retained `--compile` build (libs-server §2: stable `--compile` keeps JIT and is unaffected *because* codegen is allowed; the prescribed `z.config({jitless:true})` is an AOT-only safeguard [DOC compiler/compatibility.md]). Revisit only if AOT is ever adopted, together with jitless.
- **`BUN_BE_BUN=1`** (exe acts as the `bun` CLI; new 1.2.16; broken by `--trim`/AOT) [DOC compiler/executables.md]. `REJECT` — a production SMS gateway binary that silently becomes a package manager under an env var is an unnecessary confused-deputy surface; no Relay workflow needs it.
- **`--trim` / `--trim-locales`** — **experimental** [DOC compiler/executables.md Warning; bun-v1.5.md: with plain `--compile` it only removes the CLI, with `bun compile` it also removes unused APIs]. `REJECT` (now) — experimental + `ERR_FEATURE_REMOVED` failure mode for string-code paths [DOC bun-v1.5.md]; binary size is not a Relay constraint. Remove-API names still truthy (`typeof HTMLRewriter` checks) [DOC bun-v1.5.md] also makes trim a footgun for feature-detection code.
- **`bun compile` AOT** (`--aot`, `--explain`, `--obfuscate`, `--aot-order`, `--aot-harden`, `--no-compile-runtime` shared-runtime files) — docs: **experimental**, no cross-compile, type errors fail the build, `.env`/`bunfig` off by default, built-ins read-only, macros/breakpoints unsupported, OTel auto-instrumentation instruments nothing, `eval` interpreted (slow: zod4/ajv/Elysia called out) [DOC compiler/compatibility.md; compiler/executables.md]. Blog 1.5 claims production use at Anthropic [DOC bun-v1.5.md]. `REJECT` (now) — Relay's hot paths are SQLite+JSON, exactly the shapes AOT benchmarks show *slower* warmed-up (Express −11%, Fastify −20% vs JIT for untyped/`eval` code [DOC bun-v1.5.md]); the docs-vs-blog status discrepancy means the *documented contract* is still experimental. Revisit trigger: AOT loses its experimental label **and** a spike passes the full wire test-vector suite (HMAC/AES-GCM/Zod) compiled.
- **macOS codesigning** (`codesign --deep --force --sign … --entitlements`, JIT entitlements plist; requires ≥1.2.4) [DOC guides/runtime/codesign-macos-executable]. `ADOPT-LATER` — only if a macOS server build is ever shipped (Linux-first MVP); notarization itself: [UNVERIFIED] this pass (notarization flow not on the fetched guide — codesign ≠ notarize; do not promise Gatekeeper-clean distribution from codesign alone).
- **Windows exe metadata** (`--windows-icon/title/publisher/…`, unavailable cross-compile except hide-console) [DOC compiler/executables.md]. `REJECT` — no Windows server SKU in the blueprint; revisit with any Windows-service deployment decision (which would also re-open §5/§7 OS-cron and serving questions — out of scope).

## §15 Test runner — `bun test`

Sources: test/index.md, test/code-coverage.md, test/parallel.md (checked 2026-12-20) [DOC];
`--parallel/--isolate/--shard/--changed` in 1.3.13, parallel headline in 1.4 [DOC blog/index].

- **Core runner** (Jest-compatible, TS/JSX native, 5 s default timeout, `--test-name-pattern`, hooks) [DOC test/index.md]. `ALREADY-USED` — state-machine/claim-race/migration suites (server-store.md §10).
- **`--check` type-check-before-run** (1.4.3+) [DOC test/index.md; bun-v1.5.md]. `ADOPT-NOW` — CI gate `bun test --check` (fails before any test on type errors) in place of a separate `tsc` invocation for the *test* half of the suite; project-wide `bun check` per §13.
- **Mocks/spies (`mock`, `jest.fn`, `spyOn`, `Symbol.dispose` support 1.3.9 [DOC blog/index])** [DOC test/index.md]. `ALREADY-USED` — webhook `fetch` stubbing, clock control.
- **Module mocks (`mock.module`)** [DOC llms.txt test/mocks; bun-v1.5.md fix list]. `ALREADY-USED` — stub `bun:sqlite` neighbours / `node:dns` in SSRF tests rather than hitting the network.
- **Snapshots (file + inline, `-u`)** [DOC test/index.md]. `ADOPT-NOW` — snapshot the generated OpenAPI document and frozen DTO shapes (wire.md DTO freeze) so spec drift fails CI loudly; inline snapshots for small error-envelope cases.
- **Coverage (`--coverage`, text+lcov reporters, thresholds)** — traps documented: `statements` key accepted but **not enforced**; threshold check skipped when only `lcov` reporter is on (non-parallel) [DOC code-coverage.md]. `ADOPT-NOW` — CI: `--coverage-reporter=text --coverage-reporter=lcov` with `coverageThreshold` in bunfig `[test]` (§8 dev-config only); keep the text reporter on precisely because of the lcov-only exit-0 quirk [DOC code-coverage.md].
- **`--parallel` / `--isolate` / `--isolate=modules`** (worker per core; fresh global per file; `BUN_TEST_WORKER_ID` for per-worker DB names) [DOC test/parallel.md]. `ADOPT-NOW` — claim-race and migration suites are exactly the leak-prone shape isolation exists for; size `--parallel` to CI cores, use worker-id-suffixed temp DBs.
- **`--shard=i/n` + `--timings/--update-timings`** [DOC test/parallel.md]. `ADOPT-LATER` — adopt when suite wall-time hurts (single-operator project: probably years away); mechanism is documented and deterministic [DOC test/parallel.md], no design work needed later.
- **`test.concurrent` / `--concurrent` / `--max-concurrency`** [DOC test/index.md]. `ADOPT-LATER` — wire-contract tests against a loopback server are I/O-bound and parallelise well, but shared-DB suites must stay serial/isolated first; enable per-file after the `--isolate` baseline.
- **Fake timers / `setSystemTime`** [DOC test/index.md dates section via llms.txt; cron.md fake-timer support]. `ALREADY-USED` — sweeper (lease/TTL/presence) and webhook retry-schedule tests without real waits (server-webhooks.md §10).
- **`bun test --watch`** [DOC test/index.md]. `ADOPT-LATER` — dev-loop convenience only; CI runs one-shot.
- **Vitest compatibility (`--globals=vitest`, running Vitest-authored files; 1.5 headline)** [DOC bun-v1.5.md; test/index.md `--globals`]. `REJECT` — Relay tests are authored for `bun:test` from day one (libs-server §17); Vitest-compat is a migration on-ramp Relay never needs. Trap: a stray `vitest` import silently changes globals source under the default `"bun"` mode [DOC bunfig.md test.globals] — lint rule candidate.
- **JUnit/dots reporters, GitHub annotations** [DOC test/index.md]. `ADOPT-NOW` — `--reporter=junit --reporter-outfile` for CI visibility (ADR-009 Actions gate); dots reporter for local log volume.
- **DOM environments (`happy-dom`/`jsdom`, Testing Library)** [DOC test/index.md]. `REJECT` — server suite runs `node` environment; dashboard tests drive the real HTTP server (fetch-level), not a simulated DOM.

## §16 Watcher / hot reload / dev server

Source: runtime/watch-mode.md (checked 2026-12-20) [DOC]

- **`--watch` (hard process restart, native fs watchers, `--watch-kill-signal` default SIGTERM)** [DOC watch-mode.md]. `ADOPT-LATER` — dev only (`bun --watch --check` per §13/§15); production restarts are supervisor-owned so migrations/VACUUM backups sequence correctly.
- **`--hot` (soft reload: module registry reset, sync GC, `globalThis` persists)** [DOC watch-mode.md]. `REJECT` (prod) — persisted globals + re-transpile-everything implementation [DOC watch-mode.md] is a dev accelerant that can mask exactly the state-leak bugs the claim/lease design must not have; allowed in dev if the team wants it, banned in the release binary path (it is a runtime flag, not a compile flag — deployment docs must say so).
- **`server.reload()`** — see §1. `ADOPT-LATER` (dev).
- **`fs.watch` (rewritten on Linux/macOS in 1.3.14)** [DOC blog/index]. `REJECT` (runtime) — the server watches nothing; files are embedded or DB-resident. Dev-dashboard rebuilds use bundler `--watch` [DOC bundler/index.md] instead.

## §17 Package manager & project tooling

Sources: pm/workspaces.md, pm/catalogs.md, pm/bunx.md, runtime/bunfig.md `[install]`,
runtime/templating/init.md, llms.txt pm tree (checked 2026-12-20) [DOC]

- **`bun install` + text `bun.lock`** (default since 1.2 [DOC bunfig.md install.saveTextLockfile]; `--frozen-lockfile` in CI) [DOC llms.txt pm/cli/install]. `ALREADY-USED` — ADR-009 CI gate; text lockfile is diff-reviewable in PRs.
- **Workspaces** (globs incl. negatives, `workspace:*`, `--filter` script fan-out, self-contained workspaces via `installConfig.hoistingLimits`) [DOC pm/workspaces.md]. `ADOPT-LATER` — single server package + Android (Gradle) today; workspaces become relevant only if the server splits (e.g. shared wire-types package for docs/tests). Self-contained mode specifically solves Electron/serverless packaging [DOC pm/workspaces.md] — not Relay's shape.
- **Catalogs** (`catalog:`/`catalogs.<name>`, added 1.2.14, headline in 1.3 [DOC blog/index]) [DOC pm/catalogs.md]. `ADOPT-LATER` — same trigger as workspaces; when adopted, catalogs are the mechanism that enforces ADR-009's "latest stable at install" across packages in one edit.
- **Isolated linker + global virtual store** (1.4 headline: opt-in global store, up to 7× warm installs [DOC blog/index]; defaults: isolated for new workspaces, hoisted otherwise [DOC bunfig.md install.linker]). `ADOPT-LATER` — default hoisted is fine for one package; evaluate isolated+globalStore only in CI if install time measurably hurts (and re-check drizzle-kit/esbuild devDep behaviour under isolation).
- **`bun audit`** [DOC llms.txt pm/cli/audit; ADR-009]. `ALREADY-USED` — CI gate alongside OSV-Scanner (ADR-009 ruling unchanged).
- **`bunx` / `bun x`** [DOC pm/bunx.md]. `ADOPT-LATER` — dev/CI one-off tools (`bunx tsc`-era tasks); never invoked by the server binary at runtime. Note the daily registry check + `--minimum-release-age` flag on the same page [DOC pm/bunx.md].
- **`bun init`** (scaffolds templates; runs `bun install` of `@types/bun` **and `typescript`**; writes `CLAUDE.md`/Cursor rules when those tools are detected, disable via env) [DOC templating/init.md]. `REJECT` (as a repo-bootstrap step) — Relay's scaffold is hand-frozen by the blueprint (exact pins, ADR-009 tooling); `bun init`'s agent-rule file writes + floating installs fight the reproducible-build requirement. If used at all, `--minimal` in a scratch dir only.
- **Auto-install** (`--install=auto|fallback|force`, `-i`; default auto-installs when `node_modules` absent) [DOC bunfig.md install.auto]. `REJECT` (in every server/CI run) — production executions must run `--no-install` / `install.auto="disable"` so a missing tree fails loudly instead of phoning npm from a self-hosted SMS gateway (privacy + reproducibility).
- **Lifecycle scripts / `trustedDependencies`** [DOC llms.txt pm/lifecycle; bunfig install.ignoreScripts]. `REJECT` (adopting any postinstall) — ADR-009 runtime set is pure JS/TS with no install scripts (libs-server §18); CI may set `ignoreScripts` for the production install job since drizzle-kit/typescript binaries are dev-only.
- **`install.minimumReleaseAge` + excludes** (bunfig; filters packages published <N s ago) [DOC bunfig.md]. `ADOPT-NOW` — cheap supply-chain hardening for a project whose ADR-009 already bans install-old-migrate-later churn *and* runs OSV/audit gates: set a short floor (e.g. 3 days as in Bun's own example [DOC bunfig.md]) with explicit excludes for time-critical `@types/bun`/`typescript` bumps. Trigger to revisit: it delays emergency security bumps — excludes list is the escape hatch.
- **`bun lint` / `bun fmt`** (new in 1.5.0; 1,048 rules, ESLint/oxlint config compat; `bun fmt` Prettier-compatible, 1.4.4+ [DOC bun-v1.5.md; blog/index 1.4.4]). `ADOPT-LATER` — spike against the Biome 2.6.11 ADR-009 pick (§21): Bun's own benchmarks claim parity-or-better vs ESLint/oxlint on their corpora [DOC bun-v1.5.md], but a 1.5.0 tool replacing a mature formatter in a blueprint that must survive audit is a soak-period decision, not a launch-day swap.
- **Remaining PM surface** (`add/remove/update/dedupe/prune/outdated/why/info/publish/patch/link/pm`, scopes/registries, `.npmrc`, overrides/resolutions, security-scanner API, lockfile migration from npm/yarn/pnpm) [DOC llms.txt pm tree]. `REJECT` (no adoption decision needed) — standard registry workflow; `overrides` is the documented escape hatch if a transitive dep ever needs pinning [DOC llms.txt pm/overrides], `publish/pm pack` only if Relay ever publishes npm packages (it does not — binary distribution).

## §18 FFI, Workers, WebAssembly, Intl, Node-compat edges

Sources: runtime/ffi.md, workers.md, nodejs-compat.md, globals.md, web-apis.md (checked 2026-12-20) [DOC]

- **`bun:ffi` (`dlopen`, `CFunction`, `JSCallback`)** — **experimental, "Do not rely on it in production"**; docs point to Node-API modules as the stable path [DOC ffi.md Warning]. `REJECT` — Relay calls no native libraries; SQLite is in-process.
- **`cc()` C compiler (TinyCC)** [DOC ffi.md Performance; llms.txt runtime/c-compiler]. `REJECT` — runtime C compilation in an SMS gateway is pure attack surface; also compile-flag `--no-ffi-cc` exists to disable addons/FFI [DOC local `--help`] — consider baking `--no-addons` into the release exec-argv (§14) as a hardening row (spike: confirm no adopted dep needs addons — libs-server §18 says none do).
- **Node-API (`.node`) authoring/embedding** [DOC llms.txt runtime/node-api]. `REJECT` — see §14 `.node` embed row.
- **`Worker` (Web Workers)** — **experimental, "particularly for terminating workers"** [DOC workers.md Warning]; fast-path minting (`postMessage` string fast path, blog 500× [DOC blog/index]). `REJECT` (prod) — single-threaded sync-SQLite server has no CPU-bound offload need; worker termination semantics are the documented weak spot. (Test-parallel workers are the runner's internals, §15 — not product code.)
- **`node:worker_threads`** — partial: `resourceLimits`/`trackUnmanagedFds` ignored, message-queueing differs from Web Workers in delivery timing [DOC workers.md; nodejs-compat.md]. `REJECT` (prod) — same reasoning as above; conversation recorded so future profiling work reaches for `--cpu-prof` (§19) before threads.
- **WebAssembly** (global, `compileStreaming/instantiateStreaming` since 1.2.20 [DOC blog/index]; `.wasm` bundler loader treats files as assets [DOC bundler/index.md]) [DOC globals.md; nodejs-compat.md WASM row]. `REJECT` — no wasm dependencies in ADR-009's set; nothing to gain.
- **WASI (`node:wasi`, `bun ./program.wasm`)** — partial (no `getImportObject/initialize/sock_accept`; `proc_exit` exits the Bun process) [DOC nodejs-compat.md]. `REJECT` — no WASI payloads exist in this system.
- **`Intl`** — present in local Bun 1.5.0 (`Intl.DateTimeFormat` formats correctly, local eval 2026-12-20 [DOC local]). `REJECT` (adoption) — server formats no locale dates/numbers for display (dashboard renders in-browser; API timestamps are epoch-ms ints per wire.md); completeness of ICU data in the binary: [UNVERIFIED] (no Intl docs page fetched; JSC-builtin implies host data — do not depend on it).
- **Web-standard globals** (`structuredClone`, `BroadcastChannel`, `MessagePort`, `Compression/DecompressionStream`, `TextEncoder/Stream`, `URLPattern` (1.3.4 [DOC blog/index]), `ShadowRealm` (Stage 3)) [DOC web-apis.md, globals.md]. `REJECT` (new adoption) — the server needs only fetch/URL/streams/crypto already frozen; `URLPattern` is noted as the one to re-examine if routing ever outgrows the `routes` object (it hasn't — ~20 routes).
- **`node:sqlite`** ("Fully implemented" per compat table; `backup()` blocks the event loop synchronously, unlike Node) [DOC nodejs-compat.md]. `ADOPT-LATER` — test-environment alternative only (e.g. a Node-run fixture harness); production stays `bun:sqlite` (ADR-009). `Database[Symbol.for("sqlite-type")]` discriminator exists for multi-runtime libs [DOC sqlite.md].
- **`node:sea`** (Single Executable Applications) — **not implemented**, docs direct to `bun build --compile` [DOC nodejs-compat.md]. `REJECT` (moot) — recorded to close the "use Node SEA instead" question: Bun's answer is `--compile`, which Relay already chose.
- **Node-compat majority surface** (fs/http/https/net/tls/crypto/zlib/stream/timers/vm fully implemented vs Node 26; `node:test` partial — use `bun:test`; `node:inspector` Profiler-domain only) [DOC nodejs-compat.md]. `ALREADY-USED` (implicitly) — adopted deps are Node-API-shaped pure JS (libs-server §18 audit); the partial rows (`node:test`, `async_hooks` stubs with `asyncId=0` [DOC nodejs-compat.md]) are the traps to remember if a future dep reaches for them: OTel auto-instrumentation already rejected on the same evidence (ADR-009).

## §19 Profiling, memory, GC, runtime flags

Sources: local `bun --help` (1.5.0) [DOC]; runtime/debugger.md; bundler/executables.md `BUN_OPTIONS`
examples; blog fixes (checked 2026-12-20) [DOC]

- **`--cpu-prof` / `--cpu-prof-md` / `--cpu-prof-interval`** (added 1.3.2; `-md` markdown/LLM-friendly in 1.3.7 [DOC blog/index]) [DOC local `--help`; compiler/executables.md BUN_OPTIONS example]. `ADOPT-NOW` — operator diagnostics on the compiled binary via `BUN_OPTIONS="--cpu-prof-md" ./relay` with zero recompilation [DOC compiler/executables.md]; add to the incident runbook next to `/metrics` (§1).
- **`--heap-prof` / `--heap-prof-md` / `--heap-prof-interval`** (1.3.7 `-md` [DOC blog/index]) [DOC local `--help`]. `ADOPT-NOW` — same runbook entry: heap-growth incidents on long-lived self-host installs are diagnosed from the binary the operator already has.
- **`Bun.generateHeapSnapshot` / V8 heap-snapshot guide** (bun-apis lists the API [DOC bun-apis.md]; MS/Chrome DevTools comparison workflow [DOC blog/index "Debugging JavaScript Memory Leaks"]). `ADOPT-LATER` — guide page fetch failed this pass ([UNVERIFIED] URL: `guides/runtime/heap-snapshot.md` unreachable via fetcher 2026-12-20); API presence is [DOC]. Use only inside a leak investigation, never as a scheduled job.
- **`--smol`** (small JSC heap, more frequent GC; also `bunfig smol=true`, per-`Worker` `smol`, `test.smol`) [DOC bunfig.md; workers.md]. `ADOPT-LATER` — candidate for Raspberry-Pi-class deployments; spike on target hardware (claim-path latency vs RSS) before documenting it in install instructions. Default: off (performance).
- **`--expose-gc` / `Bun.gc()`** [DOC local `--help` ("Has no effect on Bun.gc()")]. `REJECT` — manual GC calls in product code hide leaks instead of fixing them; JSC's GC + heap snapshots (§19 above) are the honest tools.
- **`--inspect` / `--inspect-brk` / `--inspect-wait`** (WebKit Inspector Protocol; VS Code support experimental) [DOC debugger.md]. `ADOPT-LATER` — dev-only debugging aid; compiled-exe caveat: AOT builds need `--compile-inspector` for `--inspect` via `BUN_OPTIONS`, JIT `--compile` builds accept it [DOC compiler/compatibility.md]. Never enable in production units (unauthenticated code-exec surface).
- **`node:v8` profiling gaps** (`startCpuProfile/startHeapProfile/queryObjects` missing; use `bun:jsc` [DOC nodejs-compat.md]) and **JSC heap stats via `bun:jsc`** (`estimateShallowMemoryUsageOf`, `serialize/deserialize`) [DOC utils.md bun:jsc section]. `REJECT` (adoption) — recorded so profiling tooling choices (§19 rows above) are not re-litigated per incident.

## §20 Remaining llms.txt tree (guides & misc runtime)

Sources: llms.txt index (fetched 2026-12-20) [DOC]; pages not individually fetched are marked
[UNVERIFIED] for status detail but still receive a verdict so nothing is skipped.

- **REPL (`bun repl`, `bun --interactive`)** [DOC llms.txt; nodejs-compat `node:repl` partial]. `REJECT` — no interactive operator shell in the product; debugging goes through §19 flags.
- **TypeScript/JSX runtime execution + `tsconfig` paths + module resolution incl. import phases (`import source/defer`)** [DOC llms.txt; compiler/compatibility.md import-phase notes]. `ALREADY-USED` — TS sources run/bundle directly; `paths` aliases are the AOT-safe mechanism (§14) if aliases are ever introduced.
- **Runtime plugins (`Bun.plugin()`)** [DOC runtime/plugins via llms.txt; bundler/plugins.md]. `REJECT` (runtime) — loader hooks in the shipped server are a supply-chain/code-loading surface with no requirement; build-time plugins are §13 `ADOPT-LATER`.
- **`Bun.FileSystemRouter`** [DOC llms.txt]. `REJECT` — frozen `routes` object (server-api.md) beats file-system routing for a fixed, auth-matrixed route table.
- **Data-format builtins** (`Bun.TOML/YAML/JSON5/XML/JSONL/markdown`, `Bun.Image` (1.4), `Bun.semver`, `Bun.color`, `Bun.diff` (new 1.5 [DOC bun-v1.5.md])) [DOC llms.txt; bun-apis.md]. `REJECT` — wire format is JSON only (wire.md); config is env+Zod (§8). `Bun.markdown`/`Bun.Image` have no server-side consumer (dashboard renders client-side).
- **`Bun.WebView`** (headless browser automation, 1.4 headline [DOC blog/index]) [DOC llms.txt]. `REJECT` — e2e verification is k6 + HTTP-level tests (ADR-009); a headless-browser driver inside the gateway's toolchain buys nothing over the existing Maestro/Roborazzi Android-side plan.
- **Guides: cluster (`reusePort`) / systemd daemon / PM2 / Docker** [DOC llms.txt guides/http/cluster, guides/ecosystem/systemd]. `ADOPT-LATER` (cluster) — `reusePort` multi-process HTTP is the documented scale-out path, but SQLite single-writer (R-DB-002) caps its value until/unless the store design changes; systemd unit (ADR-009 deployment shape) is `ALREADY-USED` as the ops assumption. PM2: `REJECT` (systemd is the contract; two supervisors = neither).
- **Guides: `fetch` unix sockets / SSE / file-upload streaming / proxying** [DOC llms.txt guides/http/*]. Covered in §1 (SSE), §12 (unix/proxy); file uploads: `REJECT` — no upload endpoints exist in wire.md (largest body is 64 KB JSON).
- **Fullstack dev server + HMR + standalone HTML (`--target=browser --compile`)** [DOC llms.txt bundler/*]. `ADOPT-LATER` — single trigger (dashboard framework adoption, §1/§14); until then vanilla assets embedded via `type:"file"` (§14) are simpler and auditable.
- **`bun create` / templates** [DOC llms.txt]. `REJECT` — same reasoning as `bun init` (§17): hand-frozen scaffold, no template drift.
- **C compiler (`cc()`)** — see §18. **Bindgen / building Bun / benchmarking / contributing / roadmap** [DOC llms.txt project/*]. `REJECT` (n/a) — upstream-developer docs; noted only to prove the tree was enumerated completely. Roadmap page exists but no Relay decision may cite it as a commitment [UNVERIFIED — not fetched; roadmap ≠ shipped status by definition].

---

## §21 ADR-009 re-examination (explicit flags requested by task)

ADR-009 rulings under test: Drizzle over `bun:sqlite`; Hono NOT adopted; `Bun.cron` only ≥1 min;
compile embedding of Scalar/libphonenumber assets; LogTape; Zod; toolchain (Biome/tsc).

| ADR-009 ruling | Bun 1.5 evidence | Disposition |
|---|---|---|
| Drizzle + `bun:sqlite` (sync txs, R-DB-002) | `Bun.SQL` SQLite adapter exists, async, pooled [DOC sql.md]; `bun:sqlite` gained UDFs/aggregates/update hooks (1.4.4 blog) [DOC blog/index] | **NOT overturned.** Spike added (§4): claim-query benchmark + pool-semantics verification. Overturn trigger: `Bun.SQL` SQLite proves (1) single-connection/serialisable claim semantics equal to `BEGIN IMMEDIATE`, (2) ≥ Drizzle throughput, (3) a migration story at least as good as boot-migrator-over-generated-SQL. Until then Drizzle stays; repo interfaces remain driver-agnostic (libs-server §4 fallback row). |
| Hono NOT adopted (revisit = middleware sprawl/multi-app) | `Bun.serve` routes stable since 1.2.3; HTTP/2 experimental (§1); 1.5 blog benchmarks Hono-on-Bun incl. AOT numbers [DOC bun-v1.5.md] | **NOT overturned.** Nothing in 1.5 changes the earn-its-place calculus: ~20 routes, one auth wrapper, generated OpenAPI via zod-openapi (§1 of libs-server). The AOT table is a compiler benchmark, not a framework endorsement. Revisit trigger unchanged. |
| `Bun.cron` only ≥1 min; 30 s = interval timers | Cron docs unchanged: minute field is the floor [DOC cron.md] | **CONFIRMED, no change.** (In-process cron 1.3.12 + fake-timer support are additive test wins, §7.) |
| Scalar asset + libphonenumber embedding under `--compile` | `type:"file"`/`type:"text"`/`--asset`, `Bun.embeddedFiles`, `Bun.isStandaloneExecutable` all documented [DOC compiler/executables.md] | **CONFIRMED with mechanism.** Spikes narrowed: (a) serve pinned Scalar standalone from `/$bunfs` with no CDN fetch; (b) `libphonenumber-js` `max` metadata bundle size/load from embedded graph. Both are milestone-0 exit criteria, not open-ended research. |
| Zod (jitless caveat) | Compatibility page: zod 4 needs `z.config({jitless:true})` **under AOT only** [DOC compiler/compatibility.md] | **CONFIRMED.** Stable `--compile` (JIT) unaffected. One-line safeguard recorded: if AOT is ever spiked (§14), jitless lands in the same commit. |
| Tooling: Biome 2.6.11 + `typescript` devDep (TS 7.1.2 spike open in libs-server §19) | `bun check` type-checks without the `typescript` package, targets TS 7.1 features, beats `tsc` 7.1 in Bun's benchmarks [DOC bun-v1.5.md]; `bun lint`/`bun fmt` new in 1.5.0 [DOC bun-v1.5.md] | **PARTIAL REVISIT (spikes, no overturn):** (1) `bun check` in CI closes the TS-7 tool-chain spike — `typescript` remains editor-only. (2) `bun lint`/`bun fmt` vs Biome: real spike candidate (§17), soak-gated; Biome stays the blueprint pick until the spike runs on Relay's own tree. |
| LogTape + redaction | No Bun-native structured logger added in 1.3–1.5 [DOC research-versions §13 absence rechecked against llms.txt runtime tree — no logger page exists] | **CONFIRMED.** `Bun.CSRF`/cookies adoption (§11) does not interact with this ruling. |
| `bun audit` in CI gate | Still the PM surface [DOC llms.txt] | **CONFIRMED** (§17). |

**No ADR-009 ruling is overturned by this audit.** Two spikes are *added* (Bun.SQL-SQLite claim
benchmark §4; `bun lint`/`bun fmt` vs Biome §17) and one spike is *closed-by-mechanism*
(embedding §14, pending milestone-0 confirmation runs).

## §22 Experimental / deprecated / removed trap index (one-glance)

| Trap | Status | Where |
|---|---|---|
| HTTP/2 + HTTP/3 in `Bun.serve` | experimental; WS is h1-only | §1 |
| `--experimental-http2-fetch` / `-http3-fetch` | experimental flags | §12 |
| `bun compile` AOT (`--aot`, `--trim`) | experimental in docs (blog claims prod use — contract is the docs) | §14 |
| Redis Pub/Sub | experimental | §5 |
| `dns.prefetch`, `dns.getCacheStats` | experimental | §12 |
| `Worker` (web) | experimental, esp. termination | §18 |
| `bun:ffi` (+ threadsafe `JSCallback`, `cc()`) | experimental, "do not rely on in production" | §18 |
| `Bun.secrets` | new/experimental, dev-tools positioning | §11 |
| `bun build` formats `cjs`/`iife`; `--react-compiler` | experimental | §13 |
| `Bun.serve<MyData>` type-param pattern | **removed** → `websocket.data` | §2 |
| `RedisClient.getBuffer()` | **deprecated in 1.5** → `{buffer:true}` | §5 |
| `S3File.size` | **deprecated** → `stat()` | §6 |
| `deprecatedNamespaceObjectSetters` bundler option | deprecated, removal-bound | §13 bundler reference [DOC bundler/index.md] |
| `node:punycode`, `node:domain`, `node:sys` | deprecated/partial in Node-compat layer | §18 |
| Embedded `type:"sqlite", embed:"true"` DB | volatile in-memory trap | §14 |
| Default `server.publish` compression | compresses by default — wrong for doorbells | §2 |
| Coverage `statements` threshold; lcov-only exit-0 | documented not-enforced quirks | §15 |
| `bun init` writes agent-rule files + floating installs | scaffold trap | §17 |

## §23 Open verifications carried out of this audit

1. **Bun.SQL SQLite claim spike** (§4): pool semantics, sync-tx equivalence, throughput vs Drizzle. [UNVERIFIED items listed there]
2. **Scalar + libphonenumber embedding runs** (§14): milestone-0, mechanism proven, confirmation pending (carried from libs-server §18 spikes #2/#3).
3. **AES-256-GCM + HMAC wire test-vector inside `--compile` binary** (carried, libs-server spike #6). [UNVERIFIED]
4. **`bun lint`/`bun fmt` vs Biome on Relay tree** (§17/§21). No spike run in this audit.
5. **OkHttp `permessage-deflate` negotiation** with `Bun.serve` (§2): Android-side verification, [UNVERIFIED] here by scope.
6. **macOS notarization** (beyond codesign) (§14): [UNVERIFIED] — only relevant if a macOS build ships.
7. **`Intl` data completeness** in the compiled binary (§18): [UNVERIFIED]; assumption is non-reliance.
8. **Heap-snapshot guide page** fetch failure (§19): page unreachable via fetcher 2026-12-20; API itself [DOC bun-apis.md].
9. **UDP page** fetched via bun.com mirror after bun.sh fetch failure (§12) — same content tree, noted for provenance completeness.

## §24 Feature-coverage checklist (verdict-token counts per section, generated 2026-12-20)

Counts are of `` `VERDICT` `` tokens in §1–§20 feature rows (a row mentioning a second verdict
in passing, e.g. "REJECT — see ADOPT-LATER trigger", counts both; preamble definitions excluded).

| Area (§) | ALREADY-USED | ADOPT-NOW | ADOPT-LATER | REJECT | Total |
|---|---|---|---|---|---|
| §1 HTTP server (`Bun.serve`, TLS, HTTP/2/3, unix, static) | 6 | 1 | 5 | 5 | 17 |
| §2 WebSocket (pub/sub, client, deflate, backpressure) | 3 | 3 | 0 | 1 | 7 |
| §3 `bun:sqlite` sync driver | 4 | 1 | 1 | 2 | 8 |
| §4 `Bun.SQL` unified client (PG/MySQL/SQLite) | 0 | 0 | 1 | 5 | 6 |
| §5 Redis client | 0 | 0 | 0 | 4 | 4 |
| §6 S3 client | 0 | 0 | 1 | 2 | 3 |
| §7 Cron / timers / sleep | 3 | 2 | 0 | 1 | 6 |
| §8 Env / `.env` / `bunfig.toml` | 1 | 4 | 1 | 1 | 7 |
| §9 CLI parsing / shell / spawn / signals | 1 | 0 | 2 | 3 | 6 |
| §10 File I/O / streams / Glob / Archive | 2 | 1 | 2 | 4 | 9 |
| §11 Hashing / crypto / cookies / CSRF / secrets | 4 | 2 | 0 | 2 | 8 |
| §12 Networking (TCP/UDP/DNS/fetch/proxy/pin-IP) | 1 | 4 | 1 | 6 | 12 |
| §13 Transpiler / bundler / defines / bytecode | 2 | 5 | 3 | 6 | 16 |
| §14 `bun build --compile` / AOT / embedding / signing | 2 | 5 | 2 | 8 | 17 |
| §15 Test runner (mocks, snapshots, coverage, parallel) | 4 | 5 | 3 | 2 | 14 |
| §16 Watcher / hot reload | 0 | 0 | 2 | 2 | 4 |
| §17 Package manager / workspaces / catalogs / `bunx` / init | 2 | 1 | 5 | 4 | 12 |
| §18 FFI / Workers / WASM / Intl / Node-compat edges | 1 | 0 | 1 | 10 | 12 |
| §19 Profiling / memory / GC / flags | 0 | 2 | 3 | 2 | 7 |
| §20 Remaining llms.txt tree (guides, formats, misc) | 2 | 0 | 3 | 9 | 14 |
| **Total §1–§20** | **38** | **36** | **36** | **79** | **189** |

Top-10 Relay improvements from this audit (ranked; detail in the cited sections):

1. Pin-IP SSRF fetch for webhooks — closes wire.md's TOCTOU residual (§12).
2. Deterministic compiled-binary config: `--no-compile-autoload-dotenv --no-compile-autoload-bunfig` + `BUN_OPTIONS` for operator flags (§8, §14).
3. Embedded-asset discipline: migrations as `type:"text"`, Scalar/dashboard as `type:"file"`/`--asset`, `Bun.isStandaloneExecutable` DB-path branching (§14).
4. `strict:true` + prepared-cache/`BEGIN IMMEDIATE` claim discipline on `bun:sqlite` (§3).
5. Explicit WS limits: low `maxPayloadLength`/`backpressureLimit`, doorbells published uncompressed (§2).
6. `Bun.Cookie/CookieMap` + session-bound `Bun.CSRF` for the dashboard session (§11).
7. Dedicated webhook `Bun.FetchSession` (bounded keep-alive pool, `proxy:false`) (§12).
8. mTLS (`requestCert`+`ca`+`crl`) as a *designed* optional device-auth ADR, not a flag flip (§1).
9. CI: `bun test --check` + parallel/isolated runs + coverage text+lcov with thresholds (§15); `bun check` closes the TS-7 spike (§13).
10. Release binary: `--compile --bytecode --minify --sourcemap=linked`, `--cpu-prof-md`/`--heap-prof-md` runbook via `BUN_OPTIONS` (§13, §14, §19).

ADR-009 overturns: **none** (§21). Confirmed: Drizzle-over-`bun:sqlite`, Hono rejection,
cron ≥1 min rule, Zod (jitless = AOT-only). Added spikes: `Bun.SQL` SQLite adapter (§4),
`bun lint`/`bun fmt` vs Biome (§17); embedding spike narrowed to confirmation runs (§14).

— End of audit.
