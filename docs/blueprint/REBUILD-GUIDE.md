# REBUILD-GUIDE — build Relay from empty repo using only these docs

SHA: n/a (greenfield)

| Milestone | Build | Docs | Done when |
|---|---|---|---|
| 0 | Repo skeleton + spikes: `protocol/v1/` schemas + golden fixtures; server tsconfig; Android gradle (AGP 9.5.3, Kotlin 2.5.0, SDK 37/37/24). Spikes (ADR-009): TS-latest×drizzle-kit peers, Scalar/libphonenumber `--compile` embedding, Room2-vs-Room3 (newer stable wins if passes), Robolectric API-37 shadows, ktlint-vs-Kotlin-2.5 grammar, `Bun.SQL` SQLite adapter vs Drizzle sync-tx model (T6) | units/protocol.md, META versions, ADR-009 | fixtures validate both sides (stub); spike results recorded in ADR-009 addendum |
| 1 | Server store: migrations 0001.., repos, `bun test` constraint/race tests | units/server-store.md, catalogs/data-model.md | claim-race test green |
| 2 | Server messages+devices+api (no dashboard): send/claim/report/pairing/keys; OpenAPI gen | units/server-*.md, catalogs/api.md, flows/outbound-send.md+pairing.md | curl smoke vs fake phone client |
| 3 | Android data+telephony: Room queues/markers, SmsManager send, receivers, error map | units/android-data.md+android-telephony.md | emulator SMS send w/ marker test |
| 4 | Android connection: FGS specialUse, WS client, WorkManager pull/uplink, ON-device FGS/boot verification, health screen | units/android-connection.md+android-app.md, flows/reconnect-recovery.md | real-device: kill app → ≤15m pull heals; battery %/day measured |
| 5 | Webhooks + retention + dashboard | units/server-webhooks.md+server-dashboard.md | signed delivery + SSRF tests green |
| 6 | Hardening: flavors (direct/fdroid builds only — no Play, no Google deps, no ROLE_SMS; build asserts), self-update, perf-budget measurement, CI deprecation gate | decisions/ADR-007, testing/strategy.md | e2e smoke: start→pair→curl→delivery→webhook |

Order rationale: store/state-machine risk first (pure logic, TDD), radio second (hardware variance), UI last. Each milestone ends with `verification-before-completion` + code review.
