# Critical concerns register

SHA: n/a (greenfield)

| ID | Concern | Why critical | Entry points | Flow |
|---|---|---|---|---|
| CC-01 | Duplicate SMS sent (cost, spam, double-OTP) | irreversible external effect; every retry path is a suspect | `EP.rest-send`, `EP.ws-claim`, `EP.sms-sent-result` | [flows/outbound-send.md](flows/outbound-send.md), [flows/delivery-report.md](flows/delivery-report.md) |
| CC-02 | Lost SMS (outbound never sent / inbound never uploaded) | silent failure = gateway appears broken | `EP.ws-claim`, `EP.sms-received`, `EP.workmanager` | [flows/outbound-send.md](flows/outbound-send.md), [flows/inbound-receive.md](flows/inbound-receive.md) |
| CC-03 | Pairing/credential theft or replay | attacker enrolls rogue phone or hijacks identity | `EP.pair-scan`, `EP.ws-connect` | [flows/pairing.md](flows/pairing.md) |
| CC-04 | Webhook SSRF / replay / signature forgery | server tricked into hitting internal network | `EP.webhook-tick` | [flows/webhook-delivery.md](flows/webhook-delivery.md) |
| CC-05 | Secret/message-content exposure (logs, backup, DB) | OTPs + PII leak | `EP.sms-received`, `EP.dashboard` | [flows/inbound-receive.md](flows/inbound-receive.md), [flows/pairing.md](flows/pairing.md) |
| CC-06 | Process death / Doze / OEM battery killer invisibility (no Google push fallback by constraint R-GOOGLE-001 — WS+15m pull only) | phone unreachable, silent divergence phone↔server | `EP.boot`, `EP.workmanager`, `EP.heartbeat` | [flows/reconnect-recovery.md](flows/reconnect-recovery.md), [flows/boot-update.md](flows/boot-update.md) |
| CC-07 | Wrong-SIM send (multi-SIM) | wrong sender number, billing/identity harm | `EP.ws-claim` | [flows/outbound-send.md](flows/outbound-send.md) |
| CC-08 | Server DB corruption / bad migration / disk full | total data loss on single-file deployment | `EP.retention-tick`, boot | [flows/boot-update.md](flows/boot-update.md) |

Judged not applicable: payments/money movement (none — SMS cost is carrier-side, CC-01 covers); multi-region consistency (single-process SQLite by design ADR-004); user-generated code execution (none).
Mandatory rule IDs: R-CC-01-* (marker-before-radio, unknown-never-resend), R-CC-03-* (pairing single-use), R-CC-04-* (SSRF pin), R-CC-05-* (no-log-bodies) — see RULEBOOK.md.
