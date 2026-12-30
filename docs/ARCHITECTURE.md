# Relay — Architecture (as-built through M6; see Status in README.md)

Working title **Relay** retained (no better name found; trademark check [UNVERIFIED] open Q4).
Full rebuild-grade blueprint: [`blueprint/INDEX.md`](blueprint/INDEX.md) · Evidence notes: `blueprint/.cache/research-*.md` (SHA-pinned, see `blueprint/META.md`).

**Recommended system**: Bun 1.5.0 single-binary server (SQLite queue, REST+WS, signed webhooks, embedded dashboard) + native Kotlin Android app (Compose, Room outbox, FGS WebSocket pull-model). Pull-is-truth / push-is-doorbell; at-most-once radio via marker-before-send; required idempotency keys; QR pairing with rotatable per-device credentials. Minimal verified deps server-side (Zod/Drizzle/LogTape per ADR-009, built-ins first); zero Google-services requirement.

## 1. Comparison matrix (evidence: blueprint/.cache/research-*.md, pinned SHAs in META.md)

| Project (SHA) | Arch / transport | Android | Server/API | Reliability | Security | Deprecated debt | Health |
|---|---|---|---|---|---|---|---|
| httpSMS `636a2fc` | Go API + FCM wake-only → pull by ID; HTTPS-adapter alt | Kotlin 2.4, Compose, SDK37/37/28, no DI/Room, SharedPrefs | Go/Fiber+PG/Redis; x-api-key + `pk_` phone keys | state machine + expiry/retry; **no send idempotency** | plaintext keys/prefs; weak CFB E2E (`Random` IV, no auth) | `getDefault`×1 fallback; SharedPrefs×29 | v1.2.1, AGPL, bus≈1 |
| TextBee `4f47601` | Nest/Mongo/Redis; FCM doorbell + claim-pull + 30m/72h recovery | Kotlin/Compose SDK37/36/24, no DI/Room/DataStore, Gson+Retrofit dual | REST bulk/receive/devices; hashed keys; webhooks HMAC+SSRF | **best-in-class**: SendMarker pre-radio, Idempotency-Key 24h, leases, pacing | device-link pairing hashed; but plaintext phone key+webhook secret, `?apiKey=` | `getDefault`×2, SharedPrefs×22, Gson×58 | v2.11.0, AGPL, bus=1 (2239 commits) |
| Traccar GW `216a8ae` | on-device Jetty HTTP + FCM; closed cloud relay | Fossify fork, Views (no Compose), SDK36/26, Room messenger-only | `POST /` only (`to/message/slot`), UUID bearer | none: null intents, no queue/retry/idempotency/audit | plaintext HTTP LAN, static token | `getDefault`×5, Jetty 8.1.21 (2016), ASM stripper | v7.0.4, GPL, gateway bus=1 |
| capcom6 pair `c93fad0`/`3ac1bf4` | local Ktor server / cloud / private; FCM+SSE triggers, pull-truth | Kotlin 2.0 Views, Koin, Room/KSP, Ktor, targetSdk **33** | Go/Fiber v2+v3/MySQL; 19 JWT scopes, rotation+replay-revoke | idempotent queues both sides, limiter, device webhooks | HS256 pairs; plaintext prefs incl. password; private-mode phones home to vendor upstream (unauth in code) | old platform; Gson×29 | v1.80.2/v1.54.3, Apache-2.0, bus=1 |
| DekuSMS `20345f4` | AMQP pull (prefetch1, ack-after-sent), user RMQ/HTTP/SMTP/FTPS forwarders | Compose SDK37/24, Room(KSP) config-only, core SMS in opaque JitPack AARs | broker JSON `{sid,to,text,id}`; no REST in repo | broker-durable; **status loop broken in code**, `sid`→subId bug, no dedupe | Double-Ratchet in opaque lib; amqps UI disabled; DEBUG hardcoded creds; EXPORTED sent receiver | dual JSON stacks, dead Java paths | 0.79.0, GPL, bus=1 |
| NectarLink `d5134ef` | phone↔PC P2P QUIC (iroh), **no server/API** — capability reference only | Kotlin 2.5/Compose SDK37.1/26, no DI/Room, Rust core+UniFFI, FGS `connectedDevice`, flavor play/github/fdroid | n/a (PC localhost API only) | ordered streams, FIFO `send_queue`, `.part`+BLAKE3 resume, state-sync self-heal; no RPC idem table | mTLS-ish Ed25519 allowlist, QR+SAS pairing, Keystore-sealed keys; **no rotation** | SharedPrefs×133; iroh pinned 1.3; Elevated shell-helper Play-forbidden | v0.1.7, split GPL/MPL, bus severe |

Common failure modes extracted: plaintext phone secrets (×5), FCM hard lock-in, missing send-idempotency (×4), deprecated `getDefault()` for SIM selection (×5), no local durable outbox (×3). Relay design negates each (blueprint RULEBOOK anti-patterns).

## 2. Decisions (full ADRs in blueprint/decisions/)

1. **Reach phone** (ADR-001): phone-initiated persistent WS + pull-on-connect; WorkManager 15m pull fallback. **No Google services ever, never default SMS app** (user constraint 2026-12-20; RULEBOOK R-GOOGLE-001/002). FGS type `specialUse` — `dataSync` disqualified (6h/24h cap, BOOT_COMPLETED ban at target≥35 [DOC versions §3-4]).
2. **State machine/idempotency** (ADR-002): `pending→claimed→sending→sent→delivered|failed|unknown|expired|cancelled`; REQUIRED `Idempotency-Key` + fingerprint; phone marker-before-radio ⇒ at-most-once; timeout⇒`unknown`, never blind-resend (TextBee discipline [CODE]).
3. **Auth/pairing** (ADR-003): QR one-time secret + optional SAS (NectarLink ceremony adopted, frozen Ed25519 keys rejected — no rotation/multi-tenant fit); opaque rotatable device credentials + scoped API keys; argon2id passwords (`Bun.password` [DOC]). No JWT MVP.
4. **Data** (ADR-004): `bun:sqlite` WAL, numbered migrations, queue-as-table, retention scrub-to-hash (capcom6 pattern).
5. **API** (ADR-005): REST `/v1` + schema-generated OpenAPI; WS pub/sub for phone+dashboard; HMAC webhooks w/ SSRF pin-IP, stable delivery-id, budgeted retries. SSE rejected (second transport).
6. **Android** (ADR-006): modules app/core/data/telephony/connection; manual DI; Room (2.8.5/Room3 by spike, ADR-009) + DataStore + Keystore secrets; system-service `SmsManager.createForSubscriptionId`, `FLAG_IMMUTABLE` part intents [DOC §6]; **never default SMS app** — runtime perms + `SMS_RECEIVED` permanently (accepted: API37 OTP-withholding 3h [DOC §3], no provider-write, MMS dropped).
7. **Distribution** (ADR-007): direct (GitHub/F-Droid/Obtainium + self-update) / fdroid channels only. **No Play** — Play distribution is Google and its SMS policy requires default-handler status [DOC §9]; both excluded by constraint. Q1 resolved accordingly.
8. **Shared core** (ADR-008): none. JSON Schemas + golden fixtures both sides. Rust UniFFI dividend (one impl, two peer endpoints) evaporates for client↔server; KMP unjustified.
9. **Libraries/tooling** (ADR-009): built-ins first, then verified picks — server: Zod, Drizzle, LogTape, zod-openapi, uqr, libphonenumber-js (Hono evaluated, rejected as unneeded); Android: OkHttp, CameraX+ZXing QR, libphonenumber-android, custom JSONL logger; tooling: Bun built-in lint/fmt/check (Biome rejected as redundant post-1.5), ktlint, lefthook, one `ci` gate. Latest stable at install, always.

## 3. System diagram

```mermaid
flowchart LR
  OP[Operator] -->|pair QR + dashboard| SRV[Bun server<br/>binary + SQLite]
  CLI[API client] -->|REST scoped key| SRV
  SRV -->|WS doorbell + pull-claim| PH[Android app]
  PH -->|SmsManager| CAR[Carrier]
  PH -->|reports/inbound uplink| SRV
  SRV -->|HMAC webhooks| EXT[External systems]
```

## 4. Message lifecycle

Outbound: `POST → pending →(WS doorbell)→ claim → claimed → marker+radio → sending → sent-intent → sent → delivery-intent → delivered` (branches: failed/unknown/expired/cancelled per blueprint `units/server-messages.md`).
Inbound: `SMS_RECEIVED → Room queue (dedupe_key) → POST → server unique insert → webhook`.
Delivery report: per-part intents → durable uplink queue → batched report; late reports revive `unknown`; carrier-delivered ≠ handset-guaranteed.
Sequences: `blueprint/flows/*.md`.

## 5. Reliability & threat model (summary; detail CRITICAL-CONCERNS CC-01..08)

Battery killers/Doze/process death: FGS + START_STICKY + 15m WorkManager pull + boot receiver + OEM autostart onboarding + health screen (NectarLink playbook [CODE]); worst-case heal ≤15m (budget below). Multi-SIM: SubscriptionManager resolution, never positional. Carrier throttling: per-device pacing token bucket + short-code error surfacing. Replay: pairing single-use/TTL, webhook `t,v1` HMAC, idempotency fingerprint. Leaked API key: scopes limit blast radius, hash-at-rest + instant revoke. Server compromise: single binary/file — secrets hashed, bodies scrubbed by retention, message content never logged; documented backup-before-migrate (CC-08).

## 6. Performance budgets [PROPOSED — measured milestone 4/6]

| Budget | Target | Measure |
|---|---|---|
| Server cold start | <100ms to /healthz 200 | `time ./relay` ×20 |
| API p95 (ex-phone) | <10ms local | bun test perf / wrk |
| Server→phone delivery p95 (connected) | <1s | claim latency histogram |
| Phone offline heal | ≤15m (WorkManager floor) | kill-app test |
| Android cold start | <1s | Macrobenchmark |
| Idle battery | document %/day (target <2%/day FGS-on) | Battery Historian, 24h |
| Pairing | <60s operator | timed onboarding |
| First SMS (clean machine) | <5min | fresh-VM runbook test |
| Throughput SMS | carrier-bound; pacing default 30/min/device configurable | load test fake phone |

## 7. Roadmap (acceptance criteria in REBUILD-GUIDE milestones)

- **MVP**: server send/receive/list + pairing + claim/radio/reports + webhooks + dashboard + health/onboarding. Accept: e2e smoke (§6 gate) on emulator + 1 real device.
- **v1**: multi-SIM hardening, bulk, schedules, key scopes UI, direct-flavor self-update, F-Droid listing, device matrix published.
- **Later**: notification forwarding (NLS keys-only by default; A15 redaction limits [DOC §8]), call events, UnifiedPush (non-Google distributor) doorbell. **Dropped**: MMS + default-SMS-role variant (both require default role — permanently excluded).

## 8. Open questions (blocking-ish, need your call)

1. ~~Play Store~~ **DECIDED 2026-12-20**: no Play, no Google services, never default SMS app (direct/F-Droid only).
2. **FGS type**: `specialUse` declaration (reviewed in Play Console) vs `remoteMessaging` framing — accept specialUse justification burden?
3. **Idempotency-Key required vs optional**: stricter (ours) costs client DX; optional risks duplicate SMS. Confirm required.
4. **Name/trademark**: keep "Relay"? Any name constraints (org/domain)?
5. **Hosted offering**: ever multi-tenant hosted, or self-host only forever? (Schema already account-scoped; affects auth investment.)

**Risks**: (1) OEM background-kill variance caps reliability of any FGS design — mitigated, not eliminated (15m pull floor; no Google push fallback by constraint). (2) Never-default-app permanent limits: API37 OTP withholding, no MMS — accepted by constraint, documented in onboarding. (3) Android 17 target37 changes (LAN permission, OTP withholding) need real-device matrix before target bump.
