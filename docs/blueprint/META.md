# META — Relay SMS Gateway blueprint

- Status: PHASE 1 DESIGN (no production code). Awaiting approval before build.
- Blueprint SHA basis: greenfield — no system SHA. Reference evidence pinned per-project below; proposed-system docs carry header `SHA: n/a (greenfield)`.
- Date: 2026-12-20. Output dir: `docs/blueprint/`. Synthesis: `../ARCHITECTURE.md`.

## Superpowers skills found (mission §0.1) and use

| Skill | Purpose | Used when |
|---|---|---|
| `using-superpowers` | skill routing | start (preloaded) |
| `brainstorming` | design before code | Phase 1 framing |
| `repo-architecture-blueprint` | this doc set | throughout |
| `writing-plans` | concrete build plan | after approval, before code |
| `subagent-driven-development` / `dispatching-parallel-agents` | fan-out research | research (sequential override: one subagent at a time) |
| `executing-plans` | plan execution | Phase 2 |
| `test-driven-development` | TDD | Phase 2 |
| `systematic-debugging` | failures | as needed |
| `verification-before-completion` | evidence before "done" | coverage script + audits |
| `requesting-code-review` / `receiving-code-review` | review per batch | per milestone |
| `using-git-worktrees` | isolation | Phase 2 |
| `finishing-a-development-branch` | integration | Phase 2 |
| `writing-skills` | packaging learnings | only if warranted (not planned) |

Also applied: `engineering-rulebook` (stack/architecture rules). Conflicts: mission asked parallel sub-agents; user override "one subagent at a time" wins — research ran sequentially.

## Reference evidence (pinned, read-only clones in /tmp/opencode/relay-refs)

| Project | Canonical URL | Pinned SHA | Notes file |
|---|---|---|---|
| httpSMS | github.com/NdoleStudio/httpsms | `636a2fcf9bef746bc04a10ddae3309a4335807b7` | `.cache/research-httpsms.md` |
| TextBee | github.com/textbee/textbee (301 from vernu/textbee) | `4f47601d12eb98deb243345b7ec67b7cf46b6be3` | `.cache/research-textbee.md` |
| Traccar SMS Gateway | github.com/traccar/traccar-sms-gateway | `216a8ae363ca00ba03be2ecd1ed33a28c30f4c4d` | `.cache/research-traccar.md` |
| capcom6 Android | github.com/capcom6/android-sms-gateway | `c93fad0398c4e7b9f8008d5035904ee8a3dd5d95` | `.cache/research-capcom6.md` |
| capcom6 Server | github.com/android-sms-gateway/server (301 from capcom6/sms-gateway) | `3ac1bf4c5232768117715c5f011bcbdc2ab295bc` | `.cache/research-capcom6.md` |
| DekuSMS | github.com/dekusms/DekuSMS-Android | `20345f4e50d817497e2aa2ffa58a21eb6dbab279` | `.cache/research-dekusms.md` |
| NectarLink | github.com/thtbee/nectarlink | `d5134ef654249f10e1dd496a88202db54b091c3a` | `.cache/research-nectarlink.md` |
| Versions (Dec 2026) | official docs | observed 2026-12-20 | `.cache/research-versions.md` |

## Verified latest-stable stack (2026-12-20, primary sources)

| Item | Version |
|---|---|
| AGP / Gradle / JDK | 9.5.3 / 9.9.4 (min 9.6.0) / 17 |
| Kotlin (+Compose compiler plugin, bundled since 2.0) | 2.5.0 |
| compileSdk / targetSdk / minSdk | 37 / 37 (Play floor 36 from 2026-08-31) / 24 |
| Bun | 1.5.0 (2026-12-18) |
| AndroidX | core 1.20.0 · activity-compose 1.13.1 · Compose BOM 2026.12.00 · Material3 1.5.0 · Room 2.8.5/Room3 3.0.3 (spike decides, ADR-009) · DataStore 1.3.0 · WorkManager 2.12.0 · Navigation 2.10.2 · Lifecycle 2.11.1 |
| OkHttp / kotlinx-serialization / coroutines | 5.5.1 / 1.13.0 / 1.11.0 |
| Server libs (verified Dec 2026, ADR-009) | Zod 4.6.7 · zod-openapi 6.0.3 · Drizzle 0.45.4 (+kit 0.31.11 dev) · LogTape 2.4.3 · uqr 0.1.3 · libphonenumber-js 1.13.19 |
| Android libs (verified Dec 2026, ADR-009) | CameraX 1.7.0 · ZXing core 3.6.0 · libphonenumber-android 9.0.40 · Robolectric 4.18.1 · Turbine 1.2.1 |
| Tooling (verified Dec 2026, ADR-009) | Bun built-ins `bun lint`/`bun fmt`/`bun check` (1.5) · lefthook 2.3.3 · ktlint 2.0.0 · k6 v2.4.0 · VitePress 1.6.4 |

## Glossary (repo vocabulary, used throughout)

| Term | Meaning |
|---|---|
| Relay | working title of new system: Android app + Bun server |
| Account | tenant owning devices, API keys, webhooks (self-host default: one seeded admin account) |
| Device | paired Android phone; identity = server-issued `device_id` (UUID) |
| Claim | phone atomically takes pending outbound messages from server (pull model, `pull-is-truth`) |
| Marker | durable phone-side Room row written BEFORE radio call; existing marker ⇒ never re-send by radio |
| Doorbell | WS wake frame carrying only `event=+:ids`, never body (no Google push ever — R-GOOGLE-001) |
| Uplink | phone→server reports: sent/delivered/failed, inbound SMS, heartbeat |
| Radio-attempted | marker state ≥ `radio_attempted`: SMS may have left phone; outcome `unknown` until report |

## Confidence legend

`[CODE]` read in pinned source · `[DOC]` stated in docs/official pages · `[INFERRED]` deduced (basis stated) · `[UNVERIFIED]` could not verify (reason stated). `[PROPOSED]` = Relay design decision (this blueprint), not a claim about references.

## Counts

Filled by coverage script run — see COVERAGE.md footer and final report.
