# T2 — Android library / built-in research (Relay, Kotlin/Compose)

SHA: n/a (greenfield) · Date: 2026-12-20 · Evidence tier: `.cache/research-*` (not shipped docs)

Method: every version below checked 2026-12-20 against a primary source — Maven Central / Google Maven
`maven-metadata.xml` (or POM), `developer.android.com/jetpack/androidx/versions/stable-channel`,
official docs (developers.google.com/ml-kit, docs.sentry.io, develop.sentry.dev), or the upstream
GitHub repo/LICENSE. No version is from memory. Where the exact release day of the latest *stable*
could not be separated from a later alpha/rc train in metadata, the day is tagged `[UNVERIFIED]`
(the version itself is verified latest-stable).

Hard constraints applied to every verdict:

- **No Google services** (R-GOOGLE-001): no Firebase, no Play-services-dependent artifact. Any
  candidate whose default/recommended path downloads models or modules via Google Play Services is
  flagged `GMS ✗` even if a bundled fallback exists.
- **Never default-SMS-app components** (R-GOOGLE-002): no candidate below adds `ROLE_SMS`,
  `SMS_DELIVER`, or provider-write components. [PROPOSED] none needed.
- **Latest stable only**: alpha/beta/rc trains are named only to be excluded.
- Baseline stack already frozen in `META.md` / `units/android-*.md` (Kotlin 2.5.0, AGP 9.5.3,
  compile/target 37, min 24, manual `AppContainer` ADR-006, OkHttp, Room 2.8.5) is treated as the
  incumbent to beat, not a blank slate.

Tag legend: `[DOC]` = stated in fetched primary source (URL in row) · `[UNVERIFIED]` = not verified
from a primary source this pass (reason stated) · `[INFERRED]` = deduced, basis stated ·
`[PROPOSED]` = Relay design decision.

## 0. GMS-trap summary (read first)

| Candidate | GMS behaviour | Verdict impact |
|---|---|---|
| ML Kit barcode, unbundled `com.google.android.gms:play-services-mlkit-barcode-scanning:18.3.1` | Model dynamically downloaded/managed via Google Play Services [DOC https://developers.google.com/ml-kit/vision/barcode-scanning/android] | REJECT — needs GMS on device |
| ML Kit barcode, bundled `com.google.mlkit:barcode-scanning:17.3.0` | Model statically linked (+2.4 MB), available immediately, no download [DOC same URL] — but POM licence is "ML Kit Terms of Service", not Apache [DOC POM below] | REJECT — closed terms + size; ZXing earns the place instead |
| Google Code Scanner (`play-services-code-scanner`) | Unbundled library downloaded before use [DOC https://developers.google.com/ml-kit/vision/barcode-scanning/code-scanner] | REJECT — GMS download path |
| Firebase (any) | Play-services/Firebase backend | REJECT — constraint |
| Sentry SaaS (`sentry.io`) | Not GMS, but event data leaves the device to a third-party SaaS [DOC https://docs.sentry.io/platforms/android/data-management/data-collected] | REJECT MVP — privacy, §5 |
| Koin | No GMS, but POM pulls `androidx.appcompat:appcompat` + `fragment-ktx` into a Compose-only app [DOC POM §1] | REJECT — bloat + service locator |
| `androidx.credentials:credentials-play-services-auth` | Play-services-backed credential artifact exists in AndroidX test/credentials family [DOC stable-channel listing, Apr 2026] | Not a candidate; never add |

Everything adopted below is GMS-free: AndroidX (Apache-2.0, runs without Play services; note
WorkManager's *optional* GCM expedited-job path is not used — jobs run via platform JobScheduler
[PROPOSED, verify in spike, §13]), OkHttp, kotlinx, ZXing, CameraX, libphonenumber.

## 1. Dependency injection — manual AppContainer vs Hilt vs Koin

Incumbent: ADR-006 manual `AppContainer` in `Application` [CODE decisions/ADR-006-android-structure.md].

| Candidate | Latest stable (verified) | License | Maintenance signal | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Manual `AppContainer` (own code) | n/a — own ~1 file | n/a | n/a | Yes | **ADOPT** — single module graph (~5 singletons: Room, stores, OkHttp, logger, crypto) is exactly what a constructor-tree does best; zero codegen, zero KSP tracking vs Kotlin 2.5, unit-testable by constructor params. Earns its place because refs are DI-free [CODE ADR-006] and the graph is small/linear. |
| Hilt: `com.google.dagger:hilt-android:2.61` (2026-12-02, latest overall) [DOC https://repo1.maven.org/maven2/com/google/dagger/hilt-android/maven-metadata.xml] + `androidx.hilt:hilt-navigation-compose:1.4.0` (2026-07-01 stable) [DOC https://developer.android.com/jetpack/androidx/versions/stable-channel] | Apache-2.0 [DOC POM https://repo1.maven.org/maven2/com/google/dagger/hilt-android/2.61/hilt-android-2.61.pom] | Active; Dagger 2.61 Dec 2026 tracks Kotlin 2.5 | Yes | **REJECT** — compile-time codegen + KSP/Gradle wiring buys nothing at this graph size; every new dep (WorkManager workers, FGS) needs `@HiltWorker`/`@EntryPoint` ceremony. Revisit only if module count >3 grows. |
| Koin: `io.insert-koin:koin-android:4.2.2` stable (4.3.0-Beta1 is latest overall, excluded) [DOC https://repo1.maven.org/maven2/io/insert-koin/koin-android/maven-metadata.xml]; exact 4.2.2 release day `[UNVERIFIED]` | Apache-2.0 [DOC POM …/koin-android-4.2.2.pom] | Active (4.2.x, 2026) | Yes, but POM deps include `androidx.appcompat:appcompat`, `fragment-ktx`, `activity-ktx` [DOC same POM] | **REJECT** — service-locator hides the graph, fails at runtime not compile time, and drags AppCompat/Fragment into a Compose-only APK (size + a11y/theme surface we do not need). |

APK impact: manual = 0; Hilt runtime small but KSP build cost real; Koin = AppCompat stack [INFERRED ≈ +1 MB, UNVERIFIED exact].

## 2. Networking + WebSocket — OkHttp vs Ktor Client

Incumbent: OkHttp 5.5.1 WS persistent connection (`units/android-connection.md`).

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| OkHttp `com.squareup.okhttp3:okhttp:5.5.1` (lastUpdated 2026-10-22, latest overall) [DOC https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/maven-metadata.xml] | Apache-2.0 [DOC POM …/okhttp-5.5.1.pom; deps: kotlin-stdlib, okio] | Very active (5.5.x train 2026) | Yes | **ADOPT** — the persistent WS *is* the product's doorbell; OkHttp's `WebSocket` + ping/pong + MockWebServer (§17) on one train is the lowest-risk path, and every pinned reference gateway uses this shape [CODE research notes]. |
| Ktor Client `io.ktor:ktor-client-okhttp:3.6.3` / `-core:3.6.3` (2026-12-17, latest overall) [DOC https://repo1.maven.org/maven2/io/ktor/ktor-client-okhttp/maven-metadata.xml] | Apache-2.0 [DOC POM …/ktor-client-core-3.6.3.pom] | Active (JetBrains) | Yes (okhttp engine) | **REJECT** — adds a coroutine-facade layer over the same OkHttp engine for REST we barely make (claim/report/heartbeat), and Ktor's native CIO WS would be the risky variant on hostile OEM networks [INFERRED]. Earn-nothing: one HTTP stack to debug (timeouts, interceptors for auth/redaction, WS backoff) beats two. |
| Coroutines (platform) `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0` stable (1.12.0-rc01 latest overall, excluded) [DOC https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-android/maven-metadata.xml]; exact day `[UNVERIFIED]` | Apache-2.0 [DOC kotlinx POM family] | Active | Yes | **ADOPT** (built-in choice) — StateFlow screens + structured FGS/worker scopes are already the design [CODE units]. |

APK impact: OkHttp+Okio ≈ 1–1.5 MB dex `[UNVERIFIED estimate]`; Ktor would not remove OkHttp (engine), only add ~1 MB `[UNVERIFIED]`.

## 3. JSON — kotlinx.serialization

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| `org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0` (2026-11-11, latest overall) [DOC https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-serialization-json/maven-metadata.xml] — matches META | Apache-2.0 [DOC POM …/kotlinx-serialization-json-1.13.0.pom] | Active, Kotlin-team owned, compiler plugin bundled since Kotlin 2.0 [DOC META §stack] | Yes | **ADOPT** — compile-time `@Serializable` DTOs shared shape with wire.md freezes; canonical-JSON fingerprint still needs own key-sort writer [PROPOSED §catalogs/wire] but parsing/encoding is solved. |
| Moshi / Gson / Jackson | not fetched — no candidate passes the "already needed?" bar | various | — | Yes | **REJECT** (not researched further) — reflection/codegen second stack; Gson would only enter as a Tink transitive (§14) and must be excluded or accepted consciously. |

## 4. Structured logging — bounded rotating JSONL file + redaction

Requirement (rulebook shape): structured log, redacted, bounded file rotation. Server side adopted
LogTape+redaction [DOC .cache/libs-server.md §6]; the phone has no equivalent need for a framework.

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Custom logger (own `AppLog` interface → JSONL file sink + debug Logcat sink) | n/a | n/a — own code | n/a | Yes | **ADOPT** — the sink is the hard part (daily rotation, 5 MB × 3 cap [PROPOSED], fsync-free append, redaction allowlist) and no candidate below provides JSONL file rotation + field redaction for *our* fields (message body, `to`/`from`, `rt_dev_…` credential, pairing secret, SAS code must never be logged; log `message_id`+state+error_code only [PROPOSED]). ~150 lines, fully testable, zero stale-dep risk on Kotlin 2.5/compileSdk 37. |
| Timber `com.jakewharton.timber:timber:5.0.1` (2021-08-13, latest overall) [DOC https://repo1.maven.org/maven2/com/jakewharton/timber/timber/maven-metadata.xml] | Apache-2.0 [DOC POM …/timber-5.0.1.pom] | **Stale** — no release in 5+ years; pre-dates Kotlin 2.x metadata | Yes | **REJECT** — a tree/forest facade whose only sinks we need are Logcat (debug) + our own file; adopting a frozen 2021 artifact for `Timber.d/w/e` sugar risks metadata incompatibility with Kotlin 2.5 `[UNVERIFIED — spike would be required, which is itself the tell]`. |
| Napier `io.github.aakira:napier(-android):2.7.1` (2024-01-04, latest overall) [DOC https://repo1.maven.org/maven2/io/github/aakira/napier/maven-metadata.xml] | Apache-2.0 [DOC POM …/napier-2.7.1.pom] | Stale since Jan 2024; KMP-first positioning | Yes | **REJECT** — Android-only app; Napier's value (KMP multiplatform loggers) is exactly the axis we do not have, and 2024 vintage has the same Kotlin-2.5 question as Timber. |

[PROPOSED] Logger contract: `log(level, event, fields: Map<String,Any?>)` with an allowlist
serializer — unknown/string-freeform message text is dropped, never interpolated with bodies or
numbers. Ship logs only via user-initiated export from the health screen (share intent), never
auto-upload. This matches the self-host, no-third-party posture of §5.

## 5. Crash reporting (no Google services) — custom handler vs ACRA vs Sentry

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Custom `UncaughtExceptionHandler` → redacted crash JSON in `filesDir/crashes/` → uploaded next launch via existing uplink queue | n/a | n/a | n/a | Yes | **ADOPT (MVP)** — blast radius is one file write + process death (already the fate); redaction is the same allowlist as §4; upload rides the proven claim/report plumbing instead of a new network path. Earns its place: crash loop protection (cap 1 file/24 h [PROPOSED]) is 20 lines, no SDK. |
| ACRA `ch.acra:acra-core:5.14.2` (metadata lastUpdated 2026-10-01, latest overall) [DOC https://repo1.maven.org/maven2/ch/acra/acra-core/maven-metadata.xml] | Apache-2.0 [DOC POM …/acra-core-5.14.2.pom; core deps shown: annotation, kotlin-stdlib, auto-service-annotations] | **Active** (5.11→5.14 through 2026) | Yes | **ADOPT-LATER** — the credible upgrade path if custom handling grows (HttpSender to *our own* server endpoint, minidump-lite); not MVP because its dialog/report-template surface is more than a single-operator gateway needs today. Verify compileSdk-37 support in spike before adopting `[UNVERIFIED]`. |
| Sentry Android `io.sentry:sentry-android:8.69.0` stable (9.0.0-alpha.2, 2026-12-18, excluded) [DOC https://repo1.maven.org/maven2/io/sentry/sentry-android/maven-metadata.xml]; exact 8.69.0 day `[UNVERIFIED]` | SDK: MIT [DOC POM …/sentry-android-8.69.0.pom]. Self-hosted *server*: FSL (Fair Source, converts to Apache-2.0 after 2 years; not OSI today) [DOC https://develop.sentry.dev/self-hosted/] | Very active | SDK itself no GMS; **SaaS = data to sentry.io** [DOC https://docs.sentry.io/platforms/android/data-management/data-collected] | **REJECT (MVP)** — three independent reasons: (1) Privacy: Sentry collects runtime data by design unless scrubbed with `beforeSend` [DOC https://docs.sentry.io/platforms/android/data-management/sensitive-data]; in an SMS gateway, breadcrumbs/extras are one careless `setExtra` away from leaking bodies/numbers to a US SaaS. SaaS is therefore *allowed by licence but rejected by threat model* for MVP. (2) Size/surface: the POM aggregates `sentry-android-ndk` + `sentry-android-replay` [DOC same POM] — native libs per ABI + session-replay machinery we must explicitly exclude (`sentry-android-core` only) and replay must never ship in an SMS app. (3) Self-host cost: minimum 4 CPU / **16 GB RAM + 16 GB swap** / 20 GB disk, Docker Compose stack (Kafka, ClickHouse, Snuba…) [DOC https://develop.sentry.dev/self-hosted/] — grotesquely disproportionate next to the Bun server it would monitor. Revisit only for a multi-operator fleet. |

## 6. QR pairing scan — ZXing embedded vs CameraX+ZXing vs ML Kit

Task claim to verify: *"ML Kit needs Google Play services on most devices."* **Verified with nuance** [DOC]:
the official Android barcode page presents two delivery paths — unbundled (model dynamically
downloaded via Google Play Services, ~200 KB) and bundled (statically linked, ~2.4 MB, available
immediately) — and the *recommended/default* dependency it shows first for Play-Services delivery is
`play-services-mlkit-barcode-scanning:18.3.1`; the code-scanner API likewise uses an unbundled
library downloaded before use [DOC https://developers.google.com/ml-kit/vision/barcode-scanning/android,
…/code-scanner]. So the claim is **true for the default/recommended path and for devices without
Play services the unbundled scanner simply never becomes available** [INFERRED from "must be
downloaded before use" + no-results-before-download text]. The bundled artifact avoids the runtime
download — but is rejected below on licence/size/closed-model grounds, so the practical verdict is
unchanged: **no ML Kit in any build**.

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| CameraX `androidx.camera:camera-camera2/core:1.7.0` (2026-11-18) [DOC stable-channel] + ZXing core `com.google.zxing:core:3.6.0` (2026-12-19, latest overall) [DOC https://repo1.maven.org/maven2/com/google/zxing/core/maven-metadata.xml] via own `ImageAnalysis.Analyzer` | CameraX Apache-2.0 [DOC AndroidX]; ZXing Apache-2.0 [DOC https://raw.githubusercontent.com/zxing/zxing/master/LICENSE] | CameraX active Nov 2026; ZXing core actively released Dec 2026 | Yes — both | **ADOPT** — QR-only pairing (`relay://pair?v=1&…` [CODE catalogs/wire]) needs one format, not ML; a ~80-line analyzer (throttle to latest frame, `QRCodeReader`, close `ImageProxy`) is fully owned, current on compileSdk 37, and ZXing's Dec-2026 release proves the decoder is alive. Camera permission is requested only on the scan screen [PROPOSED]. |
| `com.journeyapps:zxing-android-embedded:4.3.0` (2021-10-25, latest overall) [DOC https://repo1.maven.org/maven2/com/journeyapps/zxing-android-embedded/maven-metadata.xml] | Apache-2.0 [DOC POM …/zxing-android-embedded-4.3.0.pom; dep: zxing core] | **Frozen since Oct 2021** (5 years) | Yes | **REJECT** — a ready-made scanner Activity/Viewfinder from 2021 against compileSdk 37 / CameraX 1.7 is a compat gamble `[UNVERIFIED]` for zero benefit over the analyzer above; its UI also fights Compose onboarding. (Refs used it [CODE research-httpsms] — that was then.) |
| ML Kit bundled `com.google.mlkit:barcode-scanning:17.3.0` (GM metadata lastUpdated 2024-08-07) [DOC https://dl.google.com/dl/android/maven2/com/google/mlkit/barcode-scanning/maven-metadata.xml] | **"ML Kit Terms of Service"** [DOC POM …/barcode-scanning-17.3.0.pom] — proprietary Google terms, not Apache | Google-paced (2024 train) | No download needed (bundled), but closed model + Google terms | **REJECT** — see §0 nuance: GMS-free at runtime only in bundled form, at +2.4 MB [DOC official table] and under ML Kit ToS, for a capability (multi-format ML detection) the pairing flow does not need. |
| ML Kit unbundled `com.google.android.gms:play-services-mlkit-barcode-scanning:18.3.1` (2024-08-07) [DOC GM metadata] | ML Kit ToS (family) | Google-paced | **No — requires Play Services** [DOC §0] | **REJECT** — hard constraint. |

APK impact: ZXing core + CameraX ≈ 1.5–2.5 MB `[UNVERIFIED estimate]`; ML Kit bundled alone +2.4 MB [DOC].

## 7. QR generation on the phone — if needed

Pairing QR is generated by the *server/dashboard* (`qr_payload` in wire.md); the phone only scans
[PROPOSED follows CODE catalogs/wire]. Phone-side generation would only serve a future "show my
pairing link" screen.

| Candidate | Latest stable | License | GMS-free? | Verdict |
|---|---|---|---|---|
| ZXing core `QRCodeWriter` (same artifact as §6) | 3.6.0 (2026-12-19) [DOC §6] | Apache-2.0 [DOC LICENSE] | Yes | **ADOPT-LATER** — zero marginal cost when §6 lands (same jar); render `BitMatrix` → Compose `Image`/`Canvas` [PROPOSED]. Not MVP scope. |
| Dedicated QR-gen libs (e.g. `uqr` — already server-side choice [DOC .cache/libs-server]) | n/a | — | — | **REJECT on phone** — JVM/JS-oriented; would duplicate ZXing already in the APK. |

## 8. E.164 phone numbers — libphonenumber

Wire freeze: phone normalizes via libphonenumber ≥9.0 before send; server keeps its zero-dep
`^\+[1-9]\d{7,14}$` validator [CODE catalogs/wire].

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Google core `com.googlecode.libphonenumber:libphonenumber:9.0.46` (2026-12-17, latest overall) [DOC https://repo1.maven.org/maven2/com/googlecode/libphonenumber/libphonenumber/maven-metadata.xml] | Apache-2.0 [INFERRED — POM licence element absent in fetch; GitHub google/libphonenumber is Apache-2.0, `[DOC]` via repo, POM `[UNVERIFIED]`] | Very active (monthly-ish 9.0.x) | Yes | **REJECT (on Android)** — works, but upstream itself loads metadata via `Class.getResourceAsStream()`, documented as very slow on Android [DOC https://github.com/MichaelRocks/libphonenumber-android README]. Cold-start cost on the pairing path for zero gain. (Fine on the JVM/server.) |
| Android port `io.michaelrocks:libphonenumber-android:9.0.40` (2026-09-25, latest overall) [DOC https://repo1.maven.org/maven2/io/michaelrocks/libphonenumber-android/maven-metadata.xml] | Apache-2.0 [DOC POM + README fetched] | Active single-maintainer port; tracks upstream 9.0.x (40 vs upstream 46 — lag is metadata, not API) [DOC README shows `implementation 'io.michaelrocks:libphonenumber-android:9.0.40'`] | Yes | **ADOPT** — exists precisely to fix the Android metadata-loading flaw (assets + `createInstance(Context)`, classes repackaged to `io.michaelrocks.libphonenumber.android` [DOC README]); risk (bus factor, 6-version metadata lag) is acceptable because E.164 parsing is stable and the API surface we use (`parse`, `format(Format.E164)`, `isValidNumber`) is tiny. Pin, and re-check on each 9.0.x bump. |

APK impact: metadata assets ≈ few hundred KB compressed `[UNVERIFIED]`.

## 9. Permissions help — platform contracts vs Accompanist

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Platform `ActivityResultContracts.RequestMultiplePermissions` via `rememberLauncherForActivityResult` (`androidx.activity:activity-compose:1.13.1`, 2026-12-18) [DOC stable-channel] | Apache-2.0 (AndroidX) | First-party, current train | Yes | **ADOPT** — onboarding needs exactly this (`SEND_SMS, RECEIVE_SMS, READ_PHONE_STATE, POST_NOTIFICATIONS`, CAMERA only on scan screen [CODE units/wire]); rationale UI is ours anyway (health screen verdicts [CODE android-app]). Zero deps. |
| Accompanist Permissions `com.google.accompanist:accompanist-permissions:0.37.3` (2025-04-28, latest overall) [DOC https://repo1.maven.org/maven2/com/google/accompanist/accompanist-permissions/maven-metadata.xml] | Apache-2.0 [DOC https://raw.githubusercontent.com/google/accompanist/main/README.md] | README still lists Permissions as active (other modules deprecated & removed) [DOC same README] — **but** 0.37.x targets Compose UI 1.7.x train [DOC same README table] while Relay is on Compose 1.13.1 (BOM 2026.12.00); 20 months without a release at Dec 2026 | Yes | **REJECT** — its Compose-train mismatch forces transitive downgrades/conflicts against BOM 2026.12.00 [INFERRED from README's own warning], and the repo's stated lifecycle is "upstream into AndroidX, then deprecate/remove" [DOC same README]. `rememberPermissionState` sugar does not survive that math. |

## 10. Paging for message lists — Paging 3 vs simple lazy lists

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Simple `LazyColumn` + Room `Flow<List<…>>` with `LIMIT` (own code) | n/a | n/a | n/a | Yes | **ADOPT (MVP)** — the phone's message log is a local diagnostic list (server is the system of record [CODE wire/units]); a capped query (latest ~200) with `collectAsStateWithLifecycle` is simpler, deterministic, and testable. Earns its place by not paginating a dataset the phone should not grow unboundedly (retention purge already designed [CODE android-data]). |
| Paging 3 `androidx.paging:paging-runtime-ktx + paging-compose:3.5.3` (2026-10-12) [DOC stable-channel; 3.6.0-alpha01 excluded via GM metadata] | Apache-2.0 (AndroidX) | Active | Yes | **ADOPT-LATER** — correct tool *if* the local log becomes a browsable history (scroll-back over months, search §20); adopting it now buys `Pager`/`PagingSource`/load-state machinery for a 200-row diagnostic list. Trigger to adopt: log UI ships real history/search. |

## 11. Room (built-in) — migrations

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Room 2.x `androidx.room:room-runtime/room-ktx:2.8.5` (2026-09-09) [DOC stable-channel] + KSP compiler, exported schemas | Apache-2.0 (AndroidX) | Active | Yes | **ADOPT** — already frozen (choose 2.x deliberately over Room3 [CODE android-data]); marker/outbox/uplink queues are transactional Room work [CODE units]. Migration discipline: exported schema JSON in CI + `Migration` tests (§17) — auto-migrations only for additive changes [PROPOSED]. |
| Room3 `androidx.room3:…:3.0.3` (2026-09-09, separate line) [DOC stable-channel listing "Room3 Version 3.0.3"] | Apache-2.0 (AndroidX) | New line, 2026 | Yes | **ADOPT-LATER / re-evaluate at first schema break** — Room3 is the future train (incl. `@Fts5` [DOC https://developer.android.com/reference/kotlin/androidx/room3/Fts5]); switching lines mid-blueprint invalidates the frozen 2.8.5 decision for no MVP gain. Revisit when 2.x maintenance visibly ends. |

## 12. DataStore (built-in)

| Candidate | Latest stable | License | GMS-free? | Verdict |
|---|---|---|---|---|
| `androidx.datastore:datastore-preferences:1.3.0` (2026-10-21) [DOC stable-channel; 1.4.0-alpha01 excluded via GM metadata] | Apache-2.0 (AndroidX) | Yes | **ADOPT** — non-secret prefs (`server_url`, flags) per frozen design [CODE android-data/wire]; secrets only as §14 ciphertext blob in DataStore, never plaintext, `allowBackup=false` [CODE wire]. Preferences-DataStore (not Proto) — no codegen needed for 3 keys [PROPOSED]. |

## 13. WorkManager (built-in)

| Candidate | Latest stable | License | GMS-free? | Verdict |
|---|---|---|---|---|
| `androidx.work:work-runtime-ktx:2.12.0` (2026-09-23) [DOC stable-channel] | Apache-2.0 (AndroidX) | Yes — platform JobScheduler path; do **not** enable any GCM task component [PROPOSED: default initializer uses JobScheduler on API 24+; verify no `com.google.android.gms` classes in merged manifest in spike — `[UNVERIFIED]` this pass] | **ADOPT** — already the designed fallback wake (periodic pull ≥15 min + expedited one-time) and uplink retry engine [CODE android-connection/wire]; unique-work `KEEP` semantics fit the no-double-claim rule. |

## 14. Keystore crypto — platform Keystore vs AndroidX Security-Crypto vs Tink

Frozen design: AES-256-GCM, Android Keystore alias `relay.device.v1`, blob `base64(iv‖ct+tag)` in
DataStore [CODE catalogs/wire, android-data].

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| Platform `java.security.KeyStore` ("AndroidKeyStore") + `javax.crypto` AES/GCM (built-in, no artifact) | OS-built-in (minSdk 24 era API) | n/a (platform) | Platform | Yes | **ADOPT** — exactly one algorithm, one alias, non-exportable key [CODE wire]; ~80 lines of `KeyGenerator`/`Cipher` code with full control of IV/tag layout. The official deprecation text for Security-Crypto itself points here: "Use `javax.crypto.KeyGenerator` with AndroidKeyStore instance instead" [DOC https://developer.android.com/reference/kotlin/androidx/security/crypto/package-summary]. |
| AndroidX Security-Crypto `androidx.security:security-crypto(-ktx):1.1.0` (2025-07-30) [DOC GM metadata] | Apache-2.0 (AndroidX) | **Deprecated**: `EncryptedSharedPreferences`, `EncryptedFile`, `MasterKey(s)` all marked deprecated in 1.1.0 — "Use `android.content.SharedPreferences` / `java.io.File` / Keystore directly instead" [DOC package-summary fetched] | Yes | **REJECT** — verified deprecated this pass; adopting a library whose every public API is deprecated in its latest stable is indefensible for a security boundary. (Any tutorial recommending `EncryptedSharedPreferences` for new work is outdated.) |
| Google Tink `com.google.crypto.tink:tink-android:1.24.0` (2026-10-16, latest overall) [DOC https://repo1.maven.org/maven2/com/google/crypto/tink/tink-android/maven-metadata.xml] | Apache-2.0 [DOC POM …/tink-android-1.24.0.pom; deps incl. gson, jsr305] | Active; "fully supported from API level 24" [DOC https://developers.google.com/tink/setup/java] | Yes | **REJECT (MVP)** — excellent library, wrong size: AEAD keyset management (rotation, `KeyTemplate`, keyset persistence) solves problems a single static alias does not have, and drags Gson (second JSON stack, §3) into the APK `[INFERRED ≈ +1 MB, UNVERIFIED]`. Revisit only if credential crypto grows (e.g. per-message encryption, key rotation story). |

## 15. Image loading — Coil (only if needed)

The app loads **no remote images**: no avatars, no MMS (dropped [CODE android-telephony]), QR is
generated/decoded locally (§6–7). 

| Candidate | Latest stable | License | GMS-free? | Verdict |
|---|---|---|---|---|
| Coil 3 `io.coil-kt.coil3:coil-compose + coil-network-okhttp:3.7.0` (2026-12-08, latest overall) [DOC https://repo1.maven.org/maven2/io/coil-kt/coil3/coil/maven-metadata.xml] | Apache-2.0 [DOC POM …/coil-3.7.0.pom] | Yes | **REJECT (no job to do)** — adopting an image pipeline (memory/disk cache, OkHttp network fetcher already owned) for zero images violates earn-its-place. Coil 2.x (`io.coil-kt:coil:2.7.0`, 2024-07-17 [DOC metadata]) is the legacy train — also reject. Revisit only if a future feature renders remote thumbnails. |

## 16. Navigation — nav-compose (already decided, verify latest)

| Candidate | Latest stable | License | Maintenance | GMS-free? | Verdict |
|---|---|---|---|---|---|
| `androidx.navigation:navigation-compose:2.10.2` (2026-09-23) [DOC stable-channel + GM metadata] with Lifecycle 2.11.1 (2026-11-18) [DOC stable-channel] | Apache-2.0 (AndroidX) | Active 2.10 train | Yes | **ADOPT (confirm prior decision)** — single-activity Compose UI [CODE android-app] with ~5 destinations (home, pair, permissions/health, log, settings); type-safe routes + `NavHost` is proportionate. |
| Navigation3 `androidx.navigation3:…:1.2.2` (2026-11-18) [DOC stable-channel] | Apache-2.0 (AndroidX) | New line, active | Yes | **REJECT (for now)** — the successor line exists and is stable, but Relay froze nav-compose; migrating lines before first release buys scene-strategy complexity for a 5-screen utility UI. Re-evaluate post-MVP. |

Dep-graph note: navigation-compose pulls Lifecycle/ViewModel/SavedState — all already on the frozen
train (Lifecycle 2.11.1) [DOC stable-channel]. No Hilt-Navigation integration (manual DI, §1).

## 17. Testing

All test-only artifacts: **zero release-APK impact** except LeakCanary/Baseline notes below.
`[DOC]` = version from Maven/Google metadata fetched; exact release days for non-latest-stable
trains tagged `[UNVERIFIED]`.

| Candidate | Latest stable | License | Verdict + earn-its-place |
|---|---|---|---|
| JUnit 4 `junit:junit:4.13.2` (2021-02-13, latest overall) [DOC https://repo1.maven.org/maven2/junit/junit/maven-metadata.xml] + AndroidX Test `androidx.test.ext:junit:1.3.0`, `espresso-core:3.7.0` (stable before 1.4/3.8 alphas) [DOC GM metadata] | MIT (JUnit4) / Apache-2.0 (AndroidX Test) | **ADOPT** — the Android instrumented/unit runner world (AndroidX Test runner, Robolectric) is JUnit4-centric [INFERRED]; 4.13.2 being old is fine — it is frozen upstream and universally compatible. |
| JUnit Jupiter `org.junit.jupiter:junit-jupiter:6.1.3` stable (6.2.0-M1 excluded) [DOC https://repo1.maven.org/maven2/org/junit/jupiter/junit-jupiter/maven-metadata.xml]; day `[UNVERIFIED]` | EPL-2.0 | **REJECT for Android tests** — usable on pure-JVM modules in theory, but splits the test paradigm (runner, Robolectric, Compose test all JUnit4-shaped) for no gain at this size [INFERRED]. |
| Robolectric `org.robolectric:robolectric:4.18.1` stable (4.19-beta-1, 2026-11-29, excluded) [DOC https://repo1.maven.org/maven2/org/robolectric/robolectric/maven-metadata.xml]; day `[UNVERIFIED]` | MIT [DOC POM …/robolectric-4.18.1.pom] | **ADOPT** — Room/marker/queue tests on JVM without an emulator are already the planned test shape [CODE android-data]; Robolectric is the only way to run them in CI fast. Risk: Robolectric shadows lag new platform APIs (target 37) — pin SDK level per test, verify in spike `[UNVERIFIED for API 37]`. |
| Turbine `app.cash.turbine:turbine:1.2.1` (2025-06-11, latest overall) [DOC https://repo1.maven.org/maven2/app/cash/turbine/turbine/maven-metadata.xml] | Apache-2.0 [DOC POM …/turbine-1.2.1.pom] | **ADOPT** — `StateFlow` screens are the UI contract [CODE android-app]; Turbine's `test { awaitItem() }` is the standard, low-magic way to assert them. |
| MockWebServer `com.squareup.okhttp3:mockwebserver:5.5.1` (2026-10-22, OkHttp train) [DOC https://repo1.maven.org/maven2/com/squareup/okhttp3/mockwebserver/maven-metadata.xml] | Apache-2.0 | **ADOPT** — fake WS/HTTP server for reconnect-storm and claim/report integration tests [CODE android-connection tests]; same train as production OkHttp (§2) eliminates version-skew. (WS-upgrade support in MockWebServer: `[UNVERIFIED]` this pass — spike must confirm or fall back to a tiny own fake.) |
| Compose UI test `androidx.compose.ui:ui-test-junit4:1.13.1` via BOM 2026.12.00 (Compose UI 1.13.1, 2026-12-02) [DOC stable-channel + GM metadata] | Apache-2.0 (AndroidX) | **ADOPT** — onboarding/health-screen states are the product's trust surface [CODE android-app]; `createComposeRule` + semantic matchers cover them in-process. `ui-test-manifest` debug-only. |
| Maestro CLI `2.13.0` (2026-11-27) [DOC https://github.com/mobile-dev-inc/Maestro/releases] | Apache-2.0 [DOC https://raw.githubusercontent.com/mobile-dev-inc/Maestro/main/LICENSE] | **ADOPT-LATER** — external YAML E2E driver, zero APK cost, ideal for the <60 s pairing/<5 min first-SMS onboarding script [CODE android-app]; **but** an open API-37 issue (device server `DEADLINE_EXCEEDED` on tap, filed 2026-11-29 against 2.13.0) [DOC https://github.com/mobile-dev-inc/Maestro/issues/3797] must clear or be worked around on target-37 devices first. |
| Paparazzi `app.cash.paparazzi:paparazzi:1.3.5` stable (2.0.0-alpha06, 2026-12-18, excluded) [DOC https://repo1.maven.org/maven2/app/cash/paparazzi/paparazzi/maven-metadata.xml]; day `[UNVERIFIED]` | Apache-2.0 [DOC POM …/paparazzi-1.3.5.pom] | **ADOPT-LATER** — JVM screenshot tests (no emulator) suit the thin UI [CODE android-app "screenshot tests optional"]; adopt when onboarding visuals stabilize. Cash App maintenance is active (2.0 alpha train). |
| LeakCanary `com.squareup.leakcanary:leakcanary-android:2.14` stable (3.0-alpha-9 excluded) [DOC https://repo1.maven.org/maven2/com/squareup/leakcanary/leakcanary-android/maven-metadata.xml]; day `[UNVERIFIED]` | Apache-2.0 [DOC POM …/leakcanary-android-2.14.pom] | **ADOPT-LATER (debug only)** — `debugImplementation` only, never release; valuable for hunting FGS/receiver leaks during device-matrix work, pointless to ship. No release-APK impact if miswire is guarded in CI `[PROPOSED check]`. |
| Macrobenchmark `androidx.benchmark:benchmark-macro:1.5.0` (2026-09-09) [DOC stable-channel] + Baseline Profiles `androidx.profileinstaller:profileinstaller:1.4.1` (latest in GM metadata, lastUpdated 2024-10-02) [DOC GM metadata] | Apache-2.0 (AndroidX) | **ADOPT-LATER (pre-release)** — cold-start/FGS-start latency is user-visible on a gateway device, and Baseline Profiles are the sanctioned fix; but profile generation + macrobenchmark harness is release-phase work, not MVP. ProfileInstaller 1.4.1 being the metadata-latest in Dec 2026 is itself `[UNVERIFIED]` as "current best practice" — re-check the benchmark docs at adoption time. |

## 18. Lint / static analysis

| Candidate | Latest stable | License | Verdict + earn-its-place |
|---|---|---|---|
| Android Lint (bundled with AGP 9.5.3 [CODE META]) + baseline file | AGP-tied (no separate version) | Apache-2.0 (tooling) | **ADOPT** — first-party, targetSdk-37-aware checks (FGS type, exported components, exact-alarm/SMS pitfalls) come free; ship with a checked-in baseline so CI is green on day one [PROPOSED]. This is the primary static gate. |
| ktlint `com.pinterest.ktlint:ktlint-cli:1.8.0` (2025-12-15, latest overall) [DOC https://repo1.maven.org/maven2/com/pinterest/ktlint/ktlint-cli/maven-metadata.xml] | MIT [DOC POM …/ktlint-cli-1.8.0.pom] | **ADOPT (CI gate, verify-first)** — standalone formatter/linter, zero APK/build-plugin risk; must pass a Kotlin-2.5 grammar spike before being made blocking `[UNVERIFIED compat]`. If it lags, keep it advisory-only rather than pinning the language version to the linter. |
| detekt `io.gitlab.arturbosch.detekt:detekt-gradle-plugin:1.23.8` (2025-02-21, latest overall on 1.x) [DOC https://repo1.maven.org/maven2/io/gitlab/arturbosch/detekt/detekt-gradle-plugin/maven-metadata.xml]; 2.0.0-alpha.8 (2026-12-11) excluded [DOC https://repo1.maven.org/maven2/dev/detekt/detekt-gradle-plugin/maven-metadata.xml] | Apache-2.0 [DOC POM …/detekt-gradle-plugin-1.23.8.pom] | **REJECT (MVP) / ADOPT-LATER on 2.0 stable** — 1.23.8 cannot handle Kotlin 2.3 metadata (upstream issue) and Kotlin 2.4.20+ incompatibilities "will not be fixed" on 1.x; the supported path is the 2.0/Kotlin-Analysis-API line, which is still alpha in Dec 2026 [DOC https://github.com/detekt/detekt/releases + issues #8865/#9786 via search]. Relay builds on Kotlin 2.5.0 — detekt 1.23.8 is therefore `[INFERRED]` broken-by-default. Android Lint + ktlint cover MVP; revisit at detekt 2.0 stable. |

## 19. App lock / biometric (Phase 2+)

| Candidate | Latest stable | License | GMS-free? | Verdict |
|---|---|---|---|---|
| `androidx.biometric:biometric:1.4.0` (2026-12-02) [DOC stable-channel + GM metadata] | Apache-2.0 (AndroidX) | Yes (platform BiometricPrompt; compat dialog pre-API 28) | **ADOPT-LATER (Phase 2)** — correct, current home for app-lock: gate the §14 Keystore key with `setUserAuthenticationRequired(true)` so the device credential itself only decrypts post-auth [PROPOSED]. A Compose wrapper (`biometric-compose:1.4.0`) was reported alongside [DOC secondary: dev.to/techupscale Dec 2026] — `[UNVERIFIED]` against an official AndroidX page this pass; verify before use, core `BiometricPrompt` API is sufficient regardless. Not MVP: a gateway phone is typically unattended; locking is an operator-trust feature, not a sending-path requirement. |

## 20. Full-text search — Room FTS (built-in)

| Candidate | Latest stable | Verdict |
|---|---|---|
| Room `@Fts4` (Room 2.8.5 train) [DOC https://developer.android.com/training/data-storage/room/defining-data — "Use the FTS3 or FTS4 SQLite extension…"] | **ADOPT-LATER (with search UI)** — built-in, no new artifact; backs a future message-log search (external-content table + Room-managed sync triggers) [PROPOSED]. Room3's `@Fts5` [DOC https://developer.android.com/reference/kotlin/androidx/room3/Fts5] arrives with the §11 line switch. Privacy note: FTS index is a second copy of message bodies — retention/scrub must delete entity rows so index entries follow, and FTS tables must be inside the backup-exclusion rules [PROPOSED, verify trigger behavior in spike]. MVP log is capped/filtered by state+time instead (§10) — no FTS until search ships. |

## 21. Consolidated picks (mirror of returned verdict table)

| Aspect | Pick |
|---|---|
| DI | Manual `AppContainer` (own code) |
| Networking + WS | OkHttp 5.5.1 (+ coroutines 1.11.0) |
| JSON | kotlinx.serialization 1.13.0 |
| Logging | Custom JSONL logger (own code); Timber/Napier rejected (stale) |
| Crash reporting | Custom handler → own server (MVP); ACRA 5.14.2 adopt-later; Sentry rejected |
| QR scan | CameraX 1.7.0 + ZXing core 3.6.0 analyzer; ML Kit (both paths) + zxing-android-embedded rejected |
| QR generation | ZXing `QRCodeWriter` adopt-later (same jar) |
| E.164 | `io.michaelrocks:libphonenumber-android:9.0.40` |
| Permissions | Platform contracts (activity-compose 1.13.1); Accompanist rejected |
| Paging | Simple capped `LazyColumn` (MVP); Paging 3.5.3 adopt-later |
| Room | Room 2.8.5 + KSP + exported schemas; Room3 3.0.3 re-evaluate later |
| DataStore | datastore-preferences 1.3.0 |
| WorkManager | work-runtime-ktx 2.12.0 |
| Keystore crypto | Platform AndroidKeyStore + AES-GCM (own code); Security-Crypto rejected (deprecated); Tink rejected MVP |
| Image loading | None (Coil 3.7.0 rejected — no job) |
| Navigation | navigation-compose 2.10.2 (confirm); Navigation3 later |
| Testing | JUnit4/AndroidX Test + Robolectric 4.18.1 + Turbine 1.2.1 + MockWebServer 5.5.1 + Compose UI test 1.13.1; Maestro/Paparazzi/LeakCanary/Macrobenchmark+Baseline adopt-later |
| Lint/static | Android Lint (AGP) adopt; ktlint 1.8.0 adopt-CI (verify-first); detekt rejected until 2.0 stable |
| App lock/biometric | androidx.biometric 1.4.0 adopt-later (Phase 2) |
| FTS | Room `@Fts4` adopt-later (with search UI) |

## 22. Top risks (verify in spikes, in order)

1. **Kotlin 2.5 / compileSdk 37 compat of the "stale-but-trusted" set** — Timber 5.0.1 (2021),
   Napier 2.7.1 (2024), zxing-android-embedded 4.3.0 (2021), accompanist 0.37.3 (Compose-1.7 train),
   detekt 1.23.8 are all `[UNVERIFIED]` against Kotlin 2.5 metadata / AGP 9.5.3. The verdicts above
   reject them largely for this; any reversal needs a compile spike, not optimism.
2. **detekt gap**: MVP static analysis = Android Lint + ktlint only. If ktlint 1.8.0 lags Kotlin 2.5
   grammar, the CI gate weakens until detekt 2.0 ships stable.
3. **ML Kit bundled-path trap**: a future contributor may "just add ML Kit" via the bundled artifact
   believing it GMS-free — it is ToS-licensed, closed-model, +2.4 MB. Guard: dependency allowlist in
   CI (`com.google.mlkit` / `com.google.android.gms` = build failure) [PROPOSED].
4. **WorkManager/GMS**: confirm merged manifest contains no Play-services classes from any adopted
   artifact (WorkManager default initializer, CameraX) — `[UNVERIFIED]` by inspection this pass.
5. **Robolectric/Maestro on API 37**: Robolectric 4.18.1 shadow coverage for target 37 and Maestro
   2.13.0's open API-37 device-server bug [DOC §17] are both unproven on the target SDK.
6. **libphonenumber-android bus factor + metadata lag** (9.0.40 vs upstream 9.0.46): pin, watch
   releases, keep the parse/format call surface behind one internal interface so swapping to Google
   core (slower cold start) is a fallback, not a rewrite.
7. **SentryGravity**: Sentry is the industry default and will be suggested repeatedly; the MVP
   rejection rests on privacy (SaaS exfiltration surface) + self-host floor (16 GB RAM [DOC]) +
   NDK/replay POM bloat. If ever adopted: `sentry-android-core` only, replay/NDK excluded,
   `beforeSend` scrubbing + no-PII breadcrumbs enforced by tests.
8. **Room3 divergence**: Room 2.8.5 vs Room3 3.0.3 are separate lines from Sep 2026; staying on 2.x
   is a deliberate, dated decision — set a re-evaluation trigger (2.x EOL notice or first
   FTS5/migration need), or the app will drift onto an unmaintained train by inertia.
