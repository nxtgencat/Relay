# Device matrix — pending physical verification (Relay Android)

Emulator (API 37, `relay-m3` AVD) proves the protocol/sync/Room/Keystore
paths. The items below can only be proven on physical hardware and are
**pending** — none of them are claimed by the emulator runs. Work through
this list per release candidate; record device model, Android version,
build fingerprint, and OEM skin version next to each result.

## OEM battery killers (per manufacturer)

Foreground-service + WorkManager survival under aggressive OEM power
management. For each OEM: install, pair, reboot, wait 1h / overnight,
confirm the gateway notification (9011) and WS/pull sync still recover.

- [ ] Xiaomi / Redmi / POCO (MIUI/HyperOS): autostart permission, battery
      saver = "No restrictions", lock-in-recents behaviour.
- [ ] Samsung One UI: battery "Unrestricted", sleeping-apps exclusion,
      background usage limits, `sDeviceCare` kill behaviour.
- [ ] OnePlus / OPPO / realme (ColorOS/OxygenOS): autostart manager,
      battery optimization whitelist, foreground-service launch limits.
- [ ] Vivo / iQOO (Funtouch/OriginOS): high-background-power toggle,
      background autostart management.
- [ ] Huawei / Honor (EMUI/HarmonyOS): AppGallery autostart + "manage
      manually" battery settings (Play services absent — fdroid flavor).
- [ ] Transsion (Tecno/Infinix/itel), Asus, Motorola, Sony, Nokia (HMD),
      Google Pixel (near-AOSP control): record defaults; Pixel is the
      baseline the emulator approximates.

## Dual-SIM / subscription resolution on real carriers

- [ ] `SubscriptionManager` slot/sub mapping on dual-SIM devices:
      explicit `slot:n` / `sub:id` refs resolve to the physical slot the
      server asked for (no silent fallback to the default SIM — frozen
      `no_sim` behaviour needs a negative test per OEM).
- [ ] Default-SMS-subscription changes while a message is claimed.
- [ ] SIM hot-swap / eSIM profile switch between claim and radio.
- [ ] Carrier names/numbers_last4 shapes returned by real subscription
      info vs the pairing/heartbeat schemas (blank carrier strings).

## Delivery PDU / callback variance

- [ ] Sent-result `resultCode`/`errorCode` extras per OEM radio stack
      (Samsung, Xiaomi, MediaTek vs Qualcomm basebands).
- [ ] Delivery reports: `pdu` extra present/absent (code never reads it —
      verify no OEM crashes the delivery receiver when it is missing);
      delivery `RESULT_CANCELED` vs explicit failure codes on real
      networks (no-service, radio off, message centre rejects).
- [ ] Multipart/concatenated SMS from real carriers: long-body splitting
      (`divideMessage`) and per-part aggregation at network part limits.
- [ ] MMS/shortcode/FDN-restricted numbers: reject vs radio error mapping.

## Battery / 24h soak

- [ ] 24h soak with the gateway FGS + WS + 15m periodic pull: %/day drain
      on Pixel-class hardware (target: low single digits), wakeup counts,
      heartbeat cadence adherence under Doze.
- [ ] Screen-off / Doze / App Standby buckets: expedited sync + WS
      reconnect timing without user interaction.

## Foreground-service start restrictions

- [ ] Boot-completed FGS start (`specialUse`) per OEM/Android version —
      Android 15+ background-FGS-start exemptions for `BOOT_COMPLETED`
      receivers, plus the expedited-worker fallback where refused.
- [ ] `am kill` / force-stop / swipe-from-recents recovery per OEM;
      START_STICKY restart semantics on Samsung/Xiaomi task killers.

## Camera QR framing

- [ ] QR pairing scan on a real camera: landscape dashboard QR framed in
      a portrait preview (rotation handling in the ZXing analyzer),
      glare/low-light, damaged/partial codes, and the paste-fallback path.

## API-level spread

- [ ] API 24 (minSdk; legacy `SmsManager` factory path, legacy permission
      model), API 29 (scoped-storage era), API 31 (exact-alarm/FGS
      changes), API 35 (15 forced edge-to-edge, notification rules),
      API 37 (current target/emulator) — install, pair, send, reboot on
      at least one device (or image) per level.
- [ ] 16 KB page-size devices/images once hardware targeting requires it.

## Radio/network edge cases (real hardware/carriers)

- [ ] Radio off / airplane mode / no service at claim time: retryable
      reset loop without duplicate radio sends.
- [ ] `LIMIT_EXCEEDED` behaviour from real carriers/carrier apps
      (pause gate) and recovery.
- [ ] Network handoffs (Wi-Fi <-> cellular, IPv6-only, captive portals):
      WS reconnect backoff 1s->60s and claim-on-reconnect.
- [ ] Default-SMS-app exclusion: confirm full behaviour as a non-default
      app (never `ROLE_SMS`) on OEMs that restrict `RECEIVE_SMS` for
      non-default apps.
