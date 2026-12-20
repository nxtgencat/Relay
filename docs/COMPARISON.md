# Relay vs. reference projects — comprehensive comparison

Date: 2026-12-20 · Evidence: SHA-pinned clones, notes in `blueprint/.cache/research-*.md` (citations there).
Legend: ● full · ◐ partial · ○ absent · **[V]** verified in source · **[P]** proposed (Relay, unbuilt) · **[U]** unverified expectation — no project publishes benchmarks, so *all* performance rows are architectural inference, not measurement.

## Table 1 — Stack & architecture snapshot [V unless marked]

| | httpSMS | TextBee | Traccar GW | capcom6 | DekuSMS | NectarLink* | **Relay [P]** |
|---|---|---|---|---|---|---|---|
| Model | hosted/self-host server | hosted/self-host server | on-device API (+closed relay) | local/cloud/private server | broker (user RMQ) | P2P phone↔PC, **no server** | self-host server |
| Server stack | Go/Fiber, PG/Cockroach+Redis | NestJS/TS, Mongo+Redis/Bull | none in repo (Jetty 8 on phone) | Go/Fiber v2+v3, MySQL | none (RabbitMQ/HTTP/SMTP/FTPS targets) | Rust/iroh QUIC (PC+phone peers) | **Bun 1.5, SQLite WAL only** |
| Android | Kotlin/Compose, SDK 37/37/28, no DI/Room | Kotlin/Compose, 37/36/24, no DI/Room | Kotlin/Views (Fossify fork), 36/36/26 | Kotlin/Views, 34/33/23, Koin+Room | Kotlin/Compose, 37/37/24, Room(config), SMS core in opaque AARs | Kotlin/Compose+Rust UniFFI, 37.1/37/26 | Kotlin/Compose, 37/37/24, Room+DataStore, manual DI |
| Transport server→phone | FCM wake-only→HTTPS pull | FCM doorbell + claim-pull + recovery poll | local HTTP POST / FCM trigger | pull + FCM/SSE triggers | AMQP consume (phone dials broker) | QUIC streams (phone↔PC) | **WS doorbell + pull-claim; 15m WM fallback — zero Google services** |
| Deploy footprint | PG+Redis(+Mongo)+Firebase+Turnstile+SMTP [V] | Mongo+Redis+own Firebase proj. mandatory [V] | APK only (7.6 MB release asset) [V] | binary+MariaDB (compose/Helm) [V] | APK+user's broker/endpoints [V] | APK+Rust libs (+5–8 MB/ABI) [V] | **1 binary (`bun build --compile`) + 1 SQLite file** [P] |

\* NectarLink is a continuity app, not a gateway — included for its Android capability layer; "N/A" where gateway concepts don't apply.

## Table 2 — Feature support matrix (● full · ◐ partial · ○ absent)

| Feature | httpSMS | TextBee | Traccar | capcom6 | DekuSMS | NectarLink | Relay [P] |
|---|---|---|---|---|---|---|---|
| Send SMS (single) | ● | ● | ● | ● | ● | ◐ (fire-forget) | ● |
| Bulk send | ● | ● (+CSV jobs) | ○ | ◐ (multi-recipient) | ○ | ○ | ● |
| Scheduled send | ● (480h) | ◐ (≤72h, queue-on) | ○ | ● | ○ | ○ | ● |
| Receive & forward inbound | ● | ● | ○ (never leaves phone) | ● | ● | ◐ (mirror, no fwd API) | ● |
| Sent reports (per-part) | ◐ (last part only) | ● | ○ (null intents) | ● | ◐ (ack only) | ○ (null intents) | ● |
| Delivery reports | ● | ● | ○ | ● | ○ (absent in code) | ○ | ● |
| Multi-SIM | ◐ (positional!) | ● (slot/sub) | ◐ (slot) | ● | ◐ (sid bug→subId) | ◐ | ● (SubscriptionManager) |
| Multi-device routing | ● | ● | ○ | ◐ (random pick) | ◐ (per-SIM queues) | ○ (N×M pairing) | ● |
| Idempotent send | ○ (request_id untracked) | ● (24h, fail-closed) | ○ | ● (unique ext_id) | ○ | ○ | ● (**required** key) |
| At-most-once radio (pre-send marker) | ○ | ● (SendMarker) | ○ | ◐ (mutex re-check) | ○ | ○ | ● |
| Offline queueing both sides | ◐ (in-mem self-host queue!) | ● | ○ | ● | ● (broker/WM) | ● (FIFO send_queue) | ● |
| Signed webhooks + retries | ◐ (JWT; no retry budget cited) | ● (HMAC t,v1 + SSRF) | ○ | ◐ (device-executed, weak 8-char key) | ○ (unsigned HTTP fwd) | N/A | ● (server-side, stable delivery-id) |
| Scoped API keys | ◐ (pk_ phone keys) | ◐ (hashed, scopes partial) | ○ (1 UUID) | ● (19 scopes + rotation) | ○ | N/A | ● (5 scopes, hashed) |
| QR pairing | ◐ (key-only QR) | ● (device-links) | ○ (copy token) | ◐ (OTP code) | ○ | ● (QR+SAS+USB) | ● (QR+SAS mandatory) |
| E2E encryption | ◐ (weak CFB, Random IV) | ◐ (fields exist, core plaintext) | ○ | ● (RSA-OAEP+AES-GCM opt.) | ● (Double Ratchet claim, opaque lib) | ● (QUIC TLS1.3) | ○ MVP (TLS+scrub; E2E Phase-2 opt.) |
| MMS | ◐ (lib) | ○ | ● (inherited messenger) | ◐ (needs default-role) | ● (lib) | ◐ (hand-built PDU) | ○ **dropped** (needs default role) |
| Default-SMS role | ○ | ○ | ● (required) | ○ (manual advice) | ◐ (soft-gated) | ○ | **○ NEVER (hard constraint)** |
| Notification forwarding / inline reply | ○ | ○ | ○ | ○ | ○ | ● (NLS+RemoteInput, OTP) | ○ MVP → Phase 3 (keys-only) |
| Call events/control | ◐ (missed-call webhook) | ○ | ○ | ○ | ○ | ● (state+answer/decline) | ○ → Phase 3 |
| Self-update (sideload) | ○ | ◐ (direct flavor) | ○ | ○ | ○ | ● (signed feed, hash-verified) | ● (direct flavor, SHA-256) |
| Works without Google services | ○ (FCM mandatory) | ○ (own Firebase req.) | ◐ (LAN mode) | ◐ (SSE-only mode) | ● (AMQP, no FCM) | ● (QUIC/mDNS) | ● (WS primary) |
| LAN-only mode | ○ | ○ | ● (that's the product) | ● (local server) | ◐ | ● (LAN P2P) | ● (explicit opt-in) |
| Embedded dashboard | ● (Nuxt) | ● (Next.js) | ○ (in-app only) | ◐ (Swagger+in-app) | ○ | N/A (PC app) | ● (minimal, same binary) |
| Health monitoring | ◐ (heartbeat) | ● (sms-permission-status) | ○ | ● (symmetric /health) | ◐ (FGS counts) | ● (Connection Doctor) | ● (health screen + /healthz) |

## Table 3 — Category verdicts: best-in-class and Relay's position

| Category | Best [V] | Why (evidence) | Relay position |
|---|---|---|---|
| Architecture coherence | **capcom6** | pull-is-truth, FCM/SSE arbitration w/ double-delivery guard, local+cloud+private modes one codebase [CODE] | Adopts pull-truth + arbitration; drops 3-mode complexity → 1 self-host mode + flavors [P] |
| Delivery reliability | **TextBee** | marker-before-radio, leases, 30m/72h recovery, timeout→`unknown` never-resend [CODE] | Adopts wholesale + required idempotency (TextBee's is optional) [P] |
| Performance | **none measured [U]** | no benchmarks anywhere; TextBee Bull concurrency 10 + pacing waves; Deku prefetch=1 serializes per SIM [CODE] | Expect lightest server (Bun+SQLite, no Redis/Mongo hop) — **[U] until measured** vs §6 budgets |
| Scalability | **TextBee / httpSMS** (cloud queues) | Bull/Cloud Tasks + device pools; capcom6 constrained by in-process SSE + random device pick [CODE] | Single-process ceiling accepted MVP (account-scoped schema for later) [P] |
| Resource usage | **Traccar** (no server) for LAN; **DekuSMS** (no FCM polling) | APK-only; AMQP long-lived conn only [CODE] | 1 binary+1 file, no DB/Redis sidecars — beats all server projects [P]; FGS battery **[U]** |
| Size | **Traccar** | 358 LOC gateway delta; 7.6 MB APK [CODE] | Server minimal-dep Bun (ADR-009); Android multi-module — larger than Traccar, far smaller ops footprint than TextBee/httpSMS [P] |
| Security | **capcom6** (gateway) / **NectarLink** (pairing crypto) | JWT rotation+replay-revoke, 19 scopes, opt. E2E [CODE]; QR/SAS+Keystore sealing [CODE] | QR+SAS (NectarLink) + scoped hashed keys + rotation (capcom6) + SSRF/HMAC webhooks (TextBee); frozen-key & plaintext-secret patterns rejected [P] |
| Extensibility | **TextBee** ecosystem / **DekuSMS** endpoints | official JS/Python SDKs, MCP, n8n/Zapier; user RMQ/SMTP/FTPS targets [CODE] | OpenAPI-first + webhooks; SDKs later — weaker ecosystem day-1, stated honestly [P] |
| Maintainability | **capcom6** (structure) — all bus-factor 1 | modular Go+Kotlin, changelogs, docs site [CODE]; httpSMS Docker e2e tests w/ phone emulator [CODE] | Blueprint-first (this doc set), contract tests, deprecation-as-error CI [P] |
| Developer experience | **TextBee** hosted (~2 min claim) / **capcom6** local (toggle→curl) | [DOC] | Target <60s pairing, <5min first SMS — **[P]**, must beat capcom6-local on time-to-first-SMS |
| Deployment simplicity | **Traccar** (APK) → **capcom6** (compose) | TextBee/httpSMS need Firebase+SMTP+Turnstile+SQL [CODE] | `relay` binary + data.db; no account, no Firebase, no Docker required [P] |
| Android capability handling | **NectarLink** by a wide margin | NLS/RemoteInput/OTP/redaction, battery playbook, capability matrix [CODE] | Steal battery/health/self-update patterns; defer NLS/calls to Phase 3 [P] |
| Correctness of status loop | **TextBee / capcom6** | per-part aggregation, carrier-verdict nuance [CODE] | Per-part both dimensions, absorbing terminals (wire.md R3) [P] |
| Privacy | **capcom6** | server-side body hashing/retention, logs 501-by-design [CODE] | Retention scrub + never-log-bodies [P]; Deku unsalted address-hash = anti-pattern |

## Table 4 — Adopt / improve / avoid per project

| Project | Adopt | Improve on it | Avoid |
|---|---|---|---|
| httpSMS | wake-only FCM→pull-by-ID; atomic claim tx; per-phone pacing | add required idempotency (theirs untracked); durable phone outbox | plaintext secrets, Random-IV CFB, positional SIM, in-memory queue, 8-step vendor-heavy self-host |
| TextBee | marker-before-radio; claim+recovery+leases; pacing everywhere; device-link pairing; HMAC+SSRF webhooks | make idempotency mandatory; server-side inbound dedupe (absent); WS instead of mandatory Firebase | Firebase lock-in, body-in-FCM, SharedPrefs-as-DB, `?apiKey=`, plaintext webhook secret, dual send paths |
| Traccar | minimalism instinct; dual transport one send-util; slot+multipart | everything reliability/security (their delta is a demo, not a gateway) | fire-and-forget null intents, plaintext LAN, Jetty 8, fork-coupled messenger, ASM stripper |
| capcom6 | pull-is-truth + transport arbitration; scoped rotating credentials; symmetric health; retention hashing | modernize targetSdk 33→37; scrub plaintext prefs; kill vendor-upstream relay dependence | dual Fiber v2/v3, random device pick, silent PATCH swallowing, scope divergence local↔cloud |
| DekuSMS | broker-pull shape (no inbound port); ack-after-sent; provider-agnostic endpoints; FGS+WM supervision | fix status loop (absent), sid→subId bug; real idempotency | opaque short-SHA AAR core, plaintext AMQP, DEBUG creds, EXPORTED receiver, hijack-default-role onboarding |
| NectarLink | capability matrix + health UX; battery/OEM playbook; signed-feed update; SAS ceremony; state-sync self-heal | adapt to phone↔server: rotation/revocation (theirs static-forever) | Rust/UniFFI cost for client↔server, Elevated shell-helper (Play-forbidden), always-on posture, pre-1.0 pin freezes |

## How Relay outperforms each (claimed edges, honestly tiered)

- **vs httpSMS** [V-based]: idempotent send + durable phone outbox + Keystore secrets erase its top-3 weaknesses; one binary vs PG+Redis+Firebase stack. [U] startup/p95 budgets until benchmarked.
- **vs TextBee** [V]: same reliability discipline minus Firebase/Mongo/Redis; mandatory idempotency + server inbound dedupe close its verified gaps. Ecosystem (SDKs/MCP) is TextBee's real moat — Relay concedes phase 1 there.
- **vs Traccar** [V]: Traccar wins size/simplicity, loses every gateway guarantee (queue, reports, inbound, auth). Relay keeps its LAN shape as opt-in mode only.
- **vs capcom6** [V]: closest competitor. Relay wins ops weight (SQLite vs MySQL, 1 process vs 3 modes), modern targetSdk, no vendor relay. capcom6 wins today on completeness (E2E, MMS-ish, scopes maturity) — Relay catches up by roadmap, not day 1.
- **vs DekuSMS** [V]: verifiable core (no opaque AARs), working delivery loop, no broker to operate. Deku wins only on E2EE/default-role depth today.
- **vs NectarLink** [V]: not a competitor (no gateway surface) — Relay wins as gateway by existence; it wins Android-capability depth and Relay explicitly defers those features.

## Recommendation (final architecture)

Ship the blueprint as frozen (`blueprint/catalogs/wire.md` + ADRs): **Bun 1.5 server** (`Bun.serve` routes+WS pub/sub, `bun:sqlite` WAL queue via Drizzle, Zod validation, LogTape logging, `Bun.password` argon2id, interval-timer sweeper/webhooks, `bun build --compile`, minimal verified deps per ADR-009 — Hono evaluated and rejected as unneeded) + **Kotlin Android** (AGP 9.5.3/Kotlin 2.5.0, targetSdk 37, Compose M3, Room outbox/markers, DataStore+Keystore, system-service SmsManager per-subscription, FGS `specialUse`, OkHttp WS). Reliability core = TextBee (marker/claim/leases/pacing) + capcom6 (pull-truth/arbitration/retention) + NectarLink (pairing ceremony/battery/health/update), with every verified anti-pattern from Table 4 in RULEBOOK as NEVER rules. Sequence per REBUILD-GUIDE milestones 0–6; gate MVP on the e2e smoke + real-device matrix; treat all performance claims as hypotheses until §6 budgets are measured.
