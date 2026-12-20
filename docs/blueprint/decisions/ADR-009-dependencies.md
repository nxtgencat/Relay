# ADR-009: Library & tooling choices (prod-level completeness pass)

SHA: n/a (greenfield) · Status: PROPOSED · Evidence: `.cache/libs-server.md`, `.cache/libs-android.md`, `.cache/libs-prod.md` (controller spot-verified: zod 4.6.7, drizzle-orm 0.45.4, @logtape/logtape 2.4.3, @biomejs/biome 2.6.11, lefthook 2.3.3, CameraX 1.7.0, Robolectric 4.18.1).

**Policy** (supersedes "zero npm deps" draft): built-ins first; a library earns its place per aspect (rulebook simplicity gate); **always latest stable at install time** via CLI/catalog — no install-old-migrate-later. Two-stable-lines (Room) decided by build spike, pick newer stable if it passes.

## Server (Bun)
- HTTP/WS: `Bun.serve` routes + native pub/sub. **Hono NOT adopted** (re-think ruling 2026-12-20: earn-its-place fails; revisit trigger = middleware sprawl/multi-app).
- Validation/env: **Zod** (strict, fail-closed) — one schema source → DTO types + OpenAPI.
- OpenAPI: **zod-openapi** + Scalar (locally served asset; `--compile` embedding spike at milestone 0).
- DB: **Drizzle ORM** (`bun-sqlite` driver, sync txs) + drizzle-kit dev-only migrations; hand boot migrator retained under Drizzle.
- Logging: **LogTape + @logtape/redaction** (JSON stdout prod; never log bodies/tokens).
- IDs/crypto/cron-jobs: built-ins (`Bun.randomUUIDv7`, `Bun.password`, `Bun.CryptoHasher`); **30s sweepers = interval timers, `Bun.cron` only ≥1min** (spec fix).
- QR (dashboard): **uqr** · E.164: **libphonenumber-js** (`max` metadata).
  - Provenance ruling: libphonenumber-derived *offline data/code* ≠ Google *service*; R-GOOGLE-001 bans services/GMS deps, not numbering-plan data. Google-branded package rejected regardless.

## Android
- DI manual `AppContainer`; OkHttp 5.5.1 WS/REST; kotlinx.serialization; Room 2.8.5 **or Room3 3.0.3 by milestone-0 spike** (newer stable wins if passes); DataStore; WorkManager.
- QR scan: **CameraX 1.7.0 + ZXing core 3.6.0 analyzer** (ML Kit rejected: unbundled needs Play Services, bundled is closed/ToS).
- E.164: **libphonenumber-android 9.0.40** behind interface (single-maintainer risk).
- Logging: custom bounded JSONL + allowlist redactor (Timber/Napier stale — rejected). Crash: custom handler → own server (Sentry rejected: SaaS privacy + self-host cost).
- Crypto: platform Keystore AES-GCM (Security-Crypto deprecated — rejected; Tink deferred).
- CI gate bans `com.google.mlkit`/`com.google.android.gms` artifacts (GMS-creep guard).

## Tooling/CI (one `scripts/ci.sh` gate)
GitHub Actions pinned (`ubuntu-24.04`, actions pinned versions) · **Bun built-ins `bun lint`/`bun fmt`/`bun check`** (Bun 1.5 native: 1,048 rules type-aware, Prettier-compatible fmt — Biome rejected as now-redundant, verified bun.com docs 2026-12-20; milestone-0 spike compares rule coverage on Relay tree, Biome is fallback) · Android Lint + ktlint 2.0.0 (verify-first spike) · lefthook · hygiene/doc-sync scripts · `bun audit` + OSV-Scanner + Dependabot · Betterleaks (`--redact`, validation OFF) · k6 load/soak · Maestro/Roborazzi adopt-later behind spikes · Changie + manual tags · VitePress docs (pinned) · `VACUUM INTO` backup script · jk1 license check (Android) + allowlist script (TS).
OSV-Scanner ruling: permitted as **CI-only tooling** querying the OSV database with lockfiles/manifests only — it ships in no app/server artifact and collects no user data; R-GOOGLE-001 bans Google services *in builds/products*, and this explicit CI exception is recorded here (yank it if the reading ever changes).
Adopt-later (feature triggers in libs-*.md): OTel API spans, ACRA, Paging 3, biometric, GlitchTip (maintainer-only, never in user bundle), restic offsite, Pact on external consumers.

**Bun deep-dive addendum (T6, `.cache/bun-deep.md`, 189 feature verdicts; no ADR overturns)**: pin-IP `fetch` for webhook SSRF (IP in URL + `Host` + `tls.serverName` + `proxy:false` — closes TOCTOU); deterministic compile (`--no-compile-autoload-dotenv --no-compile-autoload-bunfig`, operator env via `BUN_OPTIONS`); embedded migrations/assets (`type:"text"`/`type:"file"`, `Bun.isStandaloneExecutable` DB-path branch); `bun:sqlite` discipline (`strict:true`, prepared cache, `BEGIN IMMEDIATE` claims); WS caps (`maxPayloadLength`/`backpressureLimit`, doorbells uncompressed); dashboard `Bun.Cookie`+CSRF; dedicated webhook `Bun.FetchSession`; release flags `--bytecode --minify --sourcemap=linked` + `--cpu-prof-md/--heap-prof-md` runbook; CI `bun test --check` + coverage thresholds. Spikes only: `Bun.SQL` SQLite adapter (async surface vs sync-tx model — Drizzle stays unless spike wins), mTLS device auth as designed Phase-2 ADR (not a flag flip).

**Native-recheck addendum (T7, `.cache/native-recheck.md`, controller-verified bun.com)**: `typescript` drops out of CI — **`bun check`** is the type gate (TS 7.1 parity, no `typescript` package; editor-only pin optional, `tsc` retained only if `.d.ts` generation ever needed). TS license inventory via **`bun pm licenses --json --prod`** (spike: Unknown-license handling in allowlist gate; jk1 stays for Android). lefthook spike vs plain `.githooks` + `bun lint/fmt --staged` (must prove ktlint/Betterleaks staging). Everything else KEEP-LIB: Zod, zod-openapi, LogTape, uqr, libphonenumber×2, Scalar, ktlint, k6, Changie, VitePress, Betterleaks, OSV-Scanner, OkHttp, CameraX+ZXing, Room, DataStore, WorkManager, Turbine, MockWebServer, Robolectric, kotlinx.serialization — no Bun/AndroidX built-in covers them (evidence per-item in notes).
