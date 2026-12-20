# FLOW.pairing

SHA: n/a (greenfield) · Entry points: `EP.pair-start`, `EP.pair-scan`, `EP.ws-connect`, `EP.dashboard` · Concern: CC-03

```mermaid
sequenceDiagram
  participant O as Operator dashboard
  participant S as Server devices
  participant P as Phone app
  O->>S: POST /v1/pairings (admin)
  S-->>O: QR payload {server_url, pairing_id, secret128}
  O->>P: scan QR
  P->>S: POST complete (secret bearer, device info, SIMs)
  opt cross-network / SAS mode
    S-->>P: SAS 6-digit; O confirms same code in dashboard
  end
  S->>S: tx: pairing used, device row, credential hash stored
  S-->>P: {device_id, credential ONCE}
  P->>P: Keystore-seal credential
  P->>S: WS connect + claim (first work)
```

Failure: expired/used secret → 401/409 with plain-language error; brute force → rate limits (create 5/min/IP, complete 30/min/IP, secret 128-bit entropy) [PROPOSED]. Target: <60s operator time [PROPOSED budget].
