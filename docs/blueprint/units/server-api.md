# UNIT.server-api — HTTP/WS router & auth

SHA: n/a (greenfield) · Prerequisites: `protocol.md`, `server-store.md`

1. **Purpose/boundaries**: owns `Bun.serve` routes, WS upgrade, auth middleware, validation, error envelope. Never owns state-machine logic (delegates to `UNIT.server-messages`) or SQL (delegates to store).
2. **Position**: inbound edge. Deps: server-messages, server-devices, server-webhooks, server-store. Reverse deps: none.
3. **Data model**: none (stateless per request; WS connection map in-memory `device_id → ws`).
4. **Public interface**: all `API.*` routes (catalogs/api.md); WS topics `WS.*`. Errors `ERR.*` envelope `{error:{code,message}}`. Idempotency handled in messages unit; API layer passes key through.
5. **Behavior**: routes object (Bun ≥1.2.3 [DOC versions §12]) + `fetch` fallback; auth order: device token (phone routes) → scoped API key (`Authorization: Bearer` or `x-api-key`, NEVER query) → admin session cookie (dashboard). WS: `websocket.data={deviceId}` pattern (generic-param form removed [DOC §12]).
6. **Events**: publishes `WS.evt-message`/`WS.evt-device` to `WS.account-topic`.
7. **Config**: `CFG.port/host/tls_*/lan_mode/log_level`.
8. **Extension**: new route = add schema in protocol + handler + OpenAPI regen + test.
9. **Rules**: R-API-001 never accept credentials in query; R-API-002 validate every boundary (schema before handler); R-API-003 log redacted.
10. **Edge cases**: malformed JSON→400; body >64KB→413; WS slow consumer→drop+rely on pull.
11. **Tests**: contract tests per route; auth matrix (scope×route); WS claim integration.
12. **Rebuild notes**: Zod schemas (ADR-009) parsed fail-closed at boundary — no hand validator. Spec generated via zod-openapi.
13. **Decisions**: opaque tokens vs JWT — ADR-003 (simpler revocation). **Source map**: refs TextBee auth guard [CODE], httpSMS envelope [CODE].
