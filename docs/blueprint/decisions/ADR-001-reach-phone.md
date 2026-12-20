# ADR-001: How the server reaches a sleeping phone

SHA: n/a (greenfield) · Status: PROPOSED

**Decision (SUPERSEDES FCM-optional draft — user constraint 2026-12-20: no Google services, never default SMS app)**: persistent outbound WebSocket (phone-initiated) doorbell + pull-on-connect; WorkManager periodic pull (min 15m) as fallback. **No FCM/Firebase/Play-services in any build.** Only permitted future doorbell: UnifiedPush via a non-Google distributor (e.g. ntfy), if ever needed.
**Alternatives**: FCM anything (TextBee/httpSMS — requires Firebase project even self-hosted [CODE]; excluded by constraint); polling-only (battery/latency); on-device HTTP server (Traccar/capcom6-local — LAN exposure, no reachability behind NAT [CODE]); persistent WS only (single point: OEM kill → no wake at all, hence pull fallback).
**Why**: works with zero Google services, no inbound port/NAT, degrades gracefully; WS doorbell latency <1s while connected; FGS `specialUse` type (never `dataSync` capped/banned [DOC §3-4]).
**Consequences**: FGS battery cost must be measured (perf budget); OEM killers → 15m pull worst case — accepted, surfaced in onboarding/health UI. `specialUse` is an OS-level type (no Play declaration needed sideload/F-Droid).
