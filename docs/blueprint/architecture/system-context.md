# System context (C4 L1)

SHA: n/a (greenfield) · Prerequisites: `../META.md`, `../INVENTORY.md`

Actors: **Operator** (self-hoster, owns server + phone), **API client** (your app/automation calling REST), **Recipient** (carrier SMS network endpoint).

```mermaid
flowchart LR
  OP[Operator] -->|pair QR, dashboard| SRV[Relay server<br/>Bun single binary + SQLite]
  CLI[API client] -->|REST /v1<br/>scoped API key| SRV
  SRV -->|WebSocket pull-claim| PH[Relay Android app<br/>phone = gateway]
  PH -->|SMS/MMS radio| CAR[Carrier / SMSC]
  CAR -->|SMS_RECEIVED| PH
  PH -->|uplink reports + inbound| SRV
  SRV -->|signed webhooks| EXT[External systems<br/>n8n, Home Assistant, your backend]
  OP -->|health/onboarding guidance| PH
```

Trust boundaries: (1) public internet ↔ server (TLS + scoped keys); (2) server ↔ phone (device credential, TLS, pull model — phone initiates, no inbound port) [PROPOSED]; (3) phone ↔ carrier (untrusted content, OTP-delay rules on API 37 [DOC research-versions §3]).

External systems: carrier/SMSC (no API — `SmsManager` only). **No Google services** (R-GOOGLE-001); UnifiedPush via non-Google distributor is the only permitted future doorbell.

Key context decisions: phone-initiated connection kills NAT/LAN-exposure problems that DekuSMS (broker) and Traccar (on-device HTTP) solve differently [CODE refs]; server never needs phone's IP. See `../decisions/ADR-001-reach-phone.md`.
