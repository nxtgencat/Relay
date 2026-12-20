package app.relay.sms.connection

import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApiClient
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.ReportPart
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.Sim
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class RelayApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: RelayApiClient

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        client = RelayApiClient(
            baseUrlProvider = { server.url("/").toString() },
            credentialProvider = { "rt_dev_testcred" },
            http = OkHttpClient(),
            // MockWebServer is plain http: LAN mode on for the wire-shape tests.
            lanModeProvider = { true },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun bodyOf(node: JsonObject): JsonObject = node

    private fun requestBody(): JsonObject {
        val req = server.takeRequest()
        val text = req.body.readUtf8()
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun claim_sendsMaxAndAuthParsesMessages() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"messages":[{"id":"m1","device_id":"dev1","direction":"out",""" +
                    """"to":"+14155552671","from":null,"state":"claimed",""" +
                    """"subscription_ref":null,"client_ref":null,"scheduled_at":1735689600000,""" +
                    """"expires_at":1735693200000,"attempts":0,"error_code":null,""" +
                    """"sent_at":null,"delivered_at":null,"received_at":null,""" +
                    """"created_at":1735689600000,"updated_at":1735689600000,"body":"Hello"}],""" +
                    """"retry_after_s":3}""",
            ),
        )

        val result = client.claim(5)

        val req = server.takeRequest()
        assertEquals("/v1/device/messages/claim", req.path)
        assertEquals("Bearer rt_dev_testcred", req.getHeader("Authorization"))
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(5, sentBody["max"]?.jsonPrimitive?.intOrNull)

        assertEquals(1, result.messages.size)
        val msg = result.messages[0]
        assertEquals("m1", msg.id)
        assertEquals("Hello", msg.body)
        assertEquals("+14155552671", msg.to)
        assertEquals("dev1", msg.deviceId)
        assertNull(msg.subscriptionRef)
        assertEquals(3, result.retryAfterS)
    }

    @Test
    fun report_sendsExactWireKeysWithoutMessageId() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"message":{"id":"m1","account_id":"acc_primary","device_id":"dev1",""" +
                    """"direction":"out","to":"+14155552671","from":null,"state":"sent",""" +
                    """"subscription_ref":"default","client_ref":null,"scheduled_at":1,""" +
                    """"expires_at":2,"attempts":0,"error_code":null,"sent_at":3,""" +
                    """"delivered_at":null,"received_at":null,"created_at":1,"updated_at":3,""" +
                    """"body":"Hello"}}""",
            ),
        )

        val payload = ReportPayload(
            messageId = "m1",
            event = "sent",
            partCount = 1,
            parts = listOf(ReportPart(0, "ok")),
            at = 1735689600000L,
        )
        val result = client.report("m1", payload)

        val req = server.takeRequest()
        assertEquals("/v1/device/messages/m1/report", req.path)
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(setOf("event", "parts", "part_count", "at"), sentBody.keys)
        assertEquals("sent", sentBody["event"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1, sentBody["part_count"]?.jsonPrimitive?.intOrNull)
        assertEquals(1735689600000L, sentBody["at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull())
        val part = sentBody["parts"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("index", "result"), part.keys)
        assertEquals(0, part["index"]?.jsonPrimitive?.intOrNull)
        assertEquals("ok", part["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals("sent", result.message.state)
    }

    @Test
    fun heartbeat_sendsBatterySimsAppVersion() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"server_time":1735689600000,"heartbeat_interval_s":60,"sms_per_minute":30}"""),
        )

        val result = client.heartbeat(
            HeartbeatPayload(
                battery = 87,
                sims = listOf(Sim(slot = 0, subId = 101, carrier = "Example Mobile", numberLast4 = "4567")),
                appVersion = "0.1.0",
            ),
        )

        val req = server.takeRequest()
        assertEquals("/v1/device/heartbeat", req.path)
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(setOf("battery", "sims", "app_version"), sentBody.keys)
        assertEquals(87, sentBody["battery"]?.jsonPrimitive?.intOrNull)
        val sim = sentBody["sims"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("slot", "sub_id", "carrier", "number_last4"), sim.keys)
        assertEquals(101, sim["sub_id"]?.jsonPrimitive?.intOrNull)
        assertEquals(1735689600000L, result.serverTime)
        assertEquals(60, result.heartbeatIntervalS)
        assertEquals(30, result.smsPerMinute)
    }

    @Test
    fun uploadInbound_postsPayloadAndParsesDeduplicated() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"id":"in1","deduplicated":false}"""),
        )

        val result = client.uploadInbound(
            InboundPayload(
                dedupeKey = "dk1",
                from = "+14155552671",
                body = "hi",
                receivedAt = 1735689600000L,
                subscriptionRef = "default",
            ),
        )

        val req = server.takeRequest()
        assertEquals("/v1/device/inbound", req.path)
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(
            setOf("dedupe_key", "from", "body", "received_at", "subscription_ref"),
            sentBody.keys,
        )
        assertEquals("in1", result.id)
        assertEquals(false, result.deduplicated)
    }

    @Test
    fun completePairing_usesSecretBearerAndParsesSasRequired() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"sas_required":true}"""),
        )

        val result = client.completePairing(
            pairingId = "pr_1",
            secret = "pair-secret",
            deviceInfo = PairingCompleteRequest(
                deviceName = "Pixel 8",
                sims = listOf(Sim(slot = 0, subId = 101)),
            ),
        )

        val req = server.takeRequest()
        assertEquals("/v1/pairings/pr_1/complete", req.path)
        assertEquals("Bearer pair-secret", req.getHeader("Authorization"))
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("Pixel 8", sentBody["device_name"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result.sasRequired)
    }

    @Test
    fun confirmSas_returnsCredential() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"device_id":"dev_1","credential":"rt_dev_newcred"}"""),
        )

        val result = client.confirmSas("pr_1", "pair-secret", "334709")

        val req = server.takeRequest()
        assertEquals("/v1/pairings/pr_1/sas-confirm", req.path)
        assertEquals("Bearer pair-secret", req.getHeader("Authorization"))
        val sentBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(setOf("code"), sentBody.keys)
        assertEquals("334709", sentBody["code"]?.jsonPrimitive?.contentOrNull)
        assertEquals("dev_1", result.deviceId)
        assertEquals("rt_dev_newcred", result.credential)
    }

    @Test
    fun unauthorized401_mapsEnvelopeCode() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":{"code":"unauthorized","message":"unauthorized"}}"""),
        )
        try {
            client.claim(1)
            fail("expected Unauthorized401")
        } catch (e: ApiError.Unauthorized401) {
            assertEquals("unauthorized", e.code)
        }
    }

    @Test
    fun pairingInvalid401_mapsEnvelopeCode() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":{"code":"pairing_invalid","message":"pairing invalid"}}"""),
        )
        try {
            client.confirmSas("pr_1", "wrong-secret", "000000")
            fail("expected Unauthorized401")
        } catch (e: ApiError.Unauthorized401) {
            assertEquals("pairing_invalid", e.code)
        }
    }

    @Test
    fun rateLimited429_parsesRetryAfterHeader() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(429)
                .setHeader("Retry-After", "7")
                .setBody("""{"error":{"code":"rate_limited","message":"rate limited"}}"""),
        )
        try {
            client.claim(1)
            fail("expected RateLimited429")
        } catch (e: ApiError.RateLimited429) {
            assertEquals(7, e.retryAfterS)
            assertEquals("rate_limited", e.code)
        }
    }

    @Test
    fun notFound404_maps() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(404)
                .setBody("""{"error":{"code":"not_found","message":"not found"}}"""),
        )
        try {
            client.report("nope", ReportPayload(messageId = "nope", event = "sent", partCount = 1, at = 1L))
            fail("expected NotFound404")
        } catch (e: ApiError.NotFound404) {
            assertEquals("not_found", e.code)
        }
    }

    @Test
    fun server500_mapsToServer5xx() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(500)
                .setBody("""{"error":{"code":"internal","message":"internal error"}}"""),
        )
        try {
            client.claim(1)
            fail("expected Server5xx")
        } catch (e: ApiError.Server5xx) {
            assertEquals(500, e.status)
        }
    }

    @Test
    fun validateBaseUrl_httpBlockedUnlessLanMode_httpsAlwaysOk() {
        // Pure policy: http blocked toggle-off, allowed toggle-on, https always.
        try {
            app.relay.sms.connection.net.validateBaseUrl("http://192.168.1.10:8080", lanMode = false)
            fail("expected CleartextBlocked for http with LAN mode off")
        } catch (e: ApiError.CleartextBlocked) {
            assertEquals("cleartext_blocked", e.code)
        }
        app.relay.sms.connection.net.validateBaseUrl("http://192.168.1.10:8080", lanMode = true)
        app.relay.sms.connection.net.validateBaseUrl("https://relay.example.com", lanMode = false)
        app.relay.sms.connection.net.validateBaseUrl("https://relay.example.com", lanMode = true)
        // Scheme matching is case-insensitive and ignores surrounding space.
        try {
            app.relay.sms.connection.net.validateBaseUrl("  HTTP://192.168.1.10 ", lanMode = false)
            fail("expected CleartextBlocked for uppercase HTTP")
        } catch (e: ApiError.CleartextBlocked) {
            // expected
        }
    }

    @Test
    fun httpBaseUrl_blockedClientMakesNoRequest_allowedClientProceeds() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"messages":[]}"""),
        )
        val blocked = RelayApiClient(
            baseUrlProvider = { server.url("/").toString() },
            credentialProvider = { "rt_dev_testcred" },
            http = OkHttpClient(),
            lanModeProvider = { false },
        )
        try {
            blocked.claim(1)
            fail("expected CleartextBlocked")
        } catch (e: ApiError.CleartextBlocked) {
            // expected: validation happens before any network call
        }
        assertEquals("no request may leave the device", 0, server.requestCount)

        val allowed = RelayApiClient(
            baseUrlProvider = { server.url("/").toString() },
            credentialProvider = { "rt_dev_testcred" },
            http = OkHttpClient(),
            lanModeProvider = { true },
        )
        allowed.claim(1)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun networkFailure_mapsToNetwork() = runBlocking {
        val deadClient = RelayApiClient(
            baseUrlProvider = { "http://127.0.0.1:1" },
            credentialProvider = { "rt_dev_x" },
            http = OkHttpClient(),
            lanModeProvider = { true },
        )
        try {
            deadClient.claim(1)
            fail("expected Network")
        } catch (e: ApiError.Network) {
            assertTrue(e.cause != null)
        }
    }
}
