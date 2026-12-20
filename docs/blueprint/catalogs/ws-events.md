# Catalog: WebSocket

SHA: n/a (greenfield)

| ID | Topic / frame | Direction | Payload |
|---|---|---|---|
| `WS.device-topic` | `device:<id>` | server→phone | commands below |
| `WS.account-topic` | `account:<id>` | server→dashboard | events below |
| `WS.cmd-claim-available` | {v:1,type:"messages.available",ids:[...]} | server→phone | doorbell only; phone pulls |
| `WS.cmd-disconnect` | {v:1,type:"device.revoked"} | server→phone | phone wipes credential |
| `WS.evt-message` | {v:1,type:"message.updated",message:{...}} | server→dashboard | no body after scrub |
| `WS.evt-device` | {v:1,type:"device.presence",device_id,online,last_seen_at} | server→dashboard | debounced |

Phone→server WS frames: ping/pong only (all work via REST claim/report — WS kept dumb = pull-is-truth). `Bun.serve` native pub/sub: `server.publish(topic)` [DOC §12].
