package app.relay.sms.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.connection.net.WsState
import app.relay.sms.ui.components.LineButton
import app.relay.sms.ui.components.NoteButton
import app.relay.sms.ui.components.NoteCard
import app.relay.sms.ui.components.PillKind
import app.relay.sms.ui.components.PrimaryButton
import app.relay.sms.ui.components.PulseIcon
import app.relay.sms.ui.components.RelayBrandHeader
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.SectionCaption
import app.relay.sms.ui.components.StopIcon
import app.relay.sms.ui.theme.RelayArcBad
import app.relay.sms.ui.theme.RelayArcGood
import app.relay.sms.ui.theme.RelayArcWarn
import app.relay.sms.ui.theme.RelayDivider
import app.relay.sms.ui.theme.RelayHeroBg
import app.relay.sms.ui.theme.RelayHeroSub

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onOpenOnboarding: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    HomeContent(
        state = state,
        onStartGateway = { viewModel.startGateway() },
        onStopGateway = { viewModel.stopGateway() },
        onSyncNow = { viewModel.syncNow() },
        onOpenOnboarding = onOpenOnboarding,
        onOpenPairing = onOpenPairing,
        onOpenHealth = onOpenHealth,
        onOpenSettings = onOpenSettings,
        onOpenLog = onOpenLog,
        modifier = modifier,
    )
}

/** Stateless home: brand header, banners, dark status hero, actions, tool links. */
@Composable
fun HomeContent(
    state: HomeUiState,
    onStartGateway: () -> Unit,
    onStopGateway: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val offline = !state.revoked && (!state.gatewayRunning || state.wsState == WsState.Disconnected)
    val arcColor = when {
        state.revoked -> RelayArcBad
        offline -> RelayArcWarn
        else -> RelayArcGood
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RelayBrandHeader()

        if (state.revoked) {
            NoteCard(
                title = stringResource(R.string.home_revoked_title),
                body = stringResource(R.string.home_revoked_banner),
                kind = PillKind.BAD,
            ) {
                NoteButton(onClick = onOpenPairing) { Text(stringResource(R.string.home_revoked_action)) }
            }
        }
        if (state.onboardingIncomplete) {
            NoteCard(
                title = stringResource(R.string.home_onboarding_title),
                body = stringResource(R.string.home_onboarding_banner),
                kind = PillKind.WARN,
            ) {
                NoteButton(onClick = onOpenOnboarding) { Text(stringResource(R.string.home_onboarding_action)) }
            }
        }

        // Dark hero (prototype .hero): concentric status arcs bleeding off the corner.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(23.dp))
                .background(RelayHeroBg),
        ) {
            Canvas(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 16.dp, y = (-29).dp)
                    .size(178.dp, 170.dp),
            ) {
                val cx = 104.dp.toPx()
                val cy = 92.dp.toPx()
                for (i in 0 until 10) {
                    val r = (11 + 9 * i).dp.toPx()
                    drawCircle(
                        color = arcColor.copy(alpha = (0.72f - i * 0.068f).coerceIn(0f, 1f)),
                        radius = r,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                }
                drawCircle(color = arcColor, radius = 5.dp.toPx(), center = Offset(cx, cy))
            }
            Column(modifier = Modifier.padding(21.dp)) {
                Text(
                    text = stringResource(R.string.home_device_label) + " · " +
                        (state.deviceIdShort ?: stringResource(R.string.home_unavailable)),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    color = RelayHeroSub,
                )
                Text(
                    text = stringResource(wsStateRes(state.wsState, state.revoked)),
                    style = MaterialTheme.typography.headlineLarge.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                    color = Color.White,
                    modifier = Modifier.padding(top = 13.dp, bottom = 24.dp),
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.14f), thickness = 1.dp)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(stringResource(R.string.home_gateway_label), style = MaterialTheme.typography.bodySmall, color = RelayHeroSub)
                        Text(
                            stringResource(if (state.gatewayRunning) R.string.home_gateway_running else R.string.home_gateway_stopped),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                        )
                    }
                    Column {
                        Text(stringResource(R.string.home_last_sync_label), style = MaterialTheme.typography.bodySmall, color = RelayHeroSub)
                        Text(
                            stringResource(
                                when (state.lastSyncOk) {
                                    true -> R.string.home_last_sync_ok
                                    false -> R.string.home_last_sync_failed
                                    null -> R.string.home_last_sync_never
                                }
                            ),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                        )
                    }
                }
            }
        }

        if (offline) {
            Text(
                stringResource(R.string.home_offline_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.gatewayRunning) {
                LineButton(onClick = onStartGateway, enabled = false, modifier = Modifier.weight(1f), icon = {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(19.dp))
                }) { Text(stringResource(R.string.home_start_gateway_button)) }
            } else {
                Box(Modifier.weight(1f)) {
                    PrimaryButton(
                        onClick = onStartGateway,
                        enabled = true,
                        icon = { Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(19.dp)) },
                    ) { Text(stringResource(R.string.home_start_gateway_button)) }
                }
            }
            LineButton(onClick = onStopGateway, enabled = state.gatewayRunning, modifier = Modifier.weight(1f), icon = {
                StopIcon(modifier = Modifier.size(19.dp), color = if (state.gatewayRunning) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
            }) { Text(stringResource(R.string.home_stop_gateway_button)) }
        }

        PrimaryButton(
            onClick = onSyncNow,
            enabled = !state.syncing,
            icon = {
                if (state.syncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(19.dp))
                }
            },
        ) {
            Text(stringResource(if (state.syncing) R.string.home_syncing else R.string.home_sync_now_button))
        }

        SectionCaption(stringResource(R.string.home_tools_caption))
        RelayCard {
            ToolRow(
                label = stringResource(R.string.home_link_health),
                onClick = onOpenHealth,
                icon = { color -> PulseIcon(modifier = Modifier.size(21.dp), color = color) },
            )
            HorizontalDivider(color = RelayDivider, thickness = 1.dp)
            ToolRow(
                label = stringResource(R.string.home_link_settings),
                onClick = onOpenSettings,
                icon = { color -> Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(21.dp), tint = color) },
            )
            HorizontalDivider(color = RelayDivider, thickness = 1.dp)
            ToolRow(
                label = stringResource(R.string.home_link_log),
                onClick = onOpenLog,
                icon = { color -> Icon(Icons.Filled.List, contentDescription = null, modifier = Modifier.size(21.dp), tint = color) },
            )
        }
    }
}

@Composable
private fun ToolRow(label: String, onClick: () -> Unit, icon: @Composable (Color) -> Unit) {
    val tileBg = MaterialTheme.colorScheme.surfaceVariant
    val tileInk = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(tileBg),
            contentAlignment = Alignment.Center,
        ) {
            icon(tileInk)
        }
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Icon(
            Icons.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun wsStateRes(ws: WsState, revoked: Boolean): Int = when {
    revoked || ws == WsState.Revoked -> R.string.home_ws_revoked
    ws == WsState.Connected -> R.string.home_ws_connected
    ws == WsState.Connecting -> R.string.home_ws_connecting
    else -> R.string.home_ws_disconnected
}
