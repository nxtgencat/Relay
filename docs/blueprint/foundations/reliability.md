# Foundation: reliability

SHA: n/a (greenfield) · Prerequisites: `../CRITICAL-CONCERNS.md`

Core principle (adopted from capcom6/TextBee/httpSMS convergence [CODE]): **pull-is-truth, push-is-doorbell**. Server state in SQLite is authoritative; WS doorbell notifications only say "check for work" (no Google push — R-GOOGLE-001). Lost/duplicate pushes self-heal via claim-on-connect + WorkManager periodic pull.

Outbound guarantees [PROPOSED]:
- Server: durable row before any notification; atomic claim (`UPDATE…RETURNING` pending→claimed).
- Phone: marker transaction BEFORE radio call (TextBee SendMarkerStore [CODE]) ⇒ at-most-once radio send. Radio failure with certain error (no service/radio off) may retry per policy; ambiguous timeout ⇒ `unknown`, NEVER blind resend.
- Uplink: Room `DBR.uplink_queue` + WorkManager exponential backoff, survives process death (httpSMS WorkManager-only uplink was fragile [CODE]).
- Sweeper (30s interval timer): lease/TTL/timeout transitions — see catalogs/wire.md §Sweeper.
- Expiry: unclaimed past TTL ⇒ reschedule up to `CFG.max_send_attempts`, then `expired` (+webhook).

Inbound: phone persists to Room queue first, uploads with dedupe key; server unique constraint (`DB.inbound_messages` dedupe_key) absorbs retries (TextBee server dedupe UNVERIFIED/absent [CODE] — we add it).

Retry budgets [PROPOSED]: uplink/pull WorkManager exp-backoff; webhook max 10 attempts exp-backoff capped ~24h+; WS reconnect exp 1s→60s jitter (NectarLink pattern [CODE]).

Health: `/healthz` checks DB writable + version; phone health screen shows connection, battery exemption, OEM autostart state, permission state (NectarLink Connection Doctor [CODE]).
