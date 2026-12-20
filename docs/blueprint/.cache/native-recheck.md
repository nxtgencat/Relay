# T7 — "What else became native?" audit for Relay

SHA: n/a (greenfield) · Observed: 2026-12-20 · Researcher: implementer subagent T7
Baseline read first: `decisions/ADR-009-dependencies.md`, `META.md` stack tables,
`.cache/bun-deep.md` (T6, 189 verdicts), `.cache/libs-server.md`, `.cache/libs-android.md`,
`.cache/libs-prod.md` (skimmed picks). Not re-litigated here except where a 1.4/1.5 or platform
feature changes the answer.

## Method (primary sources only)

- **Bun 1.5 release notes end-to-end** [DOC]: `https://bun.com/blog/bun-v1.5` (fetched in full,
  frontmatter date 2026-12-18) — every `##`/`###` heading enumerated (§5 below).
- **Bun 1.4 release notes end-to-end** [DOC]: `https://bun.com/blog/bun-v1.4` (fetched in full,
  date 2026-08-20) — headings enumerated, since-1.4 features in scope.
- **Bun docs pages fetched 2026-12-20** [DOC]: `runtime/check`, `lint`, `format`,
  `pm/cli/audit`, `pm/security-scanner-api`, `pm/cli/pm` (licenses/diff), `runtime/sql`,
  `runtime/image`, `runtime/markdown`, `runtime/http/routing`, `runtime/console`,
  `runtime/globals`, plus `runtime/http/server` via search results.
- **Android docs fetched 2026-12-20** [DOC]: `develop/connectivity/network-ops/connecting`,
  `reference/android/net/http/HttpEngine`, `reference/android/telephony/PhoneNumberUtils`,
  `reference/org/json/JSONObject`, `training/camera/choose-camera-library`, `training/camera2`,
  `training/data-storage/room`, `topic/libraries/architecture/datastore`,
  `develop/background-work/background-tasks/persistent`, `studio/write/lint`,
  `kotlin/flow/test`, `training/testing/local-tests`, `training/testing/instrumented-tests`,
  `training/testing/local-tests/robolectric`.
- Tags: `[DOC]` = stated on a fetched primary page; `[UNVERIFIED]` = could not verify from a
  primary source this pass (reason stated; mostly absence claims).
- Verdicts: `KEEP-LIB` = adopted pick stays; `SWITCH-TO-BUILTIN` = platform built-in now covers
  it as well or better; `SPIKE-FIRST` = do not switch until the named milestone-0 spike passes.

## Headline

1. **One full switch found, and it is already half-made in ADR-009**: `typescript` as the CI
   type-checker → **`bun check`** (since 1.4.3, improved 1.5.0) [DOC]. `typescript` survives
   only as an optional editor-parity pin. `@types/bun` stays — `bun check`'s own setup docs
   require it [DOC].
2. **Two spike-grade candidates**: `bun pm licenses` (1.4.0) as the inventory step of the
   planned TS license gate (jk1/Android unchanged), and plain `.githooks` + `bun lint --staged`
   vs lefthook (TS slice covered; ktlint/Betterleaks staged plumbing unproven).
3. **Everything else KEEP-LIB**, including the expected rejects: OkHttp (no platform WS;
   `HttpEngine` is API 34+ and HTTP-only [DOC]), CameraX+ZXing (Google itself recommends
   CameraX over Camera2 [DOC]), Room/DataStore/WorkManager (official docs recommend each
   adopted pick over the raw platform API [DOC]).
4. **No other adopted lib is obsoleted by the 1.4/1.5 sweep.** The genuinely new built-ins
   (`bun compile` AOT, `Bun.WebView`, `Bun.diff`, `bun pm diff`, `Bun.markdown`, `Bun.Image`)
   either replace libs Relay never adopted, are unstable/experimental, or are covered in §5.

## Verdict table

| Item | Verdict |
|---|---|
| typescript devDep (CI type-check) | **SWITCH-TO-BUILTIN** (`bun check`; editor pin optional) |
| @types/bun | KEEP-LIB |
| Zod | KEEP-LIB |
| zod-openapi | KEEP-LIB |
| Drizzle + drizzle-kit | **SPIKE-FIRST** (Bun.SQL SQLite spike; kit has no rival) |
| LogTape + @logtape/redaction | KEEP-LIB |
| uqr | KEEP-LIB |
| libphonenumber-js | KEEP-LIB |
| libphonenumber-android | KEEP-LIB |
| Scalar standalone asset | KEEP-LIB (serving is already built-in) |
| lefthook | **SPIKE-FIRST** (plain hooks + `bun lint/fmt --staged`) |
| ktlint | KEEP-LIB (verify-first spike already in ADR-009) |
| k6 | KEEP-LIB |
| Changie | KEEP-LIB |
| VitePress | KEEP-LIB |
| Betterleaks | KEEP-LIB |
| OSV-Scanner | KEEP-LIB |
| jk1 license check (Android) | KEEP-LIB |
| TS license allowlist script (planned own) | **SPIKE-FIRST** (`bun pm licenses` inventory) |
| OkHttp | KEEP-LIB |
| CameraX + ZXing core | KEEP-LIB |
| Room | KEEP-LIB |
| DataStore | KEEP-LIB |
| WorkManager | KEEP-LIB |
| Turbine | KEEP-LIB (narrow use; prefer `.value` assertions) |
| MockWebServer | KEEP-LIB |
| Robolectric | KEEP-LIB |
| kotlinx.serialization | KEEP-LIB |

---

## §1 Server picks vs Bun built-ins

### 1.1 typescript devDep → `bun check` — SWITCH-TO-BUILTIN
- **Pick today:** `typescript` devDep (libs-server §19, gated on a TS-7.1.2 tool-chain spike).
- **Built-in candidate:** `bun check` — since **1.4.3**, improved **1.5.0**, targets
  TypeScript 7.1 [DOC https://bun.com/blog/bun-v1.5 heading `bun check {% since "1.4.3"
  improved="1.5.0" %}`]; exact API/flags at https://bun.com/docs/runtime/check.
- **Comparison:** `bun check` "reads your tsconfig.json, reports the same errors as tsc from
  TypeScript 7.1… You don't need the typescript package either" [DOC check docs]; 1.5 blog
  reports matching `tsc` on all 14,132 TS-suite configurations it runs, and 1.5–3.7× faster
  than `tsc` 7.1 [DOC blog]. Maturity: the checker shipped in 1.4.3 (post-August 2026 per the
  1.4.0 blog date), so it is months old, not a 1.5.0-day-one feature — only the 1.5.0
  improvements (incremental `-i`, `--no-follow-imports`, 7.1 features) are days old [DOC].
  Gaps: no language server (editor keeps its own TypeScript [DOC]), no `.d.ts` emission
  ("Keep tsc to generate .d.ts files. bun check only checks" [DOC]) — Relay ships a binary
  and publishes no packages, so both gaps are inert here.
- **Verdict: SWITCH-TO-BUILTIN** — CI runs `bun check` (and `bun test --check`); if a
  `typescript` devDep is kept at all, pin it to `bun -p process.versions.typescript` purely
  so the editor agrees with CI [DOC check docs troubleshooting].

### 1.2 @types/bun → built-in declarations — KEEP-LIB
- **Candidate:** the `lib.*.d.ts` files are built into Bun [DOC check docs], which invites
  dropping `@types/bun` too.
- **Comparison:** Bun's own `bun check` setup says the opposite for Bun APIs: "Install Bun's
  type declarations… `bun add -d @types/bun`" and list `"types": ["bun"]`, because
  `@types/bun` "declares what Bun provides: console, fetch, Bun, and modules such as
  bun:test" [DOC https://bun.com/docs/runtime/check]. The built-in libs cover only
  ECMAScript/DOM declarations, not the `Bun.*` surface Relay types against.
- **Verdict: KEEP-LIB** — `bun check` still requires `@types/bun` for every `Bun.*` name.

### 1.3 Zod → built-in validation — KEEP-LIB
- **Candidate:** none found. Bun has no runtime schema validator in the docs tree fetched
  (globals/runtime pages list `JSON`, `URLPattern`, `Bun.Transpiler` — a transpiler, not a
  validator [DOC https://bun.com/docs/runtime/globals]); `bun check` is compile-time typing
  only (§1.1).
- **Comparison:** Relay needs runtime, fail-closed boundary + env validation with error
  paths (ADR-009). Hand-rolled combinators were already rejected in libs-server §2 and
  nothing in 1.4/1.5 changed that. Bun 1.5's bundler tree-shakes Zod 4.6 ~79% smaller
  (392.5 KB → 81.6 KB in Bun's own benchmark) [DOC 1.5 blog `bun build`], which strengthens
  the keep case under `--compile`.
- **Verdict: KEEP-LIB** — no built-in performs runtime schema validation.

### 1.4 zod-openapi → built-in OpenAPI generation — KEEP-LIB
- **Candidate:** none found. Searches of bun.com docs surface only hand-written
  `Bun.serve` routes returning JSON (the `routes` examples) — no OpenAPI generator, no
  Zod→OpenAPI converter [UNVERIFIED absence: docs search this pass returned route examples
  only]. `bun build --dts` (1.5.0) generates `.d.ts` from JS/TS [DOC 1.5 blog] — the inverse
  direction, and for published packages Relay does not ship.
- **Comparison:** the ADR-009 requirement is one Zod source → DTO types + `openapi.json`
  (libs-server §3). A built-in would have to parse Zod schemas at runtime; none exists.
- **Verdict: KEEP-LIB** — `zod-openapi` remains the only verified Zod→OpenAPI path.

### 1.5 Drizzle + drizzle-kit → `Bun.SQL` — SPIKE-FIRST
- **Pick today:** Drizzle ORM (`bun-sqlite`, sync) + drizzle-kit dev-only (ADR-009).
- **Built-in candidate:** `Bun.SQL` SQLite adapter — `new SQL("sqlite://app.db")`,
  tagged templates, async/Promise-based, pooling [DOC https://bun.com/docs/runtime/sql];
  unified client reworked in 1.4.4, improved 1.5.0 [DOC 1.5 blog heading `Bun.SQL {%
  since "1.4.4" improved="1.5.0" %}`].
- **Comparison:** `Bun.SQL` is a driver, not an ORM: no typed schema, no query builder, and
  **no migration generation at all** — drizzle-kit's job has no built-in rival [DOC sql docs
  describe queries/transactions only]. Its API is async, which fights the frozen
  sync-transaction claim model (R-DB-002, T6 §4); SQLite pool semantics (pool size 1?
  per-connection WAL?) are still not stated on the fetched docs page [UNVERIFIED — same open
  item as T6 §4]. 1.5 improvements (48% fewer PG client instructions, `query.cancel()`) are
  PostgreSQL-shaped [DOC 1.5 blog].
- **Verdict: SPIKE-FIRST** — Drizzle stays; the T6 spike (claim-query equivalence +
  throughput + pool semantics) is the only path to a switch, and drizzle-kit is kept
  regardless because nothing built-in generates migrations.

### 1.6 LogTape + @logtape/redaction → Bun console/JSON — KEEP-LIB
- **Candidate:** `console` + `JSON.stringify` — Bun's console page documents only object-
  inspection depth (`--console-depth`, default 2) [DOC https://bun.com/docs/runtime/console];
  no JSON-mode logger, categories, sinks, or redaction appear anywhere in the fetched docs.
- **Comparison:** Relay's requirement is structured JSON stdout with field-pattern redaction
  and HMAC pseudonymisation (ADR-009, libs-server §6). A hand-rolled `console.log(JSON.stringify(...))`
  logger was already rejected there as re-implementing LogTape; 1.5 adds no logger (T6 §21
  rechecked the llms.txt runtime tree — still no logger page [DOC via T6]).
- **Verdict: KEEP-LIB** — Bun 1.5 ships no structured logger or redaction.

### 1.7 uqr → `Bun.Image` — KEEP-LIB
- **Candidate:** `Bun.Image` — since **1.3.14** [DOC https://bun.com/blog/bun-v1.4 heading],
  a "chainable image pipeline for decoding, resizing, rotating, and re-encoding JPEG, PNG,
  WebP, HEIC, and AVIF" [DOC https://bun.com/docs/runtime/image].
- **Comparison:** the fetched `Bun.Image` docs enumerate input/metadata/resize/rotate/flip/
  modulate/output-formats/placeholder/clipboard — every operation transforms an *existing*
  image; there is no text→QR synthesis operation [DOC absence from the enumerated page].
  uqr produces the pairing QR as an SVG string, which is the dashboard's need exactly.
- **Verdict: KEEP-LIB** — `Bun.Image` cannot generate a QR code from a payload string.

### 1.8 libphonenumber-js → Intl / Bun built-ins — KEEP-LIB
- **Candidate:** `Intl` — Bun's globals page lists no phone-number Intl constructor, and no
  phone API appears on any fetched Bun docs page [UNVERIFIED absence].
- **Comparison:** the library's job is numbering-plan validation/normalisation (`max`
  metadata: `isValidPhoneNumber`, parse national → E.164), which a syntax regex cannot do
  (libs-server §10). Nothing in 1.4/1.5 adds phone handling (`Bun.Image`, `Bun.markdown`,
  `Bun.diff` are the headline APIs [DOC 1.5 blog intro]).
- **Verdict: KEEP-LIB** — no built-in phone-number validation exists in Bun.

### 1.9 Scalar standalone asset → `Bun.serve` static serving — KEEP-LIB
- **Candidate:** built-in serving — directory routes `{dir}` (1.4.0 [DOC 1.4 blog]) and file
  routes over embedded assets [DOC https://bun.com/docs/runtime/http/routing].
- **Comparison:** serving is *already* built-in in the pick — Scalar is the renderer, not
  the server. Bun serves files (ETag/Range/304 handled [DOC routing]) but renders no
  OpenAPI UI; `Bun.WebView` is headless-browser automation for tests (§5), not a docs UI.
  Note the directory-route trap stands: "Bun doesn't filter dotfiles… including a .env
  file" [DOC routing] — embedded `type:"file"` assets (T6 §14), not `{dir}`, remain the
  serving path for the pinned asset.
- **Verdict: KEEP-LIB** — keep the pinned Scalar asset; serve it via built-in embedded
  file routes exactly as ADR-009/T6 already specify.

---

## §2 Android picks vs platform APIs

### 2.1 OkHttp → HttpURLConnection / HttpEngine — KEEP-LIB (expected reject confirmed)
- **Candidate:** `HttpsURLConnection` ("the Android platform includes the
  HttpsURLConnection client, which supports TLS, streaming uploads and downloads,
  configurable timeouts, IPv6, and connection pooling" [DOC
  https://developer.android.com/develop/connectivity/network-ops/connecting]) and the newer
  platform `HttpEngine` — **added in API level 34** [DOC
  https://developer.android.com/reference/android/net/http/HttpEngine].
- **Comparison:** three independent gaps. (1) **No WebSocket**: neither API's method list
  contains a WebSocket — `HttpEngine` exposes `UrlRequest`/`BidirectionalStream` (HTTP
  request/stream semantics) and an `HttpURLConnection` factory [DOC HttpEngine reference];
  the doorbell *is* a persistent WS (ADR-009). (2) **minSdk 24 < API 34**: `HttpEngine`
  cannot serve the frozen minSdk without a fallback stack anyway. (3) `HttpEngine`'s
  `HttpURLConnection` "does not implement… the HTTP cache… HTTP authentication… HTTP cookie
  storage" and has no `HttpsURLConnection` API support [DOC]. Android's own ECH guidance
  tells `HttpURLConnection` users to migrate to OkHttp (ECH "isn't planned" for
  HttpURLConnection) [DOC https://developer.android.com/privacy-and-security/encrypted-client-hello
  via search result].
- **Verdict: KEEP-LIB** — the platform HTTP client has no WebSocket and no coverage at
  minSdk 24; OkHttp stays.

### 2.2 CameraX + ZXing → Camera2 — KEEP-LIB (expected reject confirmed)
- **Candidate:** platform `android.hardware.camera2` (API 21+) [DOC
  https://developer.android.com/training/camera2].
- **Comparison:** Google's own guidance runs the other way: "Unless your app requires
  specific, low-level features from Camera2, we recommend using CameraX… CameraX is a
  Jetpack library… CameraX resolves device compatibility issues for you" and "CameraX is
  built on top of the Camera2 package" [DOC
  https://developer.android.com/training/camera/choose-camera-library]. Camera2 also still
  needs a QR decoder — no platform decoder exists (ML Kit rejected for GMS/ToS in
  libs-android §6, unchanged by anything fetched here).
- **Verdict: KEEP-LIB** — CameraX is the platform-recommended path and ZXing has no
  built-in decoder rival.

### 2.3 Room → SQLiteOpenHelper / raw SQLite — KEEP-LIB
- **Candidate:** `SQLiteOpenHelper`/`SQLiteDatabase` platform APIs.
- **Comparison:** the Room docs state the verdict directly: "We recommend using Room
  instead of using the SQLite APIs directly", citing compile-time SQL verification and
  streamlined migrations [DOC https://developer.android.com/training/data-storage/room] —
  exactly the marker/outbox transactional work Room was picked for (libs-android §11).
  (The fetched page now defaults its examples to Room 3.0.3 [DOC] — that is the ADR-009
  milestone-0 spike's business, not a native-vs-lib question.)
- **Verdict: KEEP-LIB** — official guidance recommends Room over the raw API.

### 2.4 DataStore → SharedPreferences — KEEP-LIB
- **Candidate:** platform `SharedPreferences`.
- **Comparison:** official direction is again toward the pick: "If you're using
  SharedPreferences to store data, consider migrating to DataStore instead" — DataStore
  adds coroutines/Flow, transactional `updateData`, and corruption handling [DOC
  https://developer.android.com/topic/libraries/architecture/datastore].
- **Verdict: KEEP-LIB** — SharedPreferences is the predecessor API DataStore replaces.

### 2.5 WorkManager → JobScheduler / AlarmManager raw — KEEP-LIB
- **Candidate:** platform `JobScheduler`, `AlarmManager`.
- **Comparison:** "When you want to execute tasks that will continue to run even if the app
  leaves the visible state, we recommend using… WorkManager", which persists/reboots-
  reschedules via its own SQLite store and is "the recommended replacement for previous
  Android background scheduling APIs"; "AlarmManager's exact alarms… Only use it for
  precise alarms… not for recurring background work" [DOC
  https://developer.android.com/develop/background-work/background-tasks/persistent].
- **Verdict: KEEP-LIB** — WorkManager is the platform-recommended layer over JobScheduler.

### 2.6 libphonenumber-android → `PhoneNumberUtils` — KEEP-LIB
- **Candidate:** `android.telephony.PhoneNumberUtils.formatNumberToE164(String,
  defaultCountryIso)` — added API 21, "or null if the given phone number is not valid"
  [DOC https://developer.android.com/reference/android/telephony/PhoneNumberUtils]; plus
  `areSamePhoneNumber` (API 31) whose matching is "based on libphonenumber" [DOC same page].
- **Comparison:** the full fetched method list exposes formatting/equality helpers only —
  no public parse, `isValidNumber`/`isPossibleNumber`, number-type, or metadata API
  [DOC absence from the enumerated reference]. Relay's frozen need is parse + validate +
  format E.164 behind an interface (libs-android §8); the platform covers only the format
  step, with opaque failure (null) semantics.
- **Verdict: KEEP-LIB** — `PhoneNumberUtils` formats but cannot validate; keep
  libphonenumber-android (a formatting-only SPIKE against the platform API is possible
  later, [UNVERIFIED] value — not recommended now).

### 2.7 Turbine → kotlinx-coroutines-test built-ins — KEEP-LIB (narrow)
- **Candidate:** `runTest` + `first()`/`toList()`/`drop().first()` and manual
  `backgroundScope.launch { flow.toList(values) }` collection [DOC
  https://developer.android.com/kotlin/flow/test].
- **Comparison:** the official page itself presents the built-ins *and* then recommends
  the third-party library: "The third-party Turbine library offers a convenient API…
  `repository.scores().test { … awaitItem() }`" [DOC same page]. Built-ins cover finite
  flows and single emissions, but interleaved emit→assert on an infinite flow needs
  hand-managed collection + index assertions (the page's own example asserts
  `values[0]`, `values[2]` [DOC]). For `StateFlow` specifically, Google recommends
  asserting `.value` instead of collecting [DOC] — Relay should follow that and keep
  Turbine only for cold-flow interleaving assertions. Test-only artifact: zero APK cost.
- **Verdict: KEEP-LIB** — Google's own testing docs endorse Turbine for this pattern;
  narrow its use to cold flows and prefer `.value` for StateFlow.

### 2.8 MockWebServer → AndroidX Test built-ins — KEEP-LIB
- **Candidate:** AndroidX Test (runner/rules/Espresso/Compose test) [DOC
  https://developer.android.com/training/testing/instrumented-tests].
- **Comparison:** AndroidX Test provides runners and UI interaction, but no scriptable
  fake HTTP/WS server; MockWebServer is OkHttp's own testing library "for testing HTTP,
  HTTPS, and HTTP/2 clients" on the same train as production OkHttp [DOC
  https://square.github.io/okhttp via search]. The known open item is unchanged:
  MockWebServer WS-upgrade support [UNVERIFIED — carried spike from libs-android §17].
- **Verdict: KEEP-LIB** — no platform fake server exists; test-only cost is nil.

### 2.9 Robolectric → mockable android.jar / instrumented-only — KEEP-LIB
- **Candidate:** AGP's mockable Android library + instrumented tests only.
- **Comparison:** the mockable jar's method bodies are removed — "If any of the methods
  are accessed, the test throws an exception" (`Method … not mocked`) [DOC
  https://developer.android.com/training/testing/local-tests]; instrumented tests "run
  much more slowly" and Google recommends them "only in cases where you must test against
  the behavior of a real device" [DOC instrumented-tests page]. Robolectric runs a
  simulated Android environment "inside a JVM, without the overhead and flakiness of an
  emulator" [DOC https://developer.android.com/training/testing/local-tests/robolectric] —
  the fast JVM shape Relay's Room/marker tests need (libs-android §17). Google also warns
  it is not a complete emulator replacement and advises last-resort use for pure unit
  tests [DOC] — consistent with the existing pick's placement.
- **Verdict: KEEP-LIB** — the built-in alternatives are stub-throwing or emulator-slow;
  Robolectric stays for JVM Android-framework tests.

### 2.10 kotlinx.serialization → org.json — KEEP-LIB
- **Candidate:** platform `org.json.JSONObject` — "A modifiable set of name/value
  mappings… This class can coerce values to another type when requested" (e.g. strings
  coerced to numbers/booleans) [DOC https://developer.android.com/reference/org/json/JSONObject].
- **Comparison:** org.json is an untyped, dynamically-coercing bag: no compile-time DTOs,
  no unknown-key strictness, no schema drift detection — the opposite of the wire-freeze
  discipline kotlinx.serialization's `@Serializable` DTOs enforce (libs-android §3).
  Android's own codelabs teach kotlinx.serialization for turning REST JSON into Kotlin
  objects [DOC via search: developer.android.com codelabs].
- **Verdict: KEEP-LIB** — org.json cannot enforce typed DTOs; kotlinx stays.

---

## §3 Tooling / CI picks vs built-ins

### 3.1 lefthook → plain git hooks + `bun lint/fmt --staged` — SPIKE-FIRST
- **Candidate:** checked-in `.githooks/pre-commit` running built-ins. Bun documents the
  exact pattern: "`--staged` lints the files you're about to commit, so you don't need
  lint-staged… `bun lint --staged --fix`" and `bun fmt --staged` "formats only the files
  you're about to commit and stages them again" [DOC https://bun.com/docs/lint;
  https://bun.com/docs/format "Git hooks" sections]. Shipped with `bun lint`/`bun fmt`
  themselves (**1.5.0** / 1.4.4→1.5.0 [DOC 1.5 blog]).
- **Comparison:** the TS slice is now fully covered by built-ins (this is the same change
  that killed Biome). What lefthook still buys (libs-prod §5): parallel staged jobs,
  per-file-type routing to **ktlint** and **Betterleaks** (neither is a Bun built-in),
  and one `lefthook install` bootstrap. Plain hooks must hand-roll: staged-file plumbing
  (`git diff --cached --name-only`), ktlint invocation scoped to staged `.kt` files, a
  Betterleaks staged scan, *and* contributor bootstrap (`git config core.hooksPath
  .githooks` documented + a setup script). Feasible in ~30 lines of shell, but it is
  exactly the plumbing lefthook's tests cover.
- **Verdict: SPIKE-FIRST** — spike a plain `.githooks` script against the full lefthook
  job list (bun lint/fmt staged + ktlint staged + Betterleaks staged + bootstrap docs);
  switch only if the spike is boring. Ranked #3 in §6.

### 3.2 ktlint → Android Lint / Android Studio formatter only — KEEP-LIB
- **Candidate:** Android Lint via `./gradlew lint` [DOC
  https://developer.android.com/studio/write/lint] plus the IDE formatter.
- **Comparison:** the fetched Lint page enumerates correctness/security/performance/
  usability/a11y/i18n checks (manifest order, API levels, HardcodedText, …) — no Kotlin
  *formatting* check or fix task appears [DOC absence from the enumerated page]; the
  standalone `lint` CLI likewise only analyzes. The Android Studio formatter is an IDE
  action with no CLI/CI gate on the fetched docs. ktlint is the only CI-runnable Kotlin
  formatter/linter (its `android_studio` code style explicitly targets compatibility
  with the Studio formatter [DOC https://ktlint.github.io/ktlint/latest/rules/code-styles
  via search]). Maturity note stands: ktlint 2.0.0 shipped 2026-12-07 and carries the
  ADR-009 verify-first spike (Gradle 9.9.4/Kotlin 2.5.0 compat) [DOC libs-prod §4].
- **Verdict: KEEP-LIB** — Lint does not format Kotlin and the Studio formatter cannot run
  in CI; ktlint stays behind its existing spike.

### 3.3 k6 → Bun-native load scripts — KEEP-LIB
- **Candidate:** hand-rolled Bun `fetch` loops (optionally `Bun.FetchSession`, since
  1.4.3 [DOC 1.5 blog]) or `bun test` against a loopback server.
- **Comparison:** neither offers staged scenarios, threshold aborts, or summary artifacts
  — the earn-its-place features libs-prod §10 already identified. Bun's own load numbers
  in release posts are vendor benchmarks of `Bun.serve`, not a test harness [DOC 1.5 blog
  HTTP/2 section]. The RSS-slope soak sampler is already a Bun/shell script and
  complements (not replaces) k6's plateau profiles.
- **Verdict: KEEP-LIB** — no built-in load/soak tester with thresholds exists.

### 3.4 Changie → `bun pm version` / manual tags — KEEP-LIB
- **Candidate:** `bun pm version` [DOC https://bun.com/docs/pm/cli/pm]: bump semver,
  optionally git-commit + tag (`from-git` included).
- **Comparison:** `bun pm version` manages the *bump*, not the *changelog*: no per-change
  fragment files, no batched release-notes generation — Changie's entire job (libs-prod
  §17). It could automate ADR-009's "manual tags" step, but that is an addition to the
  release runbook, not a Changie replacement.
- **Verdict: KEEP-LIB** — `bun pm version` does not generate changelogs.

### 3.5 VitePress → `Bun.markdown` + `bun fmt`/lint — KEEP-LIB
- **Candidate:** `Bun.markdown` (since 1.3.8, improved 1.4.0 [DOC 1.4 blog]) — "an HTML
  string / React elements / custom callbacks" renderer [DOC
  https://bun.com/docs/runtime/markdown]; `bun fmt` formats Markdown/MDX [DOC format
  docs]; `bun lint` carries 21 Markdown rules [DOC 1.5 blog rule table].
- **Comparison:** `Bun.markdown` is explicitly "**Unstable API — under active
  development and may change**" and its HTML output "is not sanitized" (raw HTML/event
  handlers/`javascript:` hrefs pass through) [DOC markdown docs; 1.4 blog]. It is a
  parser/renderer with no routing, nav, search, theming, or site build. The lint rules
  are also not zero-config: JSON/Markdown rules are the documented exception needing an
  ESLint config with `@eslint/markdown` installed [DOC https://bun.com/docs/lint
  "Configure rules"]. VitePress 1.6.4 (pinned, stable >1 year [DOC libs-prod §16])
  remains the only complete docs-site pick.
- **Verdict: KEEP-LIB** — an unstable, unsanitized parser is not a docs site.

### 3.6 Betterleaks → Bun security-scanner API / `bun audit` — KEEP-LIB
- **Candidate:** the pm Security Scanner API [DOC
  https://bun.com/docs/pm/security-scanner-api] and `bun audit`.
- **Comparison:** the scanner API is a *hook*, not a scanner: you configure
  `[install.security] scanner = "<some npm package>"` — Bun's own example,
  `@oven/bun-security-scanner`, is explicitly "not a real package" [DOC same page]. It
  receives resolved package name/version/tarball at install time — it cannot scan git
  history or staged diffs for secrets, which is Betterleaks' job (with its v2
  validation-OFF/`--redact` config, libs-prod §8). `bun audit` reports npm advisories
  (§3.7). Neither touches leaked credentials in the tree.
- **Verdict: KEEP-LIB** — the built-in is an interface third-party scanners plug into;
  it replaces nothing here.

### 3.7 OSV-Scanner → `bun audit` (+`fix`, scanner API) — KEEP-LIB
- **Candidate:** `bun audit` as documented today [DOC https://bun.com/docs/pm/cli/audit]:
  reads `bun.lock`, queries the npm advisory endpoint, `--prod`/`--omit`/`--ignore`/
  `--json` filtering, exit-code semantics; `bun audit fix` (**since 1.4.0** [DOC 1.4
  blog]) upgrades vulnerable packages within/beyond ranges.
- **Comparison:** `bun audit` is npm-ecosystem-only: scoped-registry packages without an
  advisory endpoint are "listed as skipped" [DOC audit docs]. OSV-Scanner's earning
  feature (libs-prod §7) is one pinned binary covering **both** ecosystems — `bun.lock`
  **and** Gradle — which no Bun built-in can see. `bun audit fix` is a genuine addition
  (already complementary per-PR), and a scanner-API wrapper could query OSV at install
  time (SPIKE candidate, §6 note) — but install-time gating does not replace the CI
  full-tree scan, and would add install-time network egress.
- **Verdict: KEEP-LIB** — `bun audit` cannot scan the Android/Gradle tree; OSV stays
  (ADR-009's CI-only-tooling ruling unchanged).

### 3.8 jk1 license check → `bun pm licenses` — KEEP-LIB (Android) / SPIKE-FIRST (TS side)
- **Candidate:** `bun pm licenses` — lists dependencies grouped by license from
  `node_modules` package.json files, `--json`/`--prod`/`--omit` flags [DOC
  https://bun.com/docs/pm/cli/pm]; announced as new in **1.4.0** [DOC 1.4 blog heading
  `bun pm licenses {% since "1.4.0" %}`]. (First-shipped version tag [UNVERIFIED] — the
  current docs example banner reads v1.3.0; either way it predates the 1.5.0-day-one
  maturity concern.)
- **Comparison:** split verdict by ecosystem. **Android:** `bun pm licenses` knows nothing
  about Gradle — jk1's `checkLicense` gate (fails the build on non-allowlisted licenses
  [DOC libs-prod §9]) has no built-in rival. **TS side:** the planned own allowlist script
  (libs-prod §9) currently hand-parses lockfile/package.json license fields;
  `bun pm licenses --json --prod` replaces that *inventory* step (it already emits
  `{license: [{name, versions, …}]}` and marks dev-only packages [DOC pm docs]). But it
  is an inventory, not a gate: no allowlist/fail mode exists on the fetched docs —
  "Unknown" license grouping must still be failed by our script.
- **Verdict: KEEP-LIB for jk1; SPIKE-FIRST for the TS inventory step** — spike
  `bun pm licenses --json --prod` as the data source for the allowlist script (including
  its documented requirement of `bun.lock` + `node_modules` and skip-missing-package
  warning [DOC]).

---

## §4 Other ADR-009 picks swept (no switch)

| Pick | Built-in candidate | Verdict + evidence |
|---|---|---|
| Biome (already switched in ADR-009) | `bun lint` (**1.5.0**, 1,048 rules, type-aware without the `typescript` package [DOC 1.5 blog; https://bun.com/docs/lint]) / `bun fmt` (1.4.4→1.5.0, Prettier-compatible, formats Markdown too [DOC format docs]) | **SWITCH-TO-BUILTIN — already done in ADR-009**, reaffirmed: blog benchmarks put `bun lint` at 0.64 s vs ESLint's 19.9–36.9 s on Effect's `recommendedTypeChecked` corpus [DOC]. Maturity caveat unchanged: 1.5.0 is days old at audit date; ADR-009's milestone-0 spike + Biome fallback stands. |
| Hono (REJECTED, ADR-009) | `Bun.serve` routes (already the pick) | Unchanged. 1.5 adds HTTP/2 in `Bun.serve` (since 1.4.1 [DOC 1.5 blog]) but T6 §1 keeps it experimental-status REJECT-now (WS is HTTP/1.1-only). No framework case appears. |
| Manual `AppContainer` (own code) | Hilt/Koin | Unchanged: no platform DI container; libs-android §1 reasoning untouched by anything fetched. |
| Custom bounded JSONL Android logger + crash handler (own code) | `android.util.Log`/Logcat | KEEP custom. No fetched platform API offers bounded rotating file sinks + allowlist redaction; Logcat was already insufficient in libs-android §4–5. [UNVERIFIED — platform Log reference page not fetched this pass; absence claim rests on libs-android §4.] |
| Navigation-compose 2.10.2 | Navigation3 / platform intents | Unchanged (libs-android §16): successor line exists but ADR-009 froze nav-compose pre-MVP; not a native-vs-lib question. |
| JUnit4 / AndroidX Test / Compose UI test | — (already platform test stack) | Already built-in picks; §2.8–2.9 cover the third-party test libs. Bun-side equivalent (`bun test` + coverage/parallel/isolate since 1.3.13–1.4 [DOC 1.4 blog]) already ADOPT-NOW in T6 §15. |
| Dependabot | `bun update` transitive updates (1.4.0 [DOC 1.4 blog]) | KEEP Dependabot: `bun update` is a manual command, not a PR-opening bot across bun+Gradle+Actions ecosystems (libs-prod §7). |
| GitHub Actions pins | — | No platform alternative in scope; `bun pm cache pack/unpack` (docs fetched [DOC pm page]) is a CI-cache *add-on* candidate, not a replacement — noted, not adopted. |
| Maestro / Roborazzi (adopt-later) | `Bun.WebView` is server-side only | Unchanged; see §5 WebView row for the dashboard-smoke-tests niche. |

## §5 Bun 1.4/1.5 end-to-end sweep (headings enumerated)

Method: every `##`/`###` heading in the fetched 1.5.0 and 1.4.0 posts was checked against
the adopted-pick list. Rows below are only features that obsolete a pick, add a missed
capability, or were explicitly named in the task. Everything else (performance, JSC,
Windows, Node-compat fixes) touches no adopted lib.

| Feature (version) | Obsoletes / adds | Disposition |
|---|---|---|
| `bun compile` AOT (**1.5.0**) [DOC 1.5 blog] | Would replace nothing adopted (build mode, not a lib) | **REJECT-now** — docs still label AOT experimental (T6 §14 [DOC compatibility page]) despite the blog's production claim for Claude Code; blog itself notes warmed JIT wins on untyped/`eval` code (Express −11%, Fastify −20%) [DOC] — Relay's hot paths are SQLite+Zod. Revisit when the experimental label drops. |
| `bun check` (1.4.3→1.5.0), `bun lint` (1.5.0), `bun fmt` (1.4.4→1.5.0) | typescript (CI), Biome | See §1.1, §4. The Biome switch is already in ADR-009. |
| `Bun.SQL` rework (1.4.4→1.5.0) + `bun:sqlite` UDFs (1.4.4) | Drizzle candidate | See §1.5 (SPIKE-FIRST). UDFs/hooks: REJECT per T6 §3 (pre-commit firing, re-entrancy hazard). |
| `Bun.FetchSession` (1.4.3) [DOC 1.5 blog] | — | Already ADOPT-NOW (T6 §12 webhook session). No lib involved. |
| `Bun.WebView` (1.3.12→1.4.0) [DOC 1.4 blog] | **Adds capability Relay lacks**: headless-browser automation "without Puppeteer or Playwright" [DOC] | **ADOPT-LATER candidate** for dashboard smoke tests only (no Playwright/Puppeteer is adopted, so nothing is obsoleted; k6 load and Maestro native flows are untouched). Linux needs an installed Chrome/Chromium [DOC] — CI cost is the gate. |
| `Bun.markdown` (1.3.8→1.4.0) | VitePress candidate | REJECT — unstable + unsanitized (§3.5). |
| `bun lint` Markdown rules (21 rules, 1.5.0) | markdownlint (never adopted) | REJECT-now: needs `@eslint/markdown` config installed [DOC lint]; libs-prod §6 already rejected markdownlint on voice-rule grounds. `bun fmt` formatting Markdown is the adopted slice. |
| `Bun.Image` (1.3.14) | uqr candidate | REJECT for QR (§1.7). No adopted image-processing lib exists to replace. |
| `Bun.diff` (**1.5.0**) [DOC 1.5 blog] | Replaces the npm `diff` package's API shape [DOC] | **ADOPT-LATER candidate** for the doc-sync/golden-fixture scripts if they ever hand-roll diffing; no adopted diff lib is obsoleted. |
| `bun pm licenses` (1.4.0) | TS license inventory | SPIKE-FIRST (§3.8). |
| `bun pm diff` (1.4.0→1.5.0) [DOC pm docs] | — | **ADOPT-LATER candidate** (additive): flags new lifecycle scripts, `eval`/network-API surface, and executable flips when reviewing Dependabot bumps [DOC]. Replaces no adopted tool (Socket was rejected; this is a review aid, not a gate). |
| `bun audit fix` (1.4.0) | — | Additive, already complementary to OSV (§3.7). |
| Security Scanner API (pm) | OSV/Betterleaks candidate | REJECT as replacement (§3.6–3.7): hook for third-party scanner packages; example name is fictional [DOC]. Optional future SPIKE: wrap OSV as an install-time scanner — only if install-time egress is acceptable, which CI-only OSV currently avoids. |
| `bun test` Vitest compat + jsdom/happy-dom envs (**1.5.0**) [DOC 1.5 blog] | — | REJECT: Relay tests are authored for `bun:test` (T6 §15); no Vitest/jsdom lib is adopted to replace. |
| `bun build --dts` / `--library` (**1.5.0**) [DOC 1.5 blog] | `tsc --declaration` (unused) | REJECT: for publishing JS packages with types [DOC]; Relay ships one binary. (`bun check` docs likewise: "Keep tsc to generate .d.ts" — a job Relay never runs.) |
| `import.meta.glob` (**1.5.0**), `Bun.Glob` extglob/brace ranges (1.5.0) [DOC 1.5 blog] | — | Already covered: T6 §10 ADOPT-NOW for build-time migration enumeration. No glob lib adopted. |
| `bun run --parallel` (1.3.9→1.4.0) [DOC 1.4 blog] | npm-run-all/concurrently (never adopted) | REJECT: `scripts/ci.sh` is deliberately sequential fail-fast (libs-prod §2); no adopted lib replaced. |
| `Bun.cron`/`Bun.CSRF`/`Bun.Cookie`, `--cpu-prof*`/`--heap-prof*`, `--bytecode`, `--define`, `bun test --coverage/--parallel/--isolate`, `bun --hot` | — | All already dispositioned in T6 (§7, §11, §13, §15, §16, §19) and unchanged by this pass: CSRF/Cookie/FetchSession ADOPT-NOW, `--hot` REJECT-prod, profs/bytecode ADOPT-NOW (runbook/release flags). None obsoletes an adopted lib. |
| HTTP/2 in `Bun.serve` (1.4.1), HTTP/3 (1.3.14) [DOC 1.5/1.4 blogs] | — | REJECT-now per T6 §1 (experimental; WS is HTTP/1.1-only). No lib impact. |
| Zip in `Bun.Archive` (**1.5.0**) | — | REJECT-now per T6 §10 (zstd-entry compatibility); tar.gz already covers backup bundles. No adopted archive lib. |
| Native TS type stripping (runtime) | — | Unchanged mechanism: `bun run` strips types and ignores them [DOC 1.5 blog `bun compile` section] — which is precisely why `bun check` (§1.1) is the checker-half that completes the toolchain. No further lib falls. |

## §6 Ranked SWITCH / SPIKE-FIRST recommendations

1. **SWITCH-TO-BUILTIN — `typescript` CI gate → `bun check`** (§1.1). Evidence: shipped
   since 1.4.3, matches TS 7.1 error-for-error on Bun's own 14,132-configuration TS-suite
   runs, 1.5–3.7× faster than `tsc` 7.1 [DOC 1.5 blog]. Action: ADR-009 already lists
   `bun check` among built-ins; make the milestone-0 spike the confirmation run (Relay
   tree, strict flags) rather than a `tsc` 7.1.2 tool-chain gamble, and pin any retained
   `typescript` devDep to `bun -p process.versions.typescript` for editor parity [DOC].
2. **SPIKE-FIRST — TS license inventory → `bun pm licenses --json --prod`** (§3.8).
   Evidence: since 1.4.0, emits machine-readable license groups with dev-marking [DOC];
   replaces hand-parsing in the planned allowlist script. jk1 (Android) unchanged — the
   spike covers only the inventory step; the fail-on-Unknown/disallowed gate stays ours.
3. **SPIKE-FIRST — lefthook → plain `.githooks` + `bun lint/fmt --staged`** (§3.1).
   Evidence: Bun documents the staged-hook pattern verbatim and ships `--staged` in
   1.5.0 [DOC]. Ranked last because the TS slice is the easy half; the spike must prove
   ktlint-staged, Betterleaks-staged, parallel execution, and contributor bootstrap
   before lefthook (2.3.3, zero-dep binary [DOC libs-prod §5]) is dropped.

Everything else: **KEEP-LIB** as adopted. No Android pick has a native replacement —
in four cases (CameraX, Room, DataStore, WorkManager) Google's own docs recommend the
adopted pick over the platform primitive [DOC].

## §7 Open verifications carried out

1. `bun check` on the real Relay tree under strict flags (milestone-0 confirmation,
   §1.1/§6.1) — blog parity numbers are Bun's corpora, not Relay's.
2. `bun pm licenses` output shape on Relay's actual `bun.lock` (dev-marking, Unknown
   bucket, missing-package warnings) feeding the allowlist gate (§3.8). Exact
   first-shipped version [UNVERIFIED] — 1.4.0 blog tag vs v1.3.0 docs banner.
3. Plain-hooks spike coverage of ktlint/Betterleaks staged runs (§3.1) — Betterleaks
   staged-mode invocation [UNVERIFIED] this pass.
4. No OpenAPI generator / Intl phone API / JS schema validator found in Bun docs fetched
   [UNVERIFIED absence claims §1.3, §1.4, §1.8] — absence-of-evidence, stated as such.
5. `Bun.WebView` dashboard-smoke-tests niche (§5) — Linux Chrome dependency cost
   [UNVERIFIED] until a CI spike prices it.
6. Carried from T6/libs (unchanged): Bun.SQL SQLite pool semantics [UNVERIFIED];
   MockWebServer WS-upgrade support [UNVERIFIED]; Scalar/libphonenumber `--compile`
   embedding confirmation runs.

— End of audit.
