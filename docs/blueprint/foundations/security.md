# Foundation: security

SHA: n/a (greenfield) · Prerequisites: `../units/protocol.md`, `../units/server-devices.md`

| Control | Design [PROPOSED] | Evidence from refs |
|---|---|---|
| Transport | TLS everywhere; `CFG.lan_mode` opt-in HTTP warning | Traccar plaintext LAN = anti-pattern to avoid [CODE] |
| Pairing | QR one-time secret (128-bit, 10-min TTL, single-use) + optional 6-digit SAS confirm both sides (NectarLink pattern); server stores SHA-256(secret) only | TextBee device-links (hashed poll token) + NectarLink SAS [CODE] |
| Device credential | per-device random token `rt_dev_…`, shown once, SHA-256 lookup hash at rest, rotatable + revocable; WS force-disconnect on revoke | capcom6 JWT rotation/replay/revocation idea, simplified to opaque tokens (MVP) [INFERRED simpler] |
| API keys | scoped (`sms:send`, `sms:read`, `devices:read`, `webhooks:manage`, `admin`), hashed at rest, prefix+last4 display, revocable; never in query string | capcom6 19 scopes (adopt subset), TextBee `?apiKey=` = avoid [CODE] |
| Passwords | admin password via `Bun.password` argon2id, startup refuses empty/weak | Bun.password [DOC §12]; TextBee fail-fast JWT secret [CODE] |
| Phone secrets | token encrypted with Android Keystore AES-GCM key, `allowBackup=false` + backup/data-extraction excludes | all refs plaintext SharedPreferences = avoid [CODE ×5] |
| Webhooks | HMAC-SHA256 `t=<unix>,v1=<hex>` over `t.body`, 300s tolerance guidance, fresh each attempt, SSRF blocklist (private/reserved IPs, DNS-rebind check), timeout cap | TextBee signing+SSRF [CODE]; capcom6 8-char key too weak → 32-byte secret [CODE] |
| Message content | never logged; retention scrub hashes body after terminal+`CFG.retention_days` (capcom6 hashing worker) | [CODE capcom6] |
| Anti-replay | pairing single-use+TTL; WS auth per-connect; webhook timestamp; idempotency keys | — |

NectarLink mTLS verdict: adopt enrollment ceremony, NOT frozen Ed25519 peer keys; server-issued rotatable opaque credentials fit multi-device/multi-tenant server enrollment. Full rationale ADR-003. Optional mTLS client certs = Phase 2+ (`Bun.serve` `requestCert` [DOC §12]).
