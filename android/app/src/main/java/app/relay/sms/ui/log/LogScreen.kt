package app.relay.sms.ui.log

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.ui.components.BackHeader
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.RelayCardDivider
import app.relay.sms.ui.components.SectionCaption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogScreen(viewModel: LogViewModel, onBack: () -> Unit = {}, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LogContent(state = state, onBack = onBack, modifier = modifier)
}

/**
 * Stateless minimized local log: one divided card per queue with ids/kinds/
 * attempts/times/error codes only (rows carry no body/phone data by
 * construction — see [LogRowUi]).
 */
@Composable
fun LogContent(state: LogUiState, onBack: () -> Unit = {}, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BackHeader(title = stringResource(R.string.log_title), onBack = onBack)
        Text(
            stringResource(R.string.log_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Section(titleRes = R.string.log_outbox_title, labelRes = R.string.log_label_message, emptyRes = R.string.log_empty_outbox, rows = state.outbox)
        Section(titleRes = R.string.log_inbound_title, labelRes = R.string.log_label_dedupe, emptyRes = R.string.log_empty_inbound, rows = state.inbound)
        Section(titleRes = R.string.log_uplink_title, labelRes = R.string.log_label_row, emptyRes = R.string.log_empty_uplink, rows = state.uplink)
    }
}

@Composable
private fun Section(titleRes: Int, labelRes: Int, emptyRes: Int, rows: List<LogRowUi>) {
    SectionCaption(stringResource(titleRes))
    RelayCard {
        if (rows.isEmpty()) {
            Text(
                stringResource(emptyRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
            return@RelayCard
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) RelayCardDivider()
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(labelRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    row.idLabel,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
                row.kind?.let { kind ->
                    Text(
                        kind,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                metaText(row)?.let { meta ->
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                row.errorCode?.let { code ->
                    Text(
                        stringResource(R.string.log_error, code),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/** Meta line: claimed time (outbox) or attempts + next retry (inbound/uplink). */
@Composable
private fun metaText(row: LogRowUi): String? {
    val claimed = row.timeMs?.let { stringResource(R.string.log_claimed, formatEpochMs(it)) }
    if (claimed != null) return claimed
    val attemptsText = row.attempts?.let {
        pluralStringResource(R.plurals.log_attempts_plural, it, it)
    }
    val nextText = row.nextAt?.let { stringResource(R.string.log_next_retry, formatEpochMs(it)) }
    return when {
        attemptsText != null && nextText != null -> "$attemptsText · $nextText"
        attemptsText != null -> attemptsText
        nextText != null -> nextText
        else -> null
    }
}

internal fun formatEpochMs(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
