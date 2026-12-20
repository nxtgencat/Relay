# UPDATE — incremental blueprint maintenance

SHA: n/a (greenfield)

1. Diff INVENTORY.md IDs against previous version (new/removed/renamed).
2. Re-document only units/flows/catalogs touching changed IDs; bump their headers with new basis SHA/date.
3. Re-run `python3 ~/.agents/skills/repo-architecture-blueprint/scripts/check_coverage.py docs/blueprint`.
4. New reference-project findings: add `.cache/research-<name>.md`, update META pins, adjust ADRs (never edit history silently — supersede).
5. Proposal-only: repo-root files (README, CI) proposed in PR text, not auto-edited by doc agents.
