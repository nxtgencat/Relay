# UNIT.server-store — SQLite schema & migrations

SHA: n/a (greenfield) · Prerequisites: `protocol.md` · Critical: CC-08

1. **Purpose**: sole persistence layer. `bun:sqlite` [DOC §12], WAL (`PRAGMA journal_mode=WAL; synchronous=NORMAL`), one file `CFG.db_path`.
2. **Boundaries**: no HTTP, no business rules beyond constraints/defaults. All SQL here; domains call typed functions.
3. **Data model**: `DB.*` tables — full DDL in catalogs/data-model.md. Keys: messages PK uuid text; unique `(account_id,idempotency_key)`; unique `(device_id,dedupe_key)` inbound; indexes on `(state, scheduled_at)`, `(account_id, created_at)`.
4. **Public interface**: repository functions per domain: `MessagesRepo`, `DevicesRepo`, `KeysRepo`, `WebhooksRepo`, `IdemRepo`, `SettingsRepo`. Transactions: Drizzle `bun-sqlite` driver over the single `bun:sqlite` handle opened `strict:true` (ADR-009; sync tx API [DOC §12]), repositories below own all SQL via Drizzle; prepared-statement cache on; claim txs `BEGIN IMMEDIATE` (T6).
5. **Migrations**: numbered SQL files `migrations/0001_init.sql…` embedded via `Bun.file` import attributes / compiled assets; applied on boot in tx guarded by `PRAGMA user_version`; backup `data.db.bak-<ts>` before each migration [PROPOSED].
6. **Retention** (`EP.retention-tick`, daily Bun.cron 03:17, as-built M5): terminal messages body→SHA-256 hash + phone mask `***`+last4 after terminal + `CFG.retention_days` (default 30, looped batches ≤10k/tick); idempotency rows purge via sweeper; webhook deliveries purge 90d; pairings/system stashes purged; nightly `VACUUM INTO` backup keep 7 with integrity verify.
7. **Config**: `CFG.db_path`, `CFG.retention_days`.
8. **Rules**: R-DB-001 migrations append-only; R-DB-002 every state transition in same tx as event row; R-DB-003 WAL checkpoint on graceful shutdown (macOS `-wal` cleanup note [DOC §12]).
9. **Edge cases**: corrupted file → boot fails loud with restore instructions (never auto-wipe); disk full → 503 `ERR.queue-backpressure` on writes; concurrent claim via single-writer tx + `busy_timeout=5000`.
10. **Tests**: migration up/down on fixtures; constraint tests; claim race under two connections.
11. **Rebuild notes**: build store FIRST (rebuild-guide milestone 1).
12. **Decisions**: ADR-004. **Source map**: rusqlite patterns NectarLink [CODE], capcom6 Room migrations [CODE].
