# ADR-002: Message state machine & idempotency

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: server states `pending→claimed→sending→sent→delivered|failed|unknown|expired|cancelled` (UNIT.server-messages); client `Idempotency-Key` REQUIRED on send, unique per account, fingerprint-checked (409 inflight/422 reused); phone marker-before-radio = at-most-once radio; ambiguous timeout → `unknown`, never blind-resend; inbound dedupe_key unique both ends.
**Alternatives**: optional idempotency (TextBee — duplicate POST risk remains when absent); ext-id unique (capcom6 — similar, we also fingerprint); at-least-once radio retry (duplicate SMS = user-visible cost — rejected).
**Consequences**: clients must supply key (documented DX cost, mitigated by SDK examples); `unknown` needs operator UX (dashboard badge + webhook).
