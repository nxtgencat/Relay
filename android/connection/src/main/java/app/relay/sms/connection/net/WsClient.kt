package app.relay.sms.connection.net

import app.relay.sms.core.MessageDto
import app.relay.sms.core.WireJson
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Pluggable sleep seam so reconnect backoff is deterministically testable. */
fun interface Sleeper {
    suspend fun sleep(ms: Long)
}

/** Production [Sleeper]: cancellable coroutine delay. */
object RealSleeper : Sleeper {
    override suspend fun sleep(ms: Long) = delay(ms)
}

/**
 * Exponential reconnect backoff: 1s doubling to a 60s cap, ±20% jitter from
 * [random01] in `[0,1]` (0.5 = no jitter), final value capped at 60s.
 * `attempt` is the 0-based consecutive-failure count.
 */
internal fun wsBackoffMs(attempt: Int, random01: Double): Long {
    var base = 1_000L
    repeat(attempt.coerceIn(0, 6)) { base *= 2 }
    base = min(base, 60_000L)
    val factor = 0.8 + 0.4 * random01.coerceIn(0.0, 1.0)
    return min((base * factor).roundToLong(), 60_000L).coerceAtLeast(1L)
}

/** Connection lifecycle for [WsClient.state]. */
sealed interface WsState {
    data object Disconnected : WsState
    data object Connecting : WsState
    data object Connected : WsState

    /** Server rejected the credential (401 on upgrade) or sent `device.revoked`: never auto-reconnects. */
    data object Revoked : WsState
}

/** Parsed server->phone frames (`{v:1, type, ...}` envelope, catalogs/ws-events.md). */
sealed interface WsFrame {
    /** `messages.available` doorbell: carries ids only; the phone pulls via REST claim. */
    data class MessagesAvailable(val ids: List<String>) : WsFrame

    /** `message.updated` with the full [MessageDto]. */
    data class MessageUpdated(val message: MessageDto) : WsFrame

    /** `device.presence` (debounced online transitions). */
    data class DevicePresence(val deviceId: String, val online: Boolean, val lastSeenAt: Long?) : WsFrame

    /** `device.revoked`: credential wiped server-side; client must stop and not retry. */
    data object DeviceRevoked : WsFrame

    /** Any other well-formed frame type: delivered for observability, ignored by consumers. */
    data class Unknown(val rawType: String) : WsFrame
}

/**
 * Persistent device WebSocket to `{base}/v1/device/ws` (device credential as
 * Bearer on the upgrade request). Pull-is-truth: frames are doorbells only —
 * the caller reacts (claim etc.), never trusts frame payloads as work.
 *
 * Keepalive: OkHttp protocol-level ping every 20s (`pingInterval` on the
 * client; the server auto-pongs, and also answers text `ping`/`{"type":"ping"}`
 * with `pong`, which this client drops). Pass an [OkHttpClient] with
 * `pingInterval` set, or use the default built here.
 *
 * Reconnect: exponential backoff 1s->60s ±20% jitter via [sleeper]/[jitterRandom]
 * seams, while started. A 401 upgrade or a `device.revoked` frame moves
 * [state] to [WsState.Revoked] and stops the loop (no retry storm on a dead
 * credential). [start]/[stop] are idempotent; [stop] cancels any pending
 * reconnect sleep. Callbacks ([onFrame], [logger]) run on the OkHttp reader
 * thread — hop threads in consumers. [logger] receives frame-type codes only
 * (never payloads or credentials); inject an `android.util.Log` wrapper in the app.
 */
class WsClient(
    private val baseUrlProvider: () -> String,
    private val credentialProvider: () -> String?,
    private val onFrame: (WsFrame) -> Unit,
    private val scope: CoroutineScope,
    private val sleeper: Sleeper = RealSleeper,
    private val jitterRandom: () -> Double = { Random.nextDouble() },
    private val http: OkHttpClient = defaultWsHttp(),
    private val logger: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<WsState>(WsState.Disconnected)

    /** Current connection state. */
    val state: StateFlow<WsState> = _state.asStateFlow()

    private val lock = Any()
    private var started = false
    private var revoked = false
    private var loopJob: Job? = null

    @Volatile
    private var socket: WebSocket? = null

    /** Starts the connect/reconnect loop. Idempotent while running. */
    fun start() {
        synchronized(lock) {
            if (started && loopJob?.isActive == true) return
            started = true
            revoked = false
        }
        loopJob = scope.launch { runLoop() }
    }

    /** Stops the loop, cancels any pending reconnect sleep, closes the socket. Idempotent. */
    fun stop() {
        synchronized(lock) {
            if (!started && loopJob == null) return
            started = false
        }
        loopJob?.cancel()
        loopJob = null
        socket?.close(1000, null)
        socket?.cancel()
        socket = null
        if (!revoked) _state.value = WsState.Disconnected
    }

    private suspend fun runLoop() {
        var attempt = 0
        while (isStarted() && !isRevoked() && currentCoroutineContext().isActive) {
            _state.value = WsState.Connecting
            val opened = try {
                connectOnce()
            } catch (e: CancellationException) {
                break
            } catch (e: Exception) {
                false
            }
            if (isRevoked()) {
                _state.value = WsState.Revoked
                break
            }
            if (!isStarted() || !currentCoroutineContext().isActive) break
            if (opened) attempt = 0
            val delayMs = wsBackoffMs(attempt, jitterRandom())
            attempt++
            _state.value = WsState.Disconnected
            try {
                sleeper.sleep(delayMs)
            } catch (e: CancellationException) {
                break
            }
        }
        if (isRevoked()) {
            _state.value = WsState.Revoked
        } else if (!isStarted()) {
            _state.value = WsState.Disconnected
        }
    }

    private fun isStarted(): Boolean = synchronized(lock) { started }

    private fun isRevoked(): Boolean = synchronized(lock) { revoked }

    private fun markRevoked() {
        synchronized(lock) { revoked = true }
        _state.value = WsState.Revoked
    }

    /**
     * One connection attempt; suspends until the socket closes/fails.
     * Returns whether the upgrade ever opened (backoff reset signal).
     */
    private suspend fun connectOnce(): Boolean {
        var opened = false
        suspendCancellableCoroutine<Unit> { cont ->
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    socket = webSocket
                    _state.value = WsState.Connected
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (cont.isActive) cont.resumeWith(Result.success(Unit))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (response?.code == 401) markRevoked()
                    if (cont.isActive) cont.resumeWith(Result.success(Unit))
                }
            }
            val request = wsRequest()
            val ws = http.newWebSocket(request, listener)
            socket = ws
            cont.invokeOnCancellation { ws.cancel() }
        }
        return opened
    }

    private fun wsRequest(): Request {
        val url = wsUrl()
        return Request.Builder()
            .url(url)
            .apply {
                credentialProvider()?.takeIf { it.isNotBlank() }?.let { cred ->
                    header("Authorization", "Bearer $cred")
                }
            }
            .build()
    }

    private fun wsUrl(): String {
        // HttpUrl.Builder rejects ws/wss schemes; string form is the supported
        // route (Request.Builder.url parses ws:// via HttpUrl.parse).
        val trimmed = baseUrlProvider().trimEnd('/')
        val wsBase = when {
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            else -> trimmed
        }
        return "$wsBase/v1/device/ws"
    }

    private fun handleMessage(text: String) {
        if (text == "pong") return
        val element = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            logger("ws malformed frame dropped")
            return
        }
        val obj = element as? JsonObject
        if (obj == null) {
            logger("ws malformed frame dropped")
            return
        }
        val type = obj["type"]?.jsonPrimitive?.contentOrNull
        if (type == null) {
            logger("ws malformed frame dropped (no type)")
            return
        }
        val version = obj["v"]?.jsonPrimitive?.intOrNull
        if (version != null && version != 1) {
            logger("ws unknown frame type=$type v=$version")
            onFrame(WsFrame.Unknown(type))
            return
        }
        when (type) {
            "messages.available" -> {
                val ids = try {
                    obj["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                } catch (e: Exception) {
                    logger("ws malformed frame dropped type=$type")
                    return
                }
                onFrame(WsFrame.MessagesAvailable(ids))
            }
            "message.updated" -> {
                val message = try {
                    obj["message"]?.let {
                        WireJson.json.decodeFromJsonElement(MessageDto.serializer(), it)
                    }
                } catch (e: Exception) {
                    null
                }
                if (message == null) {
                    logger("ws malformed frame dropped type=$type")
                    return
                }
                onFrame(WsFrame.MessageUpdated(message))
            }
            "device.presence" -> {
                val deviceId = obj["device_id"]?.jsonPrimitive?.contentOrNull
                val online = obj["online"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                if (deviceId == null || online == null) {
                    logger("ws malformed frame dropped type=$type")
                    return
                }
                val lastSeenAt = obj["last_seen_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                onFrame(WsFrame.DevicePresence(deviceId, online, lastSeenAt))
            }
            "device.revoked" -> {
                markRevoked()
                onFrame(WsFrame.DeviceRevoked)
                socket?.close(1000, null)
            }
            else -> {
                logger("ws unknown frame type=$type")
                onFrame(WsFrame.Unknown(type))
            }
        }
    }

    private companion object {
        /**
         * Default WS client: 20s protocol ping keepalive, no call/read
         * timeouts (a web socket is long-lived; the ping detects dead peers).
         */
        fun defaultWsHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
