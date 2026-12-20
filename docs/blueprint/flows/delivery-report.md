# FLOW.delivery-report

SHA: n/a (greenfield) · Entry points: `EP.sms-sent-result`, `EP.sms-delivery-result`, `EP.workmanager` · Concern: CC-01

```mermaid
sequenceDiagram
  participant TEL as SmsManager callbacks
  participant R as Room uplink_queue
  participant S as Server state machine
  TEL->>R: sent-intent result (per part) queued durably
  TEL->>R: delivery-intent result (per part) queued durably
  R->>S: POST report (batch parts) retry exp-backoff
  S->>S: aggregate parts: all OK→sent; terminal err→failed; timeout→unknown
  S->>S: delivery OK→delivered (record even if sent not yet applied)
  S-->>R: ACK → purge uplink rows
```

Rules: reports idempotent (state guards R-MSG-*); late report revives `unknown`→`sent/delivered/failed`; carrier delivered ≠ handset guarantee — payload records raw result, webhook copy says "carrier delivered" [PROPOSED nuance from TextBee carrier-verdict [CODE]]. Failure: phone dies between radio and callback → no report → server timeout `unknown`, operator notified, NEVER auto-resend radio.
