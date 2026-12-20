# ADR-005: API design & webhooks

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: REST `/v1` + OpenAPI generated from UNIT.protocol schemas (Bun has no built-in OpenAPI [DOC §13 UNVERIFIED-absence → generate ourselves]); WS for phone doorbell + dashboard live feed (same Bun.serve pub/sub [DOC §12]); webhooks HMAC-SHA256 `t,v1` + stable delivery-id + budget retries + SSRF pin-IP; SSE rejected (WS covers both audiences).
**Alternatives**: SSE for dashboard (capcom6 [CODE] — second transport); JWT-Bearer webhook signing (httpSMS [CODE] — plain HMAC is receiver-friendlier); device-executed webhooks (capcom6 — server-exec chosen: stable power/network).
