# Catalog: wire schemas & frozen spec decisions (dry-run fixes)

SHA: n/a (greenfield) · Resolves blind dry-run DOC-BUGs; units/ADRs subordinate to this file where they conflict.

## Conventions
- JSON: canonical form for fingerprint = recursive key-sort, no whitespace, UTF-8. Idempotency-Key: 8–128 printable ASCII (0x21–0x7E). Success codes per table; errors `ERR.*` (catalogs/errors.md, +`ERR.payload-too-large` 413 body>64KB, +`ERR.pairing-invalid` 401 unified expired/used/wrong).
- Timestamps: epoch-ms ints (exception: webhook signature `t` = unix **seconds**, below).
- Phone numbers: E.164; server validates via libphonenumber-js (`max` metadata, ADR-009) with cheap regex pre-check `^\+[1-9]\d{7,14}$`; phone normalizes via libphonenumber-android before send.
- `subscription_ref`: string `"default"` | `"slot:<0..3>"` | `"sub:<id>"`. Precedence slot > sub > default. Server validates slot against device SIM inventory from last heartbeat; stale/unknown → 400 validation_failed. Phone fallback: `SubscriptionManager.getDefaultSmsSubscriptionId()`; none → report failed `no_sim`.
- Attempts: incremented on lease-expiry reclaim, NOT on claim. `attempts ≥ CFG.max_send_attempts` + TTL passed → expired. Per-message `ttl_seconds` (60..604800) overrides `CFG.message_ttl_seconds`; expiry clock starts at created_at; `scheduled_at` must be ≤ created+7d and expiry ≥ scheduled_at+60s else 400.

## Endpoint contracts

| ID | Req | Resp |
|---|---|---|
| `API.send-message` | headers: Idempotency-Key req; body `{to,body,device_id?,subscription_ref?,scheduled_at?,ttl_seconds?,client_ref?}` body ≤1610 chars parts≤10 (400 beyond) | 201 `{message}`; replay 200 same; inflight 409; diff-fingerprint 422 |
| `API.bulk-send` | `{messages:[{to,body,device_id?,subscription_ref?,client_ref?,ttl_seconds?}]}` (1..500), Idempotency-Key covers whole request; per-item failure reported, no atomicity | 202 `{results:[{index,message_id?,error?}]}` |
| `API.list-messages` | `?state&direction&device_id&from_ts&to_ts&limit(≤200,d50)&offset&cursor` order created_at DESC | `{items,total,limit,offset,next_cursor}` — `next_cursor:"<created_at>.<id>"|null` on both paths (offset walks keyset internally; cursor mutually exclusive with offset>0) [FROZEN as-built T7] |
| `API.get-message` | — | `{message}` |
| `API.cancel-message` | — | 200 `{message}`; non-cancellable 409 |
| `API.device-claim` | `{max(1..50,d10)}` auth device; claims own `device_id=` OR pool `device_id IS NULL` same account, `scheduled_at≤now`, state pending; sets claimed_at/lease_expires_at=now+15m, claimed_by | `{messages:[ClaimedMessage]}` FIFO `scheduled_at,id` |
| `API.device-report` | `{event,parts:[{index,result:"ok"|error_code}],at}` event enum `radio_started|sent|delivered|failed|duplicate_skip` | `{message}`; ownership: claimed_by=device else 404 |
| `API.device-inbound` | `{dedupe_key,from,body,received_at,subscription_ref}` | 201 `{id,deduplicated:false}`; dup 200 `{id,deduplicated:true}` |
| `API.device-heartbeat` | `{battery:0..100,sims:[{slot,sub_id,carrier?,number_last4?}],app_version}` | `{server_time,heartbeat_interval_s:60,sms_per_minute}` device-config push |
| `API.device-rotate` | (device credential auth) `{}` | `{credential}` new; old invalid immediately. Admin rotate (`API.rotate-device-credential`) same effect; phone next 401 → UI "credential rotated — re-pair" |
| `API.create-pairing` | `{}` admin | `{pairing_id,qr_payload,qr_svg,expires_at,sas_code}` qr_payload=`relay://pair?v=1&server=<urlenc CFG.public_url>&pairing_id=<id>&secret=<b64url 16B>`; `qr_svg` = server-rendered uqr SVG of qr_payload (as-built M5; secret hash-only at rest so no standalone qr route) |
| `API.complete-pairing` | Bearer pairing_secret (one-time); `{device_name,model,android_version,app_version,sims:[...]}` step1 → `{sas_required:true}`; then `POST /v1/pairings/:id/sas-confirm {code}` (phone, secret bearer again) step2 → | 201 `{device_id,credential(rt_dev_…)}`; wrong/expired/used → 401 ERR.pairing-invalid |
| `API.poll-pairing` | admin | `{state:open|used|expired,device_id?}` |
| `API.auth-login` | `{password}` | sets `relay_session` cookie HttpOnly, SameSite=Lax, Secure if TLS, 24h; HMAC payload `exp|account_id` key=`CFG.session_secret` |
| `API.auth-logout` | — | clears cookie |

Opposite-direction SAS (older text): SAS is **mandatory**, phone displays code, operator compares to dashboard `sas_code`, phone confirms — server detects nothing.
SAS formula FROZEN as-built (T7): `msg="relay-sas-v1|"+pairing_id`; `digest=HMAC-SHA256(key=secretPlain UTF-8, msg)`; `code=uint32be(digest[0..4]) mod 1_000_000`, zero-padded 6. Vector: secret=`test-secret-for-sas-vector`, pairing_id=`pair_test_123` → `"334709"`.

## State machine (complete rows; terminal = delivered/failed/expired/cancelled)

Add to UNIT.server-messages: `pending→expired` (sweeper: TTL passed && attempts≥max), `sent→delivered`, `sending→delivered` (allowed, sent_at null), late `sent` after delivered → event only no state change, `unknown→expired` (sweeper after 7d), `unknown→cancelled` **not allowed** (operator resolves radio question first), pre-radio `failed`: none (only expired/cancelled from pending/claimed).

## Sweeper (`EP.sweeper-tick`, 30s interval timer — Bun.cron is minute-granular, ADR-009)
Lease expiry claimed→pending/expired; `sending` timeout 10m→unknown; `unknown` 7d→expired; pending TTL→expired per above; scheduled_at reached → doorbell push. Webhook drain interval-timer 30s separate. Columns added: `DB.messages.claimed_by,claimed_at,lease_expires_at,parts_json`; `DB.webhook_deliveries.status(pending|claimed|delivered|dead),lease_expires_at`.

## Idempotency storage (single source)
`DB.idempotency_keys` ONLY (drop `DB.messages.idempotency_key`). Row inserted inflight at send; fingerprint=SHA256(method+" "+path+"\n"+canonical(body)); on terminal transition set `expires_at=now+7d`; sweeper purges expired rows; replay after purge = new message (documented).

## Inbound (frozen fork)
`DB.inbound_messages` is system of record for direction=in; same tx inserts mirror `DB.messages(direction=in,state=delivered, body=…, received_at=…)` with **same id**. List/get/webhook read mirror. Duplicate upload → 200 deduplicated (returns existing mirror id).

## Webhooks (frozen)
Events: `message.sent|delivered|failed|expired|unknown|cancelled|received`, `device.online|offline|revoked`. `data` per `message.*`: `{id,to,from?,direction,state,device_id?,error?,at}` — body included **only** for `message.received`, and only if scrub not yet applied. Signing: header `X-Relay-Signature: t=<unix-seconds>,v1=<hex>`, signed string = `t + "." + rawBody`. Secret: 32B random shown once; stored `secret_enc` = base64(`iv12||ct||tag16`) AES-256-GCM under master key: `CFG.webhook_master_key` (hex) if set, else generated first-boot into `DB.settings` (single-operator threat model; documented). Test vector: secret=`test-secret-0123456789abcdef0123456789ab`, t=`1735689600`, body=`{"type":"message.sent","data":{"id":"msg_1"}}` → v1=`eb2cb597cb2cb7b554a79bd455804ec3caa0c8796c65c16827544e422324828c`.
SSRF: https required unless `CFG.lan_mode`; resolve all A/AAAA (`node:dns/promises` lookup), block private/reserved/link-local/multicast/0.0.0.0 + own hostnames, then **pin-IP fetch** (verified Bun docs pattern, T6): request URL uses the resolved IP, headers `{Host: <hostname>}`, `tls:{serverName:<hostname>}`, `proxy:false`, `redirect:"manual"`, 10s timeout — dials checked IP, SNI+cert verify against hostname; TOCTOU residual CLOSED. Try each resolved address; own-API URL rejected.

## Credentials & bootstrap
Token format: `rt_live_` / `rt_dev_` + base64url(32 random bytes); `lookup_hash`=hex SHA-256(token). First boot: create account `acc_primary`, require `CFG.auth_admin_password` (≥12 chars else refuse start non-LAN). Cross-account resource access → 404. Revoke device: `revoked_at=now, credential_hash=NULL`; its claimed→pending (device_id kept), sending→unknown via sweep; pool messages unaffected. Admin API-key creation only via dashboard session (admin scope).

## Wake path (NO Google services — user constraint 2026-12-20)
There is **no FCM/Firebase doorbell** in any build (R-GOOGLE-001). Wake = persistent WS (primary) + WorkManager periodic pull ≥15m (fallback). No push_token is collected or stored (heartbeat/device columns carry none). Only permitted future addition: UnifiedPush via non-Google distributor.

## Pacing/429
API bucket per key: 600/min, burst 60 → 429+Retry-After. SMS pacing saturation on claim → claim returns fewer/empty + `retry_after_s` (not an error). `ERR.queue-backpressure` 503 only DB write failures.

## Round-2 freezes (blind audit #2)

- **Part aggregation**: `ReportRequest` adds `part_count:int`. Server stores `parts_json` = `{"sent":{idx:result},"delivered":{idx:result}}`. Dimension complete when all idx reported. State = if any terminal error in any dimension → `failed`; else if delivered-dimension complete all-ok → `delivered`; else if sent-dimension complete all-ok → `sent`; else stays `sending`. Duplicate idx same value = idempotent; conflicting duplicate = first wins + event logged. Retryable-dimension reports incomplete until sweep timeout.
- **Retryable requeue**: report `failed` where ALL parts are retryable codes (RADIO_OFF, NO_SERVICE) → transition `sending→pending`, attempts+1 (≥max → `expired` instead), lease cleared; phone deletes marker on issuing such report. Mixed ok+retryable parts → terminal `failed` (no partial resend).
- **No-op reports**: duplicate/late/`duplicate_skip` reports → 200 `{message, deduplicated:true}`, no state change (phone purges uplink on any 2xx — no poison queue). `claimed_by` cleared on lease expiry, terminal, cancel, revoke-release. Operator override: `API.resolve-message` POST /v1/messages/:id/resolve `{outcome:"delivered"|"failed"}` admin only, from `unknown` only.
- **Expiry guard (fix)**: `expires_at = created_at + ttl` always computed. Sweeper: pending/claimed with now>expires_at → expired. Lease-expiry reclaim: attempts+1; if attempts≥max → expired even before TTL. Claim eligibility requires expires_at>now.
- **Bulk idempotency**: `DB.idempotency_keys` gains `batch_id?`, `response_json` (stored replay snapshot), `message_id` nullable (set for single only). Insert+create in one tx; unique-conflict retry-read then replay stored response (200 single / 202 bulk); 409 only transient concurrent-tx (client retry once — freeze: server internally retries read 3×, then 409).
- **Message DTO (frozen fields)**: `{id,account_id,device_id,direction,to,from,state,subscription_ref,client_ref,scheduled_at,expires_at,attempts,error_code,sent_at,delivered_at,received_at,created_at,updated_at,body}` — body=null after scrub (+`body_hash` field then present); internal claimed_by/lease fields NEVER serialized. `ClaimedMessage` = DTO minus account fields + `part_count_hint?` omitted (phone derives). WS `message.updated` = same DTO.
- **subscription_ref pool rule**: send-time slot validation only when device_id targeted (vs last heartbeat sims). Pool+explicit slot: claim filter requires claiming device inventory contains slot. Phone: explicit unresolvable slot/sub → marker(attempted) then report failed `no_sim` terminal; missing/default ref → default subscription fallback.
- **Devices storage**: `DB.devices` adds `sims_json, sms_per_minute?` (null → `CFG.sms_per_minute_default`), `online_state` (0/1, sweeper transition source). No push-token columns (R-GOOGLE-001).
- **Claim assignment**: claim sets claimed_by/lease only; `device_id` set from claimed_by at `radio_started`. Pacing bucket: capacity=sms_per_minute, continuous refill, in-memory (restart resets — documented). Empty claim: `{messages:[],retry_after_s}`.
- **Segmentation accounting**: server estimates encoding: all chars in GSM-7 basic/extended → GSM-7 (160 single, 153/part), else UCS-2 (70 single, 67/part); reject if estimated parts >10 or body >1600 chars. Phone `divideMessage` authoritative; server replays phone `part_count`.
- **Webhooks**: headers complete: `X-Relay-Signature, X-Relay-Event, X-Relay-Delivery-Id, X-Relay-Timestamp`. Envelope `{type,at,data}` (at=event time). `device.*` data `{device_id,name,online,last_seen_at}`. Inbound data = message DTO (incl body snapshot at enqueue; scrub does not alter queued payloads). CRUD: create `{url,events[],secret?}` → secret auto-generated, returned once as `secret`; PATCH `{url?,events?,enabled?,rotate_secret?}` rotate returns new `secret` once. URL validated at create+each delivery. Disabled: drain skips (pending retained); deleted: pending→dead. Retry offsets cumulative from first attempt: 0,30s,2m,10m,45m,2h,6h,12h,24h,48h; 4xx-stop counts attempts≥3 (i.e. after 10m attempt); delivery lease 5m, drain reclaims expired leases.
- **Presence transitions**: sweeper (30s) compares `last_seen_at` vs 3×heartbeat_interval (per-device pushed interval, default 60s) and stored `online_state`; on change emits WS + webhook (debounce inherent: stored state). last_seen updated by heartbeat, WS connect/activity, claim, report — any authenticated device call.
- **Residual risks** (documented, milestone-4 device matrix): OEM multipart reassembly variance; delivery-intent `pdu` mutability variance; device clock skew (server receipt time authoritative; phone `at` informational except dedupe uses carrier ts); retention_days=0 vs queued webhook body tradeoff (snapshot wins); pool FIFO global (no per-device fairness in MVP).

## Round-3 freezes (SUPREME over earlier wire text)

- **Segmentation**: hard cap body ≤1600 chars (line above's 1610 void). GSM-7 extended chars count 2 septets.
- **Report ownership**: account mismatch →404. claimed_by=device → process. State terminal OR claimed_by cleared →200 `{deduplicated:true}` no-op. claimed_by=other device non-terminal →404.
- **Retryable requeue**: requires ALL part_count parts in that dimension reported retryable. On requeue: parts_json={}, error_code=last code, lease cleared, attempts+1.
- **Absorbing terminal**: delivered/failed/expired/cancelled absorb late reports (event only). `sent→failed` allowed on delivery-dimension terminal error. `sent` never times out (delivery reports carrier-optional); >24h without delivery = dashboard badge only.
- **Bulk errors**: per-item `error:{code,message}`; whole-request 400 only schema/auth/malformed; semantic per-item failures inside 202 results.
- **Send device_id**: unknown/revoked/cross-account →400 validation_failed (details.field=device_id).
- **Retry-After**: floor with 1h cap (invalid ignored, HTTP-date parsed): next_attempt=max(scheduled, now+Retry-After≤1h).
- **SSRF**: create-time syntax+https+own-host + one resolve block-check (blocked→400). Delivery-time block/scheme → status dead, last_status=`ssrf_blocked`, no retry. Delivery-time check authoritative.
- **Webhook CRUD**: create 201 `{webhook:{id,url,events,enabled,created_at},secret?}`; list `{items}`; PATCH 200 `{webhook}`; DELETE 204. events[] nonempty ⊆ enum else 400. Client `secret` ≥16 chars else 400; returned only when generated/rotated.
- **SIM refs**: precedence applies only to missing/`default` refs. Explicit slot/sub unresolvable → `no_sim` terminal, NO fallback (voids fallback readings).
- **Error defaults** (canonical UPPER_SNAKE tokens; UNIT.android-telephony lowercase examples void): unlisted sent codes → terminal `RADIO_UNKNOWN`. Delivery RESULT_CANCELED → ignored (dimension incomplete). Synchronous SmsManager exception post-marker: SecurityException→terminal `PERMISSION_DENIED`; IllegalArgumentException→terminal `INVALID_DESTINATION`; else retryable-mapping by cause (radio-off→retryable, other→terminal `RADIO_EXCEPTION`). Pre-radio local expiry/cancel → skip radio, report failed `ABORTED_LOCAL` → server requeues to pending (or expired if TTL passed). Pre-radio credential-invalid → drop silently (revoke flow in UI). LIMIT_EXCEEDED 60s pause is phone-local dispatch pause only.

- **Nit-fixes (audit #4)**: webhook 4xx-stop = after attempts_made≥4 POSTs (the 10m attempt), 429/5xx excluded. Sweeper clocks (`sending`10m→unknown, `unknown`7d→expired) measured from entry transition time in `DB.message_events`, never `updated_at` (part reports don't reset). Pool messages (device_id null) doorbell published to ALL account device topics; targeted messages only to that device.

## Android freezes
- Manifest: permissions SEND_SMS, RECEIVE_SMS, READ_PHONE_STATE, POST_NOTIFICATIONS, INTERNET, ACCESS_NETWORK_STATE, RECEIVE_BOOT_COMPLETED, WAKE_LOCK, FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE (+ACCESS_LOCAL_NETWORK target37 referenced in code path), REQUEST_IGNORE_BATTERY_OPTIMIZATIONS; components: GatewayService(exported=false,type specialUse,property subtype), receivers SMS_RECEIVED(exported=true,permission BROADCAST_SMS), BootReceiver(exported=true? use exported=false+permission? — spec: exported=true, action BOOT_COMPLETED only, no data), sent/delivery receivers exported=false (explicit intents), MainActivity exported=true launcher. cleartext: networkSecurityConfig cleartext=false (LAN mode requires user opt-in toggle flipping config via flavor resValue — direct flavor only).
- Pre-API31: minSdk24 devices use deprecated factory ONLY under `if (SDK<31)` with `@Suppress("DEPRECATION")`+comment (compile-time deprecation, runtime-correct on those OS versions); API31+ path uses system service (RULEBOOK exception).
- Queue order: claim → outbox insert → per-message sequential dispatch (FIFO) → marker tx → radio → outbox delete after `radio_started` uplink queued. `DBR.markers.state`: `attempted|sent|delivered|failed|reset`. `DBR.uplink_queue.kind`: `radio_started|sent|delivered|failed|duplicate_skip`.
- Radio error table: GENERIC_FAILURE=terminal; RADIO_OFF/NO_SERVICE=retryable (marker→reset, server requeue); NULL_PDU/FDN_NOT_ALLOWED/SHORT_CODE_NOT_ALLOWED/SHORT_CODE_NEVER_ALLOWED/LIMIT_EXCEEDED=terminal(failed,error_code). LIMIT_EXCEEDED also pauses device pacing 60s.
- Inbound receiver: `goAsync()` + coroutine blocking Room insert (8s budget), parts concatenated by index, dedupe ts=`Telephony.Sms.Intents.getTimestampMillis` sec precision; dedupe_key includes partCount.
- Secrets concretely: DataStore keys `server_url,device_id,credential_enc`; AES-GCM Keystore alias `relay.device.v1`, blob base64(iv||ct+tag).
- Self-update feed: `feed/stable.json` from app repo raw URL configured at build (direct flavor resValue), fields `{version_code,version_name,apk_url,sha256,size_bytes}`, cap 100MB, apk_url host pinned to github release domain pattern.
- OEM intents (from NectarLink BackgroundAccess [CODE]): Xiaomi `com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity`; Samsung `com.samsung.android.lool`/BatteryActivity variants + app-info fallback; OnePlus/OPPO `com.coloros.safecenter.permission.startup.StartupAppListActivity`; Vivo `com.vivo.permissionmanager/.activity.BgStartUpManagerActivity`; Huawei `com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity`; Transsion fallbacks → app-info. Health checks: `PowerManager.isIgnoringBatteryOptimizations`, FGS running flag, WS connected state, listener bound (future), permission grants via checkSelfPermission.
