package app.relay.sms.ui.health

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.connection.net.WsState
import app.relay.sms.ui.onboarding.OnboardingPermissions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class HealthCheckId {
    CREDENTIAL,
    WEBSOCKET,
    GATEWAY,
    BATTERY,
    PERMISSIONS,
    HEARTBEAT,
    SERVER,
}

enum class HealthStatus { PASS, WARN, FAIL }

data class HealthRow(val id: HealthCheckId, val status: HealthStatus)

/** All inputs the health verdicts are computed from (one live snapshot). */
data class HealthInput(
    val credentialPresent: Boolean,
    val wsState: WsState,
    val gatewayRunning: Boolean,
    val batteryUnrestricted: Boolean,
    val grantedPermissions: Set<String>,
    val lastHeartbeatAt: Long?,
    val lastSyncOk: Boolean?,
)

/** Heartbeat ages: <=5m PASS, <=15m WARN (one periodic-pull window), older FAIL. */
const val HEARTBEAT_FRESH_MS: Long = 5 * 60_000L
const val HEARTBEAT_STALE_MS: Long = 15 * 60_000L

/**
 * Pure verdict mapping (blueprint R-APP-002: state exactly what's wrong).
 * - CREDENTIAL: absent FAIL.
 * - WEBSOCKET: Connected PASS; Connecting/Disconnected WARN; Revoked FAIL.
 * - GATEWAY: running PASS; stopped WARN (periodic pull still heals).
 * - BATTERY: unrestricted PASS; optimized FAIL.
 * - PERMISSIONS: all required granted PASS; any missing FAIL.
 * - HEARTBEAT: unpaired/never FAIL; age<=5m PASS; <=15m WARN; older FAIL.
 * - SERVER: last sync Ok PASS; Failed/Revoked FAIL; never run WARN.
 */
fun evaluateHealth(input: HealthInput, now: Long): List<HealthRow> {
    val heartbeatStatus = when {
        !input.credentialPresent -> HealthStatus.FAIL
        input.lastHeartbeatAt == null -> HealthStatus.FAIL
        else -> {
            val age = (now - input.lastHeartbeatAt).coerceAtLeast(0L)
            when {
                age <= HEARTBEAT_FRESH_MS -> HealthStatus.PASS
                age <= HEARTBEAT_STALE_MS -> HealthStatus.WARN
                else -> HealthStatus.FAIL
            }
        }
    }
    val serverStatus = when (input.lastSyncOk) {
        true -> HealthStatus.PASS
        false -> HealthStatus.FAIL
        null -> HealthStatus.WARN
    }
    return listOf(
        HealthRow(
            HealthCheckId.CREDENTIAL,
            if (input.credentialPresent) HealthStatus.PASS else HealthStatus.FAIL,
        ),
        HealthRow(
            HealthCheckId.WEBSOCKET,
            when (input.wsState) {
                WsState.Connected -> HealthStatus.PASS
                WsState.Revoked -> HealthStatus.FAIL
                else -> HealthStatus.WARN
            },
        ),
        HealthRow(
            HealthCheckId.GATEWAY,
            if (input.gatewayRunning) HealthStatus.PASS else HealthStatus.WARN,
        ),
        HealthRow(
            HealthCheckId.BATTERY,
            if (input.batteryUnrestricted) HealthStatus.PASS else HealthStatus.FAIL,
        ),
        HealthRow(
            HealthCheckId.PERMISSIONS,
            if (OnboardingPermissions.REQUIRED.all { it in input.grantedPermissions }) {
                HealthStatus.PASS
            } else {
                HealthStatus.FAIL
            },
        ),
        HealthRow(HealthCheckId.HEARTBEAT, heartbeatStatus),
        HealthRow(HealthCheckId.SERVER, serverStatus),
    )
}

/**
 * Health screen ViewModel: assembles [HealthInput] from prefs/WS flows plus
 * synchronous framework probes (re-read on [refresh] — call it on resume and
 * from each Fix action), and re-evaluates verdicts on every input change.
 */
class HealthViewModel(
    credentialPresent: Flow<Boolean>,
    wsState: Flow<WsState>,
    lastHeartbeatAt: Flow<Long?>,
    lastSyncOk: Flow<Boolean?>,
    gatewayRunning: Flow<Boolean>,
    private val batteryUnrestricted: () -> Boolean,
    private val grantedPermissions: () -> Set<String>,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ViewModel() {

    private var credential = false
    private var ws: WsState = WsState.Disconnected
    private var heartbeatAt: Long? = null
    private var syncOk: Boolean? = null
    private var gateway = false
    private var battery = false
    private var permissions: Set<String> = emptySet()

    private val _state = MutableStateFlow<List<HealthRow>>(emptyList())
    val state: StateFlow<List<HealthRow>> = _state.asStateFlow()

    init {
        viewModelScope.launch { credentialPresent.collect { credential = it; recompute() } }
        viewModelScope.launch { wsState.collect { ws = it; recompute() } }
        viewModelScope.launch { lastHeartbeatAt.collect { heartbeatAt = it; recompute() } }
        viewModelScope.launch { lastSyncOk.collect { syncOk = it; recompute() } }
        viewModelScope.launch { gatewayRunning.collect { gateway = it; recompute() } }
        refresh()
    }

    fun refresh() {
        battery = batteryUnrestricted()
        permissions = grantedPermissions()
        recompute()
    }

    private fun recompute() {
        _state.value = evaluateHealth(
            HealthInput(
                credentialPresent = credential,
                wsState = ws,
                gatewayRunning = gateway,
                batteryUnrestricted = battery,
                grantedPermissions = permissions,
                lastHeartbeatAt = heartbeatAt,
                lastSyncOk = syncOk,
            ),
            clock(),
        )
    }
}
