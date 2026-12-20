# Containers (C4 L2)

SHA: n/a (greenfield) · Prerequisites: `system-context.md`

| Container | Runtime | Owns | Talks to |
|---|---|---|---|
| Relay Server | Bun 1.5.0 single compiled binary | REST+WS API, state machine, SQLite queue, webhooks, dashboard HTML | phone (WS/HTTPS — no Google push), API clients, webhook URLs |
| Relay Phone App | Android (Kotlin, minSdk 24, targetSdk 37) | Radio send/receive, durable outbox, FGS connection, uplink | server (outbound WS/HTTPS), carrier |
| SQLite file (server) | WAL, single file | all server state (`DB.*` tables) | server process only |
| Room DB (phone) | SQLite via Room (line by ADR-009 spike) | outbox, markers, uplink retry queue (`DBR.*`) | phone process only |

```mermaid
flowchart TB
  subgraph PHONE[Android phone]
    UI[Compose UI :UNIT.android-app] --> CONN[Connection/FGS :UNIT.android-connection]
    CONN --> TEL[Telephony :UNIT.android-telephony]
    TEL --> ROOM[(Room :UNIT.android-data)]
    CONN --> ROOM
  end
  subgraph SERVER[Self-host machine / VPS]
    API[Bun.serve API+WS :UNIT.server-api] --> MSG[State machine :UNIT.server-messages]
    API --> DEV[Devices/pairing :UNIT.server-devices]
    MSG --> DB[(SQLite WAL :UNIT.server-store)]
    DEV --> DB
    WH[Webhooks :UNIT.server-webhooks] --> DB
    DASH[Dashboard :UNIT.server-dashboard] --> API
  end
  CLI[API client] --> API
  CONN -->|outbound WS + HTTPS pull/uplink| API
  TEL -->|SmsManager| CAR[Carrier]
  WH -->|HMAC HTTPS POST| EXT[External URL]
```

Dependency rules [PROPOSED]: phone UI → connection/telephone → data; no UI→Room direct. Server: api → messages/devices/webhooks → store; store never imports HTTP. Protocol types shared via `UNIT.protocol` schemas, duplicated as typed DTOs per platform (no shared code — ADR-008).
