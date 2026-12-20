# FLOW.boot-update

SHA: n/a (greenfield) · Entry points: `EP.boot`, `EP.self-update`, `EP.health`, `EP.retention-tick` · Concern: CC-06, CC-08

`EP.retention-tick`: daily Bun.cron job (UNIT.server-store §6) scrubs bodies → hashes post-retention and purges expired idempotency/pairing rows; runs inside server process, no external effect.
`EP.sweeper-tick`: 30s interval timer (wire.md §Sweeper; Bun.cron ≥1min only, ADR-009) — lease expiry, sending-timeout→unknown, TTL expiry, scheduled doorbell.

Boot: BOOT_COMPLETED/MY_PACKAGE_REPLACED receiver → start FGS if allowed else expedited WorkManager pull + reconnect (UNIT.android-connection §7, [UNVERIFIED] on-device check milestone 4). Retry schedules persist in Room/WorkManager (survive reboot).

Self-update (direct flavor only): daily check signed feed (HTTPS JSON: version, APK URL on same GitHub release, SHA-256) → download to temp → verify SHA-256 + size cap → verify APK signing cert == current app signer (PackageInstaller also enforces) → PackageInstaller session install (user confirm unless previously self-installed) [PROPOSED simplified from NectarLink dual-signed feed [CODE]; feed signing key = Phase 2 if threat model demands]. Play/F-Droid flavors: no updater code (build assert, NectarLink check-store-build pattern [CODE]).

Health: `EP.health` GET /healthz {status, version, db:ok} 200/503.
