# RULEBOOK — Relay build rules

SHA: n/a (greenfield) · Evidence: blueprint units/flows + ref [CODE] + version [DOC] tags.

## Hard rules (MUST/NEVER)

| ID | Level | Rule |
|---|---|---|
| `R-CC-01-001` | NEVER | blind-resend radio after ambiguous outcome (`unknown` stays until report/operator) |
| `R-CC-01-002` | MUST | marker tx committed before every SmsManager call |
| `R-API-001` | NEVER | accept credentials in query strings |
| `R-DB-002` | MUST | state transition + event row in same SQLite tx |
| `R-PROTO-002` | MUST | timestamps epoch-ms UTC across wire |
| `R-DEP-001` | NEVER | use deprecated APIs: `SmsManager.getDefault`, `getSmsManagerForSubscriptionId`, `AsyncTask`, `LocalBroadcastManager`, `JobIntentService`, `startActivityForResult`, `onBackPressed`, no-arg `Handler()`, `kapt`, Gson, RxJava — CI lint treats deprecation warnings as errors. Sole exception: `if (SDK<31)` dispatch branch may call the deprecated factory suppressed (runtime-correct on API24–30, wire.md) |
| `R-DEP-002` | MUST | new code: DataStore (prefs) + Keystore-sealed secrets, never SharedPreferences plaintext secrets |
| `R-CC-05-001` | NEVER | log message bodies/tokens/pairing secrets |
| `R-CC-04-001` | NEVER | webhook POST to private/reserved ranges; pin resolved IP |
| `R-MSG-001` | NEVER | re-claim `sending` messages |
| `R-NET-001` | MUST | FGS type `specialUse` (or approved `remoteMessaging`); never `dataSync` for persistence |
| `R-GOOGLE-001` | NEVER | Google services in any build: no Firebase/FCM/Play-services/GMS-dependent libraries (user constraint 2026-12-20). Wake paths = our WS + WorkManager pull only (UnifiedPush non-Google distributor = only permitted future addition) |
| `R-GOOGLE-002` | NEVER | request `ROLE_SMS` or ship default-SMS-app components (SMS_DELIVER/headless/compose providers). Permanent: runtime perms + `SMS_RECEIVED` receiver only |

## Preferred

| ID | Rule |
|---|---|
| `R-PREF-001` | PREFER pull-is-truth over push payloads (doorbell carries IDs only) |
| `R-PREF-002` | PREFER `Bun.*` built-ins + zero npm deps; a dependency needs 1-sentence justification in ADR |
| `R-PREF-003` | PREFER system-service SmsManager `.createForSubscriptionId()` over any static factory |
| `R-PREF-004` | PREFER Room 2.8.5 line over Room3 until migration path proven |

## Anti-patterns (seen in refs → correct alternative)

| Anti-pattern | Instead |
|---|---|
| FCM payload carries SMS body (TextBee) | doorbell-ID only, pull over TLS |
| SharedPreferences secret store (all refs) | Keystore AES-GCM + backup excludes |
| `request_id` untracked (httpSMS) | required Idempotency-Key + fingerprint |
| Positional SIM [0]/[1] (httpSMS) | SubscriptionManager resolution |
| Null sent/delivery intents (Traccar/NectarLink) | per-part intents → durable uplink queue |
| Plain-HTTP LAN default (Traccar/capcom6-local) | TLS default; LAN mode explicit opt-in |

## Precedence

Security rules (R-CC-*) override DX convenience (e.g. Idempotency-Key required despite extra client burden). ADR-002 documents tradeoff.

## Convention

Error envelope `ERR.*`; JSON logs fielded; Conventional-Commits; every unit change updates its blueprint unit doc + catalogs same commit (AGENTS.md).
