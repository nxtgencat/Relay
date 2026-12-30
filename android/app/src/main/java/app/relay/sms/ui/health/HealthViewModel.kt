package app.relay.sms.ui.health

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.R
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

/**
 * One health verdict plus its localized explanation: [detailRes] is a
 * string resource (optionally formatted with [detailArg], e.g. the
 * pre-formatted heartbeat age or the missing-permissions count).
 */
data class HealthRow(
    val id: HealthCheckId,
    val status: HealthStatus,
    val detailRes: Int? = null,
    val detailArg: String? = null,
)

/** Simple relative-age phrase for the heartbeat detail (computed before rounding, per prototype). */
internal fun relativeHeartbeatText(ageMs: Long): String {
    val age = ageMs.coerceAtLeast(0L)
    val minutes = age / 60_000L
    return when {
        minutes < 1L -> "just now"
        minutes < 60L -> if (minutes == 1L) "1 minute ago" else "$minutes minutes ago"
        minutes < 60L * 24L -> {
            val hours = minutes / 60L
            if (hours == 1L) "1 hour ago" else "$hours hours ago"
        }
        else -> {
            val days = minutes / (60L * 24L)
            if (days == 1L) "1 day ago" else "$days days ago"
        }
    }
}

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
    val missingPerms = OnboardingPermissions.REQUIRED.count { it !in input.grantedPermissions }
    val heartbeatDetail = if (!input.credentialPresent || input.lastHeartbeatAt == null) {
        R.string.hd_heartbeat_none to null
    } else {
        R.string.hd_heartbeat_age to relativeHeartbeatText(now - input.lastHeartbeatAt)
    }
    return listOf(
        HealthRow(
            HealthCheckId.CREDENTIAL,
            if (input.credentialPresent) HealthStatus.PASS else HealthStatus.FAIL,
            detailRes = if (input.credentialPresent) R.string.hd_credential_pass else R.string.hd_credential_fail,
        ),
        HealthRow(
            HealthCheckId.WEBSOCKET,
            when (input.wsState) {
                WsState.Connected -> HealthStatus.PASS
                WsState.Revoked -> HealthStatus.FAIL
                else -> HealthStatus.WARN
            },
            detailRes = when (input.wsState) {
                WsState.Connected -> R.string.hd_websocket_pass
                WsState.Connecting -> R.string.hd_ws_connecting
                WsState.Disconnected -> R.string.hd_ws_disconnected
                WsState.Revoked -> R.string.hd_websocket_fail
            },
        ),
        HealthRow(
            HealthCheckId.GATEWAY,
            if (input.gatewayRunning) HealthStatus.PASS else HealthStatus.WARN,
            detailRes = if (input.gatewayRunning) R.string.hd_gateway_pass else R.string.hd_gateway_warn,
        ),
        HealthRow(
            HealthCheckId.BATTERY,
            if (input.batteryUnrestricted) HealthStatus.PASS else HealthStatus.FAIL,
            detailRes = if (input.batteryUnrestricted) R.string.hd_battery_pass else R.string.hd_battery_fail,
        ),
        HealthRow(
            HealthCheckId.PERMISSIONS,
            if (missingPerms == 0) HealthStatus.PASS else HealthStatus.FAIL,
            detailRes = if (missingPerms == 0) R.string.hd_permissions_pass else R.string.hd_permissions_fail,
            detailArg = if (missingPerms == 0) null else missingPerms.toString(),
        ),
        HealthRow(
            HealthCheckId.HEARTBEAT,
            heartbeatStatus,
            detailRes = heartbeatDetail.first,
            detailArg = heartbeatDetail.second,
        ),
        HealthRow(
            HealthCheckId.SERVER,
            serverStatus,
            detailRes = when {
                input.wsState == WsState.Revoked -> R.string.hd_server_revoked
                input.lastSyncOk == true -> R.string.hd_server_pass
                input.lastSyncOk == false -> R.string.hd_server_fail
                else -> R.string.hd_server_warn
            },
        ),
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
