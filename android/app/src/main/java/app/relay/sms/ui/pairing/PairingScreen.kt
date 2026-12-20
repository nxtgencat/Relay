package app.relay.sms.ui.pairing

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.core.PairingPayload
import app.relay.sms.core.parsePairingPayload
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

@Composable
fun PairingScreen(
    viewModel: PairingViewModel,
    onPaired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var serverUrl by remember { mutableStateOf("") }
    var pairingId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var cameraDenied by remember { mutableStateOf(false) }
    var pendingHttp by remember { mutableStateOf<PairingPayload?>(null) }

    val context = LocalContext.current
    var cameraGranted by remember {
        mutableStateOf(
            context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        cameraGranted = granted
        if (granted) {
            cameraDenied = false
            scanning = true
        } else {
            cameraDenied = true
        }
    }

    fun submitPayload(payload: PairingPayload) {
        if (payload.serverUrl.startsWith("http://", ignoreCase = true)) {
            pendingHttp = payload
        } else {
            viewModel.submit(payload)
        }
    }

    LaunchedEffect(state) {
        if (state is PairingUiState.Done) onPaired()
    }

    pendingHttp?.let { payload ->
        AlertDialog(
            onDismissRequest = { pendingHttp = null },
            title = { Text(stringResource(R.string.pairing_confirm_http_title)) },
            text = { Text(stringResource(R.string.pairing_confirm_http_message)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingHttp = null
                    viewModel.enableLanModeAndSubmit(payload)
                }) { Text(stringResource(R.string.pairing_confirm_http_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingHttp = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.pairing_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.pairing_intro), style = MaterialTheme.typography.bodyMedium)

        when (val current = state) {
            is PairingUiState.AwaitingSas -> SasCard(current, onConfirm = { viewModel.confirmSas() })
            is PairingUiState.Error -> ErrorCard(
                kind = current.kind,
                retryable = current.retryable,
                onRetry = { viewModel.retry() },
            )
            else -> Unit
        }

        if (state is PairingUiState.Submitting) {
            Text(stringResource(R.string.pairing_submitting), style = MaterialTheme.typography.bodyMedium)
        }

        if (scanning && cameraGranted) {
            QrScannerView(
                onScanned = { raw ->
                    scanning = false
                    val parsed = parsePairingPayload(raw)
                    if (parsed == null) {
                        viewModel.onPayloadScanned(raw)
                    } else {
                        submitPayload(parsed)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp),
            )
            OutlinedButton(onClick = { scanning = false }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pairing_scan_stop_button))
            }
        } else {
            Text(stringResource(R.string.pairing_camera_rationale), style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    if (cameraGranted) {
                        scanning = true
                    } else {
                        cameraLauncher.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.pairing_scan_button)) }
            if (cameraDenied) {
                Text(
                    stringResource(R.string.pairing_camera_denied),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(stringResource(R.string.pairing_paste_title), style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text(stringResource(R.string.pairing_server_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = pairingId,
            onValueChange = { pairingId = it },
            label = { Text(stringResource(R.string.pairing_id_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text(stringResource(R.string.pairing_secret_label)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                val server = serverUrl.trim()
                val id = pairingId.trim()
                val sec = secret.trim()
                if (server.isNotEmpty() && id.isNotEmpty() && sec.isNotEmpty() &&
                    server.startsWith("http://", ignoreCase = true)
                ) {
                    pendingHttp = PairingPayload(server, id, sec)
                } else {
                    viewModel.submitManual(serverUrl, pairingId, secret)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.pairing_submit_button)) }
    }
}

@Composable
private fun SasCard(state: PairingUiState.AwaitingSas, onConfirm: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.pairing_sas_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = state.sasCode,
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                stringResource(R.string.pairing_sas_instructions),
                style = MaterialTheme.typography.bodyMedium,
            )
            state.error?.let { kind ->
                Text(
                    stringResource(errorStringRes(kind)),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Button(onClick = onConfirm, enabled = !state.submitting, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(
                        if (state.submitting) R.string.pairing_submitting else R.string.pairing_sas_confirm_button,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ErrorCard(kind: PairingErrorKind, retryable: Boolean, onRetry: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(errorStringRes(kind)),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (retryable) {
                OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.pairing_retry_button)) }
            }
        }
    }
}

private fun errorStringRes(kind: PairingErrorKind): Int = when (kind) {
    PairingErrorKind.INVALID_PAYLOAD -> R.string.pairing_error_invalid_payload
    PairingErrorKind.PAIRING_INVALID -> R.string.pairing_error_invalid
    PairingErrorKind.SAS_MISMATCH -> R.string.pairing_error_sas_mismatch
    PairingErrorKind.NETWORK -> R.string.pairing_error_network
    PairingErrorKind.SERVER -> R.string.pairing_error_server
    PairingErrorKind.VALIDATION -> R.string.pairing_error_validation
    PairingErrorKind.UNKNOWN -> R.string.pairing_error_unknown
}

/**
 * CameraX preview + ZXing analyzer on a single-thread executor, bound to
 * the composition lifecycle. The first successful decode wins: the analyzer
 * stops accepting frames and the camera is unbound on dispose.
 */
@Composable
private fun QrScannerView(onScanned: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val analyzer = remember { QrAnalyzer(onScanned) }
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(lifecycleOwner, executor, analyzer, previewView) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val cameraProvider = future.get()
            provider = cameraProvider
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor, analyzer)
            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            } catch (e: Exception) {
                // No usable camera (emulator/no hardware): scanner stays
                // blank and the paste fallback below remains available.
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            try {
                provider?.unbindAll()
            } catch (e: Exception) {
                // Already unbound.
            }
            executor.shutdown()
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}

/** ZXing QR decode over the Y plane (tight-copied), first hit wins. */
private class QrAnalyzer(private val onResult: (String) -> Unit) : ImageAnalysis.Analyzer {
    @Volatile
    private var done = false

    override fun analyze(image: ImageProxy) {
        if (done) {
            image.close()
            return
        }
        try {
            val text = decode(image)
            if (text != null) {
                done = true
                onResult(text)
            }
        } catch (e: Exception) {
            // Undecodable frame: keep scanning (normal during framing).
        } finally {
            image.close()
        }
    }

    private fun decode(image: ImageProxy): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        // Tight-copy the Y plane respecting rowStride (pixelStride is 1 on
        // virtually all camera frames; PlanarYUVLuminanceSource assumes it).
        val buffer = plane.buffer
        val tight = ByteArray(width * height)
        val rowStride = plane.rowStride
        if (rowStride == width) {
            buffer.get(tight)
        } else {
            val row = ByteArray(rowStride)
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(row, 0, minOf(rowStride, row.size))
                System.arraycopy(row, 0, tight, y * width, width)
            }
        }
        val source: LuminanceSource =
            PlanarYUVLuminanceSource(tight, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        return QRCodeReader().decode(bitmap, hints).text
    }
}
