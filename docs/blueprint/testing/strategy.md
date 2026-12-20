# Testing strategy

SHA: n/a (greenfield)

Tooling (ADR-009): single `scripts/ci.sh` gate (`bun check` → `bun lint`/`bun fmt --check` → ktlint/Android Lint → hygiene/doc-sync → tests → build); lefthook pre-commit (spike vs plain hooks, T7); `bun audit` + OSV-Scanner + Dependabot; licenses via `bun pm licenses --json --prod` gate; Betterleaks `--redact` (validation OFF); k6 load/soak; Maestro/Roborazzi adopt-later behind spikes; Changie changelog.

Server (`bun test`): state-machine transition table (every row UNIT.server-messages) w/ fake clock; idempotency replay/conflict; claim race (2 conns); webhook signature vectors + retry schedule + SSRF table; pairing expiry/replay/rate-limit; migration fixtures; OpenAPI ⊆ schemas check.

Android: JVM/Robolectric unit (marker-before-radio, error mapping, uplink ordering/backoff, dedupe key); Compose UI tests (onboarding/health states); instrumented emulator SMS loopback; **real-device-only list**: FGS specialUse boot-start OEM matrix, battery-killer matrix (Samsung/Xiaomi/…) , multi-SIM slot resolution, delivery-report `pdu` extras per OEM, API37 OTP withholding behavior. Document results in device-matrix doc at milestone 4.

E2E smoke (release gate): fresh server binary + emulator → pair → curl send → sent report → webhook received + signature verified. CI: lint with deprecation-as-error (both stacks), `bun test`, Android unit+assemble all flavors, dependency audit; every new dep needs ADR line.
