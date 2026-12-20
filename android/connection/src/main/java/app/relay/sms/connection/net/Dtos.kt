package app.relay.sms.connection.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Server ERR envelope (`{error:{code,message,details?}}`,
 * `server/src/protocol/schemas.ts` errorBodySchema). Internal to the
 * `:connection` error mapping — the parsed fields surface on [ApiError].
 */
@Serializable
internal data class ApiErrorEnvelope(
    @SerialName("error") val error: ErrorDetail,
)

@Serializable
internal data class ErrorDetail(
    @SerialName("code") val code: String? = null,
    @SerialName("message") val message: String? = null,
    @SerialName("details") val details: JsonElement? = null,
)
