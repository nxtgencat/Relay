package app.relay.sms.core

import java.net.URI
import java.net.URLDecoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Frozen SAS derivation (wire.md, as-built T7):
 * `msg = "relay-sas-v1|" + pairing_id`;
 * `digest = HMAC-SHA256(key = secretPlain UTF-8, msg)`;
 * `code = uint32be(digest[0..4]) mod 1_000_000`, zero-padded to 6 digits.
 *
 * The phone computes the same code the dashboard displays from the QR
 * payload (`secret` + `pairing_id`); the operator compares, and the phone
 * then confirms with that code (server detects only a wrong-code retry).
 * Vector: secret=`test-secret-for-sas-vector`, pairing_id=`pair_test_123`
 * -> `"334709"`.
 */
fun computeSasCode(secret: String, pairingId: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    val digest = mac.doFinal("relay-sas-v1|$pairingId".toByteArray(Charsets.UTF_8))
    val value = ((digest[0].toLong() and 0xFF) shl 24) or
        ((digest[1].toLong() and 0xFF) shl 16) or
        ((digest[2].toLong() and 0xFF) shl 8) or
        (digest[3].toLong() and 0xFF)
    return (value % 1_000_000L).toString().padStart(6, '0')
}

/**
 * Parsed `relay://pair?v=1&server=<urlenc>&pairing_id=<id>&secret=<secret>`
 * QR payload (wire.md `API.create-pairing`). [secret] is the one-time
 * pairing secret — never logged ([toString] is redacted).
 */
data class PairingPayload(
    val serverUrl: String,
    val pairingId: String,
    val secret: String,
) {
    override fun toString(): String =
        "PairingPayload(serverUrl=$serverUrl, pairingId=$pairingId, secret=<redacted>)"
}

/**
 * Strict parser for the pairing QR payload. Returns null for anything that
 * is not a well-formed v1 payload with non-blank server/pairing_id/secret
 * (wrong scheme/host/version, missing or blank params). The server param
 * is URL-encoded in the payload and decoded here.
 */
fun parsePairingPayload(raw: String?): PairingPayload? {
    val text = raw?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
    val uri = try {
        URI(text)
    } catch (e: Exception) {
        return null
    }
    if (uri.scheme != "relay" || uri.host != "pair") return null
    val params = mutableMapOf<String, String>()
    for (part in uri.rawQuery?.split('&').orEmpty()) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val key = urlDecode(part.substring(0, eq))
        val value = urlDecode(part.substring(eq + 1))
        if (key != null && value != null) params[key] = value
    }
    if (params["v"] != "1") return null
    val server = params["server"]?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
    val pairingId = params["pairing_id"]?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
    val secret = params["secret"]?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
    return PairingPayload(serverUrl = server, pairingId = pairingId, secret = secret)
}

private fun urlDecode(value: String): String? = try {
    URLDecoder.decode(value, Charsets.UTF_8.name())
} catch (e: Exception) {
    null
}
