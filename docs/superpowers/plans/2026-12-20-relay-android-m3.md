# Relay Android M3 (data + telephony) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (sequential, one subagent at a time). Steps use checkbox (`- [ ]`) syntax.

**Goal:** Android app builds and passes unit tests for the durable data layer + telephony send/receive path: Room queues/markers, `SmsManager` per-subscription send with marker-before-radio, SMS receivers → durable queues, canonical error mapping.

**Architecture:** Modules `:app` (UI shell + manual DI `AppContainer`), `:core` (pure models/state), `:data` (Room/DataStore/Keystore), `:telephony` (SmsManager/receivers). UI never touches DAOs. Marker tx commits BEFORE any radio call; callbacks persist to Room before any network.

**Tech Stack:** Kotlin 2.5.0, AGP 9.5.3, Gradle 9.9.4, JDK 17, compile/targetSdk 37, minSdk 24, Compose BOM 2026.12.00/Material3, Room (line by spike), DataStore 1.3.0, WorkManager 2.12.0 (declared, used M4), OkHttp 5.5.1 + kotlinx.serialization 1.13.0 (declared, used M4), CameraX/ZXing + libphonenumber-android (declared M4 — only if no-cost; else M4). Tests: JUnit4, Robolectric, Turbine, MockWebServer (later), Compose UI test.

**Spec:** `docs/blueprint/units/android-{data,telephony,app}.md`, `catalogs/wire.md` (Round-3 error table + Android freezes), `catalogs/data-model.md` (DBR.*), `decisions/ADR-009` (Android picks), `decisions/ADR-006`.

## Global Constraints

- No Google services artifacts (`com.google.mlkit`, `com.google.android.gms`, Firebase) — CI grep gate. Never `ROLE_SMS`/default-app components.
- Latest stable at install via catalog; deprecations = errors (single `@Suppress("DEPRECATION")` quarantine only for pre-API31 SmsManager factory branch in `LegacySmsFactory.kt`).
- Marker-before-radio; callbacks never depend on in-memory state; Room writes are transactions.
- Never log bodies/numbers/tokens (log lengths/counts/error codes only).
- Flavors: channel dimension `direct|fdroid` only (fdroid strips self-update — M4; declare now).

## Review Focus

- Marker exists → second claim of same message never touches radio (duplicate-skip reported).
- Process death between radio call and callback → uplink row still readable after restart (Room-only state).
- Explicit slot/sub unresolvable → `no_sim` terminal, NO fallback to default SIM (Round-3 freeze).
- Duplicate SMS_RECEIVED broadcasts (same dedupe_key) → single inbound_queue row.
- `RESULT_CANCELED` delivery intent → ignored (no failed report, dimension stays incomplete).

## File Structure (android/)

```
android/ settings.gradle.kts build.gradle.kts gradle/libs.versions.toml gradle/wrapper/
  app/ (MainActivity shell, RelayApplication+AppContainer, flavors direct/fdroid)
  core/ protocol DTOs+enums+error codes (pure)
  data/ db/{RelayDatabase,entities,daos}.kt prefs/{Prefs,SecretStore}.kt sync repos interfaces
  telephony/ SmsSender.kt SubscriptionResolver.kt Receivers.kt LegacySmsFactory.kt ErrorMap.kt
  test/... (Robolectric unit), androidTest/... (instrumented, emulator)
```

---

### Task 1: Env bootstrap, Gradle skeleton, Room spike

**Files:** Create `android/**` skeleton, `android/scripts/ci.sh`, `android/SPIKES.md` (Room decision record).

- [ ] Step 1: Bootstrap toolchain WITHOUT sudo: Temurin JDK 17 tarball → `~/opt/jdk17`; Android cmdline-tools → `~/android-sdk`; `sdkmanager "platforms;android-37" "build-tools;37.0.0" "platform-tools"` + accept licenses (`yes | sdkmanager --licenses`). Record versions in SPIKES.md. (If a component cannot install, STOP and report BLOCKED with exact error — do not fake.)
- [ ] Step 2: Base files on the official Android Studio **Empty Activity (Compose) template** file-set/structure (user suggestion 2026-12-20; fetch or faithfully replicate, deviations documented in SPIKES.md), adapted: Gradle wrapper 9.9.4, modules above, version catalog with ADR-009 versions (latest stable verified at write time), `direct|fdroid` flavors, minify off for debug, compileSdk/targetSdk 37, minSdk 24.
- [ ] Step 3: Room spike: minimal entity+DAO+in-memory DB test compiled+run under BOTH Room3 (3.0.3) and Room 2.8.5 with KSP + Kotlin 2.5. Pick newer stable if passes (ADR-009 ruling); record command outputs in SPIKES.md. Remove loser deps.
- [ ] Step 4: Minimal `MainActivity` (Compose M3 empty shell) + `RelayApplication` with empty `AppContainer`; `scripts/ci.sh` = `./gradlew testDebugUnitTest lint assembleDirectDebug assembleFdroidDebug` + GMS grep gate (`grep -r "com.google.mlkit\|com.google.android.gms\|firebase" app/build --include=*.json` on merged libs / dependency tree check via `./gradlew :app:dependencies` grep). Green run.
- [ ] Step 5: Commit `feat(android): gradle skeleton, flavors, room spike`.

### Task 2: Data layer (Room queues, prefs, Keystore secrets)

**Files:** Create `:data` entities/DAOs/database (exported schemas committed), `:core` enums/DTOs, `SecretStore` (Keystore AES-GCM alias `relay.device.v1`, blob base64(iv||ct+tag)), DataStore prefs (`server_url, device_id, credential_enc`), repositories: `MarkerRepository.markRadioAttempted(id, subRef): Boolean` (false if exists — the T5-server `DBR.markers` contract), `OutboxRepository`, `InboundQueueRepository.enqueue` (IGNORE on dedupe conflict), `UplinkQueueRepository.enqueue/drain`.

**Interfaces:**
- Entities exactly `catalogs/data-model.md` DBR.* (`markers,outbox,inbound_queue,uplink_queue`); markers.state enum `attempted|sent|delivered|failed|reset`.
- `SecretStore.seal(plain): String`, `unseal(blob): String?` (null on failure, never throws into UI).

- [ ] Step 1: Failing Robolectric tests: marker first=true second=false; inbound dedupe IGNORE; uplink ordering by (next_at,rowid); secret seal/unseal roundtrip + tamper=null; schema export file exists.
- [ ] Step 2: Run fail. Step 3: Implement (Room txs, KSP). Step 4: Pass + ci green. Commit `feat(android): room queues, prefs, keystore secrets`.

### Task 3: Telephony send path

**Files:** Create `:telephony` SmsSender, SubscriptionResolver, ErrorMap, LegacySmsFactory; unit tests with fake SmsManager seam (interface `RadioGateway` implemented by real `SmsRadioGateway` wrapping SmsManager — Robolectric shadows can't send SMS; logic tests target seams).

**Interfaces:**
- `SubscriptionResolver.resolve(ref: SubscriptionRef): Int?` — "default" → `getDefaultSmsSubscriptionId()` (may be -1?? `SubscriptionManager.DEFAULT_SUBSCRIPTION_ID` sentinel — treat invalid → null); "slot:N"/"sub:N" explicit → lookup active list, null if absent (NO fallback); ambiguous/missing default → null.
- `SmsSender.send(msg: ClaimedMessage): SendOutcome` — order: (1) pre-radio rechecks via injected `()->Boolean` hooks (credential valid, not locally expired/cancelled — M3: expiry compare + marker), (2) resolver null for explicit ref → marker(attempted) THEN report failed `no_sim` (wire R3) via UplinkRepository, (3) `MarkerRepository.markRadioAttempted` == false → report `duplicate_skip`, no radio, (4) divideMessage, per-part PendingIntents (unique data URI msgId+part, FLAG_IMMUTABLE), `sendTextMessage/sendMultipartTextMessage`, (5) sync exception mapping (SecurityException→PERMISSION_DENIED terminal; IllegalArgumentException→INVALID_DESTINATION terminal; else RADIO_EXCEPTION terminal) — marker stays.
- ErrorMap: exact Round-3 table (RESULT_ERROR_GENERIC_FAILURE→GENERIC_FAILURE terminal; RADIO_OFF/NO_SERVICE→retryable tokens RADIO_OFF/NO_SERVICE (marker reset by sender: delete marker row + report failed retryable); NULL_PDU→NULL_PDU; LIMIT_EXCEEDED→LIMIT_EXCEEDED terminal + 60s local pause gate in sender; FDNR/shortcode tokens terminal; unlisted→RADIO_UNKNOWN terminal). Retryable path resets marker (delete row) so re-claim can retry; terminal keeps marker.
- LegacySmsFactory: system-service `createForSubscriptionId` API31+; SDK<31 suppressed deprecated factory — ONLY `@Suppress` in codebase (ci grep gate).

- [ ] Step 1: Failing tests (fake RadioGateway): marker-before-radio ordering (fake gateway asserts marker exists at call time), duplicate claim skips radio, explicit slot unresolved → no_sim + marker written + no radio, default ref → default sub, multipart parts/intents count, each error-code mapping row, retryable resets marker / terminal keeps it, LIMIT_EXCEEDED pauses second send.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: Pass + ci green. Commit `feat(android): sms send path with marker-before-radio`.

### Task 4: Receivers + callbacks → durable queues

**Files:** Create `:telephony` receivers (SmsReceivedReceiver, SentResultReceiver, DeliveryResultReceiver), manifest entries (exported flags per wire Android freezes: SMS_RECEIVED exported=true + BROADCAST_SMS permission guard; sent/delivery exported=false), BootReceiver stub (real restart = M4, register only if cheap — else defer note).

**Interfaces:**
- Inbound: `goAsync()` + coroutine (bounded 8s) blocking Room insert BEFORE return; multipart concat by index; slot from `EXTRA_SUBSCRIPTION_INDEX`; dedupe_key = SHA256(sub|addr|sec(ts)|body|partCount) hex (wire freeze); enqueue upload is M4 — persist only + `InboundQueueRepository`.
- Callbacks: read resultCode + extras (delivery `pdu` may be absent → result CANCELED = ignore per Round-3); write `uplink_queue` rows (kind sent|delivered|failed, payload JSON via core DTO) in tx; never in-memory state.

- [ ] Step 1: Failing tests: receiver intent → inbound row persisted with correct dedupe_key (Robolectric shadow/ambient intent construction); duplicate intent → single row; sent callback RESULT_OK → uplink kind=sent; delivery CANCELED → NO row; delivery error pdu → failed row with code.
- [ ] Step 2: Run fail. Step 3: Implement + manifest. Step 4: Pass + ci green (lint: missing permissions check). Commit `feat(android): sms receivers to durable queues`.

### Task 5: Instrumented/emulator verification + hardening

**Files:** Create `androidTest` smoke: app launches, Room DB opens, (emulator only) dispatch SMS via emulator console/`adb emu sms send` if emulator available → inbound_queue row appears. Update `android/scripts/ci.sh` to run lint+unit always, instrumented only when emulator env present (documented, no false-green).

- [ ] Step 1: Try headless AVD (`system-images;android-37;google_apis;x86_64` — note: google_apis image is for emulator testing only, NOT shipped; fdroid flavor unaffected). Boot emu, run instrumented smoke. If KVM/emulator unavailable in env → record BLOCKED-ENV in report with exact failure; unit suite remains gate (no fake pass).
- [ ] Step 2: Whitespace: kill-app-between-radio-and-callback simulation is M4 device matrix — M3 records it as pending (testing/strategy.md update).
- [ ] Step 3: ci green. Commit `test(android): emulator smoke path + ci hardening`.

## Self-review

Coverage: wire Android freezes (T3/T4), DBR schema (T2), error table (T3), receivers (T4), Room decision (T1 spike per ADR-009). Out of scope (M4): WS/FGS/WorkManager sync, pairing UI/flow, onboarding/health. Review-Focus items each map to named tests above.
