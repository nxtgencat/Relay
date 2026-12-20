# ADR-008: No shared core code

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: NO Kotlin Multiplatform, NO Rust+UniFFI. Shared artifact = `protocol/v1/` JSON Schemas + golden fixtures + contract tests both sides.
**Alternatives considered**: Rust core (NectarLink [CODE] — dividend was one implementation for phone+PC peers; Relay server can't embed phone core → cost without benefit; 7.8k-line FFI + build pin cascade evidenced); KMP (Android-only client + Bun server share nothing at runtime; DTO duplication is small and contract-tested).
**Revisit trigger**: second native endpoint sharing engine, or protocol complexity outgrowing fixtures.
