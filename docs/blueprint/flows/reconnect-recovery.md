# FLOW.reconnect-recovery

SHA: n/a (greenfield) · Entry points: `EP.ws-connect`, `EP.heartbeat`, `EP.workmanager`, `EP.boot` · Concern: CC-06

```mermaid
sequenceDiagram
  participant P as Phone
  participant S as Server
  Note over P,S: any of: WS reconnect / 15m WorkManager pull / boot job (no Google push — R-GOOGLE-001)
  P->>S: authenticate (device credential) + heartbeat
  P->>S: claim (≤ pacing allowance)
  P->>S: drain uplink_queue (reports/inbound)
  alt credential revoked server-side
    S-->>P: 401 + WS device.revoked
    P->>P: wipe credential, FGS stop, UI "device revoked — re-pair"
  end
```

Backoff: WS reconnect 1s→60s jitter; WorkManager exp-backoff jobs. Lease expiry server-side re-offers unclaimed work (FLOW.outbound-send). Presence `online` derived in UNIT.server-devices. OEM-kill worst case: ≤15m pull latency [PROPOSED] — measured in perf budget.
