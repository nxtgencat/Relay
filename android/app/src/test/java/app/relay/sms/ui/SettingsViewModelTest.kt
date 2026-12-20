package app.relay.sms.ui

import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.ui.settings.SettingsViewModel
import kotlinx.coroutines.Dispatchers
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

    private fun vm() = SettingsViewModel(
        prefsStore = prefs,
        onDisconnect = { disconnectEffects++ },
        dispatcher = UnconfinedTestDispatcher(),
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
