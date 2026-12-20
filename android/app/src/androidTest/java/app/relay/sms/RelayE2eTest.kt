package app.relay.sms

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SendMessageResponse
import app.relay.sms.core.WireJson
import app.relay.sms.core.computeSasCode
import app.relay.sms.core.parsePairingPayload
import app.relay.sms.connection.service.GatewayService
import app.relay.sms.connection.sync.SyncTrigger
// gatewaySeen now reads the container gatewayRunning StateFlow (the
// notification-presence probe was removed in the M4 review wave).
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator <-> real-server e2e loop (M4 Task 5). Runs ONLY via
 * `RELAY_E2E=1 bash android/scripts/ci.sh`, which boots the host Relay
 * server on 127.0.0.1:18080 (temp DB, LAN mode), `adb reverse`s it into
 * the emulator, boots/launches the app, grants the SMS permissions, and
 * passes [ARG_SERVER_URL]/[ARG_ADMIN_PASSWORD] as instrumentation args.
 *
 * Flow (no camera): admin login -> create pairing -> take the secret from
 * the QR payload -> the exact client calls PairingViewModel makes
 * (completePairing step1 -> :core SAS -> confirmSas) -> credential sealed
 * in SecretStore + prefs saved -> API key created -> POST /v1/messages
 * ("e2e-hello", Idempotency-Key) -> container.startGateway() -> poll the
 * real SyncEngine until the server message leaves pending/claimed, the
 * Room marker exists, and the uplink queue for the message drained.
 * The emulator radio outcome is whatever it is (sent intent may or may
 * not fire); delivered is never asserted unless the emulator produces it.
 */
@RunWith(AndroidJUnit4::class)
class RelayE2eTest {

    private data class HttpResult(val code: Int, val body: String, val setCookie: String?)

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Test
    fun e2e_pairSendClaimRadioDrain() {
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            val serverBase = args.getString(ARG_SERVER_URL)
                ?: error("missing instrumentation arg $ARG_SERVER_URL (run via RELAY_E2E=1 ci.sh)")
            val adminPassword = args.getString(ARG_ADMIN_PASSWORD)
                ?: args.getString(ARG_ADMIN_KEY)
                ?: error("missing instrumentation arg $ARG_ADMIN_PASSWORD (run via RELAY_E2E=1 ci.sh)")
            val base = serverBase.trimEnd('/')

            val context = ApplicationProvider.getApplicationContext<Context>()
            val app = context as RelayApplication
            val container = app.container

            // Defensive clean slate (ci.sh also pm-clears before launch).
            container.prefsStore.setServerUrl(null)
            container.prefsStore.setDeviceId(null)
            container.prefsStore.setCredentialEnc(null)
            // The host server is plain http:// on loopback (direct flavor
            // permits cleartext at the OS level); the client policy still
            // needs LAN mode on — the same opt-in the pairing warning grants.
            container.setLanModeEnabled(true)

            // (a) Admin session + pairing session creation (raw HTTP in test).
            val loginBody = buildJsonObject { put("password", adminPassword) }.toString()
            val login = postJson("$base/v1/auth/login", loginBody)
            assertEquals("login status, body=${login.body}", 200, login.code)
            val cookie = login.setCookie?.substringBefore(';')
            assertTrue("login must set relay_session cookie", cookie?.startsWith("relay_session=") == true)

            val pairingResp = postJson(
                "$base/v1/pairings", "{}",
                headers = mapOf("Cookie" to cookie!!),
            )
            assertEquals("create-pairing status, body=${pairingResp.body}", 201, pairingResp.code)
            val pairingJson = Json.parseToJsonElement(pairingResp.body).jsonObject
            val pairingId = pairingJson.str("pairing_id")
            val qrPayload = pairingJson.str("qr_payload")
            val serverSas = pairingJson.str("sas_code")
            assertTrue("pairing_id present", !pairingId.isNullOrBlank())
            assertTrue("qr_payload present", !qrPayload.isNullOrBlank())
            assertTrue("sas_code present", !serverSas.isNullOrBlank())

            // Secret comes from the QR payload, exactly as a camera scan would deliver it.
            val payload = parsePairingPayload(qrPayload)
            assertNotNull("qr payload must parse", payload)
            assertEquals(pairingId, payload!!.pairingId)
            assertEquals("payload server must be the ci RELAY_PUBLIC_URL", base, payload.serverUrl.trimEnd('/'))

            // (b) Pairing WITHOUT camera: same calls PairingViewModel makes.
            // Device info from emulator Build; sims=[] (server accepts; pairing
            // precedes the READ_PHONE_STATE grant in onboarding anyway).
            val deviceInfo = PairingCompleteRequest(
                deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "relay-e2e emulator",
                model = Build.MODEL,
                androidVersion = "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
                appVersion = "0.1.0-e2e",
                sims = emptyList(),
            )
            val pairingApi = container.pairingApi(payload.serverUrl)
            val step1 = pairingApi.completePairing(
                pairingId = payload.pairingId,
                secret = payload.secret,
                deviceInfo = deviceInfo,
            )
            assertTrue("step1 must require SAS", step1.sasRequired)
            val sasCode = computeSasCode(payload.secret, payload.pairingId)
            assertEquals("phone SAS must equal server-issued SAS", serverSas, sasCode)

            val credentialResp = pairingApi.confirmSas(
                pairingId = payload.pairingId,
                secret = payload.secret,
                code = sasCode,
            )
            assertTrue("device_id present", credentialResp.deviceId.isNotBlank())
            assertTrue("credential present", credentialResp.credential.isNotBlank())

            // Seal + persist exactly as PairingViewModel.runConfirm does.
            val sealed = container.secretStore.seal(credentialResp.credential)
            container.prefsStore.setServerUrl(payload.serverUrl)
            container.prefsStore.setDeviceId(credentialResp.deviceId)
            container.prefsStore.setCredentialEnc(sealed)

            assertEquals(payload.serverUrl, container.prefsStore.serverUrl.first())
            assertEquals(credentialResp.deviceId, container.prefsStore.deviceId.first())
            val storedEnc = container.prefsStore.credentialEnc.first()
            assertTrue("credential_enc stored", !storedEnc.isNullOrBlank())
            assertEquals(
                "sealed credential must unseal to the issued credential",
                credentialResp.credential,
                container.secretStore.unseal(storedEnc!!),
            )
            // AppContainer caches prefs for its API providers; wait for the
            // cache collectors to observe the pairing before syncing.
            val cacheDeadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < cacheDeadline) {
                if (container.currentServerUrl() == payload.serverUrl &&
                    container.currentCredential() == credentialResp.credential
                ) break
                delay(200)
            }
            assertEquals(payload.serverUrl, container.currentServerUrl())
            assertEquals(credentialResp.credential, container.currentCredential())

            // (c) Server send with a fresh scoped API key.
            val keyResp = postJson(
                "$base/v1/api-keys",
                buildJsonObject {
                    put("name", "relay-e2e")
                    put("scopes", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("sms:send"))
                        add(kotlinx.serialization.json.JsonPrimitive("sms:read"))
                    })
                }.toString(),
                headers = mapOf("Cookie" to cookie),
            )
            assertEquals("create-api-key status, body=${keyResp.body}", 201, keyResp.code)
            val apiKey = Json.parseToJsonElement(keyResp.body).jsonObject.str("key")
            assertTrue("api key plaintext returned once", !apiKey.isNullOrBlank())

            val idempotencyKey = "e2e-" + UUID.randomUUID().toString()
            val sendResp = postJson(
                "$base/v1/messages",
                buildJsonObject {
                    // Valid NANP fictional-range number: the server's
                    // libphonenumber isValid() rejects +15551234567.
                    put("to", "+12125550123")
                    put("body", "e2e-hello")
                }.toString(),
                headers = mapOf(
                    "Authorization" to "Bearer $apiKey",
                    "Idempotency-Key" to idempotencyKey,
                ),
            )
            assertEquals("send status, body=${sendResp.body}", 201, sendResp.code)
            val sendBody = WireJson.json.decodeFromString<SendMessageResponse>(sendResp.body)
            val messageId = sendBody.message.id
            assertEquals("fresh message starts pending", "pending", sendBody.message.state)

            // (d) Start the gateway FGS, then poll the real sync loop.
            // The gateway's WS-connected run plus these manual triggers are
            // the same SyncEngine entry production uses; manual passes also
            // drain the radio_started row queued during claim dispatch.
            container.startGateway()
            try {
                val observedMarkerStates = linkedSetOf<String>()
                val observedServerStates = linkedSetOf<String>()
                val observedUplinkEvents = linkedSetOf<String>()
                var gatewaySeen = false
                var gatewayServiceSeen = false
                var lastNotifIds: List<Int> = emptyList()
                var lastServerState: String? = null
                var lastErrorCode: String? = null
                var lastMarkerState: String? = null
                var lastUplinkRemaining: Int? = null

                // Sample BEFORE each sync pass, so transient rows queued by
                // the previous pass (radio_started, then a callback's
                // sent/failed) are observed before the drain deletes them.
                // Returns true once the server reached a stable outcome
                // (sent/delivered/failed) with marker present + uplink empty.
                suspend fun sample(): Boolean {
                    val marker = container.markerRepository.get(messageId)
                    lastMarkerState = marker?.state
                    marker?.let { observedMarkerStates += it.state }

                    val uplinkRows = container.uplinkQueueRepository.forMessage(messageId)
                    lastUplinkRemaining = uplinkRows.size
                    for (row in uplinkRows) {
                        runCatching {
                            WireJson.json.decodeFromString<ReportPayload>(row.payloadJson)
                        }.getOrNull()?.let { observedUplinkEvents += it.event }
                    }

                    val getResp = getJson(
                        "$base/v1/messages/$messageId",
                        headers = mapOf("Authorization" to "Bearer $apiKey"),
                    )
                    assertEquals("get-message status, body=${getResp.body}", 200, getResp.code)
                    val fetched = WireJson.json.decodeFromString<SendMessageResponse>(getResp.body)
                    lastServerState = fetched.message.state
                    lastErrorCode = fetched.message.errorCode
                    observedServerStates += fetched.message.state

                    if (container.gatewayRunning.value) gatewaySeen = true
                    if (isGatewayServiceRunning(context)) gatewayServiceSeen = true
                    lastNotifIds = runCatching {
                        NotificationManagerCompat.from(context).activeNotifications.map { it.id }
                    }.getOrDefault(emptyList())

                    return lastServerState in setOf("sent", "delivered", "failed") &&
                        marker != null && uplinkRows.isEmpty()
                }

                // FGS startup is asynchronous; give the service time to come
                // up before the (fast) radio outcome ends the poll.
                val gatewayDeadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < gatewayDeadline && !gatewaySeen && !gatewayServiceSeen) {
                    if (container.gatewayRunning.value) gatewaySeen = true
                    if (isGatewayServiceRunning(context)) gatewayServiceSeen = true
                    if (!gatewaySeen && !gatewayServiceSeen) delay(250)
                }
                lastNotifIds = runCatching {
                    NotificationManagerCompat.from(context).activeNotifications.map { it.id }
                }.getOrDefault(emptyList())

                val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
                var done = false
                while (System.currentTimeMillis() < deadline && !done) {
                    done = sample()
                    if (done) break
                    container.syncEngine.syncNow(SyncTrigger.MANUAL)
                    delay(200)
                }
                if (!done) sample()

                val diag = "serverStates=$observedServerStates markerStates=$observedMarkerStates " +
                    "uplinkEvents=$observedUplinkEvents lastState=$lastServerState " +
                    "lastErrorCode=$lastErrorCode lastMarker=$lastMarkerState " +
                    "uplinkRemaining=$lastUplinkRemaining gatewaySeen=$gatewaySeen " +
                    "gatewayServiceSeen=$gatewayServiceSeen activeNotifIds=$lastNotifIds"
                // States/ids only — no bodies, numbers, or credentials (wire freeze).
                Log.i("RelayE2eDiag", diag)

                // FGS proof: the container gatewayRunning StateFlow (set by
                // the service itself) or the own-process running-services
                // entry sees GatewayService — accept either, both values
                // recorded in diag (see report).
                assertTrue(
                    "gateway FGS must be running (gatewayRunning flow or running-service); $diag",
                    gatewaySeen || gatewayServiceSeen,
                )

                // Achievable chain on the emulator: the message must leave
                // pending/claimed (radio_started drain moves it to sending;
                // a sent callback moves it to sent; delivery only if the
                // emulator produces it). Never assert delivered here.
                assertTrue(
                    "server message must not stay pending/claimed; $diag",
                    lastServerState != null && lastServerState !in setOf("pending", "claimed"),
                )
                assertNotNull("Room marker must exist for the message; $diag", lastMarkerState)
                assertTrue(
                    "uplink for the message must be drained; $diag",
                    lastUplinkRemaining == 0,
                )
                // radio_started is the drain proof when the radio path ran;
                // a NO_SIM/failed terminal (seen in uplink events) is the
                // documented emulator fallback (state != claimed above).
                assertTrue(
                    "radio_started must be reported OR a terminal failed report drained; $diag",
                    "radio_started" in observedUplinkEvents ||
                        lastServerState == "failed" ||
                        lastServerState == "sent" ||
                        lastServerState == "delivered",
                )
            } finally {
                try {
                    container.stopGateway()
                } catch (e: Exception) {
                    // Best-effort cleanup; instrumentation teardown also ends the process.
                }
            }
        }
    }

    /** Own-process running-services probe (fallback FGS evidence; see poll diag). */
    private fun isGatewayServiceRunning(context: Context): Boolean = try {
        val am = context.getSystemService(ActivityManager::class.java)
        am?.getRunningServices(Int.MAX_VALUE)
            ?.any { it.service.className == GatewayService::class.java.name } == true
    } catch (e: Exception) {
        false
    }

    private fun postJson(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): HttpResult {
        val builder = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        http.newCall(builder.build()).execute().use { resp ->
            return HttpResult(
                code = resp.code,
                body = resp.body.string(),
                setCookie = resp.headers.values("Set-Cookie").firstOrNull(),
            )
        }
    }

    private fun getJson(url: String, headers: Map<String, String> = emptyMap()): HttpResult {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        http.newCall(builder.build()).execute().use { resp ->
            return HttpResult(code = resp.code, body = resp.body.string(), setCookie = null)
        }
    }

    private fun kotlinx.serialization.json.JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.content

    private companion object {
        const val ARG_SERVER_URL = "RELAY_E2E_SERVER_URL"
        const val ARG_ADMIN_PASSWORD = "RELAY_E2E_ADMIN_PASSWORD"
        const val ARG_ADMIN_KEY = "RELAY_E2E_ADMIN_KEY"
        const val POLL_TIMEOUT_MS = 60_000L
    }
}
