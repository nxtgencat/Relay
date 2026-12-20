# UNIT.android-app — Compose UI & onboarding

SHA: n/a (greenfield) · Prerequisites: `android-connection.md`, `android-data.md`

1. **Purpose**: single-activity Compose/Material3 UI: home (connection status), pairing scan, permissions+battery onboarding, health check, message log (local), settings. Unidirectional state (StateFlow screens).
2. **Boundaries**: UI renders state only; all actions via connection/telephone/data units. No SQL, no SmsManager in UI code.
3. **Stack** [PROPOSED]: Kotlin 2.5.0, AGP 9.5.3, Compose BOM 2026.12.00, Material3 1.5.0, compile/target 37, min 24 (versions §5 [DOC]). Manual DI: `AppContainer` created in `Application` (ADR-006 — no Hilt/Koin; refs mostly DI-free [CODE]).
4. **Public interface**: `EP.pair-scan` activity result → pairing completion; settings screens write DataStore.
5. **Onboarding flow** (target <60s pairing, <5min first SMS): 1 scan QR (CameraX + ZXing analyzer, ADR-009 — no ML Kit/GMS) / paste server URL+secret → 2 runtime permissions (SEND_SMS, RECEIVE_SMS, READ_PHONE_STATE, POST_NOTIFICATIONS) with plain-language rationale → 3 battery optimization exemption request → 4 OEM autostart deep-link list (NectarLink BackgroundAccess intents per manufacturer [CODE]) → 5 health check screen with live verdicts (WS connected? FGS running? battery unrestricted? listener? each with "Fix" deep link).
6. **Rules**: R-APP-001 NEVER request default-SMS role — no toggle, no prompt, any flavor (R-GOOGLE-002, user constraint); R-APP-002 health screen must state exactly what's wrong + fix action.
7. **Edge cases**: restricted settings (sideload notification perm greyed) → guided steps; permission revoked mid-session → banner + re-request.
8. **Tests**: Compose UI tests for onboarding states; ViewModel unit tests; screenshot tests optional.
9. **Rebuild notes**: build after connection+data units; UI is thin.
10. **Source map**: NectarLink walkthroughs/Connection Doctor [CODE], TextBee onboarding [CODE].
