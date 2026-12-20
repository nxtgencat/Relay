package app.relay.sms.connection.net

import app.relay.sms.core.ClaimResponse
import app.relay.sms.core.CredentialResponse
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.HeartbeatResponse
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.InboundResponse
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingCompleteResponse
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.ReportResponse

/**
 * Typed phone->server API surface (wire.md endpoint contracts). Implementations
 * throw [ApiError] subclasses — never raw IOExceptions — so callers (SyncEngine,
 * WorkManager) can apply a typed retry/wipe policy per error kind. There is no
 * internal retry here: retries belong to the caller's scheduler.
 */
interface RelayApi {
    /** `POST /v1/device/messages/claim {max}` → `{messages, retry_after_s?}`. */
    suspend fun claim(max: Int): ClaimResponse

    /** `POST /v1/device/messages/{id}/report` with the exact wire report body. */
    suspend fun report(id: String, payload: ReportPayload): ReportResponse

    /** `POST /v1/device/inbound` → `{id, deduplicated}` (201 fresh / 200 dup). */
    suspend fun uploadInbound(payload: InboundPayload): InboundResponse

    /** `POST /v1/device/heartbeat` → server-time/interval/sms-per-minute push. */
    suspend fun heartbeat(payload: HeartbeatPayload): HeartbeatResponse

    /**
     * `POST /v1/pairings/{id}/complete` step 1: [secret] is the one-time
     * pairing secret sent as Bearer (never the device credential).
     */
    suspend fun completePairing(
        pairingId: String,
        secret: String,
        deviceInfo: PairingCompleteRequest,
    ): PairingCompleteResponse

    /**
     * `POST /v1/pairings/{id}/sas-confirm` step 2: [secret] as Bearer again;
     * success returns the new device credential (201).
     */
    suspend fun confirmSas(pairingId: String, secret: String, code: String): CredentialResponse
}

/**
 * Typed API failures, mapped from the server ERR envelope
 * `{error:{code,message,details?}}` plus the HTTP status. [code] is the
 * server token (e.g. `unauthorized`, `pairing_invalid`, `rate_limited`);
 * credentials/secrets are never carried here.
 */
sealed class ApiError(
    val code: String?,
    val serverMessage: String?,
    cause: Throwable? = null,
) : Exception(serverMessage ?: code ?: cause?.message ?: "api error", cause) {

    /** 401 — device credential rejected/revoked, or pairing secret wrong/expired/used (`pairing_invalid`). */
    class Unauthorized401(code: String? = null, serverMessage: String? = null) :
        ApiError(code, serverMessage)

    /** 400 — validation failed; [body] is the raw error envelope text. */
    class Validation400(code: String? = null, serverMessage: String? = null, val body: String? = null) :
        ApiError(code, serverMessage)

    /** 404 — e.g. reporting a message not claimed by this device / cross-account. */
    class NotFound404(code: String? = null, serverMessage: String? = null) :
        ApiError(code, serverMessage)

    /** 429 — [retryAfterS] parsed from `Retry-After` (seconds or HTTP-date), capped at 1h per wire freeze. */
    class RateLimited429(val retryAfterS: Int? = null, code: String? = null, serverMessage: String? = null) :
        ApiError(code, serverMessage)

    /** 5xx — server-side failure (includes 503 queue backpressure). */
    class Server5xx(val status: Int, code: String? = null, serverMessage: String? = null) :
        ApiError(code, serverMessage)

    /** Any other 4xx (403 scope, 409, 413, 422, …) not in the six primary kinds. */
    class Other4xx(val status: Int, code: String? = null, serverMessage: String? = null) :
        ApiError(code, serverMessage)

    /**
     * Client-side cleartext policy: the base URL is plain `http://` while
     * LAN mode is off. Thrown before any network call; https is always ok.
     */
    class CleartextBlocked : ApiError("cleartext_blocked", "cleartext http base URL blocked (LAN mode off)")

    /** 2xx received but the body did not decode as the promised DTO. */
    class MalformedResponse(val body: String? = null) : ApiError("malformed_response", null)

    /** Transport failure (connect/DNS/read); original cause retained. */
    class Network(cause: Throwable) : ApiError(null, cause.message, cause)
}
