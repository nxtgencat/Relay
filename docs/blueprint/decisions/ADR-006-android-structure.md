# ADR-006: Android module structure & background execution

SHA: n/a (greenfield) · Status: PROPOSED

**Decision**: modules `:app` (Compose UI) + `:core` (pure models/state) + `:data` (Room/DataStore/Keystore) + `:telephony` + `:connection`; manual DI `AppContainer` (no Hilt/Koin — refs: httpSMS/TextBee/NectarLink DI-free [CODE]; capcom6 Koin unjustified for this size); FGS `specialUse` (ADR-001); WorkManager for pull/uplink; **default-SMS role NEVER** (user constraint 2026-12-20, supersedes Phase-2-optional draft): never request `ROLE_SMS`, never ship SMS_DELIVER/provider components. Own `SMS_RECEIVED` receiver + runtime perms permanently. Accepted permanent limits: no provider-write, no SMS_DELIVER, API37 OTP-withholding 3h for non-default apps [DOC §3/§7], MMS dropped from roadmap (unreliable without default role on most carriers [CODE capcom6 README]). notifications-listener/calls = Phase 3 (NLS needs no default role) (NectarLink patterns [CODE], incl. A15 sensitive-redaction reality: untrusted listeners get redacted OTP content [DOC §8]).
**Consequences**: multi-module from day one slightly slower builds; module boundaries keep radio logic testable off-device.
