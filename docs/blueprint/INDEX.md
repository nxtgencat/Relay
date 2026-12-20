# INDEX — Relay blueprint (start here)

SHA: n/a (greenfield)

Reading order: `../ARCHITECTURE.md` (synthesis + comparison) → this index → `INVENTORY.md` → units → flows → catalogs → ADRs → RULEBOOK → REBUILD-GUIDE.

| Doc | One-line summary |
|---|---|
| `META.md` | pins, versions, skills, glossary |
| `INVENTORY.md` | every ID in the proposed system |
| `COVERAGE.md` | ID → doc location (script-verified 100%) |
| `CRITICAL-CONCERNS.md` | CC-01..08 register → mandatory flows |
| `architecture/system-context.md` | actors, trust boundaries (C4 L1) |
| `architecture/containers.md` | server/phone/DBs (C4 L2) |
| `architecture/deployment.md` | self-host modes, TLS, flavors |
| `foundations/security.md` | pairing, keys, webhook signing, SSRF |
| `foundations/reliability.md` | pull-is-truth, marker, retries |
| `foundations/ops-config.md` | logging, config, rate limits, cron |
| `units/server-api.md` · `server-messages.md` · `server-devices.md` · `server-webhooks.md` · `server-store.md` · `server-dashboard.md` | Bun server units |
| `units/android-app.md` · `android-connection.md` · `android-telephony.md` · `android-data.md` | Kotlin phone units |
| `units/protocol.md` | shared wire contract |
| `flows/*.md` | 7 end-to-end flows (every entry point traced) |
| `catalogs/api.md` `ws-events.md` `config.md` `errors.md` `data-model.md` `wire.md` | generated/reference tables; **wire.md = frozen spec resolving units conflicts** |
| `decisions/ADR-00*.md` | 9 decision records (ADR-009 = libs/tooling) |
| `testing/strategy.md` | test plan incl. real-device-only list |
| `RULEBOOK.md` | MUST/NEVER rules (R-CC-*, R-DEP-001...) |
| `REBUILD-GUIDE.md` | milestone build order from empty repo |
| `AGENTS.md` / `UPDATE.md` | keep-alive rules for future agents/changes |

Any fact within two hops: INDEX → unit/catalog → flow/ADR.
