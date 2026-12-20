# UNIT.protocol — shared wire contract

SHA: n/a (greenfield) · Prerequisites: `../META.md`

1. **Purpose**: single versioned contract for REST, WS frames, webhook payloads. Lives in repo `protocol/v1/` as JSON Schema files + human MD; Kotlin DTOs and Bun validators DERIVE from same schemas (contract tests run both sides [PROPOSED]). No shared runtime code (ADR-008).
2. **Versioning**: `/v1` URL + WS frame `v:1`; additive fields only within v1; breaking → v2 alongside.
3. **Schemas**: `MessageSendRequest{to, body, device_id?, subscription_ref?, scheduled_at?, ttl_seconds?, client_ref?}` (idempotency via header), `Message{...state}`, `ClaimRequest{max, subscription_hint?}`, `ReportRequest{event: radio_started|sent|delivered|failed, parts:[{index,result,error_code}], at}`, `InboundRequest{dedupe_key, from, body, sub_ref, received_at}`, `HeartbeatRequest{battery, sims[], app_version}`, `WebhookEvent{type, at, data}`.
4. **Phone numbers**: E.164 validated server+phone (libphonenumber-js `max` server-side, libphonenumber-android on phone — ADR-009); store normalized E.164 + display form.
5. **Errors**: `ERR.*` envelope `{error:{code,message,details?}}` identical all transports.
6. **Rules**: R-PROTO-001 unknown fields ignored (forward-compat); R-PROTO-002 timestamps epoch-ms UTC ints; R-PROTO-003 state enum strings are contract (change = major discussion).
7. **Tests**: golden JSON fixtures shared server/phone test suites; schema validation both sides.
8. **Rebuild notes**: write schemas FIRST (milestone 0) — everything references them.
9. **Source map**: capcom6 client-go shared types (drift risk — we add contract tests they lack [CODE/INFERRED]).
