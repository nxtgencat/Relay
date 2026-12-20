# TextBee — research notes (Relay blueprint)

All paths are repo-relative to pinned SHA unless stated. Tags: `[CODE]` inspected source/config · `[DOC]` README/external docs in repo · `[INFERRED]` deduction · `[UNVERIFIED]` not confirmed in inspected code.

## 0. Canonical repo + pin

| Item | Finding |
|---|---|
| Brief claim | `github.com/vernu/textbee` canonical; `textbee/textbee` "looks wrong" — **reversed** `[CODE]` GitHub API 2026-12-20 |
| Evidence | `GET /repos/vernu/textbee` → HTTP 301 `Moved Permanently`, `location: …/repositories/471472540` → that id is `textbee/textbee` (`GET /repos/textbee/textbee` → 200, `full_name=textbee/textbee`, org owner `textbee`) `[CODE]` |
| Canonical URL | **https://github.com/textbee/textbee** (renamed/transferred `vernu/textbee` → `textbee/textbee`); old `vernu/...` links redirect `[INFERRED]` from 301 |
| Clone reused | `/tmp/opencode/relay-refs/textbee/repo` (brief path `/tmp/opencode/relay-refs/textbee` is its parent), `origin=https://github.com/vernu/textbee` (pre-rename name; GitHub redirects) — not modified `[CODE]` |
| Pinned SHA | `4f47601d12eb98deb243345b7ec67b7cf46b6be3` — local `HEAD` = GitHub API `commits/main` SHA (2026-12-19T15:05:27Z, "Merge PR #802…") `[CODE]` (verified via API, no fetch needed) |
| Search check | `search/repositories?q=textbee in:name` top hit `textbee/textbee` (3,460★ at check); JS/Python/MCP are separate repos `[CODE]` |

---

## 1. Architecture

| Aspect | Finding |
|---|---|
| One repo or many? | **Single monorepo**: `api/`, `web/`, `android/`, `docker-compose.yaml` at root `[CODE]` (`README.md` Architecture table; root listing). SDKs/MCP/n8n/HA are separate repos (`textbee/textbee-js`, `…-python`, `…-mcp`) `[DOC]` `README.md` SDK table |
| Components | NestJS API (`api/`) · Next.js dashboard (`web/`, name `textbee.dev`) · Kotlin Android app (`android/`) · MongoDB + Redis (compose) `[DOC]` `README.md:602-628`, `docker-compose.yaml:1-118` |
| Commercial sprawl in same API | Auth, billing (Polar), support, analytics, notifications feed, mail (SES/SMTP), Zapier/app-connections, device-links — all modules in `api/src/app.module.ts:25-62` `[CODE]` |
| Client→server→phone flow | Caller → REST `POST /api/v1/gateway/send-sms` → API auth/plan-check, Mongo `SMS` row `pending` + `SMSBatch` → FCM data push (or Bull queue wave) → Android `FCMService` → `SmsSendWorker` → `SmsManager` → carrier → sent/delivered `PendingIntent` callbacks → phone `PATCH …/sms-status` → Mongo status + webhooks `[CODE]` `api/src/gateway/gateway.service.ts:1599-1910`, `android/…/services/FCMService.kt:31-140`, `helpers/SMSHelper.kt:101-144` |
| Phone→server (inbound) | `SMS_RECEIVED` broadcast → filter/dedupe → `DirectUpload` immediate HTTP + queued `SMSReceivedWorker` → `POST …/receive-sms` → Mongo `received` row → `MESSAGE_RECEIVED` webhook `[CODE]` `android/…/receivers/SMSBroadcastReceiver.kt:25-99`, `helpers/DirectUpload.kt` |
| Transport/push | **Hybrid**: FCM data messages are primary doorbell; newer builds also **pull/claim** from server (`POST …/messages/claim`, ≤25) and a **recovery poll** re-offers missed pushes. FCM payload-carrying path still exists for old builds/server flag-off `[CODE]` `FCMService.kt:51-62`, `helpers/PullClient.kt:46-226`, `api/src/gateway/gateway.controller.ts:964-1015` |
| Push TTL/priority | SMS push `priority:'high'`, TTL default **72h** (env `FCM_SMS_TTL_SECONDS`, capped 28d); heartbeat probe TTL 30m, `collapseKey:'heartbeat_check'` `[CODE]` `api/src/gateway/fcm-push-options.ts:1-60` |
| Heartbeat | Phone `PeriodicWorkRequest` (default **30m**, clamp 15–240m, server-tunable via heartbeat response config) → `POST …/heartbeat` (battery, SIMs, locale/tz, FCM token refresh, config: pull on/off, pacing, notices) `[CODE]` `android/…/helpers/HeartbeatManager.kt:42-72`, `helpers/DeviceConfig.kt:42,79-86`, `api/src/gateway/device-config.ts` (imported `gateway.service.ts:77-80`) |
| Server→phone heartbeat probe | Hourly cron wakes stale devices via FCM `heartbeat_check` (batches ≤500, spread 20m, budget 50m/run) `[CODE]` `api/src/gateway/tasks/heartbeat-check.task.ts:105-160` |
| Message lifecycle (out) | `pending` → `dispatched` (FCM accepted **or** claimed by phone) → `sent` → `delivered` \| `failed`; side states `unknown` (timed out, late report may revive), `cancelled` (bulk) `[CODE]` `api/src/gateway/schemas/sms.schema.ts:99-122` (status union), `gateway.controller.ts:762` (status enum), `README.md:91` |
| Message lifecycle (in) | Stored as `received` with `receivedAt` (carrier timestamp) vs `createdAt` (upload); >24h-late uploads backdate `createdAt=receivedAt`, keep `originalCreatedAt`; webhook suppressed >48h `[CODE]` `gateway.controller.ts:637-675`, `api/src/gateway/received-sms-input.ts` (imported `gateway.service.ts:60-65`) |
| Multi-device/SIM routing | Default device flag, else most-recent-heartbeat enabled device; per-message `deviceId`, `simSubscriptionId` **or** `simSlotIndex` (slot wins on phone) `[DOC]` `README.md:129`, `[CODE]` `android/…/models/SMSPayload.kt:1-14`, `gateway.service.ts:505-513` (controller) |
| Scheduling | `scheduledAt` ≤72h ahead `[DOC]` `README.md:89`; **requires queue enabled** or 400 `[CODE]` `gateway.service.ts:1644-1655` |

## 2. Android stack (`android/`)

| Topic | Finding (exact versions) |
|---|---|
| Language mix | Kotlin-dominant: **110 `.kt` vs 6 `.java`** in `app/src/main` `[CODE]` (count). Remaining Java: `ApiManager.java`, `AppConstants.java`, `SMSGatewayApplication.java`, `TextbeeUtils.java`, `helpers/VersionTracker.java`, `services/GatewayApiService.java` `[CODE]` |
| SDK levels | `compileSdk=37`, `minSdk=24` (Android 7.0), `targetSdk=36`, `versionName "2.12.0"` / `versionCode 26`, Java 17 `[CODE]` `android/app/build.gradle:24-34,101-104` |
| Build tools | AGP **9.5.1**, Gradle **9.9.1** (`gradle/wrapper/gradle-wrapper.properties`), google-services **4.6.0**, crashlytics plugin **3.0.8**, Kotlin Compose compiler plugin **2.4.21** `[CODE]` `android/build.gradle:2-8` |
| UI toolkit | Jetpack **Compose** (BOM `2026.09.00`, Material3, material-icons-extended) + Navigation-Compose **2.10.2**; `ComponentActivity.setContent` hosts; no XML layouts for main screens `[CODE]` `android/app/build.gradle:195-211`, `ui/main/NewMainActivity.kt:47-72` |
| Architecture pattern | Screens + `AndroidViewModel(app)` per feature (`viewModel()` Compose factory — no DI graph) `[CODE]` e.g. `ui/settings/SettingsViewModel.kt:50`, `ui/dashboard/DashboardViewModel.kt` |
| DI | **None found**: Hilt/Dagger/Koin/`@Inject` = 0 hits in `app/src/main`. Manual singletons: `ApiManager` static Retrofit holders, `SMSHelper`/`SharedPreferenceHelper`/`DirectUpload` objects, `WorkManager.getInstance(...)` everywhere `[CODE]` (grep §6 method), `android/app/src/main/java/com/vernu/sms/ApiManager.java:20-44` |
| Local DB/storage | **No Room, no DataStore** (0 hits). Plain **SharedPreferences only**: file `PREF` (`helpers/SharedPreferenceHelper.kt:11-62`, mode `0`=private), per-day marker buckets (`database/SendMarkerStore.kt`), legacy dedupe file `SMS_DEDUPE` (`database/SmsDedupeStore.kt:45-61`, read ≤8 days then deleted). Message bodies ride in WorkManager `Data` (10,240-byte limit explicitly handled) `[CODE]` `workers/SmsSendWorker.kt:140-159` |
| Networking | Retrofit **2.12.0** + `converter-gson` **2.13.2** (gson 2.13.2), OkHttp **4.12.0** `[CODE]` `android/app/build.gradle:182-187`. **Two parallel clients**: Java callback `services/GatewayApiService.java:21-42` + Kotlin suspend `services/GatewayApiServiceKt.kt:15-77`. Interceptors add `x-sdk-client: textbee-android/<ver>` + install/phone/signer headers only to API host `[CODE]` `ApiManager.java:46-84`, `AppConstants.java:4-11` |
| Background execution | WorkManager **2.12.0** core: `SmsSendWorker` OneTime (expedited when due → `RUN_AS_NON_EXPEDITED` fallback), `HeartbeatWorker` Periodic+OneTime (constraint `CONNECTED`), `SMSReceivedWorker`/`SMSStatusUpdateWorker` OneTime exp-backoff 10s, all `ExistingWorkPolicy.KEEP` unique names `[CODE]` `android/app/build.gradle:192`, `workers/SmsSendWorker.kt:161-196`, `helpers/HeartbeatManager.kt:42-110`. Custom WM executor sized 2–4 threads (`SMSGatewayApplication.java`, `getWorkManagerConfiguration`) `[CODE]` |
| Foreground service | Main manifest: only `FOREGROUND_SERVICE` perm (expedited WM ≤API30 foreground path; `SmsSendWorker.getForegroundInfoAsync` 383-407) `[CODE]` `AndroidManifest.xml:13-14`. **Direct flavor only**: `StickyNotificationService` `START_STICKY`, type `remoteMessaging`, `FOREGROUND_SERVICE_REMOTE_MESSAGING` `[CODE]` `android/app/src/direct/AndroidManifest.xml:1-16`, `…/direct/…/StickyNotificationService.kt:24-52`. Store flavor excludes it (Play-policy lean build) `[CODE]` `android/app/build.gradle:89-98` |
| Boot/network triggers | `BootCompletedReceiver` (`RECEIVE_BOOT_COMPLETED` perm+receiver guard) re-arms heartbeat; `NetworkDoorbell` registered in `Application.onCreate` `[CODE]` `AndroidManifest.xml:87-94`, `SMSGatewayApplication.java:onCreate` |
| Permissions (manifest) | `READ_PHONE_STATE`, `SEND_SMS`, `RECEIVE_SMS`, `RECEIVE_BOOT_COMPLETED`, `FOREGROUND_SERVICE`, `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`; `<uses-feature telephony required=false>` `[CODE]` `AndroidManifest.xml:5-18`. **No `READ_SMS`** (not default-SMS app) `[CODE]` (grep 0) |
| Runtime permission flow | Compose `rememberLauncherForActivityResult` (10 sites) for SMS/phone/notifications `[CODE]` e.g. `ui/onboarding/screens/PermissionsScreen.kt:89`, `ui/components/ReceiveSmsPermission.kt:51` |
| Default-SMS-role | **None**: `RoleManager`/`ROLE_SMS`/`requestRole` = 0 hits. Sending relies on granted `SEND_SMS` (+ premium-SMS special-access error text) `[CODE]` `receivers/SMSStatusReceiver.kt:103-111` (short-code denied guidance) |
| Receive path | Manifest receiver `exported=true`, `permission=BROADCAST_SMS`, priority 1000, `Telephony.Sms.Intents.SMS_RECEIVED_ACTION`; multipart concatenated; SIM read from intent via `SimLookup.fromReceivedIntent` `[CODE]` `AndroidManifest.xml:72-80`, `receivers/SMSBroadcastReceiver.kt:28-62` |
| Send path | `SMSHelper`: `divideMessage` → per-part sent+delivered `PendingIntent`s (unique data-URI per part, `FLAG_MUTABLE` for delivered `pdu` extras) → `sendTextMessage`/`sendMultipartTextMessage` `[CODE]` `helpers/SMSHelper.kt:101-144,253-311`. Specific-SIM: `getSmsManagerForSubscriptionId` (suppressed deprecation) `[CODE]` `SMSHelper.kt:84-92` |
| Flavors/channels | Dimensions `environment`×`channel`: `dev` (`com.vernu.sms.dev`, `https://api.dev.textbee.dev/api/v1/`) / `prod` (`com.vernu.sms`, `https://api.textbee.dev/api/v1/`, overridable via gradle props) × `direct` (default: self-update, QR scanner zxing 4.3.0, links, sticky svc) / `store` (lean) `[CODE]` `android/app/build.gradle:69-99,114-132` |
| Firebase client | BOM **35.2.0**: messaging + analytics + crashlytics; analytics ADID/screen-reporting disabled in manifest meta-data `[CODE]` `android/app/build.gradle:177-180`, `AndroidManifest.xml:40-48` |
| `google-services.json` | Only `*.sample.json` in `dev/prod` source sets — real file required to build (self-host must supply own Firebase project) `[CODE]` `android/app/src/prod/google-services.sample.json`, `[DOC]` `README.md` Build-the-Android-app steps |

## 3. Server stack + API surface (`api/`)

| Topic | Finding |
|---|---|
| Language/framework | TypeScript **~6.0.3** on NestJS **12.6.3** / Express **5.3.0**, Node **≥24.15.0**, pnpm **9.14.2** `[CODE]` `api/package.json:8-11,85,29-64` |
| Persistence/queue | Mongoose **9.13.3** (`MONGO_URI`), Bull **4.16.5** + `@nestjs/bull` 12.0.2 over Redis (`REDIS_URL`, ioredis 6.1.1) `[CODE]` `api/package.json:37,47,54`, `api/src/app.module.ts:27-42` |
| Other deps | `firebase-admin` 13.10.0, `@nestjs/throttler` 6.8.0, `@nestjs/jwt`+passport-jwt 4, `bcryptjs` 3.0.3, `axios` 1.22, `class-validator`, `@nestjs/swagger` 12.1.3, `@polar-sh/sdk` (billing), `nodemailer`/SES mail `[CODE]` `api/package.json:29-63` |
| Bootstrap | `NestFactory` Express, port `PORT\|\|3001`, JSON body 2mb, `trust proxy` hops configurable (req.ip correctness for throttling), CORS exposes `Idempotent-Replayed`, Firebase Admin init from `FIREBASE_*` env, Swagger UI at `/`, global uncaught handlers swallow `[CODE]` `api/src/main.ts:32-107` |
| URL prefix | Global prefix `api` + URI versioning default `1` ⇒ **`/api/v1/…`** `[CODE]` `api/src/openapi/swagger-config.ts:53-58` |
| Send routes | `POST /gateway/send-sms` (deviceId optional in body) · `POST /gateway/send-bulk-sms` (per-entry recipients/text) · **deprecated** `POST /gateway/devices/:id/sendSMS\|send-sms`, `…/send-bulk-sms` kept alive `[CODE]` `api/src/gateway/gateway.controller.ts:497-634` |
| Bulk jobs (async) | `POST/GET /gateway/bulk-jobs`, `POST :id/rows`, `:id/start\|pause\|resume\|cancel`, `GET :id` — CSV-scale sends in paced waves, draft→start lifecycle `[CODE]` `api/src/gateway/bulk-jobs/bulk-jobs.controller.ts:88-299`, `[DOC]` `README.md:87` |
| Message retrieval | `GET /gateway/messages` account-wide (filters: deviceIds, direction, status, contact, search, from/to, order; **page or cursor** polling, limit ≤100) · `GET /gateway/conversations[/unread-count]`, `POST …/conversations/read` · deprecated per-device `GET …/devices/:id/get-received-sms\|getReceivedSMS\|messages` `[CODE]` `gateway.controller.ts:702-962`, `conversations.controller.ts:115-160` |
| Device mgmt | `POST/GET /gateway/devices`, `GET/PATCH/DELETE /gateway/devices/:id`, `POST …/heartbeat`, `…/disconnect`, `…/set-default`, `PATCH …/offline-alerts`; list/get never return `fcmToken`/`serial` (projection `'-fcmToken -serial'`) `[CODE]` `gateway.controller.ts:237-460` |
| Phone-facing routes | `POST …/devices/:id/receive-sms` (+legacy `receiveSMS`), `PATCH …/sms-status`, `POST …/messages/claim`, `GET …/messages/pending` (recovery), `GET …/sms/:smsId`, `GET …/sms-batch/:smsBatchId` `[CODE]` `gateway.controller.ts:657-1111` |
| Templates/stats | `CRUD /gateway/templates` (`{{var}}` placeholders, strictVariables) · `GET /gateway/stats`, `GET /gateway/sms-permission-status` `[CODE]` `gateway.controller.ts:201-223`, `templates/message-templates.controller.ts:105-207` |
| Auth/accounts | `POST /auth/login\|google-login\|register`, `GET /auth/who-am-i`, password reset/verify-email flows, API-key CRUD (`POST/GET /auth/api-keys`, `DELETE`, `POST :id/revoke`, `PATCH :id/rename`) `[CODE]` `api/src/auth/auth.controller.ts:103-403` |
| Pairing routes | `POST /auth/device-links`, `POST /auth/device-links/poll`, `GET /auth/device-link-settings`, `GET /auth/device-links/:code`, `POST …/:code/approve\|deny` `[CODE]` `api/src/device-links/device-links.controller.ts:65-228` |
| Webhooks CRUD | `GET/POST /webhooks`, `GET/PATCH/DELETE /webhooks/:id`, `GET /webhooks/notifications` (delivery history) `[CODE]` `api/src/webhook/webhook.controller.ts:80-348` |
| Auth mechanism | `AuthGuard`: `Authorization: Bearer <JWT>` (verify, `sub`=userId) **or** `x-api-key` header **or `?apiKey=` query** `[CODE]` `api/src/auth/guards/auth.guard.ts:22-56`. Swagger declares both schemes `[CODE]` `swagger-config.ts:66-80` |
| API keys | Generated server-side; stored as bcrypt(10) hash **+ deterministic SHA-256 lookup hash** (unique sparse index, legacy bcrypt fallback+backfill on verify), masked display (prefix+tail), `revokedAt`, usage/last-used `[CODE]` `api/src/auth/auth.service.ts:726-799,1001-1047`, `auth/schemas/api-key.schema.ts:1-90` |
| Scoped keys | Server-made keys: `source='device-link'` (bound to one `linkedDevice`, revoked on install takeover with short grace as "replaced install") and `source='app-connection'` (MCP/apps); scope asserted in guard (`assertKeyScope`) `[CODE]` `api-key.schema.ts:7-20`, `auth.guard.ts:37-55`, `gateway.controller.ts:76-96` |
| App-device routes | Set of routes only the app may call restricted further (heartbeat/receive/status/claim/disconnect/PATCH device) `[CODE]` `gateway.service.ts:259-269` (constant `APP_DEVICE_ROUTES`) `[INFERRED]` enforcement detail in guard not fully traced |
| Rate limits | Global per-IP-per-route **500/min** + service-secret bucket 20,000/min (per-key tracker for MCP server) `[CODE]` `api/src/auth/guards/throttle-by-ip.guard.ts:14-60`. Device routes (receive/status): per-device **600/min** + per-IP 3000/min when enabled (setting-gated) `[CODE]` `gateway/guards/device-route-throttle.guard.ts:10-35`, applied `gateway.controller.ts:658-659,1027-1028`. Plan limits (device count, daily/monthly/per-batch SMS) via billing → 429 `[CODE]` `gateway.controller.ts:486-490`, `gateway.service.ts:356-394` |
| Claim throttles | Claim cooldown **3s**, recovery-poll cooldown **5m** per device → 429 `[CODE]` `api/src/gateway/pending-recovery.ts:13-18`, `gateway.controller.ts:964-1015` |
| Webhook events | `MESSAGE_RECEIVED`, `MESSAGE_SENT`, `MESSAGE_DELIVERED`, `MESSAGE_FAILED`, `UNKNOWN_STATE`, `SMS_STATUS_UPDATED`, `DEVICE_OFFLINE`, `DEVICE_ONLINE` `[CODE]` `api/src/webhook/webhook-event.enum.ts:1-10` |
| Health/other | `GET /health`, billing (`/billing/plans\|checkout\|webhook/polar`…), notifications feed, support, email unsubscribe/SES-events `[CODE]` controllers list §3 grep (`api/src/billing/billing.controller.ts:43-224` etc.) |
| Docs surface | Swagger UI at API root (`persistAuthorization`), checked-in `api/openapi.json` + `export:openapi` script `[CODE]` `api/src/main.ts:46-70`, `api/package.json:16` |

## 4. Delivery reliability

| Mechanism | Finding |
|---|---|
| Server queue (optional!) | `USE_SMS_QUEUE` env (default **false** in `.env.example:55`). **Off** ⇒ request synchronously `messaging().sendEach(fcmMessages)` in-handler `[CODE]` `gateway.service.ts:1820-1910`. **On** ⇒ Bull queue `sms`, processor concurrency **10**, job `attempts:1`, waves delayed `[CODE]` `queue/sms-queue.service.ts:140-185`, `queue/sms-queue.processor.ts:135-145` |
| Wave pacing | Batch split into waves of `min(MAX_SMS_BATCH_SIZE=100, BULK_DISPATCH_WINDOW)`; wave delay = device `smsSendDelaySeconds` (default **5s**) × position + backlog reservation; `estimatedCompletionAt` returned `[CODE]` `queue/sms-queue.service.ts:95-135`, `gateway.service.ts:1744-1790` |
| Device-side pacing | `SendSlotScheduler.reserve()` books slots at enqueue; worker re-checks gap just before radio (`reserveIfWithin`, max wait 120s → `Result.retry()`); user-configurable delay 0–3600s `[CODE]` `workers/SmsSendWorker.kt:161-196,294-330` |
| Push ownership/lease | Server stamps run token (`metadata.pushJob`), claim lease `PUSH_LEASE_MS=40min` (scaled by limit×delay); rows handed to one install never offered to another (`metadata.handedTo` vs `HANDED_BY_PUSH`) `[CODE]` `api/src/gateway/push-ownership.ts:12,117`, `pending-recovery.ts:18-90` |
| Cancel safety | Stopped/disconnected/key-rejected jobs re-check `isStopped`/registration **immediately before radio call** `[CODE]` `SmsSendWorker.kt:332-345` |
| Idempotency (API send) | Optional `Idempotency-Key` header (1–255 printable ASCII) on send routes: unique `(user,key)`, request fingerprint = SHA-256(canonical route+params+body), TTL **24h**; replay stored response (+`Idempotent-Replayed: true`, compacted >64KB), **409** in-progress, **422** key-reused-different-body, **503 fail-closed** if index unavailable; freed on pre-send failure, retained on post-send failure `[CODE]` `api/src/gateway/idempotency.interceptor.ts:1-170`, `schemas/idempotency-key.schema.ts:1-60`, `gateway.controller.ts:118-163` |
| Phone dedupe (send) | `SendMarkerStore.begin(smsId,phone)` **synchronous commit before radio call**; any existing marker (any state) ⇒ skip radio + `DuplicateSkip.report`; markers kept ≥8 days/9 daily buckets; write-failure ⇒ abort send, report failure `[CODE]` `helpers/SMSHelper.kt:121-143`, `database/SendMarkerStore.kt:20-120`. Plus WorkManager unique name `sms_send_<id>_<phoneHash>` `KEEP` `[CODE]` `SmsSendWorker.kt:163-186`. Legacy builds 20–21 covered by read-only `SmsDedupeStore` `[CODE]` `database/SmsDedupeStore.kt:1-60` |
| Phone dedupe (receive) | In-memory fingerprint cache (MD5 of sender\|body\|ts, 5s TTL) `[CODE]` `SMSBroadcastReceiver.kt:84-110`; WorkManager unique `sms_received_<fingerprint>` `KEEP`; `DirectUpload` 10-min recent-name map suppresses duplicate direct attempts `[CODE]` `workers/SMSReceivedWorker.kt:24-35`, `helpers/DirectUpload.kt` (`DEDUPE_WINDOW_MS`) |
| Server dedupe (receive) | `[UNVERIFIED]` — no `fingerprint` handling found in `gateway.service.ts` (grep: only OS-build-fingerprint fields); duplicate uploads may create duplicate rows/webhooks. Phone-side layers above are the confirmed defence |
| Offline (outbound) | FCM holds ≤72h TTL; Bull waves wait server-side; phone WorkManager persists jobs across reboot/doze (expedited when due) `[CODE]` `fcm-push-options.ts:4-8`, `SmsSendWorker.kt:177-181` |
| Offline (claim/recovery) | Phone pulls on FCM doorbell/app-open/heartbeat; recovery endpoint re-offers rows still `pending/dispatched/unknown` after **30min**, within **72h** window, ≤**3** dispatch attempts, only for app builds ≥`RECOVERY_MIN_VERSION_CODE` with persisted send markers `[CODE]` `pending-recovery.ts:8-18,18-95`, `gateway.controller.ts:964-986` |
| Offline (inbound upload) | `DirectUpload`: immediate call (8s callTimeout) **and** pre-queued delayed WorkManager job; job cancelled on 2xx/non-retryable; retries per `WorkerRetryPolicy` `[CODE]` `helpers/DirectUpload.kt`, `workers/WorkerRetryPolicy.kt:4-12` |
| Upload retries | Status/received workers: retry on network-null/408/429/5xx, exp backoff 10s base, **max 26 attempts** `[CODE]` `workers/WorkerRetryPolicy.kt:4-12`, `workers/SMSReceivedWorker.kt:56-125`. Send worker itself: only `WAIT`→retry; radio failures are terminal `Result.failure()` (no blind re-send) `[CODE]` `SmsSendWorker.kt:58-98,222-352` |
| Delivery reports | Per-part sent & delivered `PendingIntent`s (`CallbackPart` partIndex/count in data-URI) → `SMSStatusReceiver` maps `SmsManager.RESULT_*` to human errors (radio-off, no-service, limit-exceeded, short-code…) → `PATCH sms-status` → server `decideStatusReport` (race-safe, retries ×3 on contention) aggregates parts into batch status `[CODE]` `receivers/SMSStatusReceiver.kt:20-220`, `SMSHelper.kt:253-311`, `gateway.service.ts:196-218,2711+` |
| Carrier-verdict nuance | Delivered-intent `RESULT_OK` ⇒ phone reports `DELIVERED` with raw carrier StatusReport payload; server reads raw status (`carrier-verdict`) — carrier "delivered" ≠ guaranteed handset delivery `[CODE]` `SMSStatusReceiver.kt:145-180`, `api/src/gateway/carrier-verdict.ts` (imported `gateway.service.ts:145`) `[INFERRED]` nuance |
| Stale-state sweeps | Cron 5m: `pending` >20m → `unknown`; `dispatched` >120m (env `SMS_DISPATCHED_TIMEOUT_MINUTES`) → `unknown`; unclaimed >73h → `failed` (+webhook) `[CODE]` `api/src/gateway/tasks/sms-status-update.task.ts:20-62,110-160` |
| Webhook retries | Queue claim 5m; max **10** attempts total: stop at 3rd for 3xx/4xx≠429, 7th for 429 (~1.3d), 5xx/timeout/network ≈9–10 over ~11d (controller doc vs code constants differ by one — `[CODE]` constants `webhook.service.ts:56-62` vs doc `webhook.controller.ts:217`); cron sweep every 5m re-offers `[CODE]` `webhook.service.ts:50-62,1474` |
| Ordering | `[UNVERIFIED]` no FIFO/global-order guarantee found: Bull concurrency 10, FCM unordered, waves+device slots pace but concurrent claims/FCM-vs-pull race possible; listing order (createdAt desc/asc, cursor) is the only documented ordering `[CODE]` `gateway.controller.ts:795-820` |
| Bulk jobs | Separate Bull queue + Mongo job/row docs: pause/resume/cancel park rows (`metadata.bulkParked`), waves re-checked against job state in processor, cancel only affects not-yet-pushed rows `[CODE]` `api/src/gateway/bulk-jobs/bulk-jobs.controller.ts:88-299`, `queue/sms-queue.processor.ts:150-175`, `bulk-sms-state.ts` constants (`PARKED/UNSENT/WAVE_RUN`) |

## 5. Security

| Topic | Finding |
|---|---|
| API auth | Bearer JWT **or** `x-api-key` **or `?apiKey=` query string** `[CODE]` `auth.guard.ts:25` — query-key acceptance risks log/referrer leakage `[INFERRED]` |
| Passwords/OTP | bcryptjs cost 10 for passwords, OTPs, verification codes `[CODE]` `api/src/auth/auth.service.ts:390,463,655` |
| API-key storage (server) | Never plaintext: bcrypt hash + SHA-256 lookup hash; responses project out both hashes `[CODE]` `api-key.schema.ts:20-35`, `auth.service.ts:1105` |
| JWT secret hygiene | Startup **fails closed** if `JWT_SECRET` empty/example value; warns if <32 chars; Turnstile test-key warning `[CODE]` `api/src/common/startup-checks.ts:1-70`, `main.ts:32-39` |
| Pairing (new, phone sign-in) | App creates link → 8-char code + poll token (only phone holds it; server stores **SHA-256 hash**) → logged-in user approves in browser → phone polls and collects scoped API key. Approve window **10m**, collect window 30m, poll gap 1.5s, create limit 60/h & ≤5 pending/network, code attempts 120/h/user, wrong codes 20/h/user → 429 `[CODE]` `api/src/device-links/device-links.service.ts:83-115,268-348`, `schemas/device-link.schema.ts:30-45`, `device-links.controller.ts:43-96` |
| Pairing (legacy) | QR code / pasted API key in app → `POST /gateway/devices` with dashboard-issued `x-api-key`; self-host: sign-in off unless `DEVICE_LINKS_ENABLED=true` `[DOC]` `README.md:121,600`, `[CODE]` `api/.env.example:139-149` |
| Install ownership | `installId` + hashed phone/signer headers (`RequestHeaders`) let server detect replaced installs: old sign-in key revoked (`revokedFor='replaced-install'`), device routes serve it as replaced (read/report-only grace), disconnect from replaced install is no-op `[CODE]` `gateway.controller.ts:76-96,371-389`, `gateway.service.ts:231-269`, `android/…/helpers/RequestHeaders.kt:93` (SHA-256) `[INFERRED]` header = device-attestation-ish fingerprint |
| Secrets storage (Android) | **API key in plaintext SharedPreferences** (`PREF` file, key `API_KEY`) `[CODE]` `helpers/SharedPreferenceHelper.kt:8-15`, `AppConstants.java:12`, written at sign-in `ui/onboarding/SignInViewModel.kt:362`. **Also copied into WorkManager `Data`** for status/received workers `[CODE]` `workers/SMSStatusUpdateWorker.kt:51`, `SMSReceivedWorker.kt:47`. No EncryptedSharedPreferences/Keystore/DataStore (0 hits) `[CODE]` |
| Backup leakage mitigation | `allowBackup=true` but `backup_rules.xml` + `data_extraction_rules.xml` **exclude every domain** (root/file/database/sharedpref/external) for backup **and** device-transfer `[CODE]` `android/app/src/main/AndroidManifest.xml:30-32`, `res/xml/backup_rules.xml:1-9`, `res/xml/data_extraction_rules.xml:1-16` |
| Secrets storage (server) | Webhook `signingSecret` stored **plaintext** in Mongo — encryption line commented out: `// const encryptedSigningSecret = encrypt(signingSecret, webhookSignatureKey)` `[CODE]` `api/src/webhook/webhook.service.ts:521-573`. Firebase service-account key via env fields `[CODE]` `api/src/main.ts:72-87` |
| TLS | Android: prod/dev base URLs hardcoded `https://…` `[CODE]` `android/app/build.gradle:76,84`; **no cert pinning, no `networkSecurityConfig`, no `usesCleartextTraffic`** (grep 0) ⇒ platform defaults `[CODE]`. Server: plain HTTP listen; README instructs HTTPS reverse proxy (Caddy/Vercel) in front `[DOC]` `README.md` Run-without-Docker; `[CODE]` `main.ts:105` |
| Webhook signing | `X-Textbee-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "t.rawBody")>`, `X-Textbee-Timestamp`, legacy `X-Signature` = HMAC(rawBody); fresh timestamp per attempt; receivers told to reject >300s skew `[CODE]` `api/src/webhook/webhook.service.ts:1295-1310`, `webhook.dto.ts:27`, `webhook.controller.ts:217` |
| Webhook SSRF | Delivery URL checks + `BlockList` of private/reserved/link-local/multicast IPv4+IPv6, DNS lookup control, own-API URL rejection `[CODE]` `webhook.service.ts:221-243`, `webhook-address.ts` (imports 10-15) |
| Android component exposure | `SMSBroadcastReceiver exported=true` but guarded by `BROADCAST_SMS` permission (system-only); `FCMService exported=false`; `SMSStatusReceiver exported=false` (explicit PendingIntents only); boot receiver permission-guarded `[CODE]` `AndroidManifest.xml:65-94` |
| Throttle/guard chain | Global IP throttler → `AuthGuard` → `CanModifyDevice` (device ownership) → device-route throttle `[CODE]` `gateway.controller.ts:657-659`, `guards/can-modify-device.guard.ts` |
| Encryption of message bodies | Schema/DTO retain `encrypted`/`encryptedMessage` fields and docs say encrypted bodies unsearchable `[CODE]` `sms.schema.ts:40-44`, `gateway.dto.ts:1402-1404`; but inspected server send path stores **`message` plaintext** `[CODE]` `gateway.service.ts:1715-1735` and Android has no encrypt usage found ⇒ E2E feature status `[UNVERIFIED]` (likely legacy/web-side, not in core path) |
| FCM payload confidentiality | SMS body travels **plaintext inside FCM data message** (`smsData` JSON) through Google push `[CODE]` `gateway.service.ts:1730-1740`, `FCMService.kt:58`. Self-host still depends on Google FCM `[DOC]` `README.md:484-492` |

## 6. Deprecated / aging APIs (Android grep, `android/app/src/main` unless noted)

Method: `grep -rn` over `*.kt/*.java/*.gradle/*.xml` at pinned SHA. Counts = matching lines.

| Term | Hits | Evidence / verdict |
|---|---|---|
| `SmsManager.getDefault` | **2** | `helpers/SMSHelper.kt:56` (default-SIM send) + `:90` (pre-API22 fallback). Deprecated since Android 12 (API 31) `[CODE]` |
| `AsyncTask` | **0** | none — coroutines/WorkManager instead `[CODE]` |
| `LocalBroadcastManager` | **0** | none `[CODE]` |
| `JobIntentService` | **0** | none — WorkManager instead `[CODE]` |
| `startActivityForResult` | **0** | none; modern Compose `rememberLauncherForActivityResult` ×10 (e.g. `PermissionsScreen.kt:89`) `[CODE]` |
| `onBackPressed` | **0** | none; Compose `BackHandler` ×1 (`ui/onboarding/screens/CredentialsScreen.kt:61`) `[CODE]` |
| no-arg `Handler()` | **0** | none. Correct `Handler(Looper.getMainLooper())` ×1 (`ui/splash/SplashActivity.kt:41`) `[CODE]` |
| `kapt` | **0** | none (AGP 9 built-in Kotlin + Compose plugin 2.4.21) `[CODE]` `android/build.gradle:7` |
| `SharedPreferences` | **22** (13× `getSharedPreferences`) | Central: `helpers/SharedPreferenceHelper.kt:11-62`, `database/SendMarkerStore.kt:191`, `database/SmsDedupeStore.kt:60-61`, `ui/dashboard/DashboardViewModel.kt:54-55` listener. Aging: no DataStore/EncryptedSharedPreferences (0 hits) `[CODE]` |
| `Gson` | **58** (incl. tests) | `gson:2.13.2` + Retrofit `converter-gson` `[CODE]` `android/app/build.gradle:182-184`; main-code users incl. `services/FCMService.kt:58`, `helpers/DeviceConfig.kt` (manual `JsonObject` reads, line 120 comment re Gson 2.11+ exponent quirk). No kotlinx.serialization/Moshi (0) `[CODE]` |
| `RxJava` | **0** | none — coroutines 1.10.2 (`build.gradle:209`) `[CODE]` |

Other aging spotted:

| Pattern | Finding |
|---|---|
| `SmsManager.getSmsManagerForSubscriptionId` | 1 hit with `@Suppress("DEPRECATION")` — also deprecated API 31+; codebase uses modern `createForSubscriptionId` for `TelephonyManager` (`helpers/SimLookup.kt:104`, `TextbeeUtils.java:246`) but not for `SmsManager` `[CODE]` `SMSHelper.kt:84-92` |
| Java leftovers / dual networking | 6 Java files; Retrofit exposed twice (Java callbacks vs Kotlin suspends) — legacy surface to maintain `[CODE]` §2 |
| `Thread.sleep` pacing | `workers/SmsSendWorker.kt:306,362` (blocks WM threads; mitigated by custom 2–4-thread executor comment in `SMSGatewayApplication.java`) `[CODE]` |
| `registerReceiver(null, ACTION_BATTERY_CHANGED)` | Sticky-broadcast null-receiver idiom `[CODE]` `helpers/HeartbeatHelper.kt:59` (no `RECEIVER_EXPORTED/NOT_EXPORTED` flags anywhere — grep 0; manifest receivers unaffected) |
| `SimpleDateFormat` | 16 hits, mostly fresh instances `[CODE]` e.g. `ui/messages/MessagesScreen.kt:227,450` — thread-safety footgun if shared `[INFERRED]` |
| `MessageDigest "MD5"` | Inbound dedupe fingerprint only (`SMSBroadcastReceiver.kt:104`) — non-security use `[CODE]` |
| `PendingIntent.FLAG_MUTABLE` | Sent/delivered callbacks (delivered needs system-added `pdu`) `[CODE]` `SMSHelper.kt:277,307`; other intents correctly `FLAG_IMMUTABLE` |
| Server legacy routes | Deprecated aliases kept: `sendSMS`, `receiveSMS`, `getReceivedSMS`, `?type=` vs `?direction=` asymmetry documented `[CODE]` `gateway.controller.ts:565-634,677-700,870-962` |
| Counterweight (modern) | WorkManager expedited, Compose M3, AGP 9.5.1/Gradle 9.9.1, compileSdk 37/target 36, `FOREGROUND_SERVICE_REMOTE_MESSAGING` typed FGS, backup-exclude rules — toolchain is current, telephony/storage layers are the aged strata `[INFERRED]` |

## 7. Maintenance health `[CODE]` GitHub API 2026-12-20 + repo files

| Item | Finding |
|---|---|
| License | **AGPL-3.0-only** (`LICENSE` file 34,523 B; `api/package.json:7`, `web/package.json` license ✓, swagger SPDX `AGPL-3.0`) `[CODE]` |
| Age/activity | Created 2022-03-18; `pushed_at` **2026-12-19**; stars 3,460 · forks 565 · not archived `[CODE]` |
| Last release | **v2.11.0 on 2026-11-29**; prior v2.10.0 2026-11-13, v2.9.0 2026-09-21, v2.8.0 2026-06-10, v2.7.1 2026-03-11 (long gap after v2.6.2 2025-06-16) `[CODE]` releases API |
| Main ahead of release | Android `versionName 2.12.0` on main ⇒ next unreleased `[INFERRED]` `android/app/build.gradle:30-31` |
| Cadence (claimed) | "ships every few weeks" `[DOC]` `README.md` Stay-up-to-date — consistent with late-2026 releases above |
| Contributors/bus factor | **Extreme concentration**: `vernu` **2,239** commits; next `dependabot[bot]` 14, `coderabbitai` 8, all others ≤7 `[CODE]` contributors API. Built by "Nuver Labs, a small studio" `[DOC]` `README.md:47,715` |
| Backlog | Open **issues 30**, open **PRs 12** (search API; repo `open_issues_count=42` includes PRs) `[CODE]` |
| CI/tests | Workflows: `android.yaml` (unit tests+build, JDK17), `api.yaml` (build+unit+webhook-recovery integration), `web.yaml`, `docker-publish.yaml`, `lockfile-guard.yaml` `[CODE]` `.github/workflows/` |
| Security policy | Private GitHub advisory + email disclosure route documented `[DOC]` `SECURITY.md:1-9` |
| Languages (API) | TypeScript 6.6M B · Kotlin 878K B · Java 36K B `[CODE]` languages API |

## 8. For a new Bun + Kotlin gateway — keep / avoid (evidence-linked)

### Strengths to keep

| # | Strength | Evidence |
|---|---|---|
| S1 | **Hybrid push + pull + recovery** (FCM doorbell → claim; 30m/72h/≤3-attempt recovery; 40m leases; install ownership) — directly attacks FCM loss + OEM background-kill, the #1 failure mode of phone gateways | `FCMService.kt:51-62`, `PullClient.kt`, `pending-recovery.ts:8-95`, `gateway.controller.ts:964-1015` |
| S2 | **At-most-once radio discipline**: durable `SendMarkerStore` commit *before* `SmsManager` call + WorkManager unique-KEEP + server `Idempotency-Key` (24h, fail-closed 503) + per-part status reports with timeout→`unknown` (never blind-resend) | `SMSHelper.kt:121-143`, `SmsSendWorker.kt:163-186`, `idempotency.interceptor.ts`, `sms-status-update.task.ts:20-62` |
| S3 | **Carrier-friendly pacing at every layer**: server waves/reservation (`estimatedCompletionAt`) + device slot scheduler re-checked pre-radio + claim limits derived from ahead-time/gap; bulk pause/resume/cancel parking | `queue/sms-queue.service.ts:95-135`, `SmsSendWorker.kt:294-330`, `PullClient.kt:39-60`, `bulk-jobs.controller.ts:255-299` |
| S4 | **Pairing + scoped keys done right (server side)**: 8-char code + hashed poll-token, 10m window, rate-limited codes, per-device sign-in keys with takeover/revocation semantics; legacy QR/API-key fallback | `device-links.service.ts:83-115`, `api-key.schema.ts:7-20`, `auth.guard.ts:37-55` |
| S5 | **Signed, retrying webhooks with SSRF defence** (timestamped HMAC v1 + legacy header, per-status-class attempt budgets, private-IP blocklist, delivery history API) | `webhook.service.ts:56-62,221-243,1295-1310`, `webhook.controller.ts:80-198` |
| S6 | **Operability telemetry**: heartbeat-driven device config (server pushes pacing/pull/notice config per device), `sms-permission-status`, structured error catalogue (`api/sms-errors.json` generated), offline webhook+email alerts | `DeviceConfig.kt:23-86`, `gateway.controller.ts:207-223`, `api/package.json:17`, `README.md:107` |

### Weaknesses to avoid

| # | Weakness | Evidence |
|---|---|---|
| W1 | **Plaintext secrets**: Android API key in SharedPreferences + copied into WorkManager `Data`; webhook signing secret plaintext in Mongo (encrypt call commented out); API keys accepted via `?apiKey=` query | `SharedPreferenceHelper.kt:11`, `SMSStatusUpdateWorker.kt:51`, `webhook.service.ts:566`, `auth.guard.ts:25` |
| W2 | **Firebase hard dependency**: self-host *requires* your own Firebase project (`google-services.json` + service account) for the only wakeup channel; SMS bodies transit FCM plaintext; no WebSocket/persistent-connection alternative (pull is server-config-gated, default off) | `README.md:484-492`, `FCMService.kt`, `DeviceConfig.kt:23` (`pullEnabled=false` default), `gateway.service.ts:1730-1740` |
| W3 | **Dual send paths**: `USE_SMS_QUEUE=false` synchronous path vs queued path duplicate logic in one 3,400+ line `gateway.service.ts`; scheduled sends silently require queue on | `gateway.service.ts:1599-1910` (two branches), `queue/sms-queue.service.ts:52-62`, `api/.env.example:55` |
| W4 | **Android storage/DI debt**: SharedPreferences-as-database (per-day marker files, legacy dedupe migration shims), no Room/DataStore/DI, Gson + dual Java/Kotlin Retrofit, `Thread.sleep` pacing | §2, §6 (`SharedPreferenceHelper.kt`, `SendMarkerStore.kt`, `GatewayApiService.java` + `GatewayApiServiceKt.kt`) |
| W5 | **Deprecated telephony APIs for the core job**: `SmsManager.getDefault` ×2 + suppressed-deprecation `getSmsManagerForSubscriptionId` — multi-SIM/default-SIM behaviour is exactly what breaks across Android versions/OEMs | `SMSHelper.kt:56,84-92` |
| W6 | **Monolith sprawl/bus factor**: billing (Polar), Zapier, MCP app-connections, mail, notifications, analytics in the gateway API; one maintainer = 2,239 commits. Self-host needs 3 `.env` files + Firebase + SMTP + Turnstile + domain HTTPS before first send | `app.module.ts:25-62`, contributors API (§7), `README.md:488-600` |
| W7 | **Build-your-own-app friction**: must replace *every* `textbee.dev` string in Android project, supply `google-services.json` + release signing envs; flavor base-URLs hardcoded | `README.md` Build-the-Android-app (steps 1–4), `android/app/build.gradle:76,84` |
| W8 | Message bodies in Mongo + FCM plaintext; `encrypted` fields exist but core path stores plaintext ⇒ no confidentiality story for self-hosters who expected E2E | `gateway.service.ts:1715-1740`, `sms.schema.ts:40-44` |

## 9. DX / UX

| Aspect | Finding |
|---|---|
| Hosted time-to-first-SMS | Claimed **~2 minutes**: account → install APK → "Sign in with textbee" code → approve → grant SMS perms → send from dashboard `[DOC]` `README.md:77,112-123`. Phone needs Android ≥7 (minSdk 24) **with Google Play services** + SIM `[DOC]` `README.md:112` |
| Self-host time-to-first-SMS | Heavy: Docker + Mongo + Redis + domain HTTPS + **own Firebase project** + SMTP + Turnstile keys + 3 filled `.env` files, then build APK with own `google-services.json`/domain/signing `[DOC]` `README.md:482-600`; compose binds Mongo/Redis to localhost only `[CODE]` `docker-compose.yaml:14-16,98-99` |
| Dashboard (web) | Next.js 16.4.6/React 19.3.1/Tailwind: devices, API keys, send/history/conversations, bulk CSV/Excel, templates, webhooks+delivery history, billing/notices `[CODE]` `web/package.json:1-60`, `web/app/(app)/dashboard/…` dirs, `[DOC]` `README.md:83-108` |
| Android app UX | Compose dashboard/messages(compose+filters)/settings/device-health; permission banners + restricted-settings guidance; SMS disclosure before permission prompt `[CODE]` `ui/main/NewMainActivity.kt:149-180`, `ui/components/ReceiveSmsPermission.kt`, `helpers/SmsDisclosure.kt` |
| Docs | External `textbee.dev/docs` (getting-started, self-hosting, webhooks, API reference) + giant multilingual in-repo README (38KB EN) + Swagger at API root + checked-in `api/openapi.json` `[DOC]` `README.md:18-24,123`, `[CODE]` `api/src/main.ts:66-70` |
| SDKs/integrations | Official zero-dep JS (`@textbee/sdk`) + Python SDKs (separate repos), MCP server 26 tools, n8n/Zapier/Make/HA guides `[DOC]` `README.md:426-479` |
| Error UX (server) | Structured catalogue: `api/sms-errors.json` generated from `gateway/sms-errors.ts` (`findSmsError`/`presentSms`), `export:sms-errors` script; batch errors name failing entry; idempotency errors explicit (409/422/503 semantics) `[CODE]` `api/package.json:17`, `gateway.controller.ts:118-163,531-532` |
| Error UX (phone) | Humanised radio errors in-app + reported to server; `PERMISSION_DENIED` surfaced via `GET /gateway/sms-permission-status` + phone notifications; `ApiKeyStatus.refusesSend` stops sending when key rejected (prevents silent black hole); offline alerts (email/dashboard/`DEVICE_OFFLINE` webhook) `[CODE]` `SMSStatusReceiver.kt:92-120`, `gateway.controller.ts:207-223`, `helpers/ApiKeyStatus.kt`, `README.md:107` |
| Startup DX | API refuses to boot without real `JWT_SECRET` (fail-fast with `openssl rand -hex 32` hint); compose healthchecks for Mongo/Redis `[CODE]` `startup-checks.ts:24-45`, `docker-compose.yaml:19-23,105-110` |
| Friction points | Firebase project mandatory even self-hosted; app build = find/replace domain; sign-in pairing off by default on self-host (`DEVICE_LINKS_ENABLED`); Play-services-less phones excluded; carrier premium-SMS setting can silently block short codes `[DOC]` `README.md:484-600`, `[CODE]` `SMSStatusReceiver.kt:103-111` |

## Open questions / unverified

| # | Question |
|---|---|
| U1 | Server-side dedupe of inbound SMS uploads (fingerprint sent by phone; no consumer found in `gateway.service.ts`) — duplicate `receive-sms` posts may double-store/double-webhook `[UNVERIFIED]` |
| U2 | Is the `encrypted/encryptedMessage` E2E mode reachable from current web/Android clients, or legacy fields? Core path is plaintext `[UNVERIFIED]` |
| U3 | Exact `assertKeyScope` rules per route for device-link/app-connection keys (guard call seen, rules file not read) `[UNVERIFIED]` |
| U4 | Any documented FIFO ordering guarantee across recipients/devices — none found; pacing ≠ ordering `[UNVERIFIED]` |
| U5 | `RECOVERY_MIN_VERSION_CODE` value + `deviceCanClaim` gating details in `push-ownership.ts` (lease 40m confirmed; min-version imported from `device-config.ts` not read) `[UNVERIFIED]` |
| U6 | Heartbeat default period on server schema (30m) vs device `PeriodicWorkRequest` clamp (15–240m) — which wins when heartbeat config absent `[INFERRED]` device clamp/default |
| U7 | Store-flavor availability/listing (Play policy) — only inferred from flavor design `[UNVERIFIED]` |
