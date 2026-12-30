package app.relay.sms.ui

import app.relay.sms.connection.net.WsState
import app.relay.sms.ui.health.HealthCheckId
import app.relay.sms.ui.health.HealthInput
import app.relay.sms.ui.health.HealthStatus
import app.relay.sms.ui.health.HealthViewModel
import app.relay.sms.ui.health.evaluateHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class HealthViewModelTest {
    private val now = 1_000_000_000L
    private val allPerms = setOf(
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.READ_PHONE_STATE",
        "android.permission.POST_NOTIFICATIONS",
    )

    private fun healthy() = HealthInput(
        credentialPresent = true,
        wsState = WsState.Connected,
        gatewayRunning = true,
        batteryUnrestricted = true,
        grantedPermissions = allPerms,
        lastHeartbeatAt = now - 60_000,
        lastSyncOk = true,
    )

    private fun verdict(input: HealthInput, id: HealthCheckId): HealthStatus =
        evaluateHealth(input, now).single { it.id == id }.status

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun allHealthy_allPass() {
        val rows = evaluateHealth(healthy(), now)
        assertEquals(HealthCheckId.entries.toSet(), rows.map { it.id }.toSet())
        assertEquals(HealthStatus.PASS, rows.single { it.id == HealthCheckId.WEBSOCKET }.status)
        assertEquals(HealthStatus.PASS, rows.single { it.id == HealthCheckId.HEARTBEAT }.status)
        assertEquals(HealthStatus.PASS, rows.single { it.id == HealthCheckId.SERVER }.status)
    }

    @Test
    fun verdictTable() {
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(credentialPresent = false), HealthCheckId.CREDENTIAL))
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(wsState = WsState.Revoked), HealthCheckId.WEBSOCKET))
        assertEquals(HealthStatus.WARN, verdict(healthy().copy(wsState = WsState.Connecting), HealthCheckId.WEBSOCKET))
        assertEquals(HealthStatus.WARN, verdict(healthy().copy(wsState = WsState.Disconnected), HealthCheckId.WEBSOCKET))
        assertEquals(HealthStatus.WARN, verdict(healthy().copy(gatewayRunning = false), HealthCheckId.GATEWAY))
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(batteryUnrestricted = false), HealthCheckId.BATTERY))
        assertEquals(
            HealthStatus.FAIL,
            verdict(healthy().copy(grantedPermissions = allPerms - "android.permission.SEND_SMS"), HealthCheckId.PERMISSIONS),
        )
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(lastHeartbeatAt = null), HealthCheckId.HEARTBEAT))
        // 10 min old: stale-warn window.
        assertEquals(HealthStatus.WARN, verdict(healthy().copy(lastHeartbeatAt = now - 10 * 60_000), HealthCheckId.HEARTBEAT))
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(lastHeartbeatAt = now - 60 * 60_000), HealthCheckId.HEARTBEAT))
        assertEquals(HealthStatus.FAIL, verdict(healthy().copy(lastSyncOk = false), HealthCheckId.SERVER))
        assertEquals(HealthStatus.WARN, verdict(healthy().copy(lastSyncOk = null), HealthCheckId.SERVER))
    }

    @Test
    fun detailResourcesAndArgs() {
        val rows = evaluateHealth(healthy(), now)
        assertEquals(
            app.relay.sms.R.string.hd_credential_pass,
            rows.single { it.id == HealthCheckId.CREDENTIAL }.detailRes,
        )
        assertEquals(
            app.relay.sms.R.string.hd_heartbeat_age,
            rows.single { it.id == HealthCheckId.HEARTBEAT }.detailRes,
        )
        assertEquals(
            "1 minute ago",
            rows.single { it.id == HealthCheckId.HEARTBEAT }.detailArg,
        )
        val missing = evaluateHealth(
            healthy().copy(grantedPermissions = allPerms - "android.permission.SEND_SMS"),
            now,
        ).single { it.id == HealthCheckId.PERMISSIONS }
        assertEquals(app.relay.sms.R.string.hd_permissions_fail, missing.detailRes)
        assertEquals("1", missing.detailArg)
        val noHeartbeat = evaluateHealth(healthy().copy(lastHeartbeatAt = null), now)
            .single { it.id == HealthCheckId.HEARTBEAT }
        assertEquals(app.relay.sms.R.string.hd_heartbeat_none, noHeartbeat.detailRes)
        assertEquals(null, noHeartbeat.detailArg)
    }

    @Test
    fun viewModel_refreshReadsProbesAndFlows() {
        var battery = false
        val cred = MutableStateFlow(true)
        val ws = MutableStateFlow<WsState>(WsState.Connected)
        val hb = MutableStateFlow<Long?>(now - 30_000)
        val sync = MutableStateFlow<Boolean?>(true)
        val gateway = MutableStateFlow(true)
        val vm = HealthViewModel(
            credentialPresent = cred,
            wsState = ws,
            lastHeartbeatAt = hb,
            lastSyncOk = sync,
            gatewayRunning = gateway,
            batteryUnrestricted = { battery },
            grantedPermissions = { allPerms },
            clock = { now },
        )
        vm.refresh()
        assertEquals(HealthStatus.FAIL, vm.state.value.single { it.id == HealthCheckId.BATTERY }.status)
        assertEquals(HealthStatus.PASS, vm.state.value.single { it.id == HealthCheckId.GATEWAY }.status)

        battery = true
        vm.refresh()
        assertEquals(HealthStatus.PASS, vm.state.value.single { it.id == HealthCheckId.BATTERY }.status)

        gateway.value = false
        assertEquals(HealthStatus.WARN, vm.state.value.single { it.id == HealthCheckId.GATEWAY }.status)

        ws.value = WsState.Revoked
        assertEquals(HealthStatus.FAIL, vm.state.value.single { it.id == HealthCheckId.WEBSOCKET }.status)
    }
}
