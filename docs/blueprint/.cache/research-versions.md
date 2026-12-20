# Relay SMS-gateway — version/feature verification (Dec 2026)

Observed: 2026-12-20. Sources: primary official only (developer.android.com, kotlinlang.org, gradle.org, bun.sh + oven-sh/bun releases, support.google.com for Play policy, f-droid.org, Maven Central metadata where noted).

## Headline version table

| Item | Latest stable (Dec 2026) |
|---|---|
| Android Gradle Plugin (AGP) | 9.5.3 (9.5 line; preview 9.6.0-rc01 / 9.7.0-alpha01, not stable) |
| Gradle (for AGP 9.5) | minimum 9.6.0; latest Gradle release 9.9.4 (2026-12-10) |
| JDK (for AGP 9.5) | 17 (min and default) |
| Kotlin | 2.5.0 (2026-12-02) |
| Compose compiler | bundled with Kotlin since 2.0; plugin `org.jetbrains.kotlin.plugin.compose`, version = Kotlin version |
| compileSdk recommendation | 37 |
| targetSdk recommendation | 37 if tested; Play floor from 2026-08-31 is 36 |
| minSdk recommendation | 24 |
| Bun | 1.5.0 (2026-12-18) |
| AndroidX Core | 1.20.0 |
| Activity / Activity-Compose | 1.13.1 |
| Compose BOM | 2026.12.00 |
| Compose UI/Foundation/Runtime/Animation/Material | 1.13.1 |
| Compose Material3 | 1.5.0 |
| Room | 2.8.5 (see also Room3 3.0.3 note in §5) |
| DataStore | 1.3.0 |
| WorkManager | 2.12.0 |
| Navigation | 2.10.2 |
| Lifecycle | 2.11.1 |

## 1. AGP + Gradle + JDK

| Claim | Source | Tag |
|---|---|---|
| AGP current release 9.5.3; preview 9.6.0-rc01, 9.7.0-alpha01 | https://developer.android.com/reference/tools/gradle-api (search result, "Current Release 9.5.3", last updated 2026-12-17) | [DOC] |
| AGP 9.5 requires Gradle ≥9.6.0, JDK 17 (min=default), SDK Build Tools 36.0.0; max API supported = 37 | https://developer.android.com/build/releases/agp-9-5-0-release-notes | [DOC] |
| AGP 9.5.x → minimum Gradle 9.6.0 (table: 9.5→9.6.0, 9.4→9.6.0, 9.3→9.5.0) | https://developer.android.com/build/releases/about-agp | [DOC] |
| Latest Gradle = 9.9.4, released 2026-12-10, "Latest · Supported" | https://gradle.org/releases/ (search result) | [DOC] |
| AGP API-level minimums: API 37.0→AGP 9.1.1, 37.1→9.3.1, 37.2→9.4.0; API 36→8.9.1 | https://developer.android.com/build/releases/about-agp | [DOC] |

Pin AGP 9.5.3 + Gradle ≥9.6.0 (9.9.4 is the current supported Gradle); do not use 9.6/9.7 previews for a stable blueprint.

## 2. Kotlin + Compose compiler

| Claim | Source | Tag |
|---|---|---|
| Latest stable Kotlin 2.5.0, released 2026-12-02; 2.4 line latest 2.4.21 | https://kotlinlang.org/docs/releases.html | [DOC] |
| Compose compiler merged into Kotlin repo since 2.0.0; ships simultaneously, always compatible with same Kotlin version | https://kotlinlang.org/docs/compose-compiler-migration-guide.html (search result, modified 2026-08-12) | [DOC] |
| Apply plugin id `org.jetbrains.kotlin.plugin.compose` with `version.ref = kotlin` per Compose module | https://kotlinlang.org/docs/compose-compiler-migration-guide.html | [DOC] |
| With AGP 9.0.0+ you no longer need `org.jetbrains.kotlin.android` (AGP has built-in Kotlin support) — note in migration guide | https://kotlinlang.org/docs/compose-compiler-migration-guide.html | [DOC] |
| Old `composeOptions.kotlinCompilerExtensionVersion` is pre-2.0 only; do not use | https://kotlinlang.org/docs/whatsnew20.html (search result) | [DOC] |

## 3. Android API levels + targetSdk behavior (FGS/SMS-relevant only)

| Claim | Source | Tag |
|---|---|---|
| Android 16 = API 36, released (get-started/migration pages live) | https://developer.android.com/about/versions/16 ; API number https://developer.android.com/about/versions/16/behavior-changes-16 | [DOC] |
| Android 17 = API 37, released/stable in Dec 2026: OTA/download available for Pixel 6…10a, flash tool `17.0.0` | https://developer.android.com/about/versions/17/get ; https://developer.android.com/about/versions/17/behavior-changes-17 ("targeting Android 17 (API level 37)") | [DOC] |
| API 37.1 / 37.2 exist as later platform versions (AGP minimum table, §1) | https://developer.android.com/build/releases/about-agp | [DOC] |
| Android 18 is Beta 2 (not stable) in Dec 2026 — do not target yet | https://developer.android.com/about/versions/18 | [DOC] |
| Play floor: from 2026-08-31 new apps/updates must target API 36+ (Wear/Auto 35+, TV/XR 34+); extension to 2026-11-01 was available | https://developer.android.com/google/play/requirements/target-sdk | [DOC] |
| Android 14+: FGS must declare service type in manifest + type-specific `FOREGROUND_SERVICE_<TYPE>` permission (+ base `FOREGROUND_SERVICE`) | https://developer.android.com/develop/background-work/services/fgs/service-types ; https://developer.android.com/develop/background-work/services/fgs/changes | [DOC] |
| Android 15 (target 35+): `dataSync` + new `mediaProcessing` capped at 6h per 24h (shared across all services of that type; foregrounding app resets); `onTimeout()` then must `stopSelf()` within seconds or crash/ANR | https://developer.android.com/about/versions/15/behavior-changes-15#datasync-timeout | [DOC] |
| Android 15: `BOOT_COMPLETED` receivers may NOT launch `dataSync`, `camera`, `mediaPlayback`, `mediaProjection`, `phoneCall`, `microphone` FGS (throws `ForegroundServiceStartNotAllowedException`) | https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed | [DOC] |
| Android 15: `SYSTEM_ALERT_WINDOW` bg-FGS-start exemption narrowed — needs visible overlay window too | https://developer.android.com/about/versions/15/behavior-changes-15#fgs-sysalert | [DOC] |
| Android 16 (all apps on 16, any target): background jobs started from an FGS must obey job quotas (JobScheduler/WorkManager/DownloadManager) | https://developer.android.com/develop/background-work/services/fgs/changes | [DOC] |
| Android 17 (target 37): new `ACCESS_LOCAL_NETWORK` runtime permission is mandatory to talk to LAN devices (in 16 it was opt-in) — directly relevant to a LAN gateway client | https://developer.android.com/about/versions/17/behavior-changes-17 (Local network permission) | [DOC] |
| Android 17 (target 37): standard-SMS OTPs withheld from `SMS_RECEIVED_ACTION`/provider queries for 3h for most apps; default-SMS + companion apps exempt — do not build OTP extraction on this path | https://developer.android.com/about/versions/17/behavior-changes-17 (OTP protection) | [DOC] |
| `SCHEDULE_EXACT_ALARM` no longer pre-granted to most newly installed apps targeting Android 13+ (Android 14 "denied by default"); user must grant via settings intent | https://developer.android.com/about/versions/14/changes/schedule-exact-alarms (search result) | [DOC] |
| `POST_NOTIFICATIONS` is the Android 13 runtime notification permission (Android 13 overview: "notification permission") | https://developer.android.com/about/versions (Android 13 entry) | [DOC] (overview-level only) |
| Photo picker changes at 36/37 | not fetched in this pass | [UNVERIFIED] tried: not in fetched 16/17 behavior pages excerpts used here |

Recommendation: `compileSdk 37`, `targetSdk 37` after testing the §3/§8 changes (esp. LAN permission + OTP delay), otherwise `targetSdk 36` (Play floor), `minSdk 24` (AndroidX default min §5; Android 15 blocks installing target <24).

## 4. FGS types at latest targetSdk + gateway fit

Types (manifest `android:foregroundServiceType` → permission → `startForeground()` constant): `camera`, `connectedDevice`, `dataSync`, `health`, `location`, `mediaPlayback`, `mediaProcessing`, `mediaProjection`, `microphone`, `phoneCall`, `remoteMessaging`, `shortService`, `specialUse`, `systemExempted`. Source for all rows: https://developer.android.com/develop/background-work/services/fgs/service-types [DOC]

| Type | Eligibility / prerequisites | Timeout / boot restriction | Gateway fit |
|---|---|---|---|
| `connectedDevice` | ≥1 of declared `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE`/`CHANGE_WIFI_MULTICAST_STATE`/`NFC`/`TRANSMIT_IR`, or granted `BLUETOOTH_CONNECT/ADVERTISE/SCAN`/`UWB_RANGING`, or USB permission flow. Description: interactions with external devices needing BT/NFC/IR/USB/network connection. Note says use `mediaProjection`/`remoteMessaging` instead for projection/remote-messaging ops | none listed | Possible only if framed as a network-connected external-device link + declare e.g. `CHANGE_NETWORK_STATE`; semantics are peripheral-device oriented — Play review risk |
| `remoteMessaging` | none. Description: "Transfer text messages from one device to another. Assists continuity of messaging when switching devices" | none listed; not in Android-15 BOOT_COMPLETED ban list | Closest semantic fit for SMS relaying; continuity framing may not match a persistent gateway — reviewer judgment |
| `dataSync` | none. Upload/download/backup/fetch/local processing/device↔cloud transfer | **6h/24h cap (target 35+), BOOT_COMPLETED launch banned (target 15+)** | ❌ Cannot be the persistent connection — timer exhaustion throws on restart |
| `mediaProcessing` | none; transcoding-type work | 6h/24h cap | ❌ wrong purpose + capped |
| `specialUse` | none at runtime; must declare `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="…"/>` in the service; use cases **reviewed in Play Console** | none listed; not in BOOT_COMPLETED ban list | ✅ Best fit for a persistent device-connection/SMS gateway that no built-in type describes — budget for Play justification review |
| `systemExempted` | system apps / device-owner / profiler-owner / ROLE_EMERGENCY / device-admin / exact-alarm holders / VPN apps, else `ForegroundServiceTypeNotAllowedException` | — | ❌ not available to a normal app |
| `shortService` | ~3 min, no sticky, cannot start other FGS | hard timeout | ❌ |
| `camera`/`microphone`/`location`/`health` | while-in-use runtime permissions; cannot start from background/BOOT_COMPLETED (with narrow exemptions) | — | ❌ unless actually using those sensors |
| `mediaPlayback`/`mediaProjection`/`phoneCall` | media/call purposes; BOOT_COMPLETED launch banned at target 15+ | — | ❌ |

Also: target 34+ apps must declare FGS types in Play Console (Policy → App content) — https://developer.android.com/develop/background-work/services/fgs/service-types (Play enforcement section) [DOC]. Background-start restrictions/exemptions (Android 12+) still apply regardless of type: https://developer.android.com/develop/background-work/services/fgs/changes [DOC].

Verdict: use `specialUse` (+ subtype property + Play declaration) for the persistent gateway service, or `remoteMessaging` if Play accepts the messaging-continuity framing. Never `dataSync` for persistence. Still implement `onTimeout` defensively if any capped type is used alongside.

## 5. Libraries (latest stable, Dec 2026)

Source for AndroidX rows unless noted: https://developer.android.com/jetpack/androidx/versions (table last updated 2026-12-18) [DOC]

| Library | Stable | Source |
|---|---|---|
| Core (`androidx.core:core`) | 1.20.0 (2026-12-16) | https://developer.android.com/jetpack/androidx/releases/core |
| Activity / Activity-Compose | 1.13.1 | versions table above |
| Compose BOM | 2026.12.00 | https://developer.android.com/develop/ui/compose/bom (search result: "Always use the latest Compose BOM version: 2026.12.00") |
| Compose ui/foundation/runtime/animation/material | 1.13.1 | https://developer.android.com/jetpack/androidx/versions |
| Compose material3 | 1.5.0 | https://developer.android.com/jetpack/androidx/versions |
| Room (`androidx.room`) | 2.8.5 (2026-09-09) | https://developer.android.com/jetpack/androidx/releases/room |
| Room3 (`androidx.room3`, separate group) | 3.0.3 — newer major line; pick one line deliberately, do not mix | https://developer.android.com/jetpack/androidx/versions |
| DataStore | 1.3.0 (2026-10-21) | https://developer.android.com/jetpack/androidx/releases/datastore |
| WorkManager | 2.12.0 | https://developer.android.com/jetpack/androidx/versions |
| Navigation (incl. navigation-compose) | 2.10.2 | https://developer.android.com/jetpack/androidx/versions |
| Lifecycle | 2.11.1 | https://developer.android.com/jetpack/androidx/versions |
| OkHttp | 5.5.1 (Maven `latest`/`release`, lastUpdated 2026-10-22) | https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/maven-metadata.xml |
| kotlinx-serialization-json | 1.13.0 (2026-11-11) | https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-serialization-json/maven-metadata.xml |
| kotlinx-coroutines | 1.11.0 stable (1.12.0-rc01 is RC only) | https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/maven-metadata.xml |

OkHttp/Ktor: no official Android guidance steering away from OkHttp was found in fetched developer.android.com pages; OkHttp 5.5.1 is actively released. Any "prefer Ktor on Android" claim: [UNVERIFIED] — tried site:developer.android.com searches in this pass, no deprecation/recommendation page surfaced. Either client is defensible; do not cite Google as endorsing Ktor over OkHttp.

AndroidX default `minSdk` is 24 (versions page, "Minimum SDK Version") [DOC] — supports the §3 minSdk recommendation.

## 6. SmsManager modern API

Source: https://developer.android.com/reference/android/telephony/SmsManager [DOC]

| Claim | Tag |
|---|---|
| `SmsManager.getDefault()` **deprecated in API 31** → use `Context.getSystemService(SmsManager::class)` | [DOC] |
| `getSmsManagerForSubscriptionId(int)` **deprecated in API 31** → use system-service instance `.createForSubscriptionId(subId)`; new name also listed as `createForSubscriptionId(int)` | [DOC] |
| Stale javadoc text still says "Get this object by calling `getDefault()`" in class summary — the method-level deprecation (use system service) wins | [DOC] |
| `sendTextMessage(dest, scAddress, text, sentIntent, deliveryIntent)` and API-30 overload adding `long messageId`; both require `SEND_SMS` + `FEATURE_TELEPHONY_MESSAGING` | [DOC] |
| `sendMultipartTextMessage(dest, scAddress, ArrayList<String> parts, ArrayList<PendingIntent> sentIntents, ArrayList<PendingIntent> deliveryIntents)` (+ API-30 `List<>`+`messageId` overload); divide first via `divideMessage()` | [DOC] |
| Non-default app: system auto-writes sent SMS to SMS Provider; default SMS app must write its own sent messages to the provider | [DOC] |
| Multi-SIM: pick subscription via `SubscriptionManager` (`getActiveSubscriptionInfoList()`, default SMS subscription id) then per-subscription SmsManager; wrong/default manager can fail with `noDefault`/generic failure on multi-SIM | [DOC] |
| PendingIntent mutability must be explicit since API 31 (target): https://developer.android.com/google/play/requirements/target-sdk ("Pending intent mutability: You must specify…") and https://developer.android.com/reference/android/app/PendingIntent ("Starting with S, required to explicitly specify…; `FLAG_MUTABLE` only when functionality relies on modifying the underlying intent, e.g. inline reply") | [DOC] |
| ⇒ SMS sent/delivery PendingIntents: use `FLAG_IMMUTABLE` (system only fills result code/extras, never rewrites the intent) | [DOC] (inference from mutability rule above) |
| `sendTextMessageWithoutPersisting()` exists but is carrier/internal-grade (`MODIFY_PHONE_STATE`/carrier privileges/default-IMS) — not for a normal gateway app | [DOC] |

## 7. Default SMS app role (`ROLE_SMS`)

| Claim | Source | Tag |
|---|---|---|
| `RoleManager.ROLE_SMS` = `"android.app.role.SMS"` (API 29+); request via `createRequestRoleIntent(ROLE_SMS)` after `isRoleAvailable()` | https://developer.android.com/reference/android/app/role/RoleManager | [DOC] |
| Qualifying components (AndroidX `RoleManagerCompat.ROLE_SMS` doc): activity `SENDTO`+`DEFAULT`+`smsto`; service `RESPOND_VIA_MESSAGE` with `permission=SEND_RESPOND_VIA_MESSAGE`; receiver `BROADCAST_SMS` permission + `Telephony.SMS_DELIVER`; receiver `BROADCAST_WAP_PUSH` permission + `Telephony.WAP_PUSH_DELIVER` + mime `application/vnd.wap.mms-message` | https://developer.android.com/reference/androidx/core/role/RoleManagerCompat (search result) | [DOC] |
| Fuller Telephony doc adds schemes `sms:`, `smsto:`, `mms:`, `mmsto:` on both the SENDTO activity and RESPOND_VIA_MESSAGE service — declare all four to be safe | https://developer.android.com/reference/android/provider/Telephony (search result, "Creating an SMS app") | [DOC] |
| Old `Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT` is "no longer supported since Q" — use RoleManager | https://developer.android.com/reference/android/provider/Telephony.Sms.Intents | [DOC] |
| Only the default SMS app receives `SMS_DELIVER`/`WAP_PUSH_DELIVER` and may write the SMS Provider; receivers must declare `BROADCAST_SMS`/`BROADCAST_WAP_PUSH` | https://developer.android.com/reference/android/provider/Telephony.Sms.Intents | [DOC] |
| Without the role: `SMS_RECEIVED_ACTION` (`android.provider.Telephony.SMS_RECEIVED`) goes to all `RECEIVE_SMS` holders, is non-abortable, and those apps "are not expected to write the message or notify the user"; needs `RECEIVE_SMS` | https://developer.android.com/reference/android/provider/Telephony.Sms.Intents ; https://developer.android.com/reference/android/provider/Telephony | [DOC] |
| Android 17 OTP delay (§3) further limits what non-default apps can read, and when | https://developer.android.com/about/versions/17/behavior-changes-17 | [DOC] |

## 8. NotificationListenerService + inline reply

| Claim | Source | Tag |
|---|---|---|
| Declare with `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` + intent-filter action `android.service.notification.NotificationListenerService`; wait for `onListenerConnected()` | https://developer.android.com/reference/android/service/notification/NotificationListenerService (search result) | [DOC] |
| Android 15 (all apps, any targetSdk): untrusted NotificationListenerServices cannot read unredacted content of notifications where an OTP is detected; trusted apps (e.g. companion-device-manager associations) exempt | https://developer.android.com/about/versions/15/behavior-changes-all (OTP Redaction) | [DOC] |
| Android 15 screenshare: notification content hidden during sharing; `setPublicVersion()` content shown instead if set, otherwise fully redacted | https://developer.android.com/about/versions/15/behavior-changes-all | [DOC] |
| New permission `RECEIVE_SENSITIVE_NOTIFICATIONS` (added 36.1, protection `signature\|preinstalled\|knownSigner\|role`): NLS apps without it can't view certain sensitive notification content; also gates SMS-OTP query/broadcast for SMS-permission holders | https://developer.android.com/reference/android/Manifest.permission (search result) | [DOC] |
| Term/mechanism `custom_sensitive` (sender-side custom redaction list) | searched site:developer.android.com in this pass; no definition surfaced in fetched excerpts | [UNVERIFIED] |
| Inline reply: the reply `PendingIntent` must be created with `FLAG_MUTABLE` (system fills in RemoteInput results); official create-notification sample does exactly this | https://developer.android.com/develop/ui/compose/notifications/create-notification (search result) and https://developer.android.com/reference/android/app/PendingIntent | [DOC] |
| `MessagingStyle` conversation requirements (sender/person/messages wiring) beyond the mutable-PendingIntent point | not fetched in this pass | [UNVERIFIED] tried: only the create-notification search excerpt above |

## 9. Play policy (SMS/Call Log + FGS)

| Claim | Source | Tag |
|---|---|---|
| SMS permission group (`READ_SMS`, `SEND_SMS`, `WRITE_SMS`, `RECEIVE_SMS`, `RECEIVE_WAP_PUSH`, `RECEIVE_MMS`) must be actively registered as default SMS or Assistant handler; must become default *before* prompting for the permissions, and stop using them immediately on losing default status | https://support.google.com/googleplay/android-developer/answer/10208820 ; summary https://support.google.com/googleplay/android-developer/answer/16558241 | [DOC] |
| Declaration form in Play Console required; unnamed/unjustified use can lead to removal | https://support.google.com/googleplay/android-developer/answer/10208820 ; https://support.google.com/googleplay/android-developer/answer/9214102 | [DOC] |
| Exceptions exist for e.g. connected-device companion apps and cross-device sync/transfer (subject to review/approval, core-functionality documentation) — a gateway must fit an exception or be the default handler | https://support.google.com/googleplay/android-developer/answer/10208820 (Exceptions table) | [DOC] |
| ⚠️ "Remote control of user phone or other devices" is listed as an invalid use case — gateway framing/copy must avoid presenting as bare remote control; core purpose must be prominent in listing | https://support.google.com/googleplay/android-developer/answer/10208820 (Invalid use cases) | [DOC] |
| FGS (target 34+): declare each type in Play Console App content; `specialUse` subtype property is reviewer-checked | https://developer.android.com/develop/background-work/services/fgs/service-types | [DOC] |
| Full current FGS policy article (answer/13392821) not fetched this pass | — | [UNVERIFIED] tried: cited only via service-types page link |

## 10. F-Droid / Obtainium

| Claim | Source | Tag |
|---|---|---|
| Reproducible builds are **not** a requirement for F-Droid inclusion, but are best practice and hard to retrofit later (signing constraint) — plan for it from day one if targeting F-Droid | https://f-droid.org/docs/Submitting_to_F-Droid_Quick_Start_Guide ; https://f-droid.org/en/docs/Inclusion_How-To (search results: "Reproducible Builds are not a requirement… best practice") | [DOC] |
| F-Droid builds verify the app "contains only free software" and builds from source | https://f-droid.org/en/docs/Building_Applications (search result) | [DOC] |
| Obtainium update-source specifics | not fetched from an official Obtainium/F-Droid source in this pass | [UNVERIFIED] tried: none this pass — treat as "any free APK/releases URL can update-track; verify separately" |

## 11. Bun version

| Claim | Source | Tag |
|---|---|---|
| Latest stable Bun = **1.5.0**, released 2026-12-18 ("Latest" on releases page); previous 1.4.5 (2026-11-19) | https://github.com/oven-sh/bun/releases | [DOC] |
| Bun blog: 1.5 series current; `bun upgrade` installs latest stable | https://bun.sh/blog/bun-v1.5.md (search result) | [DOC] |

## 12. Bun APIs — status check

| Area | Current state | Source | Tag |
|---|---|---|---|
| `Bun.serve` routes | `routes` object (static/`:param`/per-method/wildcard) requires Bun ≥1.2.3; `fetch` is fallback; `server.reload()` hot-swaps `fetch`/`error`/`routes`/`websocket` | https://bun.sh/docs/runtime/http/server.md | [DOC] |
| `Bun.serve` HTTP/2, HTTP/3 | `http2: true`, `http3: true` (+`tls`, alt-svc) — both labelled **experimental**; WS upgrade is HTTP/1.1-only, no h2 server push/trailers | https://bun.sh/docs/runtime/http/server.md | [DOC] |
| Native WebSocket pub/sub | `ws.subscribe(topic)`, `ws.publish(topic,msg)` (excludes self), `server.publish(topic,msg)` (all subscribers, compress-by-default), `server.subscriberCount(topic)`; perMessageDeflate configurable | https://bun.sh/docs/runtime/http/websockets.md ; https://bun.sh/docs/runtime/http/server.md | [DOC] |
| WS changed API | `Bun.serve<MyData>({...})` type-param pattern **removed** → use `websocket: { data: {} as MyData }` | https://bun.sh/docs/runtime/http/websockets.md (Info box) | [DOC] |
| `bun:sqlite` | `new Database(path, {readonly,create,strict,safeIntegers})`, sync API, prepared statements/transactions; WAL via `db.run("PRAGMA journal_mode = WAL;")` (docs recommend WAL + `synchronous=NORMAL`); macOS system-SQLite keeps `-wal`/`-shm` after close (use `fileControl(SQLITE_FCNTL_PERSIST_WAL,0)` + checkpoint-truncate to clean up) | https://bun.sh/docs/runtime/sqlite.md | [DOC] |
| `Bun.password` | `await Bun.password.hash(pw, {algorithm})` / `.verify(pw,hash)`; default **argon2id** (PHC format), also `argon2i`/`argon2d`, `bcrypt` (MCF `$2b$`, cost 4–31, >72-byte inputs pre-hashed with SHA-512); `hashSync`/`verifySync` exist | https://bun.sh/docs/runtime/hashing.md | [DOC] |
| `Bun.password` scrypt | not documented on the hashing page fetched (argon2 family + bcrypt only) | https://bun.sh/docs/runtime/hashing.md | [DOC] (absence on page) — scrypt support itself [UNVERIFIED] |
| `Bun.hash` / file hashing | `Bun.hash` = non-cryptographic Wyhash-64 (+`.crc32/.adler32/.cityHash*/.xxHash*/.murmur*/.rapidhash`); cryptographic hashing is `Bun.CryptoHasher` (sha256/sha512/blake2/sha3… `.update().digest(enc)`, optional HMAC key) and node:crypto; `Bun.file()` is the file/Blob entry point used throughout (TLS keys, embedded assets) | https://bun.sh/docs/runtime/hashing.md ; https://bun.sh/docs/compiler/executables.md | [DOC] |
| `bun build --compile` | stable single-binary compile (`bun build ./cli.ts --compile --outfile mycli`); cross-compile `--target=` ∈ `bun-linux-x64`, `bun-linux-arm64`, `bun-windows-x64`, `bun-windows-arm64`, `bun-darwin-x64`, `bun-darwin-arm64`, `bun-linux-x64-musl`, `bun-linux-arm64-musl` (+ accepted `-baseline`/`-modern` suffixes resolving to same x64 binary, and `bun-linux-x64-baseline-musl` in the TS type union); `.env`/`bunfig.toml` autoload on by default in compiled exes, tsconfig/package.json off | https://bun.sh/docs/compiler/executables.md | [DOC] |
| `bun compile` (AOT) / `--trim` | experimental — do not base the blueprint on them | https://bun.sh/docs/compiler/executables.md (Warnings) | [DOC] |
| `bun test` | built-in Jest-compatible runner (TS/JSX, hooks, snapshots, DOM); 5s default per-test timeout; `--check` type-checks in 1.4.3+ | https://bun.sh/docs/test (search result) ; https://bun.sh/blog/bun-v1.4.3.md | [DOC] |
| Env | `Bun.env` ≡ `process.env` ≡ `import.meta.env`; auto-loads `.env`, `.env.<NODE_ENV>`, `.env.local`…; `--env-file`/`--no-env-file`; Bun Shell `$` for cross-platform scripts | https://bun.sh/docs/runtime/environment-variables.md ; https://bun.sh/docs/runtime/shell (search result) | [DOC] |
| Built-in TLS | BoringSSL; `Bun.serve({tls:{key,cert}})` — key/cert are file **contents** (string/Buffer/BunFile), not paths; `ca`, `passphrase`, `minVersion`/`maxVersion` (default TLS1.2–1.3), mTLS via `requestCert`+`rejectUnauthorized`, CRL via `crl`, SNI via array of tls objects with `serverName` | https://bun.sh/docs/runtime/http/tls.md | [DOC] |
| TLS LE/ACME issuance | no ACME/Let's-Encrypt auto-issuance documented on the TLS page — provision certs externally | https://bun.sh/docs/runtime/http/tls.md | [DOC] (absence on page) |
| WebSocket client (tests) | global `WebSocket` client for `ws://`/`wss://`; Bun extension: 2nd arg options `{headers, protocols, tls, proxy, perMessageDeflate}`; plus `ping()/pong()/terminate()`, `pause()/resume()` | https://bun.sh/docs/runtime/http/websockets.md ("Connect to a WebSocket server") | [DOC] |

No deprecated Bun APIs were flagged on the fetched pages except the removed `Bun.serve<T>` generic pattern and the experimental flags noted above.

## 13. Bun built-ins: cron / rate limiting / logging / OpenAPI

| Capability | Verdict | Source | Tag |
|---|---|---|---|
| Cron/scheduler | **YES, built-in**: `Bun.cron(expr, handler, {tz})` in-process (no-overlap, `CronJob` handle with stop/ref/unref, Disposable), `Bun.cron.parse(expr,...)` next-fire, and OS-level `Bun.cron(path, schedule, title)` registering crontab (Linux) / launchd (macOS) / Task Scheduler (Windows, 48-trigger cap; unsupported in Windows containers and inside standalone executables) | https://bun.sh/docs/runtime/cron.md | [DOC] |
| Rate limiting | no built-in limiter API found; official docs show hand-rolled Redis-window examples — implement yourself | https://bun.sh/docs/runtime/redis.md (search result, "Rate Limiting" example) | [DOC] for example-based approach; absence [UNVERIFIED] (site search only) |
| Structured logging | no structured/JSON logger API documented; only the browser/Node `console` global (+ `console.depth`/`--console-depth` inspection config). Ship your own JSON logger over `console` | https://bun.sh/docs/runtime/console.md (search result) | [DOC] for console-only surface; absence [UNVERIFIED] (site search only) |
| OpenAPI generation | no built-in OpenAPI/Swagger generation found in Bun docs searches — hand-write the spec or use a framework/library | site:bun.sh/docs searches ("OpenAPI", "swagger") returned no relevant page | [UNVERIFIED] tried: `site:bun.sh/docs OpenAPI generate swagger Bun.serve` |
