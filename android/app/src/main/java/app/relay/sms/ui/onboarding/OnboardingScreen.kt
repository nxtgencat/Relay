package app.relay.sms.ui.onboarding

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.ui.components.LineButton
import app.relay.sms.ui.components.PillKind
import app.relay.sms.ui.components.PrimaryButton
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.RelayCardDivider
import app.relay.sms.ui.components.SectionCaption
import app.relay.sms.ui.components.SoftButton
import app.relay.sms.ui.components.StatusPill

private data class PermissionRowSpec(val permission: String, val titleRes: Int, val bodyRes: Int)

private val PERMISSION_ROWS = listOf(
    PermissionRowSpec(Manifest.permission.SEND_SMS, R.string.perm_send_sms_title, R.string.perm_send_sms_body),
    PermissionRowSpec(Manifest.permission.RECEIVE_SMS, R.string.perm_receive_sms_title, R.string.perm_receive_sms_body),
    PermissionRowSpec(
        Manifest.permission.READ_PHONE_STATE,
        R.string.perm_read_phone_state_title,
        R.string.perm_read_phone_state_body,
    ),
    PermissionRowSpec(
        Manifest.permission.POST_NOTIFICATIONS,
        R.string.perm_post_notifications_title,
        R.string.perm_post_notifications_body,
    ),
)

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val localNetworkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { viewModel.refresh() }
    val localNetworkGranted =
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    // Permission/battery answers come back on resume: re-probe then.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    val oemSpecs = OemAutostart.intentsFor(state.manufacturer, state.brand)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.onboarding_title), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.onboarding_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionCaption(stringResource(R.string.onboarding_permissions_title))
        RelayCard {
            PERMISSION_ROWS.forEachIndexed { index, row ->
                if (index > 0) RelayCardDivider()
                PermissionRow(
                    spec = row,
                    granted = row.permission in state.granted,
                    onResult = { viewModel.refresh() },
                )
            }
        }

        SectionCaption(stringResource(R.string.onboarding_battery_title))
        RelayCard {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusPill(
                    text = stringResource(
                        if (state.batteryUnrestricted) R.string.onboarding_battery_unrestricted
                        else R.string.onboarding_battery_restricted
                    ),
                    kind = if (state.batteryUnrestricted) PillKind.GOOD else PillKind.WARN,
                )
                Text(
                    stringResource(R.string.onboarding_battery_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.batteryUnrestricted) {
                    SoftButton(
                        onClick = {
                            startBatteryExemption(context)
                            viewModel.refresh()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.onboarding_battery_button)) }
                }
            }
        }

        SectionCaption(stringResource(R.string.onboarding_oem_title))
        RelayCard {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(oemTitleRes(state.manufacturer, state.brand, oemSpecs.isNotEmpty())), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(oemGuideRes(state.manufacturer, state.brand, oemSpecs.isNotEmpty())),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.onboarding_oem_unverified),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (oemSpecs.isEmpty()) {
                    LineButton(
                        onClick = { startAppInfo(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.onboarding_oem_fallback_button)) }
                } else {
                    oemSpecs.forEach { spec ->
                        LineButton(
                            onClick = { startOemAutostart(context, spec) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.onboarding_oem_button)) }
                    }
                    LineButton(
                        onClick = { startAppInfo(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.onboarding_oem_fallback_button)) }
                }
            }
        }

        SectionCaption(stringResource(R.string.onboarding_lan_title))
        RelayCard {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.onboarding_lan_toggle),
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = state.lanMode,
                        onCheckedChange = { enabled ->
                            viewModel.setLanMode(enabled)
                            if (enabled) {
                                localNetworkLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                            }
                        },
                    )
                }
                Text(
                    stringResource(R.string.onboarding_lan_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.onboarding_access_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    StatusPill(
                        text = stringResource(
                            if (localNetworkGranted) R.string.onboarding_lan_granted
                            else R.string.onboarding_lan_not_granted
                        ),
                        kind = if (localNetworkGranted) PillKind.GOOD else PillKind.NEUTRAL,
                    )
                }
            }
        }

        PrimaryButton(onClick = onContinue, enabled = state.canContinue) {
            Text(stringResource(R.string.onboarding_continue_button))
        }
    }
}

/** Manufacturer display name for the autostart card (prototype titles); unknown -> App settings. */
private fun oemTitleRes(manufacturer: String, brand: String, known: Boolean): Int {
    if (!known) return R.string.onboarding_oem_fallback_title
    val haystack = "${manufacturer.lowercase()} ${brand.lowercase()}"
    return when {
        "xiaomi" in haystack || "redmi" in haystack || "poco" in haystack -> R.string.onboarding_brand_xiaomi
        "samsung" in haystack -> R.string.onboarding_brand_samsung
        "oneplus" in haystack || "oppo" in haystack || "realme" in haystack ||
            "coloros" in haystack || "oplus" in haystack -> R.string.onboarding_brand_oneplus
        "vivo" in haystack || "iqoo" in haystack -> R.string.onboarding_brand_vivo
        "huawei" in haystack || "honor" in haystack -> R.string.onboarding_brand_huawei
        else -> R.string.onboarding_oem_fallback_title
    }
}

private fun oemGuideRes(manufacturer: String, brand: String, known: Boolean): Int {
    if (!known) return R.string.onboarding_guide_other
    val haystack = "${manufacturer.lowercase()} ${brand.lowercase()}"
    return when {
        "xiaomi" in haystack || "redmi" in haystack || "poco" in haystack -> R.string.onboarding_guide_xiaomi
        "samsung" in haystack -> R.string.onboarding_guide_samsung
        "oneplus" in haystack || "oppo" in haystack || "realme" in haystack ||
            "coloros" in haystack || "oplus" in haystack -> R.string.onboarding_guide_oneplus
        "vivo" in haystack || "iqoo" in haystack -> R.string.onboarding_guide_vivo
        "huawei" in haystack || "honor" in haystack -> R.string.onboarding_guide_huawei
        else -> R.string.onboarding_guide_other
    }
}

@Composable
private fun PermissionRow(spec: PermissionRowSpec, granted: Boolean, onResult: () -> Unit) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onResult()
    }
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(spec.titleRes), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(spec.bodyRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(
                text = stringResource(if (granted) R.string.onboarding_granted else R.string.onboarding_not_granted),
                kind = if (granted) PillKind.GOOD else PillKind.NEUTRAL,
            )
            if (!granted) {
                SoftButton(onClick = { launcher.launch(spec.permission) }) {
                    Text(stringResource(R.string.onboarding_grant_button))
                }
            }
        }
    }
}
