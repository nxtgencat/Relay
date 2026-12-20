# Catalog: errors

SHA: n/a (greenfield) · Envelope: `{error:{code,message,details?}}`

| ID | HTTP | code | When |
|---|---|---|---|
| `ERR.validation` | 400 | validation_failed | schema fail, missing Idempotency-Key, bad E.164 |
| `ERR.unauthorized` | 401 | unauthorized | bad/absent key, device credential, revoked |
| `ERR.forbidden-scope` | 403 | scope_required | valid key, insufficient scope (details.scope) |
| `ERR.not_found` | 404 | not_found | id unknown |
| `ERR.idempotency-conflict` | 409 / 422 | idempotency_inflight / key_reused | in-flight same key / same key different fingerprint |
| `ERR.rate-limited` | 429 | rate_limited | API bucket or pairing limiter (+Retry-After) |
| `ERR.queue-backpressure` | 503 | queue_full | DB write fail, pacing saturation |
| `ERR.internal` | 500 | internal | bug; logged with correlation id, no body echo |
| `ERR.payload-too-large` | 413 | payload_too_large | body >64KB |
| `ERR.pairing-invalid` | 401 | pairing_invalid | pairing secret wrong/expired/used (unified, no oracle) |
| `ERR.conflict` | 409 | conflict | state conflict (cancel/resolve on wrong state) [as-built T5/T7] |

Phone radio errors mapped in UNIT.android-telephony (stable strings in report `error_code`, passthrough in webhook `data.error`).
