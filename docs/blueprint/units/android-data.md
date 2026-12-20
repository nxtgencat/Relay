# UNIT.android-data — Room outbox, prefs, secrets

SHA: n/a (greenfield) · Prerequisites: `protocol.md` · Critical: CC-05

1. **Purpose**: durable phone state surviving process death. `UNIT.android-telephony`/`android-connection` depend on it; UI depends via connection only.
2. **Stack** [PROPOSED]: Room line by milestone-0 spike (ADR-009): Room3 3.0.3 if KSP/migration spike passes on Kotlin 2.5/compileSdk 37, else Room 2.8.5 — newer stable wins when proven; KSP, migrations exported schemas either way; DataStore 1.3.0 for non-secret prefs (server URL, flags); secrets NOT in either plaintext.
3. **Schema** (`DBR.*`, catalogs/data-model.md): `markers(message_id PK, state, sub_ref, updated_at)`, `outbox(claimed messages awaiting radio)`, `inbound_queue(dedupe_key PK, payload json, attempts, next_at)`, `uplink_queue(id, kind, payload json, attempts, next_at)`.
4. **Secrets**: device credential encrypted AES-256-GCM with Android Keystore key (alias `relay.device.v1`, non-exportable), ciphertext in DataStore; `allowBackup=false`, data-extraction rules exclude all domains (TextBee backup-exclude pattern [CODE]).
5. **Rules**: R-DATA-001 marker tx before radio (caller responsibility, enforced by API `markRadioAttempted()` returning false if exists); R-DATA-002 queues ordered by `next_at, rowid`; R-DATA-003 purge terminal uplink/inbound rows after server ACK (2xx), keep markers ≥30d.
6. **Edge cases**: Room migration failure → crash with exported schema in CI catches; storage full → surface in health screen, stop claiming.
7. **Tests**: Robolectric Room tests; marker idempotency; queue ordering/backoff schedule.
8. **Rebuild notes**: milestone 2 (before telephony).
9. **Source map**: capcom6 Room queues [CODE], TextBee marker store [CODE], DekuSMS SQLCipher (evaluated, rejected MVP: complexity [INFERRED]).
