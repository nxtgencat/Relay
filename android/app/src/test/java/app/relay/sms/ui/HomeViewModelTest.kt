package app.relay.sms.ui

import app.relay.sms.connection.net.WsState
import app.relay.sms.connection.service.GatewayStarter
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncRunner
import app.relay.sms.connection.sync.SyncTrigger
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.ui.home.HomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HomeViewModelTest {
    private class FakeStarter : GatewayStarter {
        var starts = 0
        var stops = 0
        override fun startGateway() { starts++ }
        override fun stopGateway() { stops++ }
    }

    private class FakeRunner(var result: SyncResult = SyncResult.Ok(0, 0, 0, 0)) : SyncRunner {
        val triggers = mutableListOf<SyncTrigger>()
        override suspend fun syncNow(trigger: SyncTrigger): SyncResult {
            triggers += trigger
            return result
        }
    }

    private lateinit var prefs: PrefsStore
    private lateinit var starter: FakeStarter
    private lateinit var runner: FakeRunner
    private var gateway = false
    private var onboardingDone = false

    private fun vm(
        ws: MutableStateFlow<WsState> = MutableStateFlow(WsState.Connected),
        revoked: MutableStateFlow<Boolean> = MutableStateFlow(false),
    ) = HomeViewModel(
        deviceId = prefs.deviceId,
        wsState = ws,
        revokedState = revoked,
        lastSyncOk = MutableStateFlow(null),
        gatewayStarter = starter,
        syncRunner = runner,
        gatewayRunning = { gateway },
        onboardingComplete = { onboardingDone },
        dispatcher = UnconfinedTestDispatcher(),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        prefs = PrefsStore(fakePreferencesDataStore())
        starter = FakeStarter()
        runner = FakeRunner()
        gateway = false
        onboardingDone = false
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun stateShowsShortDeviceIdWsAndOnboardingBanner() = runBlocking {
        prefs.setDeviceId("dev_123456789")
        val vm = vm()
        assertEquals("dev_1234", vm.state.value.deviceIdShort)
        assertEquals(WsState.Connected, vm.state.value.wsState)
        assertTrue(vm.state.value.onboardingIncomplete)
        assertFalse(vm.state.value.revoked)
    }

    @Test
    fun startStopGateway_delegateAndRefreshRunning() {
        gateway = false
        val vm = vm()
        vm.startGateway()
        assertEquals(1, starter.starts)
        // Producer flips the probe once the service is up; refresh reflects it.
        gateway = true
        vm.refresh()
        assertTrue(vm.state.value.gatewayRunning)

        vm.stopGateway()
        assertEquals(1, starter.stops)
    }

    @Test
    fun syncNow_runsManualOffMainAndRecordsOk() {
        val vm = vm()
        vm.syncNow()
        assertEquals(listOf(SyncTrigger.MANUAL), runner.triggers)
        assertEquals(true, vm.state.value.lastSyncOk)
        assertFalse(vm.state.value.syncing)
    }

    @Test
    fun syncNow_revokedResultRecordsFalse() {
        runner.result = SyncResult.Revoked
        val vm = vm()
        vm.syncNow()
        assertEquals(false, vm.state.value.lastSyncOk)
    }

    @Test
    fun revokedFlow_setsBannerState() {
        val revoked = MutableStateFlow(false)
        val vm = vm(revoked = revoked)
        assertFalse(vm.state.value.revoked)
        revoked.value = true
        assertTrue(vm.state.value.revoked)
    }

    @Test
    fun noDeviceId_shortIsNull() = runBlocking {
        assertNull(prefs.deviceId.first())
        val vm = vm()
        assertNull(vm.state.value.deviceIdShort)
    }
}
