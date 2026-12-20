# UNIT.android-connection — FGS, WebSocket, pull, jobs

SHA: n/a (greenfield) · Prerequisites: `android-data.md`, `android-telephony.md`, `protocol.md` · Critical: CC-06

1. **Purpose**: keeps phone↔server link alive, executes claimed work, retries uplink. Owns foreground service + WorkManager jobs.
2. **FGS**: `GatewayService` type **`specialUse`** + manifest property `PROPERTY_SPECIAL_USE_FGS_SUBTYPE="sms gateway persistent server connection"` (OS-level declaration; no Play Console step — no Play distribution, ADR-007). NEVER `dataSync` (6h/24h cap + BOOT_COMPLETED ban at target35+ [DOC §3/§4]). `START_STICKY`. Persistent notification (title "Relay connected", SECRET visibility).
3. **WS client**: OkHttp 5.5.1 WebSocket to `wss://server/v1/device/ws`, `Authorization: Bearer <device credential>`; app-level ping/pong 30s (server `requestCert` mTLS later optional); reconnect exp-backoff 1s→60s ±20% jitter (NectarLink [CODE]); on connect → immediate `API.device-claim` + drain `DBR.uplink_queue`.
4. **Doorbell**: WS `WS.cmd-claim-available` ONLY (R-GOOGLE-001: no FCM/Firebase in any build). Fallback wake = WorkManager periodic pull.
5. **WorkManager fallback** (`EP.workmanager`): periodic pull 15m (platform min) + expedited one-time on boot/network regain; uplink workers exponential backoff; constraints CONNECTED. ExistingWorkPolicy.KEEP unique names (TextBee [CODE]).
6. **Heartbeat**: rides WS ping; FGS stopped → WorkManager heartbeat job posts `API.device-heartbeat`.
7. **Boot** (`EP.boot`): BOOT_COMPLETED receiver restarts FGS only where platform allows (specialUse not in A15 ban list [DOC §4] — [UNVERIFIED] on-device, verify milestone 4); else expedited WorkManager pull + notification prompting app open.
8. **Rules**: R-CONN-001 pull on every transition (connect/doorbell/job) — pushes never trusted as payload; R-CONN-002 single in-flight claim per loop iteration serializes radio dispatch order FIFO by `scheduled_at,id`.
9. **Edge cases**: server down → backoff + local queue holds inbound; network switch WiFi↔cell (ACCESS_LOCAL_NETWORK target37 LAN permission [DOC §3] — request where used); Doze: FGS exempt-ish but OEM kill → periodic pull heals within 15m [PROPOSED budget §perf].
10. **Tests**: fake WS server integration; reconnect storm; WorkManager test driver.
11. **Rebuild notes**: milestone 3-4. **Source map**: capcom6 SSE/FCM arbitration [CODE], DekuSMS FGS supervision [CODE], NectarLink reconnect [CODE].
