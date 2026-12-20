package app.relay.sms.ui.log

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogScreen(viewModel: LogViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LogContent(state = state, modifier = modifier)
}

/**
 * Stateless minimized local log: section headers + rows with ids/kinds/
 * attempts/times/error codes only (rows carry no body/phone data by
 * construction — see [LogRowUi]).
 */
@Composable
fun LogContent(state: LogUiState, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.log_title), style = MaterialTheme.typography.headlineSmall)
        Section(titleRes = R.string.log_outbox_title, rows = state.outbox)
        Section(titleRes = R.string.log_inbound_title, rows = state.inbound)
        Section(titleRes = R.string.log_uplink_title, rows = state.uplink)
    }
}

@Composable
private fun Section(titleRes: Int, rows: List<LogRowUi>) {
    Text(stringResource(titleRes), style = MaterialTheme.typography.titleMedium)
    if (rows.isEmpty()) {
        Text(stringResource(R.string.log_empty), style = MaterialTheme.typography.bodyMedium)
        return
    }
    for (row in rows) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(row.idLabel, style = MaterialTheme.typography.bodyMedium)
                row.kind?.let { kind ->
                    Text(stringResource(R.string.log_kind, kind), style = MaterialTheme.typography.bodySmall)
                }
                row.timeMs?.let { time ->
                    Text(
                        stringResource(R.string.log_time, formatEpochMs(time)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                row.attempts?.let { attempts ->
                    Text(
                        stringResource(R.string.log_attempts, attempts),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                row.nextAt?.let { next ->
                    Text(
                        stringResource(R.string.log_next_at, formatEpochMs(next)),
                        style = MaterialTheme.typography.bodySmall,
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

internal fun formatEpochMs(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
