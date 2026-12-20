# UNIT.android-telephony — radio send/receive

SHA: n/a (greenfield) · Prerequisites: `android-data.md`, `protocol.md` · Critical: CC-01, CC-07

1. **Purpose**: sole owner of SmsManager + SMS broadcasts. Converts claimed messages → radio + per-part reports; inbound broadcasts → Room queue.
2. **Send** [PROPOSED]:
   - Acquire: `context.getSystemService(SmsManager::class.java)`, per-SIM `.createForSubscriptionId(subId)` (API31+; NEVER `getDefault()`/`getSmsManagerForSubscriptionId()` [DOC §6]).
   - Resolve subId: `SubscriptionManager.getActiveSubscriptionInfoList()` matched by server-supplied `subscription_ref` (slot index preferred, stored subId hint); if ambiguous → default SMS subscription. NEVER positional [0]/[1] assumption (httpSMS flaw [CODE]).
   - **Marker first**: Room tx insert/update `DBR.markers` (state `radio_attempted`) COMMITTED before any SmsManager call; existing marker ⇒ skip radio, report duplicate-skip (TextBee [CODE]).
   - `divideMessage()`; `sendTextMessage`/`sendMultipartTextMessage(dest, null, parts, sentIntents, deliveryIntents)`; per-part PendingIntents with unique data-URI (msgId+part) `FLAG_IMMUTABLE` (system fills result code only; deliver-intent `pdu` extra needs care — docs say IMMUTABLE for SMS callbacks [DOC §6 inference]; if part `pdu` missing on some OEMs fallback: delivered intent FLAG_MUTABLE ONLY there, documented deviation [INFERRED from TextBee FLAG_MUTABLE delivered [CODE]]).
   - Pre-radio re-checks (TextBee cancel-safety [CODE]): device credential valid, message not cancelled-expired locally, marker absent. Errors `RESULT_ERROR_*` mapped to canonical UPPER_SNAKE wire tokens + terminal/retryable table in catalogs/wire.md (Round-3 freezes supreme).
3. **Receive** (`EP.sms-received`): manifest/manifest-registered receiver `SMS_RECEIVED` action, `BROADCAST_SMS` permission guard, priority high; concat multipart; read slot via `SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX`; persist `DBR.inbound_queue` with `dedupe_key=SHA256(sub|addr|ts|body)`; enqueue upload worker (immediate + queued, TextBee DirectUpload pattern [CODE]). Without default-SMS role: no provider write, notifications of our own app only [DOC §7]. OTP caveat API37: standard SMS OTPs withheld 3h for non-default apps [DOC §3] — PERMANENT accepted limitation (R-GOOGLE-002: never default role); forwards all received (post-delay) SMS as received, documented in onboarding/health copy.
4. **Sent/delivery callbacks** (`EP.sms-sent-result`, `EP.sms-delivery-result`): exported=false explicit PendingIntents; read resultCode + extras; write uplink queue row RELIABLY (Room) then trigger upload; process-death safe (intents carry msgId only; state in Room — httpSMS singleton flaw avoided [CODE]).
5. **MMS**: DROPPED from roadmap — reliable MMS requires default-SMS role on most carriers [CODE capcom6 README], which is permanently forbidden (R-GOOGLE-002). SMS only.
6. **Rules**: R-TEL-001 marker-before-radio; R-TEL-002 never resend on unknown ambiguity; R-TEL-003 callbacks never depend on in-memory state.
7. **Tests**: Robolectric/unit for marker+error-map; instrumented on emulator (SMS dispatch to emulator console) + real-device matrix doc (what needs hardware).
8. **Source map**: TextBee SMSHelper/SendMarker [CODE], httpSMS per-part handling [CODE], NectarLink PhoneSms (fire-and-forget = avoid [CODE]).
