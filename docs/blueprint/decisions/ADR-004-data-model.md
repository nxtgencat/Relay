# ADR-004: Data model (SQLite)

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: single SQLite file (WAL, synchronous=NORMAL), numbered SQL migrations via `PRAGMA user_version`, backup-before-migrate; tables in catalogs/data-model.md; append-only `DB.message_events`; retention scrub (body→hash) after terminal+30d default; job queue = table rows + interval-timer drain (no Redis/Bull; amended by ADR-009: Drizzle access layer, Bun.cron only ≥1min).
**Alternatives**: Postgres (httpSMS — ops burden vs goal); Mongo+Redis (TextBee — two services); in-memory queue (httpSMS emulator flaw [CODE]).
**Consequences**: single-process MVP ceiling (~hundreds phones) accepted; schema account-scoped for later horizontal path.
