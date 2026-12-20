# httpSMS research notes — Relay blueprint

- Repo: `https://github.com/NdoleStudio/httpsms` — confirmed canonical: clone remote + GitHub API `full_name=NdoleStudio/httpsms`, default branch `main` [CODE]
- Pinned HEAD: `636a2fcf9bef746bc04a10ddae3309a4335807b7` (`2026-12-18T11:13:24Z`, "fix(api): sync newsletter opt-outs with Plunk (#1134)") [CODE]
- Clone used read-only: `/tmp/opencode/relay-refs/httpsms`. `git fetch --tags` attempted but failed on `/tmp` per-user disk quota (`Errno 122`); pinned SHA verified identical to GitHub API `commits?per_page=1` SHA/date instead [UNVERIFIED fetch, verified-by-API]
- All paths below are repo-relative. Tags: `[CODE]` source-proven, `[DOC]` README/docs, `[INFERRED]` reasoned from code, `[UNVERIFIED]` not checked.

## 1. Architecture

| Aspect | Finding |
|---|---|
| Components | Android app (`android/`), Go API (`api/`), Nuxt web dashboard (`web/`), Postgres/Cockroach + Redis (`docker-compose.yml:2-53`), optional MongoDB, Google Cloud Tasks/Firebase/Pusher/GCS [CODE] |
| Server→phone push | **FCM data message, wake-only.** Server sends `{KEY_MESSAGE_ID}` with no body; phone then pulls content over HTTPS `GET /v1/messages/outstanding?message_id=` (`api/pkg/services/phone_notification_service.go:148-156`; `android/.../HttpSmsApiService.kt:41-46`) [CODE] |
| Alt push transport | If `Phone.FcmToken` is an `https://` URL instead of a token, server POSTs FCM-shaped JSON to that HTTPS adapter, HS256-JWT Bearer signed with phoneID as secret (`api/pkg/entities/phone.go:80-108`; `api/pkg/services/http_notification_sender.go:105-124`); used by `tests/adapter-emulator/` [CODE] |
| Polling / WS (phone) | **None for outbound.** No periodic outstanding-poll; fetch is triggered only by FCM/HTTP wake (`FirebaseMessagingService.kt:23-40,83-103`). Pusher WebSocket is server→web-dashboard only (`api/pkg/listeners/websocket_listener.go:15`) [CODE] |
| Server internal flow | Handler stores `Message{status=pending}` then dispatches CloudEvent via `EventDispatcher` → push queue (Google Cloud Tasks prod / in-process emulator queue self-host) → `POST /v1/events` consumer → listeners (`api/pkg/services/message_service.go:461-504`; `api/pkg/di/container.go:601-632`) [CODE] |
| Phone→server | Plain HTTPS REST with `x-api-key` + `X-Client-Version`, OkHttp synchronous `execute()` (`HttpSmsApiService.kt:22-26,41-63`) [CODE] |
| Message lifecycle (out) | `pending → scheduled` (notification row created, pacing applied) `→ FCM sent → sending` (phone fetches outstanding; repo atomically flips `scheduled/pending/expired→sending` in tx, `api/pkg/repositories/gorm_message_repository.go:264-283`) `→ sent` (SmsManager sent PendingIntent) `→ delivered` (delivery PendingIntent), or `failed` / `expired` [CODE] Statuses: `api/pkg/entities/message.go:27-54` [CODE] |
| Message lifecycle (in) | `SMS_RECEIVED`/`WAP_PUSH_RECEIVED` broadcast → WorkManager `ReceivedSmsWorker` → `POST /v1/messages/receive` → stored `mobile-originated/received` → webhook (`ReceivedReceiver.kt:39-62,173-227`; `message_service.go:319-363`) [CODE] |
| README sequence | Docs claim `202 Accepted` (`README.md:131`) but code returns `200` via `responseOK` (`api/pkg/handlers/handler.go:92-98`; `message_handler.go:111`) [CODE] — doc drift |

## 2. Android stack

| Item | Finding |
|---|---|
| Language / build | Kotlin `2.4.0`, AGP `9.2.1`, google-services `4.5.0` (`android/build.gradle.kts:8,13-16`); Java 8 compat (`android/app/build.gradle.kts:34-37`) [CODE] |
| SDK levels | `compileSdk=37, targetSdk=37, minSdk=28` (`android/app/build.gradle.kts:13,17-18`) [CODE] |
| UI | Jetpack Compose (BOM `2026.06.01`, Material3) hosted inside `AppCompatActivity.setContent` (`app/build.gradle.kts:47-57`; `MainActivity.kt:33,45-72`; `LoginActivity.kt:29,38`) [CODE] |
| DI | **None.** No Hilt/Koin/Dagger hits; manual `Settings` singleton + `by viewModels()` + static `HttpSmsApiService.create(context)` (`HttpSmsApiService.kt:32-38`) [CODE] |
| DB / persistence | **No Room/SQLite/DataStore.** Everything in default `SharedPreferences` via `PreferenceManager` (`Settings.kt` object, 29 calls); WorkManager's internal DB is the only durable queue [CODE] |
| Networking / JSON | OkHttp `5.4.0` hand-built requests (`app/build.gradle.kts:63`; `HttpSmsApiService.kt:26`), Klaxon `5.6` JSON (`app/build.gradle.kts:69`; `Models.kt:12,21`; `HttpSmsApiService.kt:78`) [CODE] |
| Background exec | WorkManager `2.11.2` (`app/build.gradle.kts:66`): one-time `SendSmsWorker`/`Sent/Failed/Delivered/ReceivedSmsWorker` with `NetworkType.CONNECTED`, periodic `HeartbeatWorker` 15 min (`MainActivity.kt:128-146`), FGS `StickyNotificationService:START_STICKY` + `BootReceiver` restart (`services/StickyNotificationService.kt:18-29`; `receivers/BootReceiver.kt:20-29`) [CODE] |
| Other libs | Firebase BOM `34.16.0` (messaging/analytics), Timber `5.0.1`, libphonenumber `9.0.34`, `klinkerapps:android-smsmms:5.2.6` (MMS PDU), ZXing `4.3.0` (QR pair), Sentry plugin `6.14.0` (`app/build.gradle.kts:4,59-75`) [CODE] |
| Permissions (manifest) | `READ_PHONE_STATE, READ_CALL_LOG, READ_SMS, SEND_SMS, RECEIVE_SMS, RECEIVE_MMS, INTERNET, ACCESS_NETWORK_STATE, POST_NOTIFICATIONS, FOREGROUND_SERVICE(+_REMOTE_MESSAGING), WAKE_LOCK, RECEIVE_BOOT_COMPLETED, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (=`AndroidManifest.xml:10-23`); `telephony` feature `required=false` (`:6-8`) [CODE] Runtime requests: `MainActivity.kt:94-126`, `LoginActivity.kt:129-146` [CODE] |
| Default-SMS-role | **Never requested/handled.** Zero `RoleManager`/`ROLE_SMS` hits; works as a plain app with runtime `SEND_SMS`/`RECEIVE_SMS`, registers `SMS_RECEIVED` priority 999 (`AndroidManifest.xml:72-81`) and per-SIM `SmsManager` via subscriptionId (`SmsManagerService.kt:94-121`) [CODE] Whether `SMS_RECEIVED` delivery is reliable when not default app on all OEMs: [UNVERIFIED] |
| SIM selection | SIM1/SIM2 mapped positionally to `activeSubscriptionInfoList[0]/[1]`, fallback `getDefaultSmsSubscriptionId()` (`SmsManagerService.kt:104-114`); incoming SIM from `SLOT_INDEX` extra (`ReceivedReceiver.kt:118-126`) [CODE] |
| Release build | `isMinifyEnabled=false` (`app/build.gradle.kts:30`), `allowBackup=true` (`AndroidManifest.xml:26`), hardcoded Sentry DSN (`:112`) [CODE] |

## 3. Server stack + API surface

| Item | Finding |
|---|---|
| Language/framework | Go `1.27` (`api/go.mod:3`), Fiber `v3.7.0` (`go.mod:29`), GORM `1.31.2`+Postgres driver (`go.mod:63-65`), go-redis `v9.24.1` (`:44`), Firebase Admin `3.13.0+incompatible` (`:9`), Cloud Tasks/GCS/OTel/Pusher/LemonSqueezy/Plunk (`:6-18,42`) [CODE] |
| DB topology | Postgres in `docker-compose.yml:3` (CockroachDB described for hosted in `README.md` API section); GORM `AutoMigrate` on boot — no migration files (`api/pkg/di/container.go:388-476`); optional MongoDB backend switch for contacts/heartbeats (`container.go:1032-1070`); separate `DATABASE_URL_DEDICATED` for heartbeats (`container.go:306-344`) [CODE] |
| DI/composition | Hand-rolled lazy-singleton `Container` (~1900 lines), `NewContainer` registers all routes+listeners (`container.go:130-191`); graceful shutdown 5 s (`api/main.go:54-57`) [CODE] |
| Health/swagger | `GET /health` unauthenticated (`container.go:204-206`); Swagger UI catch-all `/*` last (`:1907-1910`), spec at `api/docs/swagger.json` [CODE] |
| Auth (3 kinds) | (a) `Authorization: Bearer <Firebase ID token>` for web (`middlewares/bearer_auth_middleware.go`, `VerifyIDToken`); (b) `x-api-key: <user key>` (`middlewares/api_key_auth_middleware.go` — rejects `pk_` prefix, also accepts key in body/query); (c) `x-api-key: pk_…` phone key scoped to `PhoneNumbers/PhoneIDs` (`entities/phone_api_key.go:19-21`; `phone_api_key_auth_middleware.go`). First two middlewares are fail-open (`c.Next()` on error); routes gated by `Authenticated` → 401 envelope (`middlewares/authenticated_middlesare.go`) [CODE] |
| Routes — user API-key | `POST /v1/messages/send`, `POST /v1/messages/bulk-send`, `GET /v1/messages`, `GET /v1/messages/search` (Turnstile), `GET|DELETE /v1/messages/:messageID` (`handlers/message_handler.go:52-58`); `GET|POST /v1/bulk-messages` (`bulk_message_handler.go:49-50`); `GET /v1/message-threads[/:id]`, `PUT|DELETE /v1/message-threads/:id` (`message_thread_handler.go:44-47`); contacts CRUD+`POST /v1/contacts/upload` (`contact_handler.go:48-52`); `GET|PUT|DELETE /v1/phones`, `DELETE /v1/phones/:phoneID` (`phone_handler.go:43-45`); `GET /v1/heartbeats` (`heartbeat_handler.go:44`); `GET /v1/billing/usage[-history]` (`billing_handler.go:41-42`); webhook CRUD (`webhook_handler.go:45-48`); send-schedules CRUD (`message_send_schedule_handler.go:47-50`); `GET|PUT|DELETE /v1/users/me`, `DELETE /v1/users/:userID/api-keys`, `PUT /v1/users/:userID/notifications`, subscription endpoints (`user_handler.go:43-51`); phone-api-keys CRUD (`phone_api_key_handler.go:48-51`, under `/v1/phone-api-keys/`); discord-integrations CRUD (`discord_handler.go:62-66`) [CODE] |
| Routes — phone API-key (`pk_`) | `POST /v1/messages/:messageID/events`, `POST /v1/messages/receive`, `POST /v1/messages/calls/missed`, `GET /v1/messages/outstanding?message_id=` (`message_handler.go:62-66`); `PUT /v1/phones/fcm-token` (`phone_handler.go:50`); `POST /v1/heartbeats` (`heartbeat_handler.go:49`) [CODE] |
| Routes — system/other | `POST /v1/events` CloudEvents consumer, system-user key (`events_handler.go:42`); `POST /lemonsqueezy/event`, `POST /discord/event` (signature-verified), `POST /integration/3cx/messages` (Bearer) (`lemonsqueezy_handler.go:43-44`; `discord_handler.go:59-60,411,428`; `integration_3cx_handler.go:41-42`); `GET /v1/attachments/:userID/:messageID/:idx/:filename` **no auth** (`attachment_handler.go:34-36`) [CODE] |
| Webhooks (outbound) | Per-user URL + `phone_numbers[]` + `events[]` + optional `signing_key` (`entities/webhook.go:9-18`). Events: `message.phone.received/sent/delivered`, `message.send.failed/expired`, `phone.heartbeat.online/offline`, `message.call.missed` (`listeners/webhook_listener.go:32-42`). POST CloudEvent JSON + `X-Event-Type`; if signing key set, `Authorization: Bearer HS256-JWT(aud=url, iss=api.httpsms.com, exp+10m, nbf−10m)` (`services/webhook_service.go:261-275,328-338`) [CODE] |
| Rate limiting | (1) API: Redis Lua hourly per-user budget, fail-open, min 1000/hr, plan-based `Limit()`, cost 1 (non-GET) or `limit` param capped 200, `RATE_LIMIT_ENABLED` gate, `/v1/events` excluded (`services/rate_limit_service.go:15-64`; `middlewares/rate_limit_middleware.go:rateLimitCost,handle`) → `429 + Retry-After` [CODE]. (2) SMS pacing per phone: `MessagesPerMinute` spaces `PhoneNotification.ScheduledAt` in DB tx (`repositories/gorm_phone_notification_repository.go:106-176`) [CODE] |

## 4. Delivery reliability

| Mechanism | Finding |
|---|---|
| Server queue | Durable `Message` row first, then event enqueue with timeout=delay (`message_service.go:492-500`); Cloud Tasks `ScheduleTime=now+timeout` (`services/google_cloud_push_queue_service.go:72`), enqueue `retry.Attempts(3)` (`:42`). Self-host emulator queue = in-process `time.AfterFunc` (`services/emulator_push_queue.go:40-46`) — **lost on restart** [CODE] |
| Phone wake reliability | FCM `Priority=normal` for SMS, `TTL=MessageExpirationDuration` (default 600 s sanitized, `phone.go:64-70`); heartbeat ping is `high` priority (`phone_notification_service.go:95-100,148-156`) [CODE] |
| Retry/backoff (server) | Expired-not-sent → `MessageSendRetry` event → re-schedule notification, while `SendAttemptCount < MaxSendAttempts` (default 2 sanitized, `phone.go:72-78`; `message_service.go:811-857`). Attempt count incremented when FCM notification sent (`message_service.go:796-809`) [CODE] |
| Retry/backoff (phone) | `Sent/Failed/Delivered/Received` workers return `Result.retry()` on HTTP failure (`SentReceiver.kt:109-136`; `DeliveredReceiver.kt:82-109`; `ReceivedReceiver.kt:222-227`) — WorkManager default exponential backoff, no explicit `setBackoffCriteria` found [CODE/INFERRED]. OkHttp only `retryOnConnectionFailure(true)` (`HttpSmsApiService.kt:26`) [CODE] |
| Idempotency | **Weak.** `request_id` is client tracking string only — no unique index on `Message.RequestID` (`entities/message.go:88`), `SendMessage` always mints fresh UUID (`message_service.go:471`); duplicate POST ⇒ duplicate SMS [CODE]. Exceptions: `ScheduleExact` dedupes pending notification per message (`gorm_phone_notification_repository.go:221-244`); `HandleMessageSent` no-ops if already sent/delivered (`message_service.go:698-701`) [CODE] |
| Dedupe (events) | Listeners are mostly status-guarded but `EventDispatcher.Publish` runs subscribers in goroutines and only logs errors (`event_dispatcher_service.go:133-142`) — at-least-once queue + swallowed listener errors ⇒ possible silent drops [CODE] |
| Offline behaviour | Phone offline: FCM holds until TTL → message expires → retry up to max attempts → final `expired` (+webhook). Incoming SMS offline: WorkManager `CONNECTED` constraint defers forwarding (`ReceivedReceiver.kt:146-168`) [CODE] |
| Sent/delivery reports | Per-part `PendingIntent`s; only last multipart part carries bare `message.id`, earlier parts `id.i` are ignored by `Receiver.isValid` (`FirebaseMessagingService.kt:332-344`; `Receiver.kt:66-69`). `SENT` maps `SmsManager.RESULT_ERROR_*`→`FAILED(reason)` (`SentReceiver.kt:23-31`); delivery non-OK → `FAILED/CANNOT BE DELIVERED` (`DeliveredReceiver.kt:19-24,53-79`). Phone POSTs `{event_name:SENT/DELIVERED/FAILED,reason,timestamp}` to `/v1/messages/:id/events` (`HttpSmsApiService.kt:221-258`) [CODE]. Server accepts `DELIVERED` from sent/sending/expired/scheduled — can skip `sent` (`message_service.go:759-762`) [CODE] |
| Ordering | No phone-side FIFO: one independent `OneTimeWorkRequest` per FCM ID, tagged but not unique/chained (`FirebaseMessagingService.kt:83-103`). Server pacing spaces notifications (above); thread display order uses monotonic `OrderTimestamp` (`message.go:227-231`) [CODE] |
| Bulk/scheduled | `send_at` future schedule up to 480 h claimed in request doc (`requests/message_send_request.go:30`); bulk delay = `index × (60s/messagesPerMinute)` in `getSendDelay` (`message_service.go:552-570`) **plus** DB notification pacing — double pacing [CODE] |
| Heartbeat/liveness | Phone: periodic 15-min `HeartbeatWorker` + FCM-triggered heartbeat; server check interval 16 min (`services/heartbeat_service.go:22`), missed → `phone.heartbeat.missed` → FCM ping → `offline/online` events+webhooks [CODE] |

## 5. Security

| Aspect | Finding |
|---|---|
| API keys at rest | Plaintext columns, lookup `WHERE api_key=?`, `uniqueIndex:idx_users_api_key` (`entities/user.go:77`; `repositories/gorm_user_repository.go:169`); positive auth cached 2 h in ristretto (`:185`), negative cached 2 h (`:171`) — revoked key may live up to cache TTL [CODE/INFERRED] |
| Pairing / registration | Manual, no pairing code/challenge: create web account (Firebase) → copy user API key → app login screen (or QR-scan fills **apiKey field only**) → app proves key by `PUT /v1/phones/fcm-token` per SIM → stores key/numbers/serverURL (`LoginActivity.kt:77-93`; `ui/login/LoginViewModel.kt:125-220`) [CODE]. Android app itself uses the **user** key, not scoped `pk_` phone keys (`HttpSmsApiService.kt:23,44`) [CODE] |
| On-phone secrets | API key + E2E key + SIM numbers in plaintext `SharedPreferences` (`Settings.kt:198-213,264-277,325-332`) with `allowBackup=true` and template-only backup rules (`AndroidManifest.xml:26`; `res/xml/backup_rules.xml`) [CODE] |
| E2E encryption | `AES/CFB/NoPadding`, key=`SHA-256(passphrase)`, IV‖ciphertext Base64, flag per message; server stores ciphertext only (`Encrypter.kt:11-43`; `message.go:94`). Weaknesses: IV from `java.util.Random` not `SecureRandom` (`Encrypter.kt:33-36`), CFB has **no integrity/auth tag**, single shared passphrase [CODE] |
| TLS | Login enforces HTTPS server URL client-side (`LoginViewModel.kt:166-172`), default `https://api.httpsms.com` (`Settings.kt:300-303`); no cert pinning found. Redis `rediss://` forces TLS≥1.2 (`container.go:517-521`) [CODE] |
| Webhook/adapter auth | HS256 JWT Bearer (above); HTTP-adapter JWT signed with **phoneID as HMAC secret**, phoneID deliberately not in claims (`http_notification_sender.go:105-124`) [CODE] |
| Attachment exposure | Download route unauthenticated by design comment (`attachment_handler.go:34`); phone downloads arbitrary attachment URLs from message payload with no auth header, 1.5 MB cap (`HttpSmsApiService.kt:183-219`; `Constants.kt:23`) [CODE] |
| Other | Search gated by Cloudflare Turnstile server-side verify (`validators/turnstile_token_validator.go:46-62`); Sentry DSN hard-coded with 0.5 trace sample (`AndroidManifest.xml:112-120`); receiver registration uses `RECEIVER_EXPORTED` for sent/delivered (`Receiver.kt:18-47`) [CODE] |

## 6. Deprecated / aging APIs (grep, whole repo excl. `.git`)

| Term | Hits |
|---|---|
| `SmsManager.getDefault` | **1**: `android/.../SmsManagerService.kt:88` — only in `<API31` fallback branch under `@Suppress("DEPRECATION")` (`:83-90`) [CODE] |
| `AsyncTask` | none found [CODE] |
| `LocalBroadcastManager` | none found [CODE] |
| `JobIntentService` | none found [CODE] |
| `startActivityForResult` | none found (uses `registerForActivityResult`: `MainActivity.kt:96`, `LoginActivity.kt:77`) [CODE] |
| `onBackPressed` | none found [CODE] |
| `Handler()` (no-arg, Android) | none found in Android; raw `Thread {}` used instead: `FirebaseMessagingService.kt:66`, `MainActivity.kt:193`, `LogzTree.kt:46`. (Go `Handler()` hits are unrelated `fiber.Handler` constructors.) [CODE] |
| `kapt` | none found [CODE] |
| `SharedPreferences` | **29** in `Settings.kt` (all `PreferenceManager.getDefaultSharedPreferences(...).get/put…apply()`, e.g. `:41-43,198-213`) + 2 doc mentions in `.github/copilot-instructions.md:115,145` [CODE] |
| `Gson` | none found (Klaxon instead) [CODE] |
| `RxJava` | none found [CODE] |
| Other aging spotted | `SmsManager.getSmsManagerForSubscriptionId` `<31` branch (`SmsManagerService.kt:117`); `SubscriptionManager.from()` (`SmsManagerService.kt:35,96`; `LoginViewModel.kt:78`; `PhoneStateReceiver.kt:95`); `activeSubscriptionInfoList`/`SubscriptionInfo.number` (`LoginViewModel.kt:81-94`); `TelephonyManager.line1Number` (`LoginActivity.kt:102-118`, `@Suppress DEPRECATION`); framework `Notification.Builder` without type param (`StickyNotificationService.kt:22,62-73`); `startForeground(id,notif)` 2-arg form (`:22` despite `remoteMessaging` manifest type); positional-SIM assumptions (`SmsManagerService.kt:104-110`) [CODE] |

## 7. Maintenance health

| Signal | Value |
|---|---|
| Last release | `v1.2.1` — `2026-08-23` (GitHub API releases) [UNVERIFIED-local: tag not in shallow clone] |
| Last commit (pinned) | `2026-12-18` `636a2fc…` main HEAD, matches remote `main` [CODE/API] |
| Open items | API `open_issues_count=6` total; repo page showed Issues 1 + PRs 5 at fetch time [DOC] |
| License | AGPL-3.0 (`LICENSE`; API `spdx_id=AGPL-3.0`, 7,357 stars / 1,307 forks at fetch) [CODE/DOC] |
| Bus factor | 11 contributors, heavily skewed: `AchoArnold` 2,100 commits, `dependabot[bot]` 847, next human 30, then 28/11/6… (API contributors) ⇒ **effective bus factor 1** [CODE/API] |
| CI/tests | GitHub Actions CI; full-stack Docker integration tests with phone emulator (`tests/README.md`; `tests/adapter-emulator/`) [DOC] |

## 8. Strengths to keep / weaknesses to avoid (for a new Bun + Kotlin gateway)

| # | Keep (evidence) | Avoid (evidence) |
|---|---|---|
| S1 | Wake-only push + pull-by-ID: FCM/HTTP carries only message ID, content fetched over authenticated HTTPS (§1) — battery/privacy friendly | W1: No idempotency-key enforcement on send (§4) — require unique `(tenant, idempotency_key)` |
| S2 | Durable server state machine `pending→scheduled→sending→sent→delivered/failed/expired` with attempts+expiry+retry (§4) | W2: Plaintext secrets (DB + SharedPreferences), `Random` IV, unauthenticated CFB, public attachments (§5) |
| S3 | Scoped phone keys `pk_` + atomic outstanding-claim transition in tx (§3, §4) | W3: No local outbox — state in WorkManager `Data`/statics (`Receiver` singleton `:10-48`) is process-death fragile; persist intents in Room/DataStore |
| S4 | WorkManager `Result.retry()` uplink for sent/delivered/received events (§4) | W4: 1,900-line manual DI container, `AutoMigrate`, dual Postgres/Mongo/Cockroach quirks, in-memory queue fallback losing work (§2–4) |
| S5 | Per-phone pacing + send schedules + heartbeat liveness (§3–4) | W5: Positional dual-SIM mapping + no default-SMS-role handling (§2); `normal`-priority FCM for SMS (§4) |

## 9. DX / UX

| Aspect | Finding |
|---|---|
| Hosted setup | Install app → create account → copy API key → QR/manual login → grant SMS permissions [DOC] `README.md:14-16`; hosted docs external at `docs.httpsms.com` [UNVERIFIED content] |
| Self-host setup | **8 manual steps**: Firebase project (+disable email-enumeration bug workaround) → service-account JSON + `google-services.json` → SMTP → Cloudflare Turnstile → copy two `.env` files → `docker compose up --build` → **manual SQL `INSERT` of system user** → rebuild Android with replaced `google-services.json` (`README.md:140-260`; `api/.env.docker:1-78`) — est. 30–60 min + vendor accounts [DOC/INFERRED] |
| API docs/clients | Swagger UI + generated spec (`api/docs/swagger.json`); official Go/Node clients linked in README [DOC] |
| Dashboard | Nuxt 4 + Vuetify (`web/package.json:37,44-47`): messages, threads, contacts, bulk-messages (CSV), billing, heartbeats, phone-api-keys, settings, search pages (`web/app/pages/*/index.vue`); Pusher realtime optional (`api/.env.docker:70-74`) [CODE] |
| Errors | Uniform envelope `{status,message,data}` (`handlers/handler.go:18-98`); 401 text tells user to set `x-api-key` (`authenticated_middlesare.go`); Android inline field errors + HTTPS enforcement (`LoginViewModel.kt:142-172`) and specific toasts ("Cannot validate the API key…", "international format e.g +18005550100", `HttpSmsApiService.kt:281-285`) [CODE] |
