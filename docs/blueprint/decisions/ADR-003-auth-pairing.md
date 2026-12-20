# ADR-003: Auth & pairing

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: QR pairing with one-time 128-bit secret (10m TTL, hashed at rest) + optional 6-digit SAS confirm (NectarLink ceremony pattern [CODE]); per-device opaque credential (rotatable/revocable, hashed); scoped API keys subset (sms:send/read, devices:read, webhooks:manage, admin); admin password argon2id via `Bun.password` [DOC §12]; NO JWT in MVP.
**Alternatives**: JWT pairs w/ rotation (capcom6 [CODE] — more moving parts, revocation needs jti store anyway in SQLite: opaque tokens give same guarantees simpler); frozen Ed25519 mTLS peer keys (NectarLink — no rotation/multi-tenant enrollment [CODE]); Basic-only (capcom6 superuser asymmetry [CODE] — rejected).
**NectarLink verdict**: adopt ceremony, not static-key form (multi-device server enrollment needs rotation/revocation).
**Consequences**: mTLS client certs Phase 2 optional (Bun.serve supports requestCert [DOC §12]).
