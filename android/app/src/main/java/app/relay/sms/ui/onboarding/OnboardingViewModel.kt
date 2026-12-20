package app.relay.sms.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

/** Frozen onboarding permission set (wire Android freezes + blueprint UNIT.android-app). CAMERA is scan-only and requested from the pairing screen, never here. */
object OnboardingPermissions {
    val REQUIRED: List<String> = listOf(
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.READ_PHONE_STATE",
        "android.permission.POST_NOTIFICATIONS",
    )
}

/** Framework probe seam (production: checkSelfPermission / PowerManager / Build). */
interface OnboardingProbe {
    fun grantedPermissions(): Set<String>

    fun isIgnoringBatteryOptimizations(): Boolean

    fun manufacturer(): String

    fun brand(): String
}

data class OnboardingUiState(
    val granted: Set<String> = emptySet(),
    val batteryUnrestricted: Boolean = false,
    val manufacturer: String = "",
    val brand: String = "",
    /** LAN mode (http:// on a trusted local network); default off. */
    val lanMode: Boolean = false,
) {
    val permissionsDone: Boolean = OnboardingPermissions.REQUIRED.all { it in granted }

    /** Continue is gated on runtime permissions + battery exemption only (OEM autostart cannot be probed). */
    val canContinue: Boolean = permissionsDone && batteryUnrestricted
}

class OnboardingViewModel(
    private val probe: OnboardingProbe,
    lanMode: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false),
    private val setLanModeEnabled: (Boolean) -> Unit = {},
) : ViewModel() {
    private val backing = kotlinx.coroutines.flow.MutableStateFlow(OnboardingUiState())

    val state: kotlinx.coroutines.flow.StateFlow<OnboardingUiState> = backing

    @Volatile
    private var lanModeEnabled: Boolean = false

    init {
        viewModelScope.launch {
            lanMode.collect { enabled ->
                lanModeEnabled = enabled
                backing.value = backing.value.copy(lanMode = enabled)
            }
        }
        refresh()
    }

    fun refresh() {
        backing.value = OnboardingUiState(
            granted = probe.grantedPermissions(),
            batteryUnrestricted = probe.isIgnoringBatteryOptimizations(),
            manufacturer = probe.manufacturer(),
            brand = probe.brand(),
            lanMode = lanModeEnabled,
        )
    }

    fun setLanMode(enabled: Boolean) {
        setLanModeEnabled(enabled)
    }
}

/** One OEM autostart component candidate (package + fully-qualified class). */
data class OemIntentSpec(val packageName: String, val className: String)

/**
 * OEM battery/autostart deep-link table (wire.md Android freezes, from
 * NectarLink BackgroundAccess). Matching is case-insensitive over both
 * manufacturer and brand. Unknown/Transsion devices return an empty list —
 * the UI falls back to the app-info page. Every candidate is tried inside
 * try/catch at the call site; a missing activity falls back, never crashes.
 */
object OemAutostart {
    fun intentsFor(manufacturer: String, brand: String): List<OemIntentSpec> {
        val haystack = "${manufacturer.lowercase()} ${brand.lowercase()}"
        return when {
            "xiaomi" in haystack || "redmi" in haystack || "poco" in haystack -> listOf(
                OemIntentSpec(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            )
            "samsung" in haystack -> listOf(
                OemIntentSpec(
                    "com.samsung.android.lool",
                    "com.samsung.android.lool.battery.activity.BatteryActivity",
                ),
                OemIntentSpec(
                    "com.samsung.android.sm",
                    "com.samsung.android.sm.battery.activity.BatteryActivity",
                ),
            )
            "oneplus" in haystack || "oppo" in haystack || "realme" in haystack ||
                "coloros" in haystack || "oplus" in haystack -> listOf(
                OemIntentSpec(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                ),
                OemIntentSpec(
                    "com.oplus.safecenter",
                    "com.oplus.safecenter.permission.startup.StartupAppListActivity",
                ),
            )
            "vivo" in haystack || "iqoo" in haystack -> listOf(
                OemIntentSpec(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                ),
            )
            "huawei" in haystack || "honor" in haystack -> listOf(
                OemIntentSpec(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                ),
            )
            else -> emptyList()
        }
    }
}
