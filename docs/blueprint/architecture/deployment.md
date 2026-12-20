# Deployment

SHA: n/a (greenfield) · Prerequisites: `containers.md`

| Mode | Server | Phone | Notes |
|---|---|---|---|
| Self-host (primary) | `relay` binary + `data.db` on any always-on box/Raspberry Pi/VPS; systemd unit shipped | APK sideload/GitHub Release/F-Droid/Obtainium | one binary + one file; no Docker required, Dockerfile optional |
| LAN-only | same binary, `CFG.lan_mode=true` allows plain HTTP on private interfaces only | same | explicit opt-in, loud startup warning [PROPOSED, security baseline §5] |
| Hosted/multi-tenant | out of MVP scope; schema is account-scoped from day one so it *can* host later | — | no forced cloud account |

TLS: terminate at binary (`Bun.serve` tls options, cert/key file contents [DOC research-versions §12]) or reverse proxy (Caddy/nginx). No ACME built-in — document Caddy one-liner [DOC absence §12 → RUNBOOK note].

Android distribution flavors [PROPOSED, ADR-007]: `direct` (GitHub Releases/Obtainium, self-update), `fdroid` (reproducible, no self-update). **No Play flavor, no Google services, never default SMS app** (user constraint 2026-12-20). Flavor dimension = channel(direct|fdroid) only; code shared; build asserts ban Google deps + ROLE_SMS components. Cleartext: `direct` flavor ships cleartext-permitted config gated at runtime by the user LAN-mode toggle (default off, https otherwise enforced); `fdroid` flavor hard `cleartext=false` (as-built M4 fix wave).

Release: `bun build --compile --bytecode --minify --sourcemap=linked --no-compile-autoload-dotenv --no-compile-autoload-bunfig` (deterministic binary, T6) cross-targets linux-x64/arm64 (+musl) [DOC §12]; operator config via env/`BUN_OPTIONS` only; embedded migrations/assets; Android signed APK/AAB per flavor; checksums published. Reproducible build: target from day one for F-Droid (best practice, not requirement [DOC §10]).
