# Catalog: config

SHA: n/a (greenfield)

| ID | Env | Default | Effect |
|---|---|---|---|
| `CFG.port` | PORT | 8080 | listen port |
| `CFG.host` | HOST | 0.0.0.0 | bind |
| `CFG.db_path` | RELAY_DB | ./data.db | SQLite file |
| `CFG.auth_admin_password` | RELAY_ADMIN_PASSWORD | (required non-LAN) | dashboard admin; argon2id |
| `CFG.tls_cert_file` / `CFG.tls_key_file` | RELAY_TLS_CERT/KEY | unset | Bun.serve tls file contents |
| `CFG.lan_mode` | RELAY_LAN_MODE | false | allow HTTP; loud warning |
| `CFG.public_url` | RELAY_PUBLIC_URL | derived | QR payload server_url |
| `CFG.retention_days` | RELAY_RETENTION_DAYS | 30 | body scrub after terminal |
| `CFG.message_ttl_seconds` | RELAY_MSG_TTL | 3600 | unclaimed expiry window |
| `CFG.max_send_attempts` | RELAY_MAX_SEND_ATTEMPTS | 3 | claim→radio attempts |
| `CFG.webhook_timeout_ms` | RELAY_WEBHOOK_TIMEOUT_MS | 10000 | per-attempt timeout |
| `CFG.log_level` | RELAY_LOG_LEVEL | info | JSON logs |
| `CFG.webhook_master_key` | RELAY_WEBHOOK_MASTER_KEY | unset→generate into DB.settings | AES-GCM key for webhook secrets (wire.md) |
| `CFG.session_secret` | RELAY_SESSION_SECRET | unset→generate into DB.settings | dashboard cookie HMAC key |
| `CFG.sms_per_minute_default` | RELAY_SMS_PER_MINUTE | 30 | default per-device pacing; per-device override in devices row via heartbeat config |

Android: DataStore prefs (server_url, flags, pacing override) — no env. FGS subtype property fixed in manifest.
