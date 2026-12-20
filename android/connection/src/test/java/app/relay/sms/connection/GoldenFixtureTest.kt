package app.relay.sms.connection

import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.HeartbeatResponse
import app.relay.sms.core.ReportMessageRequest
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SendMessageRequest
import app.relay.sms.core.SendMessageResponse
import app.relay.sms.core.WireJson
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden wire fixtures from server `protocol/v1/` JSON files must parse into the
 * `:core` DTO mirrors and re-serialize with the same key sets (subset equality
 * on key fields — parsed values asserted, not string equality).
 */
class GoldenFixtureTest {
    private fun protocolDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "protocol/v1")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("protocol/v1 directory not found from ${System.getProperty("user.dir")}")
    }

    private fun fixture(name: String): String = File(protocolDir(), name).readText()

    private fun keysOf(text: String): Set<String> =
        Json.parseToJsonElement(text).jsonObject.keys

    private fun roundTripKeys(text: String, reSerialized: String): Set<String> {
        val original = Json.parseToJsonElement(text).jsonObject
        val again = Json.parseToJsonElement(reSerialized).jsonObject
        assertEquals("top-level keys", original.keys, again.keys)
        return again.keys
    }

    @Test
    fun fixtureInventoryMatchesExpectedSet() {
        val names = protocolDir().listFiles()!!.filter { it.extension == "json" }.map { it.name }.toSet()
        assertEquals(
            setOf(
                "heartbeat.request.json",
                "heartbeat.response.json",
                "report.request.json",
                "send-message.request.json",
                "send-message.response.json",
            ),
            names,
        )
    }

    @Test
    fun heartbeatRequest_roundTrips() {
        val text = fixture("heartbeat.request.json")
        val dto: HeartbeatPayload = WireJson.json.decodeFromString(text)
        assertEquals(87, dto.battery)
        assertEquals(1, dto.sims.size)
        assertEquals(0, dto.sims[0].slot)
        assertEquals(101, dto.sims[0].subId)
        assertEquals("Example Mobile", dto.sims[0].carrier)
        assertEquals("4567", dto.sims[0].numberLast4)
        assertEquals("0.1.0", dto.appVersion)

        val again = WireJson.json.encodeToString(dto)
        roundTripKeys(text, again)
        val againObj = Json.parseToJsonElement(again).jsonObject
        val simKeys = againObj["sims"]!!.jsonArray[0].jsonObject.keys
        assertEquals(setOf("slot", "sub_id", "carrier", "number_last4"), simKeys)
    }

    @Test
    fun heartbeatResponse_roundTrips() {
        val text = fixture("heartbeat.response.json")
        val dto: HeartbeatResponse = WireJson.json.decodeFromString(text)
        assertEquals(1735689600000L, dto.serverTime)
        assertEquals(60, dto.heartbeatIntervalS)
        assertEquals(30, dto.smsPerMinute)
        roundTripKeys(text, WireJson.json.encodeToString(dto))
    }

    @Test
    fun reportRequest_roundTripsIntoWireAndLocalDtos() {
        val text = fixture("report.request.json")

        val wireDto: ReportMessageRequest = WireJson.json.decodeFromString(text)
        assertEquals("sent", wireDto.event)
        assertEquals(1, wireDto.partCount)
        assertEquals(1735689600000L, wireDto.at)
        assertEquals(1, wireDto.parts.size)
        assertEquals(0, wireDto.parts[0].index)
        assertEquals("ok", wireDto.parts[0].result)
        roundTripKeys(text, WireJson.json.encodeToString(wireDto))

        // Phone-local stored payload (superset with message_id) also decodes it.
        val local: ReportPayload = WireJson.json.decodeFromString(text)
        assertEquals("sent", local.event)
        assertEquals(1, local.partCount)
        assertEquals(1735689600000L, local.at)
    }

    @Test
    fun sendMessageRequest_roundTrips() {
        val text = fixture("send-message.request.json")
        val dto: SendMessageRequest = WireJson.json.decodeFromString(text)
        assertEquals("+14155552671", dto.to)
        assertEquals("Hello from Relay", dto.body)
        assertEquals("default", dto.subscriptionRef)
        assertEquals("smoke-1", dto.clientRef)
        roundTripKeys(text, WireJson.json.encodeToString(dto))
    }

    @Test
    fun sendMessageResponse_roundTripsWithNestedMessageKeys() {
        val text = fixture("send-message.response.json")
        val dto: SendMessageResponse = WireJson.json.decodeFromString(text)
        assertEquals("0192b8f0-0000-7000-8000-000000000001", dto.message.id)
        assertEquals("acc_primary", dto.message.accountId)
        assertEquals("pending", dto.message.state)
        assertEquals("+14155552671", dto.message.to)
        assertEquals("Hello from Relay", dto.message.body)
        assertEquals(0, dto.message.attempts)

        val again = WireJson.json.encodeToString(dto)
        roundTripKeys(text, again)
        val originalMsg = Json.parseToJsonElement(text).jsonObject["message"]!!.jsonObject
        val againMsg = Json.parseToJsonElement(again).jsonObject["message"]!!.jsonObject
        assertEquals(originalMsg.keys, againMsg.keys)
        assertTrue(againMsg["id"]!!.jsonPrimitive.contentOrNull!!.startsWith("0192"))
        assertEquals(0, againMsg["attempts"]!!.jsonPrimitive.intOrNull)
    }
}
