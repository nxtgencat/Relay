# capcom6 / android-sms-gateway pair — research notes

/repos verified 2026-12-20 via GitHub API + `git ls-remote` HEADs match clones exactly.
Legend: A=android repo root, S=server repo root. Tags: [CODE]/[DOC]/[INFERRED]/[UNVERIFIED]

| Repo | Canonical URL | Pinned SHA (HEAD) | Last release |
|---|---|---|---|
| Android | https://github.com/capcom6/android-sms-gateway | `c93fad0398c4e7b9f8008d5035904ee8a3dd5d95` (2026-12-18) | v1.80.2 (2026-12-18) [CODE] |
| Server | https://github.com/capcom6/sms-gateway → **301 to https://github.com/android-sms-gateway/server** [CODE API] | `3ac1bf4c5232768117715c5f011bcbdc2ab295bc` (2026-12-18) | v1.54.3 (2026-12-18) [CODE] |

Clones reused unmodified: `/tmp/opencode/relay-refs/capcom6-{android,server}`. Module name already migrated: `github.com/android-sms-gateway/server` S:go.mod:1.

## 1. Architecture

| Aspect | Android facts | Server facts |
|---|---|---|
| Components | Koin module graph wired in `App.onCreate`, started by `OrchestratorService`: messages, incoming, webhooks, device(keys), gateway(cloud), localserver, ping, receiver [CODE A:app/src/main/java/me/capcom/smsgateway/App.kt, modules/orchestrator/OrchestratorService.kt] | fx module graph: handlers, users, auth, push, events(pubsub+SSE), messages, devices, webhooks, settings, inbox, jwt, otp, online, cache; separate `worker` and `health` CLI modes [CODE S:cmd/sms-gateway/main.go, internal/sms-gateway/app.go] |
| Shared contract | Own DTO copies (`GatewayApi.kt`, `modules/localserver/domain/*`) over Ktor/Gson [CODE A:modules/gateway/GatewayApi.kt] | Imports shared types from `github.com/android-sms-gateway/client-go v1.19.1` [CODE S:go.mod:7] — contract drift risk between hand-copied Android DTOs and client-go [INFERRED] |
| Local mode | Phone hosts Ktor-Netty HTTP server (default `:8080`), Basic/JWT auth, no account/server needed; deviceId synthesized from model-hash+firstInstallTime if unset [CODE A:modules/localserver/WebService.kt:73-197, LocalServerService.kt:20-37] | n/a |
| Cloud/public mode | `serverUrl` default `https://api.sms-gate.app/mobile/v1` [CODE A:modules/gateway/GatewaySettings.kt:85]; device registers, public API at `https://api.sms-gate.app/3rdparty/v1/*` [DOC A:README.md:282] | Operator-hosted (author's cloud) Go server; `gateway.mode: public` → direct FCM client, anonymous registration allowed [CODE S:internal/config/module.go:73-77, modules/auth/service.go:IsPublic] |
| Private mode | Same client; custom `cloud_url` (https-enforced on import) + stored `private_token` sent as Bearer at registration [CODE A:modules/gateway/GatewaySettings.kt:49-65, GatewayApi.kt:58-62] | Self-host same binary, `mode: private` → private_token gates **new-account** creation only; existing users enroll devices via Basic or OTP code [CODE S:handlers/mobile.go:85-105, modules/auth/service.go:AuthorizeRegistration]; push relayed via upstream (below) |
| Send data-flow | Pull → Room queue → `SendMessagesWorker` → SmsManager/MMS providers [CODE A:modules/gateway/GatewayService.kt:239-322, modules/messages/MessagesService.kt] | 3rd-party POST → pick device (`GetAny`: specified, else uniform-random among Active, optional `deviceActiveWithin` filter) → DB Pending → notify → device pulls `GET /mobile/v1/message(s)` [CODE S:handlers/messages/3rdparty.go:82-148, modules/devices/service.go:81-109, modules/messages/service.go:Enqueue] |
| Receive data-flow | Telephony receivers/observers → local inbox DB + webhooks; if cloud enabled, encrypted upload queue → `POST /mobile/v1/inbox` [CODE A:modules/receiver/*, modules/gateway/inbox/InboxUploadService.kt] | Stores inbox batch idempotently; serves 3rd-party list/attachment/refresh [CODE S:inbox/repository.go:23-51, handlers/inbox/3rdparty.go] |
| Push mechanism (cloud→device) | Three triggers, all payload-light: (1) **FCM** data message (`event`+optional `data`) → `PushService` → `RegistrationWorker`/pull; (2) **SSE** `GET {serverUrl}/events` Bearer → same `EventsRouter`; (3) polling: WorkManager periodic pull (15-min min interval) + optional ping FGS event [CODE A:services/PushService.kt, modules/gateway/services/SSEForegroundService.kt, workers/PullMessagesWorker.kt:88-105] | `events.Service.Notify` publishes to pubsub → per device: if pushToken present → push service (FCM or upstream HTTP), else direct SSE write [CODE S:modules/events/service.go:processEvent] |
| Transport arbitration | `NotificationChannel.AUTO` (default): FCM active ⇒ SSE torn down to avoid double commands; no FCM token ⇒ SSE FGS started. `SSE_ONLY`: FCM registration skipped entirely [CODE A:modules/gateway/EventsReceiver.kt:140-160, services/PushService.kt:25-39,82-94] | Push-token presence decides server-side; token type `token`\|`fid` (Firebase installation IDs; legacy tokens still sent) [CODE S:modules/push/fcm/client.go:newMessage] |
| Registration flow | Start pressed → if cloud on & unregistered, dialog: Sign Up / Sign In / By Code [DOC A:README.md:296-304]; `deviceRegister`: existing valid token→PATCH, else POST `/device` (anon: private-token Bearer or no auth in public; credentials: Basic; code: `Authorization: Code …`) incl. pushToken, redacted SIMs (last-4 only), RSA public key [CODE A:modules/gateway/GatewayService.kt:117-183] | POST `/mobile/v1/device`: skip server-key check if public **or** user already authenticated; else constant-time compare private_token; new user id=upper6/password=lower-rest of one NanoID(21) [CODE S:handlers/mobile.go:85-105,173-224] |
| Lifecycle | `App.onCreate` starts Koin + `OrchestratorService.start(autostart=true)` gated by autostart pref; `BootReceiver` (BOOT_COMPLETED/MY_PACKAGE_REPLACED/…) toggled via component-enabled when autostart set; mode toggles take effect only after service restart [CODE A:App.kt, receivers/BootReceiver.kt, helpers/SettingsHelper.kt; DOC A:README.md:231] | Single binary: default=API server (30-min write timeout for SSE), `worker`=cleanup/hashing tasks, `health`=CLI checker [CODE S:cmd/sms-gateway/main.go, internal/config/module.go:44-57] |

Private-mode push relay detail: private server has no FCM credentials; its push client POSTs batched `UpstreamPushRequest` to `{gateway.upstream_url=/push}` (default `https://api.sms-gate.app/upstream/v1`), and the public server exposes that relay endpoint, rate-limited 5/min sliding-window [CODE S:internal/config/module.go:73-85, modules/push/upstream/client.go, handlers/upstream.go:Register]. So private mode still depends on the public upstream for FCM wake-ups unless device uses SSE-only/no-token path [INFERRED].

## 2. Android stack

| Item | Fact [CODE] |
|---|---|
| Language/build | Kotlin 2.0.21, KSP 2.0.21-1.0.27, AGP 8.1.2, Gradle wrapper 8.0, JDK17 to build but `sourceCompatibility 1.8`/`jvmTarget 1.8` (A:build.gradle:9-14, app/build.gradle:58-64; DOC A:README.md:175) |
| SDK levels | compileSdk 34, targetSdk 33, minSdk 23 (Android 6.0; dropped 5.x in v1.80.0) (A:app/build.gradle:13-18, CHANGELOG.md) |
| UI toolkit | Classic Views: single `AppCompatActivity` + ViewPager2/Fragments, ViewBinding, `PreferenceFragmentCompat` settings screens, LiveData; **no Compose** (no compose deps A:app/build.gradle:87-150) (A:MainActivity.kt, ui/*) |
| DI | Koin 3.4.0, module graph declared in `App.kt` (A:app/build.gradle:143, App.kt:37-58) |
| DB | Room 2.6.1 via KSP, 11 entities, schema v25, AutoMigrations + 3 manual, `allowMainThreadQueries()` (A:app/build.gradle:90,133-134; data/AppDatabase.kt:28-97) |
| Networking | Ktor client 2.3.13 (OkHttp engine) + Gson serialization for cloud; OkHttp-SSE 4.10.0 for SSE client; Ktor server (Netty) embedded for local mode; libphonenumber 9.0.22 (A:app/build.gradle:88-115,140) |
| Background execution | WorkManager 2.7.1 `CoroutineWorker`s (send, pull, registration, state-report, webhook queue, inbox upload, periodic settings/webhook sync — see §4). Foreground services declared `dataSync` (SSE, Ping, WorkManager SystemForegroundService) and `connectedDevice` (local WebService); `FOREGROUND_SERVICE`+`WAKE_LOCK` perms; WakeLock+WifiLock held by SSE/ping/local services (A:AndroidManifest.xml:36-114; outbound FGS) |
| Permissions | Manifest: SEND_SMS, RECEIVE_SMS/MMS/WAP_PUSH, READ_SMS, READ_PHONE_STATE/NUMBERS, RECEIVE_BOOT_COMPLETED, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, telephony feature required. Runtime bundle requested from HomeFragment (incl. READ_PHONE_NUMBERS ≥API33); denial still starts gateway with toast [CODE A:AndroidManifest.xml:5-22, ui/HomeFragment.kt:406-468] |
| Default-SMS role | **No role request code found** (no `RoleManager`/`ROLE_SMS` hits in app/src/main [CODE grep]); README says app "must be set as default SMS app for reliable MMS sending on most carriers" — manual user step [DOC A:README.md:258] |
| Versions of note | Firebase BoM 34.15.0 (`firebase-messaging`); coroutines pinned old **1.6.1** despite Kotlin 2.0.21; lifecycle 2.6.2; preference-ktx 1.2.0/1.2.1 duplicated deps (A:app/build.gradle:91-129) |

## 3. Server stack + API

| Item | Fact [CODE] |
|---|---|
| Stack | Go 1.26.0; Fiber **v2.52.16** (main API) **and v3.6.1** (worker/health infra) both in go.mod; uber/fx DI; GORM→MySQL 8/MariaDB (SQL dialect hardcoded `DialectMySQL`), cache/pubsub `memory://` or `redis://`; Firebase Admin v4.22; Prometheus `/metrics` (S:go.mod:3-40; internal/config/module.go:52-66,151-164; DOC S:README.md:45-47) |
| Processes | `main`: API server; `worker`: periodic tasks messages_hashing(168h)/messages_cleanup(24h,30d)/devices_cleanup(8760h)/tokens_cleanup/inbox_cleanup [DOC S:README.md:106-116, configs/config.example.yml:59-70]; `health`: one-shot checker (S:cmd/sms-gateway/main.go) |
| 3rd-party API base | `/api/3rdparty/v1` (+ singular aliases `/message`,`/device` mounted alongside plurals [CODE S:handlers/3rdparty.go:92-96]). Auth: Basic **or** JWT Bearer, user required [CODE S:handlers/3rdparty.go:84-88] |
| Messages | `POST ""` enqueue→202+Location (scope `messages:send`); `GET ""` list w/ filter/pagination/`X-Total-Count` (`messages:list`); `GET :id` (`messages:read`); `DELETE :id` cancel (`messages:cancel`); deprecated `POST inbox/export`→202 (`messages:export`) [CODE S:handlers/messages/3rdparty.go:351-360] |
| Devices | `GET ""` list (`devices:list`); `PATCH :id` state only (`devices:update`); `DELETE :id` (`devices:delete`) [CODE S:handlers/devices/3rdparty.go:142-146] |
| Settings/Inbox/Webhooks/Logs | Settings `GET/PUT/PATCH ""` (`settings:read/write`); Inbox `GET ""`, `GET /:id/attachments/:partId`, `POST /refresh` (`inbox:list/read/refresh`); Webhooks `GET/POST ""`, `DELETE /:id` (`webhooks:list/write/delete`); `GET /logs` registered (scope `logs:read`) but **always 501** "privacy" [CODE S:handlers/{settings,inbox,webhooks,logs}/*.go] |
| Auth endpoints | `POST /auth/token` (`tokens:manage`, Basic or JWT-with-manage) →201 pair; `POST /auth/token/refresh` (exact `tokens:refresh`); `DELETE /auth/token/{jti}` (`tokens:manage`) [CODE S:handlers/thirdparty/auth.go:38-47] |
| Mobile API base | `/api/mobile/v1`, device Bearer token (`deviceauth`); registration trio unauthenticated-by-device: `POST /device`, `GET /user/code` (Basic), then `GET/PATCH /device`, `PATCH /user/password`; `GET/PATCH /message(s)`; `GET /webhooks`; `GET /settings`; `GET /events` (SSE); `POST /inbox` [CODE S:handlers/mobile.go:82-132] |
| Root/misc | `/health[/live\|/ready\|/startup]`, `/metrics`, `/.well-known/api-catalog`, `/api/docs/*` only if `http.openapi.enabled` (mobile API excluded from schema), `/upstream/v1/push` only in public mode [DOC S:README.md:143-147; CODE S:handlers/root.go, upstream.go] |
| JWT scopes (19 + wildcard) | `messages:send,list,read,export,cancel`, `devices:list,update,delete`, `inbox:list,read,refresh`, `logs:read`, `settings:read,write`, `tokens:manage`, `tokens:refresh`, `webhooks:list,write,delete`, plus `all:any` [DOC S:README.md:126; CODE S:handlers/middlewares/permissions/permissions.go:ScopeAll] |
| Scope enforcement | Per-route `permissions.RequireScope(...)` middleware →403 `scope required: …`; Basic auth sets scopes=`[all:any]` (superuser); JWT sets claims scopes; refresh endpoint requires exact single scope [CODE S:handlers/middlewares/userauth/userauth.go:NewBasic, jwtauth/jwtauth.go, permissions/permissions.go:HasScope] |
| Device registration | See §1; OTP: 6-digit default, TTL 60s (`otp.length/ttl`, min length 6), code issued to authenticated user for enrolling another device [CODE S:configs/config.example.yml:51-55; handlers/mobile.go:getUserCode] |
| Webhooks (server role) | Server only stores CRUD rows + notifies devices; **delivery is executed by the Android device** directly to the URL [CODE S:handlers/webhooks/{3rdparty,mobile}.go; A:modules/gateway/workers/WebhooksUpdateWorker.kt]. Signing/retries: Android-side, §4/§5 |
| Health payload (server) | `GET /health*` + `/3rdparty/v1/health`(readiness alias): `{status,version,releaseId,checks{name:{description,observedUnit,observedValue,status}}}` 200 or 503-on-fail; providers: system (goroutines>100 / alloc>128MiB ⇒ warn, liveness), db ping (readiness) [CODE S:handlers/health.go:72-104, pkg/health/*, modules/db/health.go] |
| Health payload (android local) | `GET /health` (unauthenticated, outside auth block): same shape `{status,version,releaseId,checks}`; checks `messages:failed` (last hour), `connection:*`, `battery:*`; FAIL→500, WARN/PASS→200 [CODE A:modules/localserver/WebService.kt:136-146, domain/HealthResponse.kt, modules/health/HealthService.kt] |

## 4. Delivery reliability

| Concern | Server [CODE] | Android [CODE] |
|---|---|---|
| Queueing | DB-backed `messages` rows state=Pending/Cancelling; pending fetch batch cap **100** (S:modules/messages/repository.go:14,96-110) | Room-persistent pending queue; `SendMessagesWorker` unique-work (REPLACE/KEEP by priority/schedule) (A:modules/messages/MessagesService.kt:96-140) |
| Idempotency/dedupe | Unique index `(ext_id, device_id)` → duplicate client ID surfaces 409 `ErrMessageAlreadyExists`; server generates ID if absent; duplicate phone numbers in one request rejected (S:modules/messages/models.go:37-38, service.go:prepareMessage, repository.go:Insert) | `SQLiteConstraintException`→`ConflictException`→409 locally (A:MessagesService.kt:103-110, routes/MessagesRoutes.kt post); cloud pull skips already-known IDs, nudging state-report instead (A:GatewayService.kt:280-284) |
| Backpressure | Cached per-device limiter (ticker refresh): oldest-pending-age, max pending count, all-failed streak in window → 503 `ErrQueueLimitExceeded`; each check skipped when configured ≤0 (defaults 0 ⇒ disabled) (S:modules/messages/limiter.go, config.go:IsEmpty) | Rate limit (count/period), send-interval jitter range, working-hours window — all bypassed once for expedited priority (A:modules/messages/MessagesSettings.kt, MessagesService.kt:338-445) |
| Retries/backoff (push) | Push cache debounce ≥5s drain ticker; per-event retry counter max **3**, permanent FCM `unregistered` ⇒ token blacklist 15min; cache-key collapses duplicate (tokenType,token,eventType) (S:modules/push/service.go, consts.go, types.go:key) | Push loss self-heals: periodic pull 15min + SSE reconnect (5s→30s→60s steps, 60s read-timeout vs 15s keepalive) + coalesced pulls ≤1/5s on events (A:helpers/SSEManager.kt:22-27,182-212; workers/PullMessagesWorker.kt) |
| Retries/backoff (workers) | — | WorkManager: pull/registration/settings/webhook-sync EXPONENTIAL from `MIN_BACKOFF`; send LINEAR expedited; state-report bounded by `runAttemptCount<RETRY_COUNT` then failure; inbox-upload LINEAR unique APPEND_OR_REPLACE (A:modules/gateway/workers/*.kt, gateway/inbox/InboxUploadWorker.kt) |
| SMS send itself | n/a | Single attempt: provider exception ⇒ recipient Failed `Can't send message: …`, **no SMS retry**; re-check state under mutex before dispatch prevents double-send when REPLACE worker races in-flight send (#476) (A:MessagesService.kt:446-490) |
| Delivery/sent reports | `PATCH /mobile/v1/message` updates state+recipients+state-history (`OnConflict DoNothing`), Pending reported by device rewritten to Processed, then async hashing enqueued (S:handlers/messages/mobile.go:93-117, modules/messages/service.go:UpdateState) | Sent/Delivered PendingIntents; delivered PDU parsed (3gpp status&0x7F / 3gpp2 fields; intermediate SC-retry states ignored); malformed reports logged+ignored (A:MessagesService.kt:180-330); state diff → `SendStateWorker` PATCH (A:modules/gateway/EventsReceiver.kt) |
| Offline | Pending rows retained (cleanup deletes only non-Pending/Cancelling >30d default); enqueue works regardless of device online (S:modules/messages/repository.go:Cleanup; worker tasks DOC S:README.md:112-113) | Local mode fully offline-capable; cloud pull/state workers queue in Room/WorkManager and retry when network returns (constraints CONNECTED) (A:workers/PullMessagesWorker.kt:88-96) |
| Ordering | Pending order `schedule_at ASC, priority DESC, id ASC(FIFO)\|DESC(LIFO)` (S:repository.go:52-55) | Local `getPending(processingOrder)` default LIFO, setting mirrored to server pull param (A:MessagesSettings.kt:processingOrder, GatewayService.kt:242-246) |
| Scheduling/TTL/cancel | `scheduleAt`,`validUntil`/`ttl`; cancel = Pending→Cancelling + notify (409 if not pending) (S:service.go:prepareMessage,CancelMessage) | Worker delayed to `scheduleAt`/work-hours; expired `validUntil`⇒Failed "TTL expired"; cloud Cancelling resolved locally (found+pending→cancel; absent→report Cancelled; already-sent→stay silent) (A:MessagesService.kt:96-140,460-466; GatewayService.kt:404-440) |
| Inbox dedupe | Unique `(ext_id,device_id)` + `OnConflict DoNothing` batch insert (S:inbox/repository.go:24-51) | Room `OnConflictStrategy.IGNORE` insert into upload queue (A:gateway/inbox/InboxUploadDao.kt:10) |
| Webhooks delivery | n/a (device-executed) | Persistent Room queue ordered by `next_attempt`; success=2xx; retry delay `5s·2^(n-1)` up to `retryCount` (default **15**); stuck-"processing" recovery after 5min; 7-day cleanup; deprecated direct `SendWebhookWorker` still present (A:modules/webhooks/{db/WebhookQueueRepository.kt,workers/WebhookQueueProcessorWorker.kt,workers/SendWebhookWorker.kt:50-53}) |

## 5. Security

| Topic | Fact |
|---|---|
| JWT design (both sides, mirrored) | HS256; server secret from config/env (empty ⇒ JWT service disabled ⇒ token endpoints 501, Basic still works); access TTL default 15m, refresh 720h (S:configs/config.example.yml:46-50; jwt/disabled.go). Android local: per-device random 48-char secret generated on first use, access TTL default 24h cap 365d, refresh = 7×access capped (A:modules/localserver/{LocalServerSettings.kt:33-51,auth/JwtService.kt}) [CODE] |
| Rotation/revocation | Server: jti rows in DB (`tokens` table, parent_jti chain); refresh is single-use — row-locked rotate, replay ⇒ `ErrTokenReplay`, revoke by jti cascades access+child refresh (S:jwt/repository.go,service.go). Android local replicates: `rotateRefreshToken` with AlreadyRevoked⇒replay exception, `revokeWithChildren` (A:auth/JwtService.kt, data/dao/TokensDao.kt) [CODE] |
| Scope enforcement asymmetry | Server Basic ⇒ `all:any` superuser. Android local Basic principal bypasses `requireScope` (except exact-match refresh) ⇒ local Basic creds are full-access (A:auth/ScopeAuthorization.kt:15-19) [CODE]. Android local scope enum lacks `messages:list`, `devices:update/delete` present server-side (A:auth/AuthScopes.kt) [CODE] |
| Token/secret storage (Android) | **Plaintext SharedPreferences** (`PreferencesStorage` over default prefs): cloud registration (device token **and account password**), local username/password, JWT secret, webhook signing key, private token (A:modules/settings/{Module.kt,PreferencesStorage.kt}, gateway/GatewaySettings.kt:31-49, localserver/LocalServerSettings.kt, webhooks/WebhooksSettings.kt) [CODE]. No EncryptedSharedPreferences [CODE grep] |
| Passwords (server) | bcrypt (`DefaultCost`) hashes; login results briefly cached keyed by SHA256(username‖password) (S:users/passwords.go, users/cache.go) [CODE] |
| E2E encryption | Optional per-message `isEncrypted`: hybrid **RSA-OAEP-SHA256 (MGF1-SHA1 forced by AndroidKeyStore limits) + AES-256-GCM**, keys RSA-2048 in AndroidKeyStore only, fingerprint=SHA256(SPKI), rotation worker; public key uploaded at registration; legacy passphrase providers (AES-CBC/PBKDF2WithHmacSHA1) still decryptable (A:modules/encryption/providers/*.kt, modules/device/keys/{KeyStore,Fingerprint}.kt, workers/KeyRotationWorker.kt) [CODE]. Server stores envelope opaquely; for unencrypted processed messages a hashing worker replaces content with SHA-256 and truncates phone hashes to 16 hex chars (S:modules/messages/repository.go:HashProcessed) [CODE] |
| Webhook signing | HMAC-SHA256 hex over `body+timestamp` (headers `X-Signature`/`X-Timestamp`), key=`WebhooksSettings.signingKey` auto-generated **8-char NanoID** (~47 bits) — weak-ish secret [CODE A:modules/webhooks/plugins/PayloadSingingPlugin.kt, WebhooksSettings.kt:18-27]. Note: no replay-window enforcement possible device-side; verifier-side policy [UNVERIFIED] |
| Pairing/registration secrets | Private token compared constant-time (S:modules/auth/service.go). OTP code 6-digit/60s for "by code" enrollment (S:configs/config.example.yml:52-54). New-account credentials are server-generated random NanoID-derived (S:handlers/mobile.go:189-195) [CODE] |
| TLS | Android release: cleartext denied except `127.0.0.1`, but trust anchors include **user CAs + bundled `@raw/ca`** even in release (A:res/xml/network_security_config.xml) [CODE]; `insecure` buildType allows all cleartext (A:app/build.gradle:45-50). Cloud URL import enforces https:// (A:GatewaySettings.kt:90-95). Server config exposes no TLS listener settings (plain HTTP behind proxy config) [INFERRED S:configs/config.example.yml:22-30]. Local server is plain HTTP on LAN ⇒ Basic creds sniffable on local net [INFERRED A:WebService.kt embeddedServer] |
| Secrets in app/binary | No `google-services.json` in clone (gitignored; CI injects from secret) and signing passwords via env only [DOC A:README.md:177-187]. FCM service-account JSON is server-side env (`FCM__CREDENTIALS_JSON`, public mode only) [CODE S:configs/config.example.yml:31-32]. Upstream relay endpoint `/upstream/v1/push` has **no auth middleware in code** (rate-limit only) [CODE S:handlers/upstream.go:Register] — abuse/whatever-trust question, §9/Q |

## 6. Deprecated/aging APIs (grep both repos, `.git` excluded)

| Term | Android [CODE] | Server [CODE] |
|---|---|---|
| `SmsManager.getDefault` | **2 hits**: `helpers/SmsManagerHelper.kt:31,40` — both `@Suppress("DEPRECATION")`, only on pre-API-31 branch (S+ uses `getSystemService(SmsManager).createForSubscriptionId`) | none |
| `AsyncTask` | none | none |
| `LocalBroadcastManager` | none (own `EventBus` instead) | none |
| `JobIntentService` | none (WorkManager used) | none |
| `startActivityForResult` | none (ActivityResultContracts used) | none |
| `onBackPressed` | none | none |
| no-arg `Handler()` | none (only false-positive substring `getDefaultUncaughtExceptionHandler()` App.kt:67) | none (false positive `newHTTPHandler()` internal/sms-gateway/modules/metrics/handler.go:18) |
| `kapt` | none (KSP used, app/build.gradle:4,134) | none |
| `SharedPreferences` | **6 files**: modules/settings/{PreferencesStorage.kt:3,8, Module.kt:23}, helpers/SettingsHelper.kt:12, ui/settings/{MessagesSettingsFragment.kt:4,74, DeviceSettingsFragment.kt:6,106, CloudServerSettingsFragment.kt:4,179} | none |
| `Gson` | **29 hits / 15 main files**: data/{Converters.kt, entities/Message.kt}, extensions/GsonBuilder.kt, modules/gateway/GatewayApi.kt, modules/gateway/events/MessageCancelledEvent.kt, modules/gateway/inbox/{InboxUploadService,InboxUploadWorker}.kt, modules/logs/LogsService.kt, modules/messages/MessagesRepository.kt, modules/mms/MmsAttachmentStorage.kt, modules/receiver/{ReceiverSettings.kt, events/MessagesExportRequestedEvent.kt}, modules/settings/ValueSerializer.kt, modules/webhooks/workers/{SendWebhookWorker,WebhookQueueProcessorWorker}.kt (+6 test files) | none |
| `RxJava` | none | none |

Other aging spotted [CODE]: Android — `targetSdk 33`/`compileSdk 34`+Java 8 target under AGP 8.1.2; coroutines 1.6.1 pinned; `WifiManager.WIFI_MODE_FULL_HIGH_PERF` WifiLocks (3 FGS files); `stopForeground(true)` old form in Ping/WebService (SSE guards new API); `SmsMessage.createFromPdu(pdu)` single-arg fallback (MessagesService.kt:229); `allowMainThreadQueries()` (AppDatabase.kt:94); deprecated `PreferenceManager.getDefaultSharedPreferences` (Module.kt:23); bundled Swagger-UI assets dated 2021 (app/src/main/assets/api/swagger-ui.css); deprecated `SendWebhookWorker` "remove after 2026-11-30" still shipped. Server — dual Fiber v2+v3; swaggo-generated `openapi/docs.go` ("DO NOT EDIT"); singular-alias routes with overdue removal TODOs (2025-07-11, 2025-12-31) still mounted (handlers/3rdparty.go:92-96); deprecated JWT `ttl` config key (remove after 2027-03-01, internal/config/config.go:110); `POST /messages/inbox/export` deprecated in favor of `/inbox/refresh` but still live (handlers/messages/3rdparty.go:292).

## 7. Maintenance

| Repo | Last release/commit | License | Contributors/bus factor |
|---|---|---|---|
| Android | v1.80.2 2026-12-18; HEAD c93fad0 2026-12-18 "reconnect after silently dead SSE stream" [CODE] | Apache-2.0 (LICENSE file + API) [CODE] | capcom6 447 commits, 3 others ×1 each ⇒ bus factor **1** [CODE GitHub API contributors] |
| Server | v1.54.3 2026-12-18; HEAD 3ac1bf4 2026-12-18 "[push] scope send timeout to individual messages" [CODE] | Apache-2.0 [CODE] | capcom6 597, dependabot 28, eiabea 2 ⇒ bus factor **1** [CODE GitHub API] |

Both repos highly active at pin date (daily-ish cadence in Dec 2026 changelogs [DOC A:CHANGELOG.md]) but single-author in practice.

## 8. Strengths to keep / weaknesses to avoid (for Bun+Kotlin gateway)

Keep:
1. **Pull-is-truth, push-is-wakeup**: messages fetched over authenticated HTTPS pull; FCM/SSE carry only event types, so lost/duplicated pushes self-heal via periodic pull + reconnect pull (A:GatewayService.kt:getNewMessages, PullMessagesWorker coalescing; S:modules/events/service.go) [CODE].
2. **Dual-transport arbitration with double-delivery guard**: AUTO tears SSE down when FCM active, SSE_ONLY mode for FCM-less/private deployments; single-stream-token guard in SSEManager (A:EventsReceiver.kt:140-160, helpers/SSEManager.kt:56-64) [CODE].
3. **Scoped JWT pairs with rotation/replay/revocation, mirrored local+cloud** incl. exact-scope refresh endpoint and DB-backed jti state (S:jwt/*, A:auth/JwtService.kt) [CODE].
4. **Idempotent queues both sides**: unique `(ext_id,device)` 409 semantics, inbox OnConflict-ignore, push-cache key collapse, webhook persistent retry queue with diagnostics UI (S:modules/messages/{models,repository}.go; A:modules/webhooks/*) [CODE].
5. **Privacy posture**: optional E2E hybrid encryption with Keystore-held keys + server-side hashing/retention cleanup of processed messages; cloud logs hard-501 (A:modules/encryption/*; S:handlers/logs/3rdparty.go, worker hashing task) [CODE].
6. **Health symmetry**: same `{status,version,releaseId,checks}` shape phone-side and server-side (local `/health` reachable without cloud) (A:domain/HealthResponse.kt; S:handlers/health.go) [CODE].

Avoid:
1. **Plaintext secrets at rest on Android** (SharedPreferences incl. account password, JWT secret, 8-char webhook signing key) and user-CA trust in release builds; local server speaks plain HTTP on the LAN (A:PreferencesStorage.kt, network_security_config.xml, WebService.kt) [CODE].
2. **Private mode still phones home**: FCM delivery for self-hosted servers is relayed through the vendor's public upstream endpoint, and that relay endpoint shows no auth in code (S:handlers/upstream.go, modules/push/upstream/client.go) [CODE].
3. **Aging platform**: targetSdk 33, Java 8 target, coroutines 1.6.1, Gson+reflection DTOs everywhere, SharedPreferences-as-database, LiveData/Views UI (A:app/build.gradle) [CODE]; server dual Fiber v2/v3 + swaggo-generated docs (S:go.mod) [CODE].
4. **No default-SMS-role handling**: MMS reliability depends on user manually setting default SMS app (A:README.md:258; no RoleManager code) [DOC/CODE].
5. **Silent state-update failures**: mobile PATCH swallows per-message errors (incl. not-found) and still returns 204, so device↔server state divergence is invisible to the device (S:handlers/messages/mobile.go:99-117) [CODE].
6. **Scope-surface divergence local vs cloud** (`messages:list`, `devices:update/delete` absent locally) invites client bugs assuming parity (A:auth/AuthScopes.kt vs S:README.md:126) [CODE].
7. **Single-maintainer bus factor** in both repos (§7) [CODE].

## 9. DX/UX

| Aspect | Fact |
|---|---|
| Local setup burden | Lowest: toggle Local Server → Start Service → shown LAN/public IP + Basic creds (auto-generated password), `curl :8080/message`, Swagger at `/docs`; no account [DOC A:README.md:221-262] |
| Cloud setup burden | Toggle Cloud → Start → first-run dialog (Sign Up anonymous / Sign In / By Code from second device); credentials then displayed for API use; unregister only clears device-side registration (server record persists, stale pushes ignored) [DOC A:README.md:264-311; CODE A:services/PushService.kt:45-56] |
| Private/self-host story | Server: copy `configs/config.example.yml`, set `gateway.mode: private`+`private_token`, docker/compose (backend+worker+MariaDB) or Helm; every env var documented in `.env.example` (S:README.md:55-104, deployments/docker-compose/docker-compose.yml) [DOC/CODE]. Android side: point `cloud_url` at self-host + supply private_token in settings import [CODE A:GatewaySettings.kt]. Hidden burden: upstream relay dependency (§1) not obvious from quickstart [INFERRED] |
| Build-from-source burden (Android) | JDK17+SDK34, own `google-services.json`, own keystore + signing env vars; four buildTypes (release/insecure/debug/debugInsecure) differing by cleartext policy [DOC A:README.md:171-210] |
| Docs | External docs site (docs.sms-gate.app) heavily linked; in-app Swagger assets bundled; server OpenAPI UI opt-in and excludes mobile API (S:README.md:147) [CODE/DOC]. Server README API table itself warns `GET /logs` ⇒ 501 [DOC S:README.md:145] |
| Errors | Android local: uniform `{message}` bodies, IAE/BadRequest→400, NotFound→404, else 500 (A:WebService.kt:114-126) [CODE]; server: typed fiber errors mapped per-controller (400/401/403/404/409/503 taxonomy documented in swagger comments, e.g. queue-limit 503) (S:handlers/messages/3rdparty.go:314-349) [CODE]. Permission denial at runtime: toast + gateway still starts degraded (A:ui/HomeFragment.kt:444-468) [CODE] |
| Operability UX | In-app logs viewer + webhook-queue diagnostics screens; local `/logs` endpoint vs cloud 501-by-design; Prometheus `/metrics`, Grafana dashboards + Helm chart shipped (A:ui/settings/WebhookQueue*Fragment.kt; S:deployments/{grafana,prometheus,helm-chart}) [CODE] |

## Open questions

1. Is `/upstream/v1/push` authenticated anywhere (network policy/reverse proxy) or truly open to anyone who knows a device FID/token? No auth in handler code [UNVERIFIED].
2. Multi-replica SSE: connections are in-process memory maps while events fan out via pubsub — does every replica attempt SSE send (and fail on other replicas), making Redis pubsub + sticky routing required? [UNVERIFIED S:modules/sse/service.go]
3. Device auth token generation/length/storage on server (hashed? indexed plaintext for `GetByToken` cache) — not traced (S:modules/devices/service.go:GetByToken).
4. Random `GetAny` device selection ignores load/queue depth — intentional? Any affinity by `deviceActiveWithin=0` default? (S:modules/devices/service.go:81-109)
5. Android local `deviceId` derivation (model+install-time hashes) collision/portability across reinstalls/backups — backup allowed (`allowBackup=true`) vs `server_token→PASSWORD` migration residue (SettingsHelper.kt:38-47) [CODE].
6. Does the bundled `@raw/ca` in release network config correspond to a private-server CA pinning feature undocumented in README? (A:res/xml/network_security_config.xml)
7. FID migration completeness: server still accepts legacy registration tokens (`staticcheck` comment S:modules/push/fcm/client.go); Android `PUSH_TOKEN_TYPE_FID="fid"` — private-upstream relay handling of `fid` vs `token` at the public endpoint [UNVERIFIED].
