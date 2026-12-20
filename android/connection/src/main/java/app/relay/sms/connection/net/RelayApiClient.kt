package app.relay.sms.connection.net

import app.relay.sms.core.ClaimRequest
import app.relay.sms.core.ClaimResponse
import app.relay.sms.core.CredentialResponse
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.HeartbeatResponse
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.InboundResponse
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingCompleteResponse
import app.relay.sms.core.ReportMessageRequest
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.ReportResponse
import app.relay.sms.core.SasConfirmRequest
import app.relay.sms.core.WireJson
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * OkHttp [RelayApi] implementation. Device endpoints authenticate with
 * `Authorization: Bearer <credential>` from [credentialProvider] (read fresh
 * per call, so credential rotation/revocation is picked up immediately); pairing
 * endpoints use the one-time pairing secret as Bearer instead. Base URL comes
 * from [baseUrlProvider] per call (pairing/prefs may change it).
 *
 * No internal retries: failures surface as typed [ApiError]s for the caller's
 * policy (WorkManager backoff, credential wipe on 401, …). Timeouts: the
 * supplied client is cloned with a [requestTimeoutMs] call timeout; connect
 * settings stay the caller's.
 */
/**
 * Base-URL cleartext policy (pure): plain `http://` base URLs are rejected
 * with [ApiError.CleartextBlocked] unless LAN mode is on (trusted local
 * network); `https://` is always permitted. Unparseable/blank URLs fall
 * through to the existing URL parsing in the client (which fails typed).
 */
fun validateBaseUrl(baseUrl: String, lanMode: Boolean) {
    if (lanMode) return
    val trimmed = baseUrl.trim()
    if (trimmed.startsWith("http://", ignoreCase = true)) {
        throw ApiError.CleartextBlocked()
    }
}

class RelayApiClient(
    private val baseUrlProvider: () -> String,
    private val credentialProvider: () -> String?,
    http: OkHttpClient,
    requestTimeoutMs: Long = 15_000,
    private val lanModeProvider: () -> Boolean = { false },
) : RelayApi {

    private val httpClient: OkHttpClient =
        http.newBuilder().callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS).build()

    override suspend fun claim(max: Int): ClaimResponse {
        val request = post(
            pathSegments = listOf("v1", "device", "messages", "claim"),
            jsonBody = WireJson.json.encodeToString(ClaimRequest(max = max)),
            bearer = deviceBearer(),
        )
        return execute(request) { body -> WireJson.json.decodeFromString<ClaimResponse>(body) }
    }

    override suspend fun report(id: String, payload: ReportPayload): ReportResponse {
        val request = post(
            pathSegments = listOf("v1", "device", "messages", id, "report"),
            jsonBody = WireJson.json.encodeToString(ReportMessageRequest.fromLocal(payload)),
            bearer = deviceBearer(),
        )
        return execute(request) { body -> WireJson.json.decodeFromString<ReportResponse>(body) }
    }

    override suspend fun uploadInbound(payload: InboundPayload): InboundResponse {
        val request = post(
            pathSegments = listOf("v1", "device", "inbound"),
            jsonBody = WireJson.json.encodeToString(payload),
            bearer = deviceBearer(),
        )
        return execute(request) { body -> WireJson.json.decodeFromString<InboundResponse>(body) }
    }

    override suspend fun heartbeat(payload: HeartbeatPayload): HeartbeatResponse {
        val request = post(
            pathSegments = listOf("v1", "device", "heartbeat"),
            jsonBody = WireJson.json.encodeToString(payload),
            bearer = deviceBearer(),
        )
        return execute(request) { body -> WireJson.json.decodeFromString<HeartbeatResponse>(body) }
    }

    override suspend fun completePairing(
        pairingId: String,
        secret: String,
        deviceInfo: PairingCompleteRequest,
    ): PairingCompleteResponse {
        val request = post(
            pathSegments = listOf("v1", "pairings", pairingId, "complete"),
            jsonBody = WireJson.json.encodeToString(deviceInfo),
            bearer = secret.takeIf { it.isNotBlank() },
        )
        return execute(request) { body -> WireJson.json.decodeFromString<PairingCompleteResponse>(body) }
    }

    override suspend fun confirmSas(pairingId: String, secret: String, code: String): CredentialResponse {
        val request = post(
            pathSegments = listOf("v1", "pairings", pairingId, "sas-confirm"),
            jsonBody = WireJson.json.encodeToString(SasConfirmRequest(code = code)),
            bearer = secret.takeIf { it.isNotBlank() },
        )
        return execute(request) { body -> WireJson.json.decodeFromString<CredentialResponse>(body) }
    }

    private fun deviceBearer(): String? =
        credentialProvider()?.takeIf { it.isNotBlank() }

    private fun post(pathSegments: List<String>, jsonBody: String, bearer: String?): Request {
        val baseUrl = baseUrlProvider()
        validateBaseUrl(baseUrl, lanModeProvider())
        val url: HttpUrl = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
            .apply { pathSegments.forEach { addPathSegment(it) } }
            .build()
        return Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .apply {
                if (bearer != null) header("Authorization", "Bearer $bearer")
            }
            .build()
    }

    private suspend fun <T> execute(request: Request, decode: (String) -> T): T =
        withContext(Dispatchers.IO) {
            val response = try {
                httpClient.newCall(request).execute()
            } catch (e: IOException) {
                throw ApiError.Network(e)
            }
            response.use { resp ->
                val body = resp.body.string()
                if (resp.isSuccessful) {
                    try {
                        decode(body)
                    } catch (e: SerializationException) {
                        throw ApiError.MalformedResponse(body)
                    }
                } else {
                    throw errorFor(resp.code, resp.headers, body)
                }
            }
        }

    private fun errorFor(status: Int, headers: Headers, body: String): ApiError {
        val envelope = try {
            WireJson.json.decodeFromString<ApiErrorEnvelope>(body)
        } catch (e: SerializationException) {
            null
        }
        val code = envelope?.error?.code
        val message = envelope?.error?.message
        return when (status) {
            401 -> ApiError.Unauthorized401(code, message)
            400 -> ApiError.Validation400(code ?: "validation_failed", message, body)
            404 -> ApiError.NotFound404(code, message)
            429 -> ApiError.RateLimited429(parseRetryAfter(headers), code, message)
            in 400..499 -> ApiError.Other4xx(status, code, message)
            else -> ApiError.Server5xx(status, code, message)
        }
    }

    /**
     * `Retry-After`: delta-seconds first, HTTP-date second (delta from now).
     * Capped at 3600s per wire.md Round-3 freeze; unparseable -> null.
     */
    private fun parseRetryAfter(headers: Headers): Int? {
        val raw = headers["Retry-After"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = raw.toLongOrNull()
            ?: parseHttpDateSeconds(raw)
            ?: return null
        return seconds.coerceIn(0, 3_600).toInt()
    }

    /** RFC 1123 HTTP-date (`EEE, dd MMM yyyy HH:mm:ss zzz`, GMT) -> delta seconds from now. */
    private fun parseHttpDateSeconds(raw: String): Long? {
        val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        format.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val date = try {
            format.parse(raw)
        } catch (e: java.text.ParseException) {
            null
        } ?: return null
        return (date.time - System.currentTimeMillis()) / 1000
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
