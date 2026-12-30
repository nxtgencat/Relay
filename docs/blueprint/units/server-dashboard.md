# UNIT.server-dashboard — embedded web UI

SHA: n/a (greenfield) · Prerequisites: `server-api.md`

1. **Purpose**: minimal operator UI served by same binary: login, devices+pair QR, send test SMS, message log, API keys, webhooks. Small on purpose (mission guidance).
2. **Boundaries**: static assets embedded at compile (`Bun.build --compile` single binary [DOC §12]); no framework dependency — vanilla HTML/JS + fetch to `API.*` (dogfoods the scoped-key model via session cookie→admin scope).
3. **Data model**: none. Session = signed cookie (HMAC, server secret) 24h.
4. **Public interface**: `EP.dashboard` routes `/`, `/login`, `/assets/*`.
5. **Behavior**: login vs `CFG.auth_admin_password` (argon2id verify [DOC §12], rate-limited); QR rendered server-side as `qr_svg` in the create-pairing response (as-built M5 — secret is hash-only at rest); live updates via `WS.account-topic` (message.updated triggers list refetch) + 10s poll fallback.
6. **Rules**: R-DASH-001 dashboard uses same authz as API (no god-mode bypass); R-DASH-002 CSP `default-src 'self'`; no inline third-party scripts.
7. **Edge cases**: expired session → re-login preserving return path; WS down → poll fallback 10s.
8. **Tests**: smoke (login→pair→send test) in e2e; CSP header assertion.
9. **Rebuild notes**: build LAST (milestone 6); keep <100KB JS.
10. **Source map**: TextBee dashboard scope [CODE], httpSMS dashboard [CODE] — deliberately far smaller.
