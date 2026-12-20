# Relay Android M4 (connection + pairing/onboarding) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (sequential, one subagent at a time). Steps use checkbox (`- [ ]`) syntax.

**Goal:** Phone connects to Relay server over persistent WS, pairs via QR+SAS, claims and sends real SMS through the M3 telephony path, uploads reports/inbound, survives process death — proven end-to-end emulator↔server.

**Architecture:** `:connection` module (REST+WS client, SyncEngine single entry, WorkManager jobs, FGS hosting sync) between `:app` UI and `:data`/`:telephony`. Pull-is-truth: WS doorbell (`messages.available`) only triggers claim; WorkManager periodic pull (≥15m) is fallback. No Google services.

**Tech Stack:** OkHttp 5.5.1 (WS+REST), kotlinx.serialization, coroutines 1.11.0, WorkManager 2.12.0, CameraX 1.7.0 + ZXing core 3.6.0 (QR scan), libphonenumber-android 9.0.40 (E.164 display/validate), Navigation-Compose 2.10.2, Compose BOM 2026.12.00.

**Spec:** `docs/blueprint/units/android-{connection,app}.md`, `catalogs/wire.md` (WS frames, pairing contracts, Android freezes incl. OEM intents), `units/protocol.md`, server API as built M0–M2 (`server/src/protocol/schemas.ts` is the wire source — mirror DTOs in `:core`).

## Global Constraints

- No Google artifacts (CI grep gate stays); never default-SMS role; FGS type `specialUse` + subtype property only.
- Credential only from SecretStore (sealed); never logged. WS/REST base URL from pairing/prefs, https enforced except explicit LAN-mode toggle in settings (debug-visible warning).
- Every network call: timeouts + retry policy typed; WorkManager unique names KEEP; workers catch-all (never crash process).
- UI: single-activity Compose, UiState StateFlows; screens render state, ViewModels call repositories/sync engine only.

## Review Focus

- Server kills WS / network drops → reconnect backoff 1s→60s jitter, claim on reconnect, no duplicate radio (marker).
- Server revokes credential mid-session → 401 → local credential wiped, FGS stops, UI shows re-pair state (not retry loop).
- Process death after claim before radio → outbox persists; restarted worker resumes without re-claiming duplicates.
- Pairing secret wrong/expired → pairing_invalid shown, no device registered, retry allowed.
- Doorbell with ids for another device / spoofed frames → ignored after claim returns others' messages never sent (server enforces; phone re-checks device binding on claimed DTO device_id when present).

## File Structure (android/)

```
connection/ net/{RelayApiClient.kt, WsClient.kt, Dtos.kt} sync/{SyncEngine.kt, ClaimDispatcher.kt, UplinkDrainer.kt, InboundUploader.kt, HeartbeatLoop.kt} work/{SyncWorkers.kt, WorkScheduler.kt} service/GatewayService.kt
app/ ui/{pairing,onboarding,health,home,settings,log} viewmodels, navigation
telephony/ (M3, unchanged except hooks wiring in AppContainer)
```

---

### Task 1: Network client (REST + WS) and DTO mirror

**Files:** Create `:connection` module skeleton + `net/RelayApiClient.kt`, `net/WsClient.kt`, `net/Dtos.kt`; add deps to catalog (OkHttp, CameraX, ZXing core, libphonenumber-android if not present — present catalog-only entries become real deps of right modules). Tests in `:connection` (MockWebServer + fake WS server via OkHttp MockWebServer webSocket).

**Interfaces:**
- `RelayApiClient(baseUrl, credentialProvider: () -> String?, http: OkHttpClient)`: `claim(max): List<ClaimedMessage>`, `report(msgId, ReportPayload)`, `uploadInbound(InboundPayload)`, `heartbeat(HeartbeatPayload)`, `completePairing(pairingId, secret, deviceInfo)`, `confirmSas(pairingId, secret, code)` — all typed DTOs mirroring `server/src/protocol/schemas.ts` in `:core` (hand-mirrored, golden JSON fixtures from `protocol/v1/` must round-trip).
- `WsClient(url, credentialProvider, onFrame: (WsFrame)->Unit, scope)`: `start()/stop()`, connect with `Authorization: Bearer <cred>`, app ping 30s (server ping/pong control frames OK), reconnect exp-backoff 1→60s ±20% jitter via injected Clock/sleeper seam, emits `WsState` StateFlow (Disconnected/Connecting/Connected/Revoked on 401).

- [ ] Step 1: Failing tests: claim parse golden fixture; report body exact JSON; 401 → Revoked state + no reconnect loop; malformed frame ignored; backoff sequence via fake sleeper.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green. Commit `feat(android): relay api + websocket client`.

### Task 2: SyncEngine — claim dispatch, uplink drain, inbound upload, heartbeat

**Files:** Create `sync/SyncEngine.kt` (single entry `syncNow(reason)` mutex-serialized), `ClaimDispatcher` (claim → outbox.put → SmsSender.send per message FIFO), `UplinkDrainer` (due rows → reportMessage → ack-delete on 2xx; 401 → credential wipe callback; other errors bump attempts+backoff), `InboundUploader` (same pattern), `HeartbeatLoop` (post heartbeat payload battery/SIMs from `SubscriptionManager`+`BatteryManager`).

**Interfaces:**
- `SyncTrigger` enum: WS_DOORBELL, WS_CONNECTED, WORK_PERIODIC, WORK_EXPEDITED, MANUAL, BOOT.
- Every trigger funnels to `SyncEngine.syncNow(trigger)`; concurrent calls coalesce (mutex + dirty flag).
- Dispatch uses real `SendHooks` from AppContainer (credential-exists via SecretStore/Prefs, expiry vs msg.expiresAt) — replace M3 stubs here.
- Claimed message device binding check: if DTO device_id present and != local device_id → skip send, report failed `no_sim`? NO — skip + log code only (server-side bug guard; document). Pool (null) → send.

- [ ] Step 1: Failing tests (fake RelayApiClient seam interface — extract `RelayApi` interface in T1 for testability): claim→outbox→sender order; duplicate claim same id → sender marker blocks second radio; uplink 2xx deletes, 500 bumps next_at, 401 wipes cred + stops; inbound dedupe upload once; coalesced concurrent syncNow runs once+rerun.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green. Commit `feat(android): sync engine claim/upload/heartbeat`.

### Task 3: WorkManager jobs + FGS GatewayService

**Files:** Create `work/SyncWorkers.kt` (PeriodicPullWorker 15m CONNECTED, ExpeditedSyncWorker one-time, UplinkRetryWorker exp-backoff), `WorkScheduler` (enqueue unique KEEP names, expedited when due), `service/GatewayService.kt` (LifecycleService, FGS type specialUse + PROPERTY_SPECIAL_USE_FGS_SUBTYPE, START_STICKY, persistent notification SECRET visibility "Relay connected"), BootReceiver update (start FGS via startForegroundService where allowed — specialUse not in A15 ban list; catch ForegroundServiceStartNotAllowedException → expedited worker + ongoing notification prompting open), NetworkCallback → SyncEngine.manual trigger on regain.

**Interfaces:** `GatewayService.start(ctx)/stop(ctx)`; service owns WsClient + heartbeat loop while running; on Revoked state → wipe credential (SecretStore delete blob via Prefs clear), stopSelf, broadcast state via AppContainer state holder for UI.

- [ ] Step 1: Failing tests: WorkScheduler unique names (WorkManager test driver); FGS manifest types asserted via PackageManager in Robolectric/instrumented-lite (manifest XML parse ok); boot receiver delegates (fake starter seam).
- [ ] Step 2: Run fail. Step 3: Implement + manifest (FOREGROUND_SERVICE + FOREGROUND_SERVICE_SPECIAL_USE permissions, service decl, boot receiver actions BOOT_COMPLETED only).
- [ ] Step 4: ci green. Commit `feat(android): workmanager sync + gateway foreground service`.

### Task 4: Pairing, onboarding, health, home/settings/log UI

**Files:** Create app UI: navigation graph (pairing → onboarding → home), `PairingViewModel` (QR scan via CameraX PreviewView+ZXing analyzer → step1 → SAS code display + confirm → credential sealed to SecretStore+Prefs; paste-URL+secret fallback form; error mapping pairing_invalid), `OnboardingViewModel` (permission rationale screens with ActivityResultContracts: SEND_SMS/RECEIVE_SMS/READ_PHONE_STATE/POST_NOTIFICATIONS/CAMERA(scan only), battery exemption ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, OEM autostart intents list from wire.md table w/ per-manufacturer try/catch), `HealthViewModel` (checks: credential present, WS state, FGS running, battery unrestricted, permissions granted, last heartbeat — each verdict + fix deep-link/intent), Home (status card + Sync now + Start/Stop gateway), Settings (server URL, disconnect local-only wipe, LAN-mode toggle w/ warning), Log (inbound/outbox/uplink lists capped LazyColumn from Room flows).

- [ ] Step 1: Failing tests: PairingViewModel state transitions with fake api (step1→sas→done stores sealed cred; wrong SAS stays; expired secret error state); HealthViewModel verdict mapping from fake probes; Onboarding permission state mapping. Compose UI tests: onboarding screens render with fake state (no emulator needed, Robolectric/compose test).
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green. Commit `feat(android): pairing, onboarding, health and home UI`.

### Task 5: E2E emulator ↔ real server + device-matrix pending list

**Files:** Instrumented test `RelayE2eTest` (androidTest): start against host server via adb reverse tcp (test harness spawns `bun run server/src/index.ts`? NO — ci.sh responsibility: script starts server binary on host with temp DB, adb reverse 18080, launches app, completes pairing via API-driven paste-seam (test calls CompletePairing via client with a test pairing created through server admin API — use debug-only test hook? Prefer: instrumentation creates pairing through RelayApiClient using admin key env passed via instrumentation args), sends SMS via server API with Idempotency-Key, waits claim → SmsSender radio attempt on emulator (sent intent may/may not fire on emulator — assert OUTBOX→marker attempted + uplink radio_started/report attempted OR sent state server-side per emulator behavior; record actual), asserts server message not stuck claimed after sync. Plus FGS assert: service running + notification posted (shadow/UiDevice? use ActivityManager running services check deprecated — use UsageStats? simpler: instrumentation asserts GatewayService.started flag via AppContainer state).

- [ ] Step 1: ci.sh gains `RELAY_E2E=1` gated step: starts server (bun --cwd server src/index.ts with temp env PORT/DB/LAN_MODE), adb reverse, connected test, kills server. Default ci unchanged (SKIPPED printed, not pass).
- [ ] Step 2: Run RELAY_E2E=1 green on emulator (or BLOCKED-ENV honest report).
- [ ] Step 3: Report device-matrix pending list (physical: OEM killers, dual-SIM slot, delivery pdu variance, battery %/day 24h, boot FGS start) appended to report + `android/DEVICE-MATRIX.md`.
- [ ] Step 4: Commit `test(android): emulator-server e2e loop`.

## Self-review

Wire coverage: pairing (T4), claim/report/inbound/heartbeat (T1/T2), WS frames (T1/T3), FGS/boot (T3). Review-Focus items map to T1/T2/T4 tests + T5 e2e. Out of scope: notifications-listener/calls (Phase 3), self-update (M6 hardening), MMS (dropped).
