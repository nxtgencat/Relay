package app.relay.sms.ui

import app.relay.sms.ui.onboarding.OnboardingPermissions
import app.relay.sms.ui.onboarding.OnboardingProbe
import app.relay.sms.ui.onboarding.OnboardingViewModel
import app.relay.sms.ui.onboarding.OemAutostart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnboardingViewModelTest {
    private var granted = mutableSetOf<String>()
    private var battery = false

    private val probe = object : OnboardingProbe {
        override fun grantedPermissions(): Set<String> = granted
        override fun isIgnoringBatteryOptimizations(): Boolean = battery
        override fun manufacturer(): String = "Xiaomi"
        override fun brand(): String = "Xiaomi"
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        granted = mutableSetOf()
        battery = false
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun nothingGranted_canContinueFalse() {
        val vm = OnboardingViewModel(probe)
        vm.refresh()
        val state = vm.state.value
        assertFalse(state.permissionsDone)
        assertFalse(state.canContinue)
        assertFalse(state.batteryUnrestricted)
    }

    @Test
    fun allPermissionsButBattery_canContinueFalse() {
        granted = OnboardingPermissions.REQUIRED.toMutableSet()
        val vm = OnboardingViewModel(probe)
        vm.refresh()
        assertTrue(vm.state.value.permissionsDone)
        assertFalse(vm.state.value.canContinue)
    }

    @Test
    fun allPermissionsAndBattery_canContinueTrue() {
        granted = OnboardingPermissions.REQUIRED.toMutableSet()
        battery = true
        val vm = OnboardingViewModel(probe)
        vm.refresh()
        assertTrue(vm.state.value.canContinue)
    }

    @Test
    fun lanMode_flowReflectsInStateAndSetterDelegates() {
        var setterArg: Boolean? = null
        val lanFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
        val vm = OnboardingViewModel(
            probe,
            lanMode = lanFlow,
            setLanModeEnabled = { setterArg = it },
        )
        assertFalse(vm.state.value.lanMode)

        lanFlow.value = true
        assertTrue(vm.state.value.lanMode)

        vm.setLanMode(false)
        assertEquals(false, setterArg)
    }

    @Test
    fun requiredList_isFrozenFour() {
        assertEquals(
            listOf(
                "android.permission.SEND_SMS",
                "android.permission.RECEIVE_SMS",
                "android.permission.READ_PHONE_STATE",
                "android.permission.POST_NOTIFICATIONS",
            ),
            OnboardingPermissions.REQUIRED,
        )
    }

    @Test
    fun oemIntents_perManufacturerTable() {
        fun pkgs(m: String, b: String = m) = OemAutostart.intentsFor(m, b).map { it.packageName }

        assertTrue(pkgs("Xiaomi").contains("com.miui.securitycenter"))
        assertTrue(pkgs("Samsung").contains("com.samsung.android.lool"))
        assertTrue(pkgs("OnePlus").contains("com.coloros.safecenter"))
        assertTrue(pkgs("OPPO").contains("com.coloros.safecenter"))
        assertTrue(pkgs("vivo").contains("com.vivo.permissionmanager"))
        assertTrue(pkgs("HUAWEI").contains("com.huawei.systemmanager"))
        // Unknown / Transsion: no OEM component — app-info fallback only.
        assertTrue(OemAutostart.intentsFor("Transsion", "Tecno").isEmpty())
        assertTrue(OemAutostart.intentsFor("Google", "google").isEmpty())
        // Brand fallback when manufacturer is generic.
        assertTrue(pkgs("unknown", "Xiaomi").contains("com.miui.securitycenter"))
    }
}
