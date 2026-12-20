# DekuSMS-Android — research notes (Relay blueprint)

- Canonical: https://github.com/dekusms/DekuSMS-Android [DOC GitHub API `html_url`, default branch `master`]
- Pinned SHA: `20345f4e50d817497e2aa2ffa58a21eb6dbab279` (2026-10-26, merge PR #566, v0.79.0) — local clone remote matches, SHA = GitHub API HEAD [CODE]
- Clone reused, unmodified: `/tmp/opencode/relay-refs/dekusms/repo`
- Companion repos exist by org/JitPack reference only (not researched): `dekusms/Deku-Cloud-BE-REST` (Python REST, last push 2023-10-24), `Deku-Cloud-Docker-Builds`, `Deku-Websocket-server`, `DekuSMS-Website`; core engines as JitPack deps `com.github.smswithoutborders:lib_smsmms_android:d315c816eb`, `lib_signal_double_ratchet_java:ad727a57b3` (`app/build.gradle:152-153`), `org.fossify:android-smsmms:c3e678befd` (`gradle/libs.versions.toml:56,64`) [CODE/DOC]

## 1. Architecture

| Aspect | Finding |
|---|---|
| Shape | Single module `:app` only (`settings.gradle:10`); `MainActivity` is a Compose shell delegating the actual SMS/MMS inbox/composer to external `lib_smsmms_android` (`NavHostControllerInstance`, `app/src/main/java/com/afkanerd/deku/MainActivity.kt:98-212`) [CODE] |
| Planes | (a) local SMS/MMS via lib, (b) inbound forwarding `Forwarder/`, (c) outbound cloud→phone gateway `RemoteListeners/RMQ/` [CODE] |
| Outbound flow | AMQP consume → `SMSRequest{text,to,sid,id}` → lib `SmsManager.sendSms(bundle=sid/consumerTag/deliveryTag)` → sent-broadcast → `basicAck`/`basicReject(requeue)` (`RMQ/RMQConnectionWorker.kt:303-325,255-301`) [CODE] |
| Inbound flow | lib sent/received broadcast `SMS_SENT_BROADCAST_INTENT_LIB` → decrypt-if-accepted → overwrite stored body → `GatewayServerViewModel.route()` → per-server `RouterWorkManager` → HTTP-POST/SMTP/FTPS (`DefaultSMS/receivers/SmsMmsNotificationReceiver.kt:35-75`, `Forwarder/data/RouterWorkManager.kt:26-86`) [CODE] |
| Push model | No FCM/Firebase/polling-HTTP found (grep `firebase\|fcm\|gcm` = none); long-lived AMQP TCP kept by foreground `dataSync` service + WorkManager restart observers (`RemoteListenerConnectionService.kt:190-208`, START_STICKY) [CODE] |
| Offline | Broker-durable queues hold gateway jobs; forwarding persists as WorkManager unique work until CONNECTED (`Forwarder/ui/viewModels/GatewayServerViewModel.kt:83-86`) [CODE/INFERRED] |

## 2. Android stack

| Item | Finding |
|---|---|
| Language/versions | Kotlin primary (55 `.kt` vs 3 `.java`, latter FTP model/Images/tests); `compileSdk/targetSdk 37`, `minSdk 24`, Java 11, split APKs arm64-v8a/armeabi-v7a/x86_64 (`app/build.gradle:22,50-51`; `version.properties` = 0.79.0/tag 93) [CODE] |
| UI | Jetpack Compose + Material3 (BOM 2025.09.01), Navigation-Compose type-safe routes (`screens.kt`), Coil 3, Accompanist-permissions; `AppCompatActivity` host + legacy Preference settings screen coexisting (`gradle/libs.versions.toml:14,37,66`) [CODE] |
| DI | None — no Hilt/Dagger/Koin; manual `@Synchronized` singleton `Datastore.getDatastore()` (`Datastore.kt:130-137`), `by viewModels()`, `object` handlers, Context threaded everywhere [CODE] |
| DB | Room 2.8.4 via KSP (+ duplicate `annotationProcessor`, `app/build.gradle:187,330`), DB v31 auto-migrations 9→31; this DB holds only `GatewayServer/RemoteListeners/RemoteListenersQueues`; conversations DB belongs to lib (`interogation via getDatabase()`) [CODE] |
| Networking | Fuel 2.3.1 (forwarding, `Forwarder/data/Network.kt`), RabbitMQ `amqp-client 5.26.0`, commons-net FTPS, android-mail SMTP; kotlinx-serialization **and** Gson both carried [CODE] |
| Background | WorkManager 2.10.5: `RMQWorkManager` (blocking `Worker` — opens connection, returns success, socket lives on callbacks) and `RouterWorkManager` (`CoroutineWorker`); FGS `RemoteListenerConnectionService` (manifest `foregroundServiceType=dataSync`); ad-hoc `CoroutineScope(Dispatchers.Default)` fire-and-forget throughout [CODE] |
| Permissions (requested) | Runtime: `SEND_SMS`, `READ_SMS` (const misnamed `requiredReceiveSMSPermission`), `READ_PHONE_STATE`, `POST_NOTIFICATIONS` via Accompanist + `ActivityResultContracts.RequestPermission` (`RemoteListeners/ui/RMQMain.kt:86-90`, `components/Permissions.kt`) [CODE] |
| Permissions (manifest) | This repo's manifest declares only INTERNET/WIFI/NETWORK/WIFI-state etc. (`AndroidManifest.xml:9-16`) — SMS/phone permissions must merge from lib AAR [UNVERIFIED in-repo] |

### Default-SMS-app role (in depth)

| Topic | Finding |
|---|---|
| Request | Q+: `RoleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)` + `Telephony.Sms.Intents.EXTRA_PACKAGE_NAME`; pre-Q: `ACTION_CHANGE_DEFAULT` (`RemoteListeners/ui/RMQMain.kt:341-353`) [CODE] |
| Launch | Via lib `getSetDefaultBehaviour(context){}` activity-result launcher (`RMQMain.kt:75,122,257`); lib impl not in repo [UNVERIFIED] |
| Gating | Activation checks runtime `READ_SMS`+`SEND_SMS` grants, not role-held (`RMQMain.kt:285-289`); `MainActivity.startServices()` likewise checks `READ_SMS` (`MainActivity.kt:274-276`). Modal: “make default **or** grant the necessary permissions” (`RemoteListenerSMSPermissionsModal.kt`) [CODE] |
| Providers in this manifest | None of `SMS_DELIVER` receiver / headless-SMS service / compose-activity / MMS-receiver declared here. Only `MainActivity`: `SEND/SENDTO`+`DATA_SMS_RECEIVED` for sms/smsto/mms/mmsto schemes, and a dual Activity+Service `RESPOND_VIA_MESSAGE` entry (`AndroidManifest.xml:30-97`). Role-provider components must come from lib manifest merge [UNVERIFIED] |
| What's gained | `isDefault()` (lib) fed to lib UI (`MainActivity.kt:82,97,166`); by platform default grants provider write + exclusive SMS delivery — general Android behaviour, not evidenced in this repo [INFERRED] |
| E2EE caveat | README: both peers must use DekuSMS **as default** for E2EE data-SMS handshakes to be seen (`README.md:40-42`) [DOC] |

### MMS / RCS

| Topic | Finding |
|---|---|
| MMS | Via lib + Fossify `android-smsmms`; this repo has direct `Telephony.Mms`/`content://mms/{id}/addr`, `content://mms/part` cursor/insert code for lib-DB sync (`DefaultSMS/extensions/context/SmsMmsNativesControls.kt:51-543`) [CODE] |
| RCS | No RCS classes/APIs (grep `Rcs\|RCS` = none) [CODE] |
| Image-over-SMS | `Images/Images/ImageViewActivity.java` excluded from build (`app/build.gradle:88`) — dead path [CODE] |

## 3. Server / API surface (client side only; no server code in repo)

| Surface | Protocol / auth |
|---|---|
| Gateway inbound | AMQP 0-9-1 topic exchange (durable), queue `durable=true,exclusive=false,autoDelete=false`, bound `binding1Name`(SIM1)/`binding2Name`(SIM2), `basicQos(1)`, manual ack (`RMQ/RMQConnectionHandler.kt:61-68,114-147`) [CODE] |
| Gateway payload | JSON `{"sid","id","to","text"}` (`SMSRequest`, `RMQConnectionWorker.kt:56`; `README.md:96-107`) [CODE/DOC] |
| Gateway status callback | README promises `{"type":"SMS_TYPE_STATUS","status":sent\|delivered\|failed,"sid"}` (`README.md:108-113`) but no `basicPublish` exists in repo (grep = none) — only broker ack/reject [CODE — doc/code mismatch] |
| Forwarding HTTP | `POST RouterItem{thread_id,address,dialing_code,date,date_sent,read,status,type,body,text,sub_id,url?,tag?}` to user URL, **no auth header** (`RouterWorkManager.kt:65-77`, `Network.kt:89-110`) [CODE] |
| Forwarding SMTP/FTPS | SMTP auth+STARTTLS `Transport.send(user,pass)`; FTPS `TLS`+`execPROT("P")` (`RouterHandler.kt:25-78`) [CODE] |
| AMQP auth | `factory.username/password/virtualHost/host/port` from Room row; `amqps` radio in UI is **disabled** and factory never calls `useSslProtocol()` — port default 5672 plaintext (`RMQAdd.kt:83,254`, `RMQConnectionWorker.kt:95-105`) [CODE] |

## 4. Delivery reliability

| Concern | Finding |
|---|---|
| Queueing | Broker-durable queue (gateway) / WorkManager unique work (forwarding) [CODE] |
| Retries: RMQ connect | `Timeout/UnknownHost → Result.retry()`, linear backoff MIN (`RMQWorkManager.kt:30-34`, `RemoteListenersHandler.kt:125-129`); `factory.isAutomaticRecoveryEnabled=false`, service observers restart closed connections [CODE] |
| Retries: forwarding | HTTP 5xx/exception → retry; else failure — **2xx falls into failure** (`RouterWorkManager.kt:74-77`). SMTP `MailConnectException` branch discards `Result.retry()` then returns failure (`:50-54`). FTP: any exception → failure [CODE flaws] |
| Idempotency/dedupe | Gateway: none — `sid` carried in bundle but never deduped; worse, `sid.toLong()` is passed as `subscriptionId` (`RMQConnectionWorker.kt:319`). Forwarding: unique-work `KEEP` name `conversationId:URL:protocol` suppresses duplicate enqueue (`GatewayServerViewModel.kt:124-131`) [CODE] |
| Sent reports | `SMS_SENT` broadcast → RESULT_OK `basicAck`, else `basicReject(requeue=true)` (`RMQConnectionWorker.kt:277-287`); registered `RECEIVER_EXPORTED` (`:295-300`) — spoofable [CODE] |
| Delivery reports | No delivered-report handling in repo (activity declares `SMS_DELIVERED_BROADCAST_INTENT` only); local `STATUS_FAILED` → notify + strip encryption mode (`SmsMmsNotificationReceiver.kt:42-50`) [CODE] |
| Ordering | Prefetch=1, one channel per SIM×queue, “only 1 connection at a time…bottleneck” UI note (`RMQMain.kt:209`); channel# = `getCarrierId(mncString.toInt())` collision-prone (`RemoteListenersHandler.kt:51-59`) [CODE] |
| Offline | Forwarding waits for CONNECTED constraint (+ optional battery-not-low, `GatewayServerViewModel.kt:83-86`); gateway relies on broker retention [CODE] |

## 5. Security / encryption

| Topic | Finding |
|---|---|
| E2EE protocol | Delegate lib `EncryptionController{sendRequest,receiveRequest,encrypt,decrypt}` per phone-number address; modes `REQUEST_NONE/RECEIVED/ACCEPTED` gate encryption in `SecureConversationViewModel.sendSms` (ciphertext sent by SMS, plaintext body then written back to lib DB, `:39-68`) [CODE] |
| Protocol claims | README: Double-Ratchet/PFS, DH handshake, 32-byte SK (~50B SMS) → RK, ≥50B plaintext headers “not encrypted (yet)”, both-Alice race acknowledged (`README.md:44-56`) [DOC]. Wire crypto (X25519/AES/HMAC) lives in external lib — not in this repo [UNVERIFIED] |
| Pairing/trust | User taps Request/Agree in modal (`SecureConversationModal.kt:101-179`); identity = phone number; **no fingerprint/safety-number/QR verification UI** in repo [CODE] |
| Key lifecycle | New `TYPE_REQUEST` → `removeEncryptionRatchetStates+removeEncryptionModeStates`; failed send → mode states removed (`SmsMmsNotificationReceiver.kt:47-49,128-129`). README admits peer key-deletion undetectable (`README.md:52`) [CODE/DOC] |
| At rest | Room DB SQLCipher 4.12.0, password via lib `getDatabasePassword(keystoreAlias)` (`Datastore.kt:126,140-151`); `allowBackup=false`, `fullBackupContent=false` (`AndroidManifest.xml:19-21`). RMQ/SMTP/FTP passwords are columns inside that DB [CODE]; lib conversations-DB key management [UNVERIFIED] |
| In transit | SMS plaintext unless E2EE accepted. AMQP effectively plaintext (amqps disabled, above). HTTP forwarding: bare IPs forced to `http://` (`RouterWorkManager.kt:67-69`) contradicting `network_security_config.xml` `cleartextTrafficPermitted=false` [CODE inconsistency] |
| Hardcoded secret | DEBUG-only prefill `staging.smswithoutborders.com / sherlock / asshole` (`RMQAdd.kt:86-92`) [CODE] |
| Optional privacy | Forwarded address can be unsalted SHA-256 hex (`Forwarder/extensions/Strings.kt:6-10`, `RouterItem.kt:27`) — deterministic, phone-number dictionary-reversible [INFERRED] |
| Exported receiver | Sent-broadcast `RECEIVER_EXPORTED` lets any app forge ack/reject → duplicate sends via requeue [CODE/INFERRED] |

## 6. Deprecated / aging APIs (grep over `app/src` + gradle)

| Term | Result |
|---|---|
| `SmsManager.getDefault` | 1 hit: `Images/Images/ImageViewActivity.java:248` — in build-excluded tree (`app/build.gradle:88`), guarded by SDK check; live path uses lib `SmsManager` wrapper [CODE] |
| `AsyncTask` | none [CODE] |
| `LocalBroadcastManager` | none [CODE] |
| `JobIntentService` | none [CODE] |
| `startActivityForResult` | none (ActivityResultContracts used) [CODE] |
| `onBackPressed` | Legacy override `Images/ImageViewActivity.java:326` (excluded); modern `OnBackPressedCallback` `AboutActivity.kt:41` + Compose `BackHandler` elsewhere [CODE] |
| `Handler()` no-arg | none (`DefaultExceptionHandler()` false positive, `RMQConnectionWorker.kt:100`) [CODE] |
| `kapt` | none — KSP [CODE] |
| `SharedPreferences` | none literal; `androidx.preference` dep + stray `PreferenceManager` import (`RMQMain.kt:59`); DataStore-Preferences used (`GatewayClientsSettingsManager.kt:14`) [CODE] |
| `Gson` | Present 2.13.2: `SmsMmsNotificationReceiver.kt:150`, `SecureConversationComposable.kt:29`, `SmsMmsNativesControls.kt:136,341`; dual JSON stack with kotlinx-serialization [CODE] |
| `RxJava` | 0 source imports; unused deps `work-rxjava2`, `runtime-rxjava2`, `datastore-rxjava2/3`, `rxbinding` (`app/build.gradle:167,230,270,298-301`) [CODE] |
| Other aging | `legacy-support-v4` + Volley/Java-WebSocket deps with no main-source use; duplicate room compiler (annotationProcessor+KSP); root `kotlin_version 2.0.0` vs catalog `2.3.0`; stale compose `1.3.1-beta02` ext block (`app/build.gradle:73-80`); `Thread.sleep` in workers; `org.junit.Assert` in prod (`RMQConnectionWorker.kt:268-269`); `printStackTrace` everywhere; two overlapping SMS libs pinned by short JitPack SHAs [CODE] |

## 7. Maintenance

| Item | Finding |
|---|---|
| Last release/commit | 0.79.0, 2026-10-26 (HEAD `20345f4…`); cadence 0.75 Jul → 0.79 Oct 2026 [DOC API/CODE] |
| License | GPL-3.0 (`LICENSE`, API `spdx_id`) [DOC] |
| Bus factor | `git shortlog`: sherlock/Wisdom Nji/sherlockwisdom aliases ≈989/~1025 commits (one person, `sherlockwisdom`); next contributors ≤5 commits each. **Bus factor 1** [CODE] |
| Distribution | F-Droid + Play badges, reproducible split APKs w/ SHA-256 (`README.md`, releases) [DOC] |

## 8. Strengths to keep / weaknesses to avoid (for Bun + Kotlin gateway)

| Keep (evidence) | Avoid (evidence) |
|---|---|
| Pull-based gateway: phone consumes broker queue, no inbound port/NAT problem; durable queue + prefetch=1 + manual ack **after** sent-result bounds in-flight SMS (`RMQConnectionHandler.kt:61-68,125-135`) | **Requiring default-SMS role**: Deku itself gates activation on runtime grants, offering default as shortcut (`RMQMain.kt:285`, modal) — hijacking the user's messenger harms onboarding/retention and breaks if revoked. Treat default as optional fidelity boost, not a gateway prerequisite; E2EE-over-data-SMS is the only feature that truly needs both-default (`README.md:40`) |
| Provider-agnostic endpoints: user's own RMQ/HTTP/SMTP/FTPS (`README.md:25,85-94`) — mirror as per-device server config on Bun side | Opaque core: SMS+MMS+E2EE hidden in short-SHA JitPack AARs (`app/build.gradle:152-153`), provider components unverifiable in-repo |
| Forwarding: CONNECTED-constrained WorkManager + unique-work KEEP dedupe + opt hash-address/low-battery pause (`GatewayServerViewModel.kt:83-131`) | Broken status loop: README status-callback absent in code; `sid`→`subscriptionId` bug; HTTP-2xx-as-failure; no idempotency key/dedupe store on sends |
| FGS + WorkManager double supervision with live counts in notification (`RemoteListenerConnectionService.kt:52-132,214-273`) | Plaintext AMQP (amqps disabled), DEBUG hardcoded creds, exported receiver, unsalted address hashing |

## 9. DX / UX

| Topic | Finding |
|---|---|
| Build docs | README steps stale: clone URL typo `Deku-SMS-Android.git`, `cp release.properties.example` (file absent), `git submodule` with 0-byte `.gitmodules` (`README.md:115-121`) [DOC/CODE] |
| User setup | Self-host everything (own RabbitMQ/URL), “technical functionalities not user friendly…as customizable as possible” (`README.md:23-25`); in-app permission cards/modal, queue setup screens [DOC/CODE] |
| Errors | Toast + `printStackTrace` + Logcat predominate; FGS notification shows started/failed/waiting counts (`RemoteListenerConnectionService.kt:228-237`) [CODE] |
| Docs | No `docs/` prose (screenshots only); release notes minimal (“font scaling”); wiki via GitHub [CODE] |
