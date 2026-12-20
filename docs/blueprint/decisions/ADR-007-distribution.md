# ADR-007: Distribution & flavors

SHA: n/a (greenfield) · Status: PROPOSED

**Decision (SUPERSEDES Play-flavor draft — user constraint 2026-12-20: no Google services, never default SMS app)**: GitHub Releases (direct APK + checksums) → F-Droid (reproducible build from day one [DOC §10]) → Obtainium-trackable. **No Play flavor ever**: Play distribution is Google, and its SMS policy requires default-handler status (or exception) [DOC §9] — both excluded. Flavor dimension `channel(direct|fdroid)` controls only the self-updater. Build-time asserts: no Google-service deps, no ROLE_SMS components, in ANY channel (NectarLink check-store-build pattern [CODE]).
**Consequences**: smaller surface (2 channels); F-Droid review is the store gate; sideload self-update (direct) is the update path.
