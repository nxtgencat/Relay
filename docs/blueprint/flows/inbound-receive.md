# FLOW.inbound-receive

SHA: n/a (greenfield) · Entry points: `EP.sms-received`, `EP.workmanager` · Concern: CC-02

```mermaid
sequenceDiagram
  participant CAR as Carrier broadcast
  participant P as Phone telephony
  participant R as Room inbound_queue
  participant S as Server
  CAR->>P: SMS_RECEIVED (multipart, slot extra)
  P->>P: concat parts, dedupe_key=SHA256(sub|addr|ts|body)
  P->>R: insert (IGNORE on conflict)
  P->>S: POST /v1/device/inbound (immediate attempt)
  alt 2xx
    S->>S: unique(dedupe_key) insert, webhook message.received
    P->>R: delete row
  else network/5xx
    P->>R: attempts+1 backoff; WorkManager CONNECTED retries
  end
```

Failure: process death after broadcast → receiver persists to Room synchronously before any network (survives). Duplicate broadcast (OEM redelivery) → dedupe_key IGNORE both ends. API37 OTP withholding [DOC] delays some OTP SMS up to 3h for non-default apps — accepted MVP limitation, documented in app health/onboarding copy.
