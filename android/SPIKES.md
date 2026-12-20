# Android bootstrap + spikes (M3 Task 1)

Record of the Task-1 environment bootstrap, version verification, and the
Room 2.8.5 vs Room3 3.0.3 spike (ADR-009: newer stable wins iff it passes).

## Toolchain (user-space, no sudo)

| Component | Version / source | Install path |
|---|---|---|
| Temurin JDK 17 | 17.0.21.1+2, Adoptium API `binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse` | `~/opt/jdk17` |
| Gradle | 9.9.4 (`gradle-9.9.4-bin.zip` from services.gradle.org) | `~/opt/gradle/gradle-9.9.4` |
| Android cmdline-tools | `commandlinetools-linux-17093898_latest.zip` (highest in `dl.google.com/android/repository/repository2-3.xml` at install time) -> `~/android-sdk/cmdline-tools/latest` | `~/android-sdk` |
| sdkmanager | shim reports `1.1.17205650 (Android CLI)`; `sdkmanager --list` shows cmdline-tools package `24.0.0` with update `24.0.0` | — |
| SDK packages | `platforms;android-37.0` (rev 2, ApiLevel 37.0) then `platforms;android-37.1` (rev 1, ApiLevel 37.1) — see compileSdk note below; `build-tools;37.0.0` (exact, no adjustment needed); `platform-tools` 37.0.3 | `~/android-sdk` |

Exact prescribed platform id does not exist in this repository listing:

```
$ sdkmanager "platforms;android-37" "build-tools;37.0.0" "platform-tools"
Package platforms/android-37 not found.
... build-tools and platform-tools installed OK ...
```

Available instead: `platforms;android-37.0`, `android-37.1`, `android-37.2`.
Licenses: `yes | sdkmanager --licenses` exits 0 with
`Warning: The --licenses option is no longer needed.` (new Android-CLI-backed
sdkmanager shim).

`android/local.properties` sets `sdk.dir=/home/nxtgencat/android-sdk`
(machine-local; gitignored via `android/.gitignore`, not committed).
`scripts/ci.sh` defaults `JAVA_HOME=~/opt/jdk17`, `ANDROID_HOME=~/android-sdk`.

### Java networking workaround (this machine)

Gradle wrapper/daemon downloads timed out (`SocketTimeoutException: Connect
timed out`, 10 s networkTimeout) to services.gradle.org while curl worked.
`JAVA_TOOL_OPTIONS=-Djava.net.preferIPv4Stack=true` fixes wrapper and daemon
downloads; `scripts/ci.sh` exports it (append-if-absent). Wrapper generation
succeeded with the same flag (`gradle wrapper --gradle-version 9.9.4`).

## Verified versions (2026-12-20)

Checked against Google Maven (`dl.google.com/dl/android/maven2`) and Maven
Central metadata plus `docs/blueprint/META.md` stack table and
`docs/blueprint/.cache/libs-android.md`. All are latest *stable* (alpha/beta/
rc lines excluded) at install time; no META version needed changing.

| Item | Version | Notes |
|---|---|---|
| AGP | 9.5.3 | latest stable (9.7.0-alpha in metadata tail excluded) |
| Gradle | 9.9.4 | wrapper generated into `gradle/wrapper/` |
| Kotlin (KGP) | 2.5.0 | see AGP built-in Kotlin note below |
| KSP | 2.3.16 | latest stable in metadata; Kotlin 2.5.0 quickstart pairs 2.3.15, 2.3.16 requires KGP >= 2.2.10 and passed both spikes below |
| JDK | 17.0.21.1 Temurin | `compileOptions` 17; built-in Kotlin jvmTarget defaults from it |
| compileSdk / targetSdk / minSdk | 37.1 / 37 / 24 | compileSdk minor note below |
| core-ktx | 1.20.0 | latest stable |
| activity-compose | 1.13.1 | latest stable (1.14 alphas excluded) |
| Compose BOM | 2026.12.00 | BOM POM maps material3 1.5.0, compose ui/foundation 1.13.1 |
| Material3 | 1.5.0 | via BOM (also declared in catalog) |
| Lifecycle | 2.11.1 | latest stable (2.12.0-rc excluded) |
| Navigation Compose | 2.10.2 | latest overall |
| Room (loser) | 2.8.5 | spike only; removed from catalog, see below |
| Room3 (winner) | 3.0.3 | `androidx.room3:room3-runtime/-compiler/-testing` |
| SQLite (Room3 driver) | 2.7.1 | `androidx.sqlite:sqlite-framework` (`AndroidSQLiteDriver`) |
| DataStore Preferences | 1.3.0 | latest stable |
| WorkManager | 2.12.0 | latest overall |
| OkHttp / MockWebServer | 5.5.1 | latest overall |
| kotlinx-serialization | 1.13.0 | plugin + json, latest overall |
| kotlinx-coroutines | 1.11.0 | latest stable (1.12 rc excluded) |
| CameraX | 1.7.0 | catalog-only in T1 (applied with pairing UI in M4); latest stable |
| ZXing core | 3.6.0 | catalog-only in T1; latest overall (Maven Central) |
| libphonenumber-android | 9.0.40 | `io.michaelrocks:libphonenumber-android`; catalog-only in T1 (M4) |
| JUnit 4 | 4.13.2 | latest overall |
| AndroidX test ext-junit / runner / espresso / core | 1.3.0 / 1.7.0 / 3.7.0 / 1.7.0 | latest stable lines (1.4/1.8/3.8 alphas excluded) |
| Robolectric | 4.18.1 | latest stable (4.19-beta excluded); SDK-35 pin note below |
| Turbine | 1.2.1 | latest overall |

### AGP 9 built-in Kotlin

AGP 9.5.3 rejects `org.jetbrains.kotlin.android`
("no longer required for Kotlin support since AGP 9.0"). Modules therefore
do **not** apply it (also removed from root/catalog). AGP 9.5's built-in
default KGP is 2.2.10, so the root `build.gradle.kts` pins
`org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0` on the buildscript
classpath (documented AGP mechanism). Verified: `kotlin-stdlib:2.5.0`
resolves in `:data` runtime classpath. Compose/serialization plugins are
still applied by alias (app / future core).

### compileSdk 37.1 vs targetSdk 37

`compileSdk = 37` resolves to platform 37.0, but Compose 1.13.1 AAR metadata
(6 artifacts: ui, foundation, animation, ui-tooling, ...) requires
"compile against version 37.1 or later" (`checkDebugAarMetadata` failure).
Fix per AGP DSL: `compileSdk { version = release(37) { minorApiLevel = 1 } }`
in every module, with `platforms;android-37.1` installed. `targetSdk`
stays plain 37 — runtime behavior is governed by targetSdk, not compileSdk.

### Robolectric on JDK 17

Robolectric 4.18.1 SDK-36 sandbox fails on JDK 17:
`UnsupportedOperationException: Android SDK 36 requires Java 21 (have Java 17)`
(attempted first, recorded here). JVM tests therefore pin
`@Config(sdk = [35])` (spike test; T2 inherits this pin). SDK 36/37 JVM
tests would need a Java-21 test launcher — a future, explicit decision.

## Room spike (ADR-009 decision record)

Spike types live in `:data` (`spike` package, scratch — Task 2 replaces them
with the DBR.* entities): one `@Entity`, one DAO (suspend insert/findById +
Flow observeAll), one `@Database(version=1, exportSchema=false)`, and a
Robolectric in-memory test (`SpikeDatabaseTest`: insert -> id 1 -> read back
-> Flow first emission). Both runs: KSP, Kotlin 2.5.0, compileSdk 37.1.

### Run 1 — Room 2.8.5 (`androidx.room:room-runtime/-ktx/-compiler`)

```
$ ./gradlew :data:testDebugUnitTest
BUILD SUCCESSFUL  (after @Config sdk 35 pin; first sdk-36 attempt failed
                   with the Java-21 message above, unrelated to Room)
testsuite tests="1" skipped="0" failures="0" errors="0"
generated: SpikeDatabase_Impl.kt
```

### Run 2 — Room3 3.0.3 (`androidx.room3:room3-runtime/-compiler`)

Room3 differences exercised: new `androidx.room3` package, suspend DAO
functions (already the spike shape), and a mandatory SQLiteDriver — the test
builder adds `.setDriver(AndroidSQLiteDriver())` from
`androidx.sqlite:sqlite-framework:2.7.1`. No `@ConstructedBy` was needed in
this Android-only (non-KMP) module. Clean run:

```
$ ./gradlew :data:clean :data:testDebugUnitTest
> Task :data:kspDebugKotlin
> Task :data:compileDebugKotlin
> Task :data:testDebugUnitTest
BUILD SUCCESSFUL in 1m 29s
testsuite tests="1" skipped="0" failures="0" errors="0"
generated: SpikeDatabase_Impl.kt
```

### Decision

**Room3 3.0.3 adopted** (ADR-009: newer stable line wins if the spike
passes). The loser is removed from the catalog: `room` version and
`androidx-room-runtime/-compiler/-ktx/-testing` entries deleted; this file
is the record (Room 2.8.5 + KSP passed as above). `:data` keeps
`room3-runtime`, `sqlite-framework` (driver), `room3-compiler` (KSP), and
`room3-testing` (test).

Caveats carried into Task 2:

- Room3 DAO functions must be `suspend` (or Flow/reactive) — no blocking
  DAO calls. Transactions use Room3 APIs, not SupportSQLite types.
- A `SQLiteDriver` must be set when building; spike used framework
  `AndroidSQLiteDriver` (works under Robolectric). `BundledSQLiteDriver`
  was not spiked (native-lib loading under Robolectric is the open risk).
- Spike used `exportSchema=false`; Task 2 must enable exported schemas
  (Room Gradle plugin `androidx.room3` + `schemaDirectory`, schemas committed).
- Transitive Room 2 remains in the *app* classpath: `work-runtime-ktx`
  2.12.0 pulls `androidx.room:room-runtime:2.7.0` internally. Distinct
  package from `androidx.room3` (the reason Room3 moved groups); our code
  must import only `androidx.room3.*`. No GMS/Firebase/MLKit artifacts
  appear (ci gate below).

## Template basis (official Empty Activity, adapted)

Structure/file-set mirrors the official Android Studio **Empty Activity**
(Compose) project template. Fidelity: **high for file set, naming, and
build-file shape; content adapted** — the raw generated template files are
produced by the IDE wizard (no stable raw-file URL for the AGP 9.5 template
variant; `platform/tools/adt/idea` recipes are versioned per Studio release),
so the file-set was replicated manually from the documented/generated Empty
Activity shape and verified by building with AGP 9.5.3.

Mirrored from the template: `settings.gradle.kts` (pluginManagement with
google content filters, dependencyResolutionManagement FAIL_ON_PROJECT_REPOS,
`rootProject.name`, `include(":app")`); top-level `build.gradle.kts` plugin
aliases `apply false`; `app/build.gradle.kts` shape (namespace, compileSdk,
defaultConfig with applicationId/minSdk/targetSdk/versionCode/versionName/
testInstrumentationRunner, buildTypes.release with proguardFiles, compileOptions,
buildFeatures compose=true, packaging META-INF excludes, BOM `platform(...)`
dependencies); version-catalog style; wrapper files; template `.gitignore`
(root entries + app `/build`); `app/proguard-rules.pro`; `res/values/{strings,themes}.xml`;
`res/xml/{backup_rules,data_extraction_rules}.xml`; manifest with exported
LAUNCHER activity; `MainActivity` (ComponentActivity + enableEdgeToEdge +
setContent + MaterialTheme Surface + `Greeting` + `GreetingPreview`);
`ui/theme/{Color,Theme,Type}.kt` (RelayTheme with dynamic color).

Deviations (minimal, deliberate):

1. Multi-module: `:core`, `:data`, `:telephony` added (template is single
   `:app`); root also declares `android.library`, `kotlin.serialization`,
   `ksp` aliases `apply false`; per-module `.gitignore` `/build`.
2. Flavors: `channel` dimension `direct` (first/default) + `fdroid`.
3. Versions are ours, not the template's: AGP 9.5.3, Kotlin 2.5.0,
   Gradle 9.9.4, JDK 17, compileSdk 37.1 / targetSdk 37 / minSdk 24.
4. AGP 9 built-in Kotlin: no `kotlin-android` plugin (AGP 9.5 rejects it);
   KGP 2.5.0 pinned via root buildscript classpath instead (see above).
5. `compileSdk` uses `minorApiLevel = 1` (37.1) — see above.
6. Names: applicationId `app.relay.sms`, app_name `Relay`, theme
   `RelayTheme` / `Theme.Relay`, `Greeting(name = "Relay")`.
7. Manifest hardening vs template: `allowBackup=false` + all-domain backup
   exclusion (template: backup allowed), `networkSecurityConfig`
   cleartext=false (template: none), INTERNET + POST_NOTIFICATIONS
   permissions (template: none yet — SMS permissions in Tasks 3-4).
8. Launcher icon: single placeholder vector drawable vs the template's
   generated mipmap/adaptive-icon density set.
9. Release `isMinifyEnabled = false` (layout/proguardFiles as template;
   plan keeps minify off for now).
10. `gradle.properties` adds caching/parallel beyond template properties;
    `testOptions.isIncludeAndroidResources = true` for Robolectric.
11. `RelayApplication` + empty `AppContainer` (ADR-006 manual DI) — the
    template generates neither; manifest `android:name` points at it.
12. CameraX/ZXing/libphonenumber catalog entries exist but are not applied
    dependencies yet (no pairing UI in T1).

## Skeleton choices / assumptions

- Modules `:app`, `:core`, `:data`, `:telephony` (all Android libraries
  except `:app`; `:core` contains no Android-API code yet).
- Flavors: dimension `channel` with `direct` declared first (the default
  channel; AGP has no "default flavor" switch, and `assembleDebug` builds
  both — `scripts/ci.sh` always builds both explicitly).
- `applicationId`/namespace `app.relay.sms` (no blueprint-specified id
  exists; placeholder until branding/domain is fixed).
- Debug (and release, for now) `isMinifyEnabled = false`.
- Placeholder vector launcher icon; real branding pre-release.
- Manifest permissions in T1: `INTERNET`, `POST_NOTIFICATIONS` only.
  `networkSecurityConfig` = cleartext `false`; backup excluded via
  `dataExtractionRules` (all domains) + `allowBackup=false`.
- Gitignore trap: the repo-root `.gitignore` bare `data/` pattern swallows
  `android/data/`; `android/.gitignore` re-includes the module sources
  (`!data/`, `!data/build.gradle.kts`, `!data/src/**`, `!data/schemas/**`)
  while `**/build/` still excludes outputs. Do not remove those negations.
- CameraX/ZXing/libphonenumber are catalog-declared but not yet applied as
  dependencies (no pairing UI in T1; applying unused deps now is dead
  weight). WorkManager, OkHttp, serialization, DataStore, coroutines are
  applied in `:app`/`:data` where M4 will use them.

## Emulator smoke (M3 Task 5)

Headless AVD verified on this machine (no sudo):

- Packages: `emulator` 37.3.10 + `system-images;android-37.0;google_apis;x86_64`
  rev 8 (the exact `system-images;android-37;...` id does not exist in the
  repository listing — same 37.0/37.1 minor-level split as the T1 platform
  note above; 37.0 google_apis x86_64 matches targetSdk 37). Installed via
  `sdkmanager` into `~/android-sdk`; AVD `relay-m3` (pixel_6 profile)
  created with `avdmanager`, stored in `~/.android/avd/relay-m3.avd`.
- KVM: `/dev/kvm` is `root:kvm 0660` and this user is not in the `kvm`
  group, but an ACL (`user:nxtgencat:rw-`, per `getfacl`) grants access, so
  the emulator boots with hardware acceleration. Boot command:
  `emulator -avd relay-m3 -no-window -no-audio -no-snapshot -gpu swiftshader_indirect`;
  `sys.boot_completed=1` after ~115 s (API 37 / Android 17).
- Instrumented smoke (`:app:connectedDirectDebugAndroidTest`, 7 tests, all
  green on the AVD): MainActivity launches and renders; production file DB
  (all DBR.* tables) + in-memory DB round-trip; `SecretStore` against the
  REAL AndroidKeystore (seal/unseal + tamper=null) — this closes Task 2's
  Robolectric seam caveat; injected SMS lands in `inbound_queue` with a
  64-hex dedupe_key.
- SMS injection ordering trap (found by failure, then broadcast-history +
  pulled-DB verification): `adb shell pm clear` leaves the package in the
  STOPPED state, where manifest receivers receive nothing. `scripts/ci.sh`'s
  RELAY_EMU step therefore launches MainActivity (`am start`) after
  `pm clear` + `pm grant RECEIVE_SMS` and before `adb emu sms send
  +15551234567 "relay-smoke-body"`; the receiver then persists the row
  before Gradle's `install -r` (which preserves the DB) runs the polling
  test.
- `scripts/ci.sh` gates instrumentation on RELAY_EMU=1 + a booted emulator
  device on adb (fails loudly if absent); default CI never runs it and
  prints SKIPPED, never a pass. The google_apis system image exists only on
  this dev machine for emulator testing — it is not shipped in the app
  (no GMS artifacts; fdroid flavor unaffected; ci GMS gate still applies).
