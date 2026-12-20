package app.relay.sms.connection

import app.relay.sms.connection.net.Sleeper
import app.relay.sms.connection.net.WsClient
import app.relay.sms.connection.net.WsFrame
import app.relay.sms.connection.net.WsState
import app.relay.sms.connection.net.wsBackoffMs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class WsClientTest {
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        scope = CoroutineScope(Dispatchers.IO + Job())
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun awaitUntil(timeoutMs: Long = 8_000, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    private fun client(
        frames: MutableList<WsFrame>,
        sleeper: Sleeper = Sleeper { ms -> kotlinx.coroutines.delay(ms) },
        logger: (String) -> Unit = {},
        random: () -> Double = { 0.5 },
    ): WsClient = WsClient(
        baseUrlProvider = { server.url("/").toString() },
        credentialProvider = { "rt_dev_testcred" },
        onFrame = { frames.add(it) },
        scope = scope,
        sleeper = sleeper,
        jitterRandom = random,
        http = OkHttpClient(),
        logger = logger,
    )

    private fun upgradeSending(vararg texts: String): MockResponse =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                for (text in texts) webSocket.send(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        })

    @Test
    fun backoffPureSequenceCapsAtSixtySeconds() {
        // random01 = 0.5 -> jitter factor exactly 1.0
        val seq = (0..8).map { wsBackoffMs(it, 0.5) }
        assertEquals(
            listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L, 60000L),
            seq,
        )
        // jitter bounds at attempt 0: 800..1200
        assertEquals(800L, wsBackoffMs(0, 0.0))
        assertEquals(1200L, wsBackoffMs(0, 1.0))
    }

    @Test
    fun connect_mapsFramesAndIgnoresMalformed() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        val logs = CopyOnWriteArrayList<String>()
        server.enqueue(
            upgradeSending(
                """{"v":1,"type":"messages.available","ids":["m1","m2"]}""",
                """{"v":1,"type":"message.updated","message":{"id":"m9","account_id":"acc_primary",""" +
                    """"device_id":"dev1","direction":"out","to":"+14155552671","from":null,""" +
                    """"state":"sent","subscription_ref":"default","client_ref":null,""" +
                    """"scheduled_at":1,"expires_at":2,"attempts":0,"error_code":null,""" +
                    """"sent_at":3,"delivered_at":null,"received_at":null,"created_at":1,""" +
                    """"updated_at":3,"body":"Hello"}}""",
                """{"v":1,"type":"device.presence","device_id":"dev1","online":true,"last_seen_at":1735689600000}""",
                """{"v":1,"type":"something.new","x":1}""",
                "not-json{{{",
            ),
        )
        val ws = client(frames, logger = { logs.add(it) })

        ws.start()
        awaitUntil { ws.state.value == WsState.Connected }
        awaitUntil { frames.size >= 4 }

        val doorbell = frames[0] as WsFrame.MessagesAvailable
        assertEquals(listOf("m1", "m2"), doorbell.ids)

        val updated = frames[1] as WsFrame.MessageUpdated
        assertEquals("m9", updated.message.id)
        assertEquals("sent", updated.message.state)
        assertEquals("Hello", updated.message.body)

        val presence = frames[2] as WsFrame.DevicePresence
        assertEquals("dev1", presence.deviceId)
        assertEquals(true, presence.online)
        assertEquals(1735689600000L, presence.lastSeenAt)

        assertEquals(WsFrame.Unknown("something.new"), frames[3])
        // Malformed frame: logged, no extra frame delivered, still connected.
        awaitUntil { logs.any { it.contains("malformed") } }
        Thread.sleep(200)
        assertEquals(4, frames.size)
        assertEquals(WsState.Connected, ws.state.value)
        assertTrue(logs.any { it.contains("something.new") })
        ws.stop()
    }

    @Test
    fun unauthorized401_setsRevokedAndDoesNotReconnect() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        val delays = CopyOnWriteArrayList<Long>()
        repeat(4) {
            server.enqueue(
                MockResponse().setResponseCode(401)
                    .setBody("""{"error":{"code":"unauthorized","message":"unauthorized"}}"""),
            )
        }
        val ws = client(
            frames,
            sleeper = Sleeper { ms -> delays.add(ms) },
        )

        ws.start()
        awaitUntil { ws.state.value == WsState.Revoked }
        Thread.sleep(400)
        assertEquals(1, server.requestCount)
        assertTrue("expected no backoff sleeps, got $delays", delays.isEmpty())
        ws.stop()
    }

    @Test
    fun deviceRevokedFrame_setsRevokedAndStops() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        server.enqueue(upgradeSending("""{"v":1,"type":"device.revoked"}"""))
        val delays = CopyOnWriteArrayList<Long>()
        val ws = client(frames, sleeper = Sleeper { ms -> delays.add(ms) })

        ws.start()
        awaitUntil { ws.state.value == WsState.Revoked }
        awaitUntil { frames.any { it is WsFrame.DeviceRevoked } }
        Thread.sleep(300)
        assertEquals(1, server.requestCount)
        ws.stop()
    }

    @Test
    fun backoffSequenceWithFakeSleeper() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        val delays = CopyOnWriteArrayList<Long>()
        repeat(12) { server.enqueue(MockResponse().setResponseCode(500)) }
        val ws = client(frames, sleeper = Sleeper { ms -> delays.add(ms) })

        ws.start()
        awaitUntil { delays.size >= 4 }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L), delays.take(4))
        ws.stop()
    }

    @Test
    fun stopCancelsPendingReconnect() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        val delays = CopyOnWriteArrayList<Long>()
        repeat(4) { server.enqueue(MockResponse().setResponseCode(500)) }
        val ws = client(
            frames,
            sleeper = Sleeper { ms ->
                delays.add(ms)
                awaitCancellation()
            },
        )

        ws.start()
        awaitUntil { delays.size >= 1 }
        assertEquals(1000L, delays[0])
        ws.stop()

        awaitUntil { ws.state.value == WsState.Disconnected }
        val countAtStop = server.requestCount
        Thread.sleep(300)
        assertEquals(countAtStop, server.requestCount)
    }

    @Test
    fun startStopAreIdempotent() {
        val frames = CopyOnWriteArrayList<WsFrame>()
        server.enqueue(upgradeSending("""{"v":1,"type":"messages.available","ids":[]}"""))
        val ws = client(frames)

        ws.start()
        ws.start()
        awaitUntil { ws.state.value == WsState.Connected }
        ws.stop()
        ws.stop()
        awaitUntil { ws.state.value == WsState.Disconnected }
    }
}
