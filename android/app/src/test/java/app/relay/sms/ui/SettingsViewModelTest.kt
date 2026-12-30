package app.relay.sms.ui

import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.ui.settings.SettingsViewModel
import app.relay.sms.update.UpdateChecker
import app.relay.sms.update.UpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

class SettingsViewModelTest {
    private lateinit var prefs: PrefsStore
    private var disconnectEffects = 0

    private class FakeUpdateChecker : UpdateChecker {
        private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
        override val state: StateFlow<UpdateUiState> = _state
        var checkCalls = 0
        var downloadCalls = 0

        override suspend fun checkNow() {
            checkCalls++
            _state.value = UpdateUiState.UpdateAvailable("0.2.0", 2L)
        }

        override suspend fun downloadAndInstall() {
            downloadCalls++
            _state.value = UpdateUiState.Installing
        }
    }

    private fun vm(updateChecker: UpdateChecker? = null) = SettingsViewModel(
        prefsStore = prefs,
        onDisconnect = { disconnectEffects++ },
        dispatcher = UnconfinedTestDispatcher(),
        updateChecker = updateChecker,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        prefs = PrefsStore(fakePreferencesDataStore())
        disconnectEffects = 0
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun saveServerUrl_whenUnpaired_persists() = runBlocking {
        val vm = vm()
        vm.saveServerUrl("  https://relay.example/  ")
        assertEquals("https://relay.example/", prefs.serverUrl.first())
    }

    @Test
    fun saveServerUrl_whenPaired_isIgnored() = runBlocking {
        prefs.setServerUrl("https://old.example")
        prefs.setCredentialEnc("SEALED:cred")
        val vm = vm()
        vm.saveServerUrl("https://new.example")
        assertEquals("https://old.example", prefs.serverUrl.first())
        assertTrue(vm.state.value.paired)
    }

    @Test
    fun lanMode_defaultsOff_togglePersistsAndReflects() = runBlocking {
        val vm = vm()
        assertFalse(prefs.lanMode.first())
        assertFalse(vm.state.value.lanMode)

        vm.setLanMode(true)
        assertTrue(prefs.lanMode.first())
        assertTrue(vm.state.value.lanMode)

        vm.setLanMode(false)
        assertFalse(prefs.lanMode.first())
        assertFalse(vm.state.value.lanMode)
    }

    @Test
    fun updateState_delegatesCheckAndDownloadToChecker() = runBlocking {
        val checker = FakeUpdateChecker()
        val vm = vm(updateChecker = checker)
        assertEquals(UpdateUiState.Idle, vm.state.value.updateState)

        vm.checkForUpdates()
        assertEquals(1, checker.checkCalls)
        assertEquals(UpdateUiState.UpdateAvailable("0.2.0", 2L), vm.state.value.updateState)

        vm.downloadAndInstall()
        assertEquals(1, checker.downloadCalls)
        assertEquals(UpdateUiState.Installing, vm.state.value.updateState)
    }

    @Test
    fun disconnect_clearsPrefsFiresEffectsAndMarksDisconnected() = runBlocking {
        prefs.setServerUrl("https://relay.example")
        prefs.setDeviceId("dev_1")
        prefs.setCredentialEnc("SEALED:cred")
        prefs.setLastHeartbeatAt(123L)
        val vm = vm()

        vm.disconnect()

        assertNull(prefs.credentialEnc.first())
        assertNull(prefs.deviceId.first())
        assertNull(prefs.serverUrl.first())
        assertNull(prefs.lastHeartbeatAt.first())
        assertEquals(1, disconnectEffects)
        assertTrue(vm.state.value.disconnected)
        assertFalse(vm.state.value.paired)
    }
}
