# FLOW.webhook-delivery

SHA: n/a (greenfield) · Entry points: `EP.webhook-tick`, `EP.rest-send` (event source) · Concern: CC-04

```mermaid
sequenceDiagram
  participant M as State machine event
  participant DB as webhook_deliveries
  participant WH as Webhook unit
  participant EXT as Receiver URL
  M->>DB: insert delivery (stable delivery_id, attempt 0 due now)
  WH->>DB: claim due rows (lease)
  WH->>EXT: POST payload + X-Relay-Signature t,v1 (fresh t)
  alt 2xx
    WH->>DB: delivered
  else 429/5xx/network
    WH->>DB: next_attempt per budget, Retry-After honored
  else 3xx/4xx≠429
    WH->>DB: stop after 3rd attempt → dead
  end
```

SSRF: resolve+blocklist+pin-IP before POST (UNIT.server-webhooks). Receiver dedupe by `X-Relay-Delivery-Id`. Dead deliveries visible in dashboard (retry button Phase 2).
