package app.relay.sms.connection.sync

import app.relay.sms.connection.net.ApiError

/**
 * Deterministic retry backoff for queued uplink/inbound rows: base 5s
 * doubling per prior attempt (`5s * 2^attempts`), capped at 5 minutes.
 * A server `Retry-After` (429) wins when longer, itself capped at 1h
 * (wire Round-3 freeze). No jitter: the schedule is a pure function of
 * the persisted attempt count so tests and restarts agree exactly.
 */
internal fun retryBackoffMs(attempts: Int, retryAfterS: Int? = null): Long {
    val exponent = attempts.coerceIn(0, 10)
    var backoffMs = BASE_BACKOFF_MS shl exponent
    backoffMs = minOf(backoffMs, MAX_BACKOFF_MS)
    if (retryAfterS != null) {
        val retryAfterMs = (retryAfterS.toLong() * 1_000L).coerceIn(0L, MAX_RETRY_AFTER_MS)
        backoffMs = maxOf(backoffMs, retryAfterMs)
    }
    return backoffMs
}

/** Short stable token for logging / [SyncResult.Failed] codes. Never carries payloads. */
internal fun apiErrorCode(error: ApiError): String {
    error.code?.takeIf { it.isNotBlank() }?.let { return it }
    return when (error) {
        is ApiError.Unauthorized401 -> "unauthorized"
        is ApiError.Validation400 -> "validation_failed"
        is ApiError.NotFound404 -> "not_found"
        is ApiError.RateLimited429 -> "rate_limited"
        is ApiError.Server5xx -> "server_5xx"
        is ApiError.Other4xx -> "client_4xx"
        is ApiError.CleartextBlocked -> "cleartext_blocked"
        is ApiError.MalformedResponse -> "malformed_response"
        is ApiError.Network -> "network"
    }
}

/** Log/result code for any throwable from a sync step (typed API errors first). */
internal fun errorCodeOf(error: Throwable): String =
    if (error is ApiError) apiErrorCode(error) else error.javaClass.simpleName

/**
 * Poison-row (dead-letter) classification: a 400 validation failure or a
 * 404 will never succeed on retry for the same stored row, so the drainer/
 * uploader delete the row and log its code instead of bump-retrying.
 * 401 (revoke), 429 (rate limit) and 5xx are transient for queue purposes
 * and never dead-letter.
 */
internal fun isDeadLetterError(error: Throwable): Boolean =
    error is ApiError.Validation400 || error is ApiError.NotFound404

/** `Retry-After` seconds carried by a 429, if any. */
internal fun retryAfterSOf(error: Throwable): Int? =
    (error as? ApiError.RateLimited429)?.retryAfterS

private const val BASE_BACKOFF_MS: Long = 5_000L
private const val MAX_BACKOFF_MS: Long = 5 * 60_000L
private const val MAX_RETRY_AFTER_MS: Long = 3_600_000L
