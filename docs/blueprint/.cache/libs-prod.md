# Production tooling research — Relay (Dec 2026)

SHA: n/a (greenfield) · Basis: META.md stack pins, testing/strategy.md, REBUILD-GUIDE.md,
decisions/ADR-007-distribution.md (read before research). Method: every version below was
checked 2026-12-20 against the linked primary source (GitHub release/API, npm registry,
official docs, plugin portal) — nothing from memory. `[DOC]` = source states it;
`[UNVERIFIED]` = could not confirm on a primary source (reason in line);
`[PROPOSED]` = Relay choice, not a claim about references.

## Hard-constraint interpretation (applies to every verdict below)

- **No Google services** = no Play Services/Firebase/Play distribution/default-SMS anywhere
  in app or build path (ADR-007). GitHub-hosted runners are Microsoft CI infra, not a Google
  service — acceptable, but pinned (see §1 risks). Android SDK/AndroidX/AOSP tooling is
  Google-*published* open source that the F-Droid buildserver also requires; it is not a
  runtime Google service and no GMS artifact may enter the APK (ADR-007 build asserts).
  Emulator system images must be AOSP `default`, never `google_apis*`/Play images (§1).
- OSV-Scanner and release-please are Google-org OSS tools (not services); only their
  fit is judged, but both send CI-time network queries (osv.dev) — noted where relevant.
- **Latest stable only**: alpha/beta/canary lines are named only to reject/defer them.
- F-Droid-compatible: nothing proprietary or SaaS-required in the *build path* (signing,
  building, testing). SaaS that only *reports* is still rejected where a local equivalent exists.

---

## 1. CI — GitHub Actions: runners + Bun/Android jobs

- **Runner label `ubuntu-24.04` (pin it)** — `ubuntu-latest` began migrating 24.04→26.04
  2026-10-19…11-19 [DOC](https://github.blog/changelog/2026-09-17-ubuntu-26-generally-available-and-latest-migration);
  standard x64 Linux label = 4 CPU/16 GB public repos [DOC](https://docs.github.com/en/actions/reference/runners/github-hosted-runners);
  Linux runners give SDK hardware acceleration, arm64 labels are the wrong choice for emulator jobs [DOC](https://docs.github.com/en/actions/reference/runners/github-hosted-runners).
  Image 20261129.29.1 pre-installs build-tools 37.0.0 and platforms `android-37.0 (rev 2)`,
  `android-37.1`, `android-37.2` [DOC](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md).
  **Verdict: ADOPT pinned `ubuntu-24.04`** — an unpinned `latest` would silently change OS mid-release.
- **actions/checkout v7.0.1 (2026-07-20)** [DOC](https://github.com/actions/checkout/releases/tag/v7.0.1) · MIT (repo `LICENSE`) · **ADOPT** — pin by full version tag so Dependabot (§7) proposes bumps.
- **oven-sh/setup-bun v2.2.0 (2026-03-14)** [DOC](https://github.com/oven-sh/setup-bun/releases/tag/v2.2.0) · MIT · **ADOPT** with `bun-version: 1.5.0` (META pin) — the action is only as reproducible as the pinned runtime version.
- **actions/setup-java v6.3.0 (2026-11-14)** [DOC](https://github.com/actions/setup-java/releases/tag/v6.3.0) · MIT · **ADOPT** `distribution: temurin, java-version: 17` (META JDK pin; note v6.3.0 makes the PR problem-matcher opt-in [DOC same release]).
- **gradle/actions (setup-gradle) v6.5.0 (2026-12-11)** [DOC](https://github.com/gradle/actions/releases/tag/v6.5.0) · MIT per repo `LICENSE` (which notes a vendor component under separate terms) · **ADOPT** wrapper-validation + Gradle-user-home cache, Develocity features **off** — earns its place by checksum-verifying the wrapper instead of hand-rolled caching.
- **actions/upload-artifact v7.0.2 (2026-10-07)** [DOC](https://github.com/actions/upload-artifact/releases/tag/v7.0.2) · license [UNVERIFIED] (not fetched from primary source) · **ADOPT** for test/lint report artifacts only (never signing keys).
- **actions/download-artifact v8.0.2 (2026-10-07)** [DOC](https://github.com/actions/download-artifact/releases/tag/v8.0.2) · license [UNVERIFIED] · **ADOPT-LATER** only if jobs split across runners.
- **actions/cache v6.1.0 (2026-06-26)** [DOC](https://github.com/actions/cache/releases/tag/v6.1.0) · license [UNVERIFIED] · **REJECT** — duplicates setup-gradle caching; two cache owners corrupt restore logic.
- **actions/setup-node v7.2.0 (2026-12-02)** [DOC](https://github.com/actions/setup-node/releases/tag/v7.2.0) · license [UNVERIFIED] · **ADOPT-LATER**, docs job only (§16) — the server job must never depend on Node.
- **ReactiveCircus/android-emulator-runner v2.38.0 (2026-07-05)** [DOC](https://github.com/ReactiveCircus/android-emulator-runner/releases/tag/v2.38.0) · Apache-2.0 (repo `LICENSE`) · **ADOPT-LATER** for a scheduled (not per-PR) emulator job with AOSP `default` system image — per-PR emulator minutes buy nothing the JVM suites don't already prove.
- **softprops/action-gh-release v3.1.0 (2026-12-19)** [DOC](https://github.com/softprops/action-gh-release/releases/tag/v3.1.0) · license [UNVERIFIED] · **ADOPT** in the tag-triggered release job (§17) — one action instead of hand-written `gh release create` + asset loops.
- **Version-pinned raw binaries instead of actions** for OSV-Scanner/Betterleaks/k6/Changie (§7/§8/§10/§17), checksum-verified in-script · **ADOPT** [PROPOSED] — removes third-party-action supply-chain surface from the security gate itself.

⚠️ **API-37 runner risk**: the 24.04 image lists platform dirs as `android-37.0`/`37.1`/`37.2`,
and an open runner-images issue reports builds asking for `android-37` failing against it
[DOC](https://github.com/actions/runner-images/issues/13859). Milestone-0 spike must run
`sdkmanager "platforms;android-37" "build-tools;37.0.0"` explicitly and prove `compileSdk 37` resolves.

## 2. Single `ci` gate composition

No new tool. [PROPOSED] one aggregator — `bun run ci` on the server side invoking a checked-in
shell gate (`scripts/ci.sh`) — composing exactly what testing/strategy.md already mandates,
so local pre-push (§5) and CI can never drift:

1. `biome check` (format+lint, deprecation rules as errors) · 2. server typecheck ·
3. `bun test` · 4. `bun audit` + OSV-Scanner (§7) · 5. Betterleaks scan (§8) ·
6. license allowlist check (§9) · 7. OpenAPI⊆schemas + golden-fixture validation (§14) ·
8. Android: ktlint + detekt(if §4 spike passes) + `./gradlew lint` warnings-as-errors ·
9. Android unit tests + `assembleDirect` + `assembleFdroid` (both flavors, REBUILD-GUIDE milestone 6) ·
10. build asserts: no Google-service deps, no `ROLE_SMS` components (ADR-007) ·
11. blueprint coverage/doc-sync script (§6, AGENTS.md rule).
Nightly/scheduled extras (never PR-blocking): emulator job (§1), Maestro flows (§12), k6 load (§10), k6 soak (§11).

- **Nx / Turborepo / Bazel** — not version-checked, deliberately: **REJECT** — a two-package repo with one shell gate needs no task-graph orchestrator; every added layer is a new place for the gate to silently no-op.

## 3. TS formatting/linting — Biome vs oxlint vs ESLint

- **Biome `@biomejs/biome` 2.6.11 (2026-12-12)** [DOC](https://github.com/biomejs/biome/releases/tag/@biomejs/biome%402.6.11) · MIT OR Apache-2.0 (npm metadata) · **ADOPT as the only TS/JSON formatter+linter** — one Rust binary replaces ESLint+Prettier config sprawl for a Bun server with no React plugin needs.
- **oxlint 1.98.0 (2026-12-14)** [DOC](https://github.com/oxc-project/oxc/releases/tag/oxlint_v1.98.0) · MIT (npm) · **REJECT as primary, ADOPT-LATER as add-on** — lint-only (its formatter oxfmt is still labelled Beta by Oxc [DOC](https://oxc.rs/)), so adopting it now means running two toolchains; its type-aware linting is the trigger to revisit if Biome rule coverage gaps appear.
- **ESLint 10.17.0 (2026-12-11)** [DOC](https://eslint.org/blog/2026/12/eslint-v10.17.0-released/) · MIT · **REJECT** — heaviest config/plugin surface of the three and still formatter-less; keep only as documented fallback if a required rule class never lands in Biome.

## 4. Kotlin linting — ktlint / detekt / Android Lint

- **Android Lint (ships with AGP 9.5.3, META pin)** — run via `./gradlew lint`, configure `warningsAsErrors`/`abortOnError` in the `lint {}` DSL [DOC](https://developer.android.com/studio/write/lint) · **ADOPT** — it is the only one of the three that understands Android manifests/resources/APIs, and the strategy already requires deprecation-as-error, which Lint expresses natively.
- **ktlint 2.0.0 (2026-12-07)** [DOC](https://github.com/ktlint/ktlint/releases/tag/2.0.0) · MIT (distro package metadata) · **ADOPT** as formatter+style linter — note the coordinated move off Pinterest: Maven coordinates changed `com.pinterest.ktlint`→`io.github.ktlint.core`, with a bridge `1.9.0-FINAL` (2026-12-08) published on the old coordinates [DOC same release]; Gradle-plugin version compatibility with Gradle 9.9.4/Kotlin 2.5.0 is **[UNVERIFIED]** and is a milestone-0 spike item.
- **detekt — latest stable 1.23.8 (2025-02-21)** [DOC](https://github.com/detekt/detekt/releases/tag/v1.23.8) · Apache-2.0 (repo `LICENSE`) · **REJECT the stable line** — its own compatibility table pairs 1.23.8 with Kotlin 2.0.21/AGP 8.8.1/Gradle 8.12.1 [DOC](https://github.com/detekt/detekt/blob/main/README.md), i.e. a generation behind the META stack.
- **detekt 2.0.0-alpha.8 (2026-12-11, pre-release)** [DOC](https://github.com/detekt/detekt/releases/tag/v2.0.0-alpha.8) · Apache-2.0 · **ADOPT-LATER** — alpha.8 is built for exactly Kotlin 2.5.0/Gradle 9.9.4/AGP 9.5.3 [DOC same release], but the project itself warns further breaking changes are expected before stable; adopt only after a spike proves the Gradle plugin runs green on this stack, and re-pin per alpha.

## 5. Pre-commit hooks — lefthook vs husky vs pre-commit framework

- **lefthook 2.3.3 (2026-12-14)** [DOC](https://github.com/evilmartians/lefthook/releases/tag/v2.3.3) · MIT · **ADOPT** — a single dependency-free Go binary runs staged-file Biome/ktlint/Betterleaks checks in parallel for a repo containing neither a Node-only nor a Python-only contributor path; its 2.3.3 telemetry is opt-in/build-tagged [DOC same changelog], keep it off (§25).
- **husky 9.1.7 (2024-11-18)** [DOC](https://github.com/typicode/husky/releases/tag/v9.1.7) · MIT · **REJECT** — no release in two years, Node `prepare`-script install path, and no built-in staged-file filtering (needs lint-staged, a second tool).
- **pre-commit framework v4.7.0 (2026-10-13)** [DOC](https://github.com/pre-commit/pre-commit/releases/tag/v4.7.0) · MIT · **REJECT** — excellent for Python repos, but here it forces a Python runtime + per-hook env construction to run two commands lefthook runs natively.

## 6. Hygiene / doc-sync scripts approach

- **Checked-in scripts, no framework** [PROPOSED]: the AGENTS.md coverage script (doc↔code sync, same-change rule), a `scripts/ci.sh` gate (§2), and small Bun scripts for `bun.lock` license inventory (§9). **ADOPT** — the blueprint process already defines the contract; a framework would only obscure drift failures.
- **lychee 0.24.2 (2026-05-01)** [DOC](https://github.com/lycheeverse/lychee/releases/tag/lychee-v0.24.2) · Apache-2.0 OR MIT (crates metadata) · **ADOPT-LATER** as a scheduled docs job: `--offline` internal-anchor check per PR, full external check weekly — earns its place only once docs site (§16) exists to link-check.
- **markdownlint / mdformat** — not version-checked: **REJECT** — Biome + lychee cover the enforceable subset; prose style rules would fight the blueprint voice rules in AGENTS.md.

## 7. Dependency audit + supply chain — bun audit / OSV-Scanner / Dependabot vs Renovate / Socket

- **`bun audit`** (ships with Bun 1.5.0 META pin) [DOC](https://bun.com/docs/pm/cli/audit) · Bun license (runtime pin) · **ADOPT** as the fast per-PR npm-ecosystem check — zero new surface, runs inside the existing server job.
- **OSV-Scanner v2.8.0 (2026-12-17)** [DOC](https://github.com/google/osv-scanner/releases/tag/v2.8.0) · Apache-2.0 (repo `LICENSE`) · **ADOPT** pinned-binary in CI over the full tree (bun.lock + Gradle lockfiles/reports) — it is the one scanner covering *both* ecosystems in the repo, which `bun audit` alone cannot.
- **Dependabot** (GitHub-hosted feature, no version) — docs list `bun >=v1.1.39`, Gradle (`build.gradle.kts`, version catalogs, lockfile, wrapper), and `github-actions` ecosystems [DOC](https://docs.github.com/en/code-security/dependabot/ecosystems-supported-by-dependabot/supported-ecosystems-and-repositories) · **ADOPT as the only update bot** — zero infrastructure, and it already runs on GitHub Actions runners [DOC](https://docs.github.com/en/code-security/concepts/supply-chain-security/dependabot-on-actions) (note: it bypasses repo Actions policy by design — accepted risk, fork-PR workflows stay restricted regardless).
- **Renovate 45.44.5 (2026-12-20)** [DOC](https://github.com/renovatebot/renovate/releases/tag/45.44.5) · license [UNVERIFIED] on primary source fetched · **REJECT (both forms)** — the hosted Mend app is a SaaS in the supply chain, and self-hosted Renovate is a stateful service the project must operate/update itself [DOC](https://docs.renovatebot.com/getting-started/running/); Dependabot covers the same ecosystems with no ops.
- **Socket** (proprietary SaaS; Team $25/dev/mo monthly per pricing page) [DOC](https://socket.dev/pricing) · **REJECT** — per-seat SaaS that must ingest every manifest diff to earn its keep, JS-centric, and duplicative of OSV+Dependabot for a two-ecosystem repo; revisit only if a malware (not CVE) incident pattern appears in the dep tree.
- **Actions/AST auditing** (`actions/dependency-review-action`, CodeQL) — not version-checked: **ADOPT-LATER** dependency-review on PRs once Dependabot PR volume exists [PROPOSED]; CodeQL **REJECT** for now (duplicates lint+tests for a small codebase, hosted-scanner minutes).

## 8. Secret scanning — gitleaks vs Betterleaks

- **Betterleaks v2.0.3 (2026-12-16)** [DOC](https://github.com/betterleaks/betterleaks/releases/tag/v2.0.3) · MIT (repo `LICENSE`) · **ADOPT** pinned binary in lefthook + CI, full-history scan on main — it is the Gitleaks author's successor [DOC](https://github.com/betterleaks/betterleaks), actively releasing.
  ⚠️ **Mandatory config**: v2 repurposed `-v` to enable *live credential validation against providers* [DOC](https://github.com/betterleaks/betterleaks/blob/main/docs/v2_migration.md) — validation OFF, `--redact` ON, always; a leaked-looking fixture must never be sent to a third-party API (§25).
- **gitleaks 8.30.1 (2026-03-21)** [DOC](https://github.com/gitleaks/gitleaks/releases/tag/v8.30.1) · MIT · **REJECT for new adoption** — the repo states it is feature-complete with security patches only, focus moved to Betterleaks [DOC](https://github.com/gitleaks/gitleaks); acceptable fallback pin if Betterleaks v2 misbehaves in the spike.

## 9. License compliance check

- **Android CI gate: jk1 Gradle-License-Report 3.1.6 (2026-12-01)** [DOC](https://plugins.gradle.org/plugin/com.github.jk1.dependency-license-report) · Apache-2.0 (repo) · **ADOPT** its `checkLicense` task (fails the build on non-allowlisted licenses [DOC](https://github.com/jk1/Gradle-License-Report)) — turns "every new dep needs an ADR line" (strategy.md) into a mechanical gate.
- **Server TS: checked-in allowlist script over `bun.lock`/installed `package.json` license fields** [PROPOSED] · **ADOPT** — no new dependency; the same script emits the inventory the jk1 report emits for Gradle.
- **In-app OSS screen: AboutLibraries 15.3.0 (2026-10-13)** [DOC](https://github.com/mikepenz/AboutLibraries/releases/tag/15.3.0) · Apache-2.0 (Maven POM) · **ADOPT-LATER** (milestone 5/6 UI) — it collects licenses at build time and its Android plugin can fail the build in strict mode [DOC](https://github.com/mikepenz/AboutLibraries/blob/develop/README.md); until there is an About screen, the CI reports above are the gate.
- **jaredsburrows gradle-license-plugin 0.9.91 (2026-09-01)** [DOC](https://plugins.gradle.org/plugin/com.jaredsburrows.license) · license [UNVERIFIED] · **REJECT** — report generation only, no failing allowlist task; jk1 covers both jobs.
- **FOSSA / Socket license reports** (proprietary SaaS) · **REJECT** — §7 reasoning; license *checking* must work offline in the F-Droid build path.

## 10. Load testing — k6

- **Grafana k6 v2.4.0 (2026-11-12)** [DOC](https://github.com/grafana/k6/releases/tag/v2.4.0) · AGPL-3.0 (repo `LICENSE` per GitHub) · **ADOPT** as a *tool-only* dependency (scripts in-repo, binary never shipped/linked, so AGPL copyleft does not reach the product) — runs the §2-adjacent baseline: pair/claim/report/webhook flows, p95 + error-rate thresholds abort the run. Notes: v2.4.0 deprecates built-in InfluxDB/Prometheus remote-write ahead of v3 [DOC same release] → emit local JSON summary only, no cloud streaming (§25).
- **hey / wrk / custom Bun load script** — not version-checked: **REJECT** — no staged scenarios, thresholds, or summary artifacts; k6's script-as-code model is the earn-its-place feature.

## 11. Soak / leak testing

- **k6 soak profile** (same scripts as §10, plateau lengthened to 2–8 h at average load) [DOC](https://grafana.com/docs/k6/latest/testing-guides/test-types/soak-testing) · **ADOPT-LATER** as a weekly/manual job — soak is definitionally the long-plateau variant, and Grafana's guide names memory growth/pool exhaustion/disk fill as the defects only duration exposes [DOC](https://grafana.com/docs/learning-paths/k6-soak-testing/).
- **RSS-slope sampler** [PROPOSED]: 60 s sampling of `/proc/<server-pid>/status` `VmRSS` + SQLite/WAL file sizes during the soak, fail on sustained positive slope — **ADOPT** (shell+Bun script, no new tool); a soak that only watches client latency cannot distinguish a server leak from noise.
- **memlab / clinic / heap-snapshot tooling** — not version-checked: **REJECT for now** — on-demand diagnosis aids, not gates; adopt only when a soak failure needs attribution.

## 12. Mobile e2e — Maestro

- **Maestro CLI 2.14.0 (2026-12-14)** [DOC](https://github.com/mobile-dev-inc/Maestro/releases/tag/cli-2.14.0) · Apache-2.0 (repo `LICENSE`) · **ADOPT-LATER** (milestone 4+ scheduled job, milestone 6 release gate): flows for onboarding/pairing/health states on the AOSP emulator image (§1), pinned CLI binary + checksum, local execution only (Maestro Cloud **REJECT** — SaaS, §25). Caveat from its own changelog: library modules stopped publishing to Maven Central after 2.12.1, CLI unaffected [DOC same release] — use CLI-only, never as a Gradle dependency.
- **Compose UI tests + instrumented emulator loopback** (already in strategy.md) · **ADOPT as the per-PR layer** — Maestro's YAML flows earn their place at release-smoke level, not as a replacement for typed tests.
- **Espresso-only / Appium** — not version-checked: **REJECT** — Espresso is subsumed by the Compose test layer above; Appium's server/driver stack is heavier than Maestro's single binary for three flows.

## 13. Screenshot tests — Paparazzi vs Roborazzi

- **Roborazzi 1.82.0 (2026-12-13)** [DOC](https://github.com/takahirom/roborazzi/releases/tag/1.82.0) · Apache-2.0 (repo `LICENSE`) · **ADOPT-LATER, behind a spike** — JVM (Robolectric) screenshot tests would give golden coverage of onboarding/health screens without emulator minutes, but compatibility with AGP 9.5.3/Kotlin 2.5.0/API 37 Robolectric runtime is **[UNVERIFIED]**; pilot scope: two screens, recorded goldens in-repo, verify mode in CI.
- **Paparazzi — latest stable 1.3.5 (2024-11-07)** [DOC](https://github.com/cashapp/paparazzi/releases/tag/1.3.5) · Apache-2.0 (Maven POM) · **REJECT now** — 1.3.5 targets AGP 8.4.2/Kotlin 2.0.21/Compose 1.7.5 [DOC same release], a full generation behind META; the 2.0 line is at `2.0.0-alpha06` (2026-12-18, targets API 37 but alpha with golden-breaking changes warned [DOC](https://github.com/cashapp/paparazzi/releases/tag/2.0.0-alpha06)) — revisit when 2.0 ships stable.
- **Manual screenshot review in PRs** · **ADOPT until the Roborazzi spike passes** [PROPOSED] — zero tooling risk while the UI surface is onboarding/health only.

## 14. API client generation from OpenAPI

- **Hand-written Kotlin DTOs + golden contract fixtures** (OkHttp + kotlinx-serialization, META stack) · **ADOPT as primary** [PROPOSED] — the API is small and single-consumer; fixtures under `protocol/v1/` (REBUILD-GUIDE milestone 0) validate both sides, and the server OpenAPI⊆schemas check (strategy.md) already gates drift.
- **openapi-fetch 0.17.0** [DOC](https://registry.npmjs.org/openapi-fetch/latest) · MIT (npm metadata) · **ADOPT-LATER for TS test/dashboard client, types-only** — pair with openapi-typescript-generated `v1.d.ts` checked in and diff-gated in CI; generates no runtime client of its own.
- **@hey-api/openapi-ts 0.99.0** [DOC](https://registry.npmjs.org/@hey-api/openapi-ts/latest) · MIT (npm) · **REJECT** — a second client-generation philosophy duplicating openapi-fetch for the same one test client.
- **OpenAPI Generator 7.28.0 (2026-11-26), kotlin generator `STABLE`** [DOC](https://github.com/OpenAPITools/openapi-generator/releases/tag/v7.28.0) [DOC](https://openapi-generator.tech/docs/generators/kotlin) · Apache-2.0 (repo `LICENSE`) · **REJECT** — its default Kotlin client drags OkHttp-4/Moshi template surface contrary to the pinned OkHttp 5.5.1/kotlinx stack, and generated-code churn costs review on every API tweak; revisit trigger: API surface exceeds what hand DTOs+fixtures can hold.
- **Speakeasy / hosted SDK generators** (proprietary SaaS) · **REJECT** — §7/§25 reasoning.

## 15. Contract testing — Pact

- **Pact-JVM 4.7.7 (2026-11-04)** [DOC](https://github.com/pact-foundation/pact-jvm/releases/tag/4_7_7) · Apache-2.0 (repo `LICENSE`) · **REJECT now, ADOPT-LATER on trigger** — consumer-driven contracts pay off across team/service boundaries; here consumer and provider are one repo, one release train, already bound by OpenAPI + golden fixtures (§14), so Pact adds a broker-shaped burden with no second party to protect.
- **pact-js v17.1.5 (2026-12-18)** [DOC](https://github.com/pact-foundation/pact-js/releases/tag/v17.1.5) · license [UNVERIFIED] · **REJECT** — same reasoning, JS side; the TS client in tests is a consumer fixture, not a deployed consumer.
- Trigger to revisit [PROPOSED]: a third-party integrator, a separately-versioned server, or an external consumer appears.

## 16. Docs site — VitePress vs Docusaurus vs MkDocs

- **VitePress 1.6.4 (2025-08-05, npm `latest`)** [DOC](https://registry.npmjs.org/vitepress) · MIT (npm metadata) · **ADOPT, pinned** — smallest static build (Markdown→static files served by any host, incl. the Bun server host) fitting self-host docs; the 2.0 line is `2.0.0-alpha.21` (2026-10-25) [DOC](https://github.com/vuejs/vitepress/blob/main/CHANGELOG.md) and is **ignored** until stable. Risk noted: stable line is over a year old — pinning is the mitigation.
- **Docusaurus v3.10.2 (2026-07-10)** [DOC](https://github.com/meta/docusaurus/releases/tag/v3.10.2) · MIT (repo `LICENSE`) · **REJECT** — 3.10 is explicitly the last v3-line release with v4 only in canary and no date [DOC](https://docusaurus.io/blog/releases/3.10), and its React/MDX weight is unjustified for install/pairing docs.
- **MkDocs 1.6.1 (2024-08-30)** [DOC](https://github.com/mkdocs/mkdocs/releases/tag/1.6.1) · BSD-2-Clause · **REJECT** — core line stale since 2024 with a ground-up MkDocs 2.0 announced [DOC](https://squidfunk.github.io/mkdocs-material/blog/2026/02/18/mkdocs-2.0).
- **Material for MkDocs 9.8.3 (2026-12-17)** [DOC](https://github.com/squidfunk/mkdocs-material/blob/master/CHANGELOG) · MIT · **REJECT despite freshness** — its maintainers announced Material end-of-life on 2027-05-05 (critical/security fixes until then) [DOC](https://mkdocs-ng.org/user-guide/material-end-of-life); starting a new docs site on an EOL theme fails the ≥2-year test.

## 17. Changelog / release — release-please vs semantic-release vs changie/manual + tags

- **Changie v1.27.0 (2026-12-06)** [DOC](https://github.com/miniscruff/changie/blob/main/CHANGELOG.md) · MIT · **ADOPT** — per-change fragment files batched at release time [DOC](https://changie.dev/guide/quick_start) fit a gated, infrequent release cadence (ADR-007 direct+F-Droid) without imposing conventional-commit discipline on every commit; single Go binary runs offline.
- **Manual semver tag + softprops/action-gh-release (§1)** · **ADOPT** — tag push builds both flavors, signs (§18), emits SHA-256 checksums, creates the GitHub Release F-Droid `Binaries:` metadata points at (§19).
- **release-please-action v5.0.4 (2026-12-18)** [DOC](https://github.com/googleapis/release-please-action/releases/tag/v5.0.4) · Apache-2.0 (repo `LICENSE`); underlying library npm `release-please` 17.13.1 Apache-2.0 [DOC](https://registry.npmjs.org/release-please/latest) · **REJECT** — its maintained-release-PR machinery presumes near-continuous releases and squash-merge conventional commits [DOC](https://github.com/googleapis/release-please/blob/main/docs/design.md); wrong cadence for a signing-key-gated dual-channel release.
- **semantic-release v26.0.3 (2026-12-18)** [DOC](https://github.com/semantic-release/semantic-release/releases/tag/v26.0.3) · MIT (repo `LICENSE`) · **REJECT** — fully-automated publish-on-push [DOC](https://semantic-release.org/intro) conflicts with key-custody and F-Droid review gating; automation here would release first and verify never.
- **conventional-changelog / git cliff** — not version-checked: **REJECT** — same commit-message coupling as semantic-release, minus the publisher.

## 18. Android signing / release automation

- **AGP/Gradle signing backed by `apksigner`** (Android SDK Build-Tools ≥24.0.3 ships it [DOC](https://developer.android.com/tools/apksigner); exact build-tools revision rides the META SDK 37 pin, not a separate version) · **ADOPT** — signing inside the Gradle build keeps the F-Droid reproducible-build hash stable (no post-build re-signing step to diverge).
- **Key custody** [PROPOSED]: release keystore lives offline; CI receives it only in the tag-triggered release job via secrets, never in PR jobs; checksums published with the release (§17).
- **`zigner`** — **no canonical APK signer by this name found on primary sources (Dec 2026) [UNVERIFIED]**; the nearest pure-Python signer, `sign-apk-py` (created 2026-08-22, Unlicense, 5 commits at fetch) [DOC](https://github.com/adityatelange/sign-apk-py) · **REJECT** — an immature reimplementation of signature-scheme cryptography in the release path is a needless reproducibility and correctness risk next to `apksigner`.
- **uber-apk-signer** — not version-checked: **REJECT** — post-build re-signing breaks the byte-identical property F-Droid verification depends on (§19).
- **Triple-T `gradle-play-publisher` / any Play publishing** · **REJECT (not applicable)** — no Play flavor exists (ADR-007); the tool would also drag Google Play APIs into the toolchain.

## 19. F-Droid submission tooling

- **`fdroiddata` metadata (`metadata/<applicationId>.yml`) + upstream fastlane-style metadata** [DOC](https://f-droid.org/en/docs/Submitting_to_F-Droid_Quick_Start_Guide) · F-Droid considers reproducible builds best practice for new apps and notes they cannot be retrofitted without a reinstall-causing key change [DOC same guide] · **ADOPT from day one** (ADR-007): `Binaries:` pointing at the GitHub Release APK + `AllowedAPKSigningKeys` so F-Droid publishes the developer-signed artifact after rebuild-verification [DOC](https://f-droid.org/en/docs/Reproducible_Builds).
- **fdroidserver** (`fdroid lint`, `fdroid rewritemeta`, `fdroid import` for templating) [DOC](https://f-droid.org/en/docs/Submitting_to_F-Droid_Quick_Start_Guide) · latest stable version **[UNVERIFIED]** (GitLab-tagged, not fetched) · **ADOPT unpinned-latest-via-buildserver-image for local lint** — its job is metadata hygiene only, never in the app build path; pin by container digest at adoption time [PROPOSED].
- **Self-hosted F-Droid repo (`fdroid publish`/`makerepo`)** · **ADOPT-LATER** only for pre-release/beta channel — main-repo submission is the distribution gate (ADR-007), a personal repo adds signing-key management for no release benefit.

## 20. Backup tooling — SQLite single-file server

- **`VACUUM INTO` script** — SQLite docs: transactional consistent snapshot of a live DB, minimal file, deleted content purged from the copy [DOC](https://sqlite.org/lang_vacuum.html) · **ADOPT as primary** [PROPOSED script]: scheduled `VACUUM INTO 'relay-<ts>.db'` → verify `PRAGMA integrity_check` → retain N → optional push (below). Zero new moving parts matches the single-file server shape.
- **restic v0.20.0 (2026-11-19)** [DOC](https://github.com/restic/restic/releases/tag/v0.20.0) · BSD-2-Clause (repo `LICENSE`) · **ADOPT-LATER as the optional encrypted off-site push** of the vacuumed file — earns its place only when "backup" must mean "off this machine"; it never touches the live DB.
- **Litestream v0.5.21 (2026-12-15)** [DOC](https://github.com/benbjohnson/litestream/releases/tag/v0.5.21) · Apache-2.0 (repo `LICENSE`) · **REJECT now** — continuous WAL replication to object storage is engineered for always-on multi-writer servers; a low-rate single-file gateway gains a daemon, credentials, and restore complexity for a snapshot `VACUUM INTO` already provides. Revisit trigger: server becomes 24/7 multi-device with minutes-level RPO demand.

## 21. Uptime monitoring (self-host note)

- **Healthchecks pattern, not a hosted dependency** [PROPOSED]: server exposes `/healthz`; the retention/backup cron (§20) optionally pings a user-supplied `HEALTHCHECKS_PING_URL` so a *dead* server alerts — the ping is opt-in and self-hosted by the user.
- **Healthchecks (self-hosted) v5.1 (2026-12-14)** [DOC](https://github.com/healthchecks/healthchecks/releases/tag/v5.1) · BSD-3-Clause [DOC](https://github.com/healthchecks/healthchecks/blob/master/LICENSE) · **ADOPT-LATER** only for users already running a monitoring stack (it requires Python 3.12 + PostgreSQL/MySQL per its docs [DOC](https://healthchecks.io/docs/self_hosted)) — never bundled with Relay.
- **healthchecks.io hosted / Uptime Kuma / Grafana Cloud synthetic** · **REJECT as defaults** — hosted pings leak liveness/timing metadata to a third party (§25); Uptime Kuma not version-checked here and is an HTTP-poller the pattern above subsumes.

## 22. Error tracking (self-host) — custom handler vs GlitchTip

- **Custom server-side handler (already decided, per task premise) + GitHub-issue workflow** · **KEEP/ADOPT** — structured log records with request/device/message IDs cover a single-binary server's incident surface with no extra service for the user to run or patch.
- **GlitchTip 7.0 (2026-11-09) / 7.0.1 (Dec 2026)** [DOC](https://glitchtip.com/blog/2026-11-09-glitchtip-7-0-release) [DOC](https://gitlab.com/glitchtip/glitchtip-backend/-/releases/v7.0.1) · MIT [DOC](https://hub.docker.com/r/glitchtip/glitchtip) · **ADOPT-LATER for a maintainer-operated, opt-in endpoint only; REJECT for the end-user self-host bundle** — 7.0 requires PostgreSQL 15+ and recommends 512 MB RAM [DOC](https://glitchtip.com/documentation/install): that is a second database + worker fleet to operate on the user's box to catch errors their own logs already record. Issue-count verdict: **not worth it** at Relay's scale; revisit if a hosted/telemetry-opt-in offering ever exists.
- **Sentry SaaS / Sentry SDK in Android app** · **REJECT** — third-party egress of device/message metadata violates §25; GlitchTip's Sentry-compatible protocol is acceptable *transport*, never a default destination.

## 23. Accessibility

- **Android Lint a11y checks** (content labels, touch targets, contrast — in AGP 9.5.3, §4) · **ADOPT, errors-on** — the only a11y gate that runs in CI with no device.
- **Accessibility Scanner app v2.5 (Play listing updated 2026-04-15)** [DOC](https://support.google.com/accessibility/android/answer/6376570) · proprietary, Google Play-distributed · **REJECT as toolchain** — requiring a Google Play app contradicts the no-Google toolchain constraint; manual optional use by a developer who already has it is fine, never a CI/release requirement. Google's own docs state it does not replace manual testing [DOC same page].
- **Roborazzi accessibility-legend captures** (§13) · **ADOPT-LATER with the screenshot pilot** — legend goldens make traversal-order regressions reviewable in-diff.
- **Manual TalkBack pass on real device** (milestone 4 device matrix) · **ADOPT** [PROPOSED] — automated checks cannot cover the FGS/health screens' runtime announcements.

## 24. i18n approach

- **Android `values/` resources + Lint gates** (`MissingTranslation`, `HardcodedText` set to error via the Lint DSL [DOC](https://developer.android.com/reference/tools/gradle-api/9.7/com/android/build/api/dsl/Lint)) · **ADOPT** — platform mechanism, no new library; Compose screens read `stringResource` only.
- **Server: no i18n layer** [PROPOSED] — API returns locale-neutral error codes + English developer messages; localization is a client concern.
- **Crowdin / Weblate / gettext toolchain** — versions **[UNVERIFIED]** (not researched to primary sources) · **REJECT now, ADOPT-LATER (self-hosted Weblate only)** — there are no translators yet; hosted translation SaaS would put strings (and release gating) outside the repo. Trigger: first community translation lands.

## 25. Privacy / no-analytics stance (cross-cutting, normative)

**ADOPT as a build-time invariant** [PROPOSED, extending ADR-007 asserts]:
no analytics SDKs, no crash-reporting SaaS, no hosted error/monitoring endpoints by default —
in any flavor. The §2 gate asserts it mechanically (dependency-graph check: no analytics/
tracking artifacts), because a stance that lives only in prose will drift.

Toolchain corollaries already applied above: Betterleaks validation **off** (§8); lefthook
telemetry **off** (§5); k6/Maestro local-only, no cloud streaming (§10/§12); Renovate hosted
app and Socket **rejected** partly on egress (§7); Accessibility Scanner not required (§23);
GlitchTip never a default destination (§22); OSV-Scanner queries osv.dev from CI only, with
manifests — never runtime telemetry from user machines (§1/§7). **ADOPT** the stance;
**REJECT** every hosted-default alternative named in this file.

---

## Top risks (ranked)

1. **API 37 / AndroidX-next toolchain friction** — runner image platform naming (`android-37.0` vs `android-37`) [DOC issue §1], detekt stable a generation behind (§4), Paparazzi stable likewise (§13). Mitigation: milestone-0 spikes pinned in §§1/4/13 before any of these enter the gate.
2. **Betterleaks v2 credential-validation egress** — `-v` silently means "send secrets to providers" in v2 [DOC §8]. Mitigation: pinned invocation without validation flags + `--redact`, asserted in the lefthook/CI config review.
3. **Runner-image drift** — `ubuntu-latest`→26.04 migration and continuously rebuilt images break unchanged workflows [DOC §1]. Mitigation: pin `ubuntu-24.04`, pin every action by version tag, wrapper validation on.
4. **Docs-tooling transitions** — VitePress stable dormant >1 year (§16), Docusaurus v3 end-of-line, MkDocs Material EOL 2027-05-05. Mitigation: VitePress 1.6.4 pinned, content kept in plain Markdown so a generator swap is a re-skin, not a rewrite.
5. **Signing-key custody vs reproducibility** — CI-held release keys are hot keys; post-build signing would break F-Droid verification (§§18–19). Mitigation: signing only in tag-triggered job, offline master key, developer-signed `Binaries:` flow.
6. **Gate scaffolding creep** — Pact, GlitchTip, Litestream, Renovate/Socket all offer real value at 10× Relay's current scale and negative value now (§§7/15/20/22). Mitigation: each carries an explicit revisit trigger above; none enters without an ADR line (strategy.md rule).
