# Research — Traccar SMS Gateway (Android)

- Canonical: https://github.com/traccar/traccar-sms-gateway — verified via GitHub API `full_name=traccar/traccar-sms-gateway`, `html_url` same, default branch `master` [DOC: GitHub API repo/branch, 2026-12-20]
- Clone reused: `/tmp/opencode/relay-refs/traccar-sms-gateway`, remote `https://github.com/traccar/traccar-sms-gateway.git`, shallow (50 commits) [CODE: `.git/config`, `git rev-parse --is-shallow-repository`]
- Pinned SHA: `216a8ae363ca00ba03be2ecd1ed33a28c30f4c4d` = GitHub API `master` HEAD ("Update app version", 2026-07-05) [DOC: GitHub API branches/master; CODE: `git rev-parse HEAD`]. Clone not modified (fetch skipped: /tmp quota; SHA equality is the verification).
- Paths below are repo-relative to that clone root, at pinned SHA. Tags: `[CODE]/[DOC]/[INFERRED]/[UNVERIFIED]` on every claim.

## 1. Architecture

| Aspect | Finding |
|---|---|
| What it is | A full Android SMS *messenger app* (Fossify Messages fork) with a `traccar` product flavour adding an HTTP/FCM send-SMS gateway; README: "based on … Fossify Messages" [DOC: `README.md:7-9`]; flavours `core/foss/gplay/traccar` (traccar default) [CODE: `app/build.gradle.kts:90-101`] |
| Modules | Single Gradle module `:app` only — no server module, no library modules [CODE: `settings.gradle.kts:17`] |
| Gateway delta (why "small") | Only 5 Kotlin files / 358 LOC in `app/src/traccar/kotlin/org/traccar/gateway/` (`GatewayServer` 103, `GatewayActivity` 101, `GatewayService` 88, `GatewayMessagingService` 31, `GatewayServiceUtil` 35), on top of ~13.9k LOC inherited messenger (14,231 Kotlin LOC total) [CODE: `wc -l` over `app/src/**/*.kt`] |
| Why so small [INFERRED] | It outsources everything hard — default-SMS role flow, Telephony provider sync, MMS, Room conversation store, notifications, contacts — to Fossify Messages/Commons, and adds only a Jetty handler + FCM receiver + settings screen [CODE: `app/build.gradle.kts:164-187`; `GatewayServer.kt:11-15`] |
| Transport (local) | On-device HTTP server (Jetty) embedded in a foreground service; external caller `POST`s to the phone [CODE: `GatewayServer.kt:6-15,22-39`; `GatewayService.kt:53-67`] |
| Transport (cloud/push) | Firebase Cloud Messaging data messages trigger the same send path; no WebSocket/long-polling in client code [CODE: `GatewayMessagingService.kt:7-29`; grep `Socket/WebSocket/HttpURLConnection` in `app/src/traccar` = 0 hits] |
| Separate server? | Not in this repo. A closed Traccar cloud relay exists externally: docs point Traccar Server at `https://www.traccar.org/sms/` with the app's FCM token as `sms.http.authorization` [DOC: https://www.traccar.org/http-sms-api/ "Traccar SMS Gateway" section] — its code is not in this repo [CODE: `settings.gradle.kts:17` only `:app`] |
| Message lifecycle — outbound (gateway) | `POST /` or FCM data msg → parse `to/message/slot` → `SmsManager.divideMessage()` → `sendMultipartTextMessage(phone,null,parts,null,null)` → HTTP 200 immediately; no DB insert, no sent/delivery `PendingIntent`s [CODE: `GatewayServer.kt:42-77`; `GatewayServiceUtil.kt:23-33`] |
| Message lifecycle — inbound | OS `SMS_DELIVER` → Fossify `SmsReceiver` inserts into Telephony provider + Room, posts notification. Gateway code does **not** forward received SMS anywhere (no webhook/HTTP client in `app/src/traccar`) [CODE: `app/src/main/kotlin/.../receivers/SmsReceiver.kt:32-74`; `app/src/traccar/AndroidManifest.xml:11-30`] |
| Message lifecycle — UI-sent | Separate, richer path: `MessagingUtils/SmsSender` with per-part sent/delivery `PendingIntent`s updating Telephony+Room [CODE: `messaging/SmsSender.kt:51-110`; `receivers/SmsStatusSentReceiver.kt:26-60`] — gateway bypasses it [CODE: `GatewayServiceUtil.kt:32`] |

Data flow (gateway send only):

```
Local:  curl ──POST http://<phone-LAN-IP>:8082/  Authorization:<uuid>──▶ Jetty(GatewayServer)
Cloud:  Traccar Server ──HTTPS──▶ traccar.org/sms/ relay ──FCM──▶ GatewayMessagingService
both ──▶ GatewayServiceUtil.sendMessage() ──▶ SmsManager.sendMultipartTextMessage() ──▶ radio
       (no queue, no persistence, no callback; errors → Toast on phone + HTTP 500 local only)
```

[CODE: `GatewayServer.kt:46-76`; `GatewayMessagingService.kt:16-27`; `GatewayServiceUtil.kt:23-33`]

## 2. Android stack

| Item | Finding |
|---|---|
| Language | Kotlin (only; `src/main/kotlin` added as java dir) [CODE: `app/build.gradle.kts:103-105`; HTTP `language=Kotlin` [DOC: GitHub API repo]] |
| UI toolkit | Classic XML Views + ViewBinding (42 layouts), no Jetpack Compose runtime (`@Composable` grep = 0) [CODE: `app/build.gradle.kts:69-72`; `app/src/main/res/layout/*.xml`] |
| Headless? | No — full messenger UI (Main/Thread/NewConversation/Settings…); gateway adds one settings-style activity [CODE: `app/src/main/AndroidManifest.xml:41-161`; `app/src/traccar/.../GatewayActivity.kt:22-36`] |
| SDK levels | compileSdk 36, targetSdk 36, minSdk 26 [CODE: `gradle/libs.versions.toml:26-28`; wired at `app/build.gradle.kts:36-41`] |
| Build | AGP 9.2.1, Kotlin 2.3.21, KSP 2.3.9, Java/JVM target 17 [CODE: `gradle/libs.versions.toml:3,6,24,29-30`; `app/build.gradle.kts:107-126`] |
| DI | None — no Hilt/Koin/Dagger (`@Inject` grep = 0); manual singletons/companion `getInstance` [CODE: grep `app/src`; `databases/MessagesDatabase.kt:48-75`; `messaging/SmsSender.kt:124-132`] |
| DB | Room 2.8.4 (`conversations.db`, v10, migrations + `fallbackToDestructiveMigration()`) for messenger; Telephony provider is source of truth for SMS; **gateway path uses neither** [CODE: `gradle/libs.versions.toml:18,47-49`; `databases/MessagesDatabase.kt:24-70`; `GatewayServiceUtil.kt:23-33`] |
| Embedded server lib | Jetty `jetty-server 8.1.21.v20160908` + `javax.servlet-api 4.0.1`, traccar-flavour only [CODE: `gradle/libs.versions.toml:33-35,63-64`; `app/build.gradle.kts:179-182`] |
| Other deps | Fossify Commons 6.1.6, mmslib 1.0.0, EventBus 3.3.1, ez-vcard 0.12.2, kotlinx-serialization-json 1.11.0; Firebase BOM 34.14.0 (analytics/crashlytics/messaging, traccar only) [CODE: `gradle/libs.versions.toml:4,16,20-22,32,37`; `app/build.gradle.kts:164-187`] |
| Background exec | Local: foreground service `remoteMessaging` type + `START_STICKY`, started manually from UI toggle [CODE: `GatewayService.kt:60-68`; `app/src/traccar/AndroidManifest.xml:17-20`; `GatewayActivity.kt:51-61`]. Push: `FirebaseMessagingService` [CODE: `GatewayMessagingService.kt:11-16`]. No WorkManager (grep=0) [CODE: grep `app/src`]. No boot receiver for gateway (only scheduled-message `RescheduleAlarmsReceiver`) [CODE: `app/src/main/AndroidManifest.xml:246-256`] |
| Permissions (main) | `READ_SMS, WRITE_SMS, SEND_SMS, RECEIVE_SMS, RECEIVE_MMS, WAKE_LOCK, SCHEDULE_EXACT_ALARM, RECEIVE_BOOT_COMPLETED, READ_PHONE_STATE, POST_NOTIFICATIONS, CALL_PHONE, READ_CONTACTS` [CODE: `app/src/main/AndroidManifest.xml:6-22`] |
| Permissions (gateway flavour) | + `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_REMOTE_MESSAGING`; package `<queries>` removed [CODE: `app/src/traccar/AndroidManifest.xml:6-9`] |
| Default-SMS role | Required by messenger: `RoleManager.ROLE_SMS` request (API≥29) / legacy `ACTION_CHANGE_DEFAULT`, finishes app if denied; gateway UI is only reachable via main-menu entry after this [CODE: `activities/MainActivity.kt:228-251,194`]. Gateway send code itself checks neither role nor permission (`@SuppressLint("MissingPermission")`) [CODE: `GatewayServiceUtil.kt:22-23`] |
| Flavour wiring | Gateway entry in main menu uses reflection `Class.forName("org.traccar.gateway.GatewayActivity")` so non-traccar flavours compile [CODE: `activities/MainActivity.kt:194`; `app/src/main/res/menu/menu_main.xml:29-32`] |

## 3. Server / API surface

| Item | Finding |
|---|---|
| Separate server in repo | None; cloud relay is external/closed (see §1) [CODE: `settings.gradle.kts:17`; DOC: https://www.traccar.org/http-sms-api/] |
| Routes | Exactly one handler for **all paths**: `POST <any-path>` = send; any non-POST = HTML help page. `target` is ignored [CODE: `GatewayServer.kt:23-38,79-101`] |
| Send request | JSON body `{"to": "+10000000000", "message": "…", "slot": 0\|1?}`; help page documents only `to/message` [CODE: `GatewayServer.kt:55-63,90-96`; slot parsing `GatewayServiceUtil.kt:24-30`] |
| Success | `200 OK`, empty body, returned after radio dispatch (§4) [CODE: `GatewayServer.kt:71-72`] |
| Errors | `401` empty body on auth mismatch [CODE: `GatewayServer.kt:46-49`]; `500` + plain-text exception message, or `"Missing phone or message"` [CODE: `GatewayServer.kt:65-76`]; malformed JSON / unknown-field handling has no try/catch or `skipValue()` in handler → Jetty-level 500 [CODE: `GatewayServer.kt:55-63` — absence of `else`/catch] |
| Receive endpoint | None. Inbound SMS never leaves the phone via gateway code [CODE: `app/src/traccar/kotlin/org/traccar/gateway/*.kt` (no HTTP client); `receivers/SmsReceiver.kt:92-153`] |
| Health/info | `GET /` returns static HTML instructions, unauthenticated (auth check only in `handlePost`) [CODE: `GatewayServer.kt:31-35,79-101`] |
| FCM (cloud) API | Data fields `phone`, `message`, `slot?` → same send util; no response to sender possible in client [CODE: `GatewayMessagingService.kt:16-29`] |
| Port | Fixed `8082`, not configurable [CODE: `GatewayService.kt:20,57`] |

## 4. Delivery reliability

| Mechanism | Gateway path verdict |
|---|---|
| Queueing/persistence | **Absent.** Synchronous dispatch in request/FCM callback; nothing stored (no Room/Telephony insert, no file queue) [CODE: `GatewayServer.kt:65-66`; `GatewayServiceUtil.kt:31-32`; `GatewayMessagingService.kt:20-27`] |
| Retries | **Absent** in gateway code (no retry loop/backoff; grep `retry` in `app/src/traccar` = 0). Failure = Toast on phone + HTTP 500 (local) or silent loss (FCM) [CODE: `GatewayService.kt:78-86`; `GatewayMessagingService.kt:21-27`] |
| Idempotency / dedupe | **Absent.** No message-id field accepted or generated; duplicate POST/FCM = duplicate SMS [CODE: `GatewayServer.kt:51-63`; `GatewayMessagingService.kt:17-19`] |
| Offline behaviour | **Absent.** If local service off / phone offline / app killed, local POST is refused (nothing listening) and FCM message is simply dropped by client logic after one attempt; `START_STICKY` only restarts service process, no boot restart [CODE: `GatewayService.kt:53-67`; manifest grep `BOOT_COMPLETED` only at `app/src/main/AndroidManifest.xml:251`] |
| Sent/delivered reports | **Absent on gateway path**: `sendMultipartTextMessage(phone, null, parts, null, null)` — both intent lists null [CODE: `GatewayServiceUtil.kt:31-32`]. Contrast UI path which wires sent/delivery `PendingIntent`s and updates DBs [CODE: `messaging/SmsSender.kt:58-105`; `receivers/SmsStatusSentReceiver.kt:26-41`; `receivers/SmsStatusDeliveredReceiver.kt:19-60`] |
| Ordering/concurrency | Jetty handler threads call `SmsManager` directly; no serial queue in gateway code [CODE: `GatewayServer.kt:22-39`; absence of queue types in `app/src/traccar`] |
| Multipart | Handled: `divideMessage()` + `sendMultipartTextMessage` [CODE: `GatewayServiceUtil.kt:31-32`] |

## 5. Security

| Aspect | Finding |
|---|---|
| Local auth | Shared-secret `Authorization` header must equal locally generated UUID (`UUID.randomUUID()`), exact string compare (not constant-time, no `Bearer` scheme) [CODE: `GatewayServer.kt:46`; `GatewayActivity.kt:81-88`]; UI labels it "Token", copy-to-clipboard [CODE: `app/src/traccar/res/values/donottranslate.xml:12`; `GatewayActivity.kt:65-72`] |
| Null-key edge | If key were null (never generated) and request sends no `Authorization`, `null != null` is false → auth passes. In practice UI generates key in `onResume` before toggle can start service [CODE: `GatewayServer.kt:46`; `GatewayService.kt:54-57`; `GatewayActivity.kt:38-48`] [INFERRED exploitability: low, by UI sequencing] |
| TLS/encryption (local) | **None.** Plain `http://<LAN-IP>:8082`, endpoints listed include every non-loopback IPv4; no `networkSecurityConfig`/cleartext config in repo [CODE: `GatewayActivity.kt:90-99`; grep `networkSecurityConfig|usesCleartextTraffic` in `app/src/main/AndroidManifest.xml` = absent] |
| Cloud auth | FCM token displayed/copied as "Cloud Key"; client performs **no** verification on incoming FCM data messages (anyone able to push to that token via the Traccar relay/Google can trigger SMS) [CODE: `GatewayActivity.kt:42-49,65-68`; `GatewayMessagingService.kt:16-22`] [INFERRED: trust rests entirely on Traccar relay + Google push auth] |
| Secret storage | Token in default `SharedPreferences` plaintext (`gateway_api_key`); app `allowBackup="true"` [CODE: `GatewayService.kt:19,54-56`; `GatewayActivity.kt:32,85`; `app/src/main/AndroidManifest.xml:34`] |
| Pairing | None — manual copy/paste of token + endpoint/IP into the caller (e.g. Traccar Server config) [DOC: https://www.traccar.org/http-sms-api/; CODE: `GatewayActivity.kt:63-76`] |
| Signing/update trust | Release APK via GitHub Actions + Play upload workflow; signing from env/keystore secrets [CODE: `.github/workflows/release.yml:20-39,99-111`; `app/build.gradle.kts:49-67`] |
| Misc | Foreground notification lockscreen visibility `SECRET` [CODE: `GatewayService.kt:34`]; committed `google-services.json` (Firebase API key in repo) [CODE: `app/google-services.json`] |

## 6. Deprecated / aging APIs (grep at pinned SHA, `app/src` + gradle unless noted)

| Term | Hits / verdict |
|---|---|
| `SmsManager.getDefault` | **5**: gateway `GatewayServiceUtil.kt:29`; messenger `messaging/SmsManager.kt:18,20`; `getDefaultSmsSubscriptionId()` (distinct API) `activities/ThreadActivity.kt:1088,1537`. Files carry `@Suppress("DEPRECATION")` [CODE: `GatewayServiceUtil.kt:9`; `messaging/SmsManager.kt:9`] |
| `SmsManager.getSmsManagerForSubscriptionId` | 2: `GatewayServiceUtil.kt:27`, `messaging/SmsManager.kt:14` (also deprecated-era API; slot→subId lookup can NPE if no active subscription for slot) [CODE: `GatewayServiceUtil.kt:24-27`] |
| `AsyncTask` | **none** (0) |
| `LocalBroadcastManager` | **none** (0) — app uses EventBus instead [CODE: `app/build.gradle.kts:166`; `activities/MainActivity.kt:271-273`] |
| `JobIntentService` | **none** (0); also no WorkManager (0) |
| `startActivityForResult` | **3**: `activities/MainActivity.kt:236,248` (default-SMS role), `activities/ThreadActivity.kt:1343`; paired `onActivityResult` override `MainActivity.kt:209-218` [CODE] |
| `onBackPressed` | Literal override **none** (0). `onBackPressedCompat()` (Fossify Commons shim) **2**: `MainActivity.kt:158`, `ThreadActivity.kt:326` [CODE] |
| no-arg `Handler()` | **none** — all `Handler(Looper.getMainLooper())`: `GatewayMessagingService.kt:13`, `App.kt:38`, `receivers/SmsStatusSentReceiver.kt:63`, `receivers/ScheduledMessageReceiver.kt:61`, `receivers/DirectReplyReceiver.kt:58`, `extensions/Context.kt:1058,1231` [CODE]. (Raw grep `Handler()` also matches Jetty `AbstractHandler`/`setHandler` at `GatewayServer.kt:7,22` — false positives) |
| `kapt` | **none** (0) — KSP used instead [CODE: `app/build.gradle.kts:11,176`; `gradle/libs.versions.toml:6`] |
| `SharedPreferences` | Gateway: deprecated `android.preference.PreferenceManager.getDefaultSharedPreferences` at `GatewayService.kt:11,54-56` and `GatewayActivity.kt:9,32` (+ field `GatewayActivity.kt:7,24`). Messenger settings via Fossify `BaseConfig.prefs` throughout `helpers/Config.kt:8-151` [CODE] |
| `Gson` | Messenger only (gateway uses `android.util.JsonReader` [CODE: `GatewayServer.kt:3,55`]). `com.google.gson` in 13 files incl. `helpers/Converters.kt:4,11`, `extensions/gson/Gson.kt:3-8`, `ThreadActivity.kt:51,1710`; **no direct Gson dep/version in `gradle/libs.versions.toml`** → transitive via Fossify libs [CODE: `gradle/libs.versions.toml:40-81` absence; INFERRED transitive] |
| `RxJava` | **none** (0 in source and gradle) |
| Legacy `HttpServer` (`com.sun.net`) | **none** (0). Instead Jetty **8.1.21.v20160908 (2016)** + Servlet 4.0.1 mismatch [CODE: `gradle/libs.versions.toml:34-35`; `app/build.gradle.kts:179-182`] |
| Other aging | `ActivityManager.getRunningServices()` (deprecated) `GatewayServiceUtil.kt:14`; `NotificationCompat.PRIORITY_LOW` `GatewayService.kt:45`; `android.enableJetifier=true` `gradle.properties:1`; EventBus 3.3.1 `gradle/libs.versions.toml:16`; reflective `Class.forName` flavour bridge `MainActivity.kt:194`; ASM stripper to neuter upstream Fossify "modded app" check `buildSrc/.../FakeVersionCheckStripper.kt:9-20` [CODE] |

## 7. Maintenance

| Item | Finding |
|---|---|
| Last release | `v7.0.4`, 2026-07-05, APK asset 7,619,132 bytes; four patch releases in Jun–Jul 2026 (v7.0.1→v7.0.4) after v6.1.0 (2026-05-18), v5.9 (2025-07-02) [DOC: GitHub API releases] |
| Last commit | Pinned HEAD 2026-07-05 "Update app version"; shallow history shows all recent commits by Anton Tananaev, incl. "Implement Traccar flavor" 2026-06-06 [CODE: `git log` in clone] |
| License | GPL-3.0 [CODE: `LICENSE:1-3`; `README.md:15-17`; DOC: GitHub API `license.spdx_id=GPL-3.0`] |
| Contributors/bus factor | GitHub API lists ~100 contributors (top: `tibbi` 1351, `naveensingh` 562) — overwhelmingly inherited Fossify Messages history [DOC: GitHub API contributors]. Gateway-specific commits (10, Jun 2026) are single-author (Anton Tananaev) [CODE: `git log -- app/src/traccar`] → gateway bus-factor = 1 [INFERRED] |
| Upstream coupling | Fork of Fossify Messages [DOC: `README.md:9`]; recent commits repeatedly "Fix fake version check / sideload check" + ASM stripper vs upstream Commons [CODE: `git log -6`; `buildSrc/.../FakeVersionCheckStripper.kt:9-10`] |
| Tests/CI | No `src/test`/`src/androidTest` (find = 0). CI: `assembleTraccarDebug` on push/PR [CODE: `.github/workflows/build.yml:22`]; release workflow builds + emulator launch smoke test (API 34) + Play upload [CODE: `.github/workflows/release.yml:39-111`] |
| Repo vitals | 705 stars, 142 forks, 30 open issues at fetch time [DOC: GitHub API repo] |

## 8. Strengths to keep / weaknesses to avoid (for a Bun+Kotlin gateway)

| # | Keep (evidence) | Avoid (evidence) |
|---|---|---|
| S1 | **Zero-server option**: phone-hosted HTTP API + optional push wake-up means no relay ops for LAN use [CODE: `GatewayServer.kt:11-15`; `GatewayService.kt:57-67`] | W1 **Fire-and-forget send**: null sent/delivery intents, no queue/idempotency (§4) — a Bun-side durable outbox + device ack + delivery-report callback fixes the core gap [CODE: `GatewayServiceUtil.kt:32`] |
| S2 | **Reuse a maintained messenger core**: role/permissions/MMS/provider sync inherited instead of reinvented [DOC: `README.md:9`; CODE: `MainActivity.kt:228-251`] | W2 **Plaintext LAN HTTP + static UUID bearer** (§5): add TLS/pairing, constant-time compare, per-device revocable tokens [CODE: `GatewayServer.kt:46`; `GatewayActivity.kt:90-99`] |
| S3 | **Dual transport, same 12-line send util** for local HTTP and FCM; multi-SIM `slot` + multipart handled [CODE: `GatewayServiceUtil.kt:23-33`; `GatewayServer.kt:58-66`; `GatewayMessagingService.kt:17-22`] | W3 **Fork coupling**: reflection flavour bridge, ASM anti-check stripper, 14k LOC messenger for a send-only gateway (§6-7) [CODE: `MainActivity.kt:194`; `FakeVersionCheckStripper.kt:9-20`] |
| — | Minimalism buys: 358-line gateway delta, one-file API contract, trivial deploy (APK only) [CODE: §1 LOC] | Minimalism loses: no inbound forwarding, no audit log (gateway sends aren't even written to Telephony/Room), no errors back to FCM caller, ancient Jetty 8/Servlet mismatch [CODE: `GatewayServiceUtil.kt:32`; `gradle/libs.versions.toml:34-35`] |

Net [INFERRED]: keep the *shape* (on-device API, push-triggered send, SIM-slot+multipart), discard the *implementation minimalism* (no persistence/ack/security) and the full-messenger fork.

## 9. DX / UX

| Aspect | Finding |
|---|---|
| Setup flow | Install APK/Play → app forces default-SMS role + `READ_SMS/SEND_SMS` permissions (finishes if denied) [CODE: `MainActivity.kt:228-279`] → main-menu overflow → "Gateway configuration" [CODE: `MainActivity.kt:194`; `res/menu/menu_main.xml:29-32`] → copy Cloud (FCM) token and/or Local token + endpoint URLs, flip "Enable service" [CODE: `GatewayActivity.kt:42-61`; `res/layout/activity_gateway.xml:37-134`] |
| Docs | README is 30 lines, defers to external https://www.traccar.org/sms-gateway/ + /http-sms-api/ [DOC: `README.md:1-9`; fetched pages]. In-app `GET /` snippet omits `slot` and auth header placement [CODE: `GatewayServer.kt:89-96`] |
| Errors surfaced | Local: HTTP 401/500 + exception text [CODE: `GatewayServer.kt:46-76`]. On-phone: Toast (local) / Toast via main-looper Handler (FCM) [CODE: `GatewayService.kt:82-84`; `GatewayMessagingService.kt:23-27`]. No logcat logging in gateway files (grep `Log.` = 0) [CODE: `app/src/traccar/**/*.kt`] |
| Build DX | `./gradlew :app:assembleTraccarDebug`; release needs keystore props/env secrets, unsigned-with-warning fallback [CODE: `app/build.gradle.kts:49-67`; `.github/workflows/release.yml:20-39`]. Weird but documented-in-code ASM instrumentation on every variant [CODE: `app/build.gradle.kts:145-155`] |
| UX friction [INFERRED] | Must become *default SMS app* (invasive) even for send-only gateway use; endpoint list shows all LAN IPv4s (confusing on multi-interface/VPN); service state checked via deprecated `getRunningServices` scan [CODE: `GatewayServiceUtil.kt:12-20`; `GatewayActivity.kt:90-99`] |
