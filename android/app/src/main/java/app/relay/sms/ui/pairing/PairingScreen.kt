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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.core.PairingPayload
import app.relay.sms.core.parsePairingPayload
import app.relay.sms.ui.components.LineButton
import app.relay.sms.ui.components.NoteButton
import app.relay.sms.ui.components.NoteCard
import app.relay.sms.ui.components.PillKind
import app.relay.sms.ui.components.PrimaryButton
import app.relay.sms.ui.components.QrScanIcon
import app.relay.sms.ui.components.RelayBrandHeader
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.SectionCaption
import app.relay.sms.ui.components.SoftButton
import app.relay.sms.ui.theme.RelayFire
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

    val submitting = state is PairingUiState.Submitting
    val scanDescription = stringResource(R.string.pairing_scan_title)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (val current = state) {
            is PairingUiState.AwaitingSas -> SasScreen(current, onConfirm = { viewModel.confirmSas() })
            else -> {
                if (scanning && cameraGranted) {
                    Text(stringResource(R.string.pairing_scan_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.pairing_scan_instructions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ScannerBox(
                        onScanned = { raw ->
                            scanning = false
                            val parsed = parsePairingPayload(raw)
                            if (parsed == null) {
                                viewModel.onPayloadScanned(raw)
                            } else {
                                submitPayload(parsed)
                            }
                        },
                        contentDescription = scanDescription,
                    )
                    LineButton(
                        onClick = { scanning = false },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.pairing_scan_stop_button)) }
                } else {
                    RelayBrandHeader()
                    Text(stringResource(R.string.pairing_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.pairing_intro),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (current is PairingUiState.Error) {
                        NoteCard(
                            title = stringResource(R.string.pairing_failed_title),
                            body = stringResource(errorStringRes(current.kind)),
                            kind = PillKind.BAD,
                        ) {
                            if (current.retryable) {
                                NoteButton(onClick = { viewModel.retry() }) {
                                    Text(stringResource(R.string.pairing_retry_button))
                                }
                            }
                        }
                    }
                    if (cameraDenied) {
                        NoteCard(
                            title = stringResource(R.string.pairing_camera_denied_title),
                            body = stringResource(R.string.pairing_camera_denied),
                            kind = PillKind.WARN,
                        )
                    }
                    if (submitting) {
                        Text(stringResource(R.string.pairing_submitting), style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    Text(stringResource(R.string.pairing_camera_rationale), style = MaterialTheme.typography.bodySmall)
                    PrimaryButton(
                        onClick = {
                            if (cameraGranted) {
                                scanning = true
                            } else {
                                cameraLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        enabled = !submitting,
                        icon = {
                            QrScanIcon(modifier = Modifier.size(19.dp), color = MaterialTheme.colorScheme.onPrimary)
                        },
                    ) { Text(stringResource(R.string.pairing_scan_button)) }

                    SectionCaption(stringResource(R.string.pairing_paste_title))
                    RelayCard {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            LabeledField(
                                label = stringResource(R.string.pairing_server_label),
                                value = serverUrl,
                                onValueChange = { serverUrl = it },
                                enabled = !submitting,
                            )
                            LabeledField(
                                label = stringResource(R.string.pairing_id_label),
                                value = pairingId,
                                onValueChange = { pairingId = it },
                                enabled = !submitting,
                            )
                            LabeledField(
                                label = stringResource(R.string.pairing_secret_label),
                                value = secret,
                                onValueChange = { secret = it },
                                enabled = !submitting,
                                password = true,
                            )
                            SoftButton(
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
                                enabled = !submitting,
                                icon = {
                                    if (submitting) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(Icons.Filled.Phone, contentDescription = null, modifier = Modifier.size(19.dp))
                                    }
                                },
                            ) {
                                Text(stringResource(if (submitting) R.string.pairing_busy else R.string.pairing_submit_button))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Label-above-input field (prototype .field); the secret masks like a password. */
@Composable
private fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    password: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Dark rounded live-preview box with the corner-bracket frame overlay. */
@Composable
private fun ScannerBox(onScanned: (String) -> Unit, contentDescription: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(280.dp)
            .clip(RoundedCornerShape(20.dp))
            .semantics { this.contentDescription = contentDescription },
    ) {
        QrScannerView(onScanned = onScanned, modifier = Modifier.fillMaxSize())
        Canvas(modifier = Modifier.fillMaxSize()) {
            val side = minOf(size.width, size.height) * 0.72f
            val left = (size.width - side) / 2f
            val top = (size.height - side) / 2f
            val leg = side * 0.18f
            val stroke = 5.dp.toPx()
            fun corner(x: Float, y: Float, dx: Float, dy: Float) {
                val path = Path().apply {
                    moveTo(x + dx * leg, y)
                    lineTo(x, y)
                    lineTo(x, y + dy * leg)
                }
                drawPath(path, Color.White, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            corner(left, top, 1f, 1f)
            corner(left + side, top, -1f, 1f)
            corner(left, top + side, 1f, -1f)
            corner(left + side, top + side, -1f, -1f)
            drawLine(
                color = Color(0xFFFF7B42),
                start = Offset(left, top + side / 2f),
                end = Offset(left + side, top + side / 2f),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun SasScreen(state: PairingUiState.AwaitingSas, onConfirm: () -> Unit) {
    Text(stringResource(R.string.pairing_sas_title), style = MaterialTheme.typography.headlineSmall)
    Text(
        stringResource(R.string.pairing_sas_instructions),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    RelayCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(28.dp))
            // Grouped visually ("042 816"); TalkBack hears the plain 6-digit code.
            val grouped = if (state.sasCode.length == 6) {
                state.sasCode.substring(0, 3) + " " + state.sasCode.substring(3)
            } else {
                state.sasCode
            }
            Text(
                text = grouped,
                style = MaterialTheme.typography.displayMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                ),
                color = RelayFire,
                modifier = Modifier.semantics { contentDescription = state.sasCode },
            )
            Text(
                stringResource(R.string.pairing_sas_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    state.error?.let { kind ->
        val retryable = kind == PairingErrorKind.NETWORK || kind == PairingErrorKind.SERVER || kind == PairingErrorKind.UNKNOWN
        NoteCard(
            title = stringResource(R.string.pairing_failed_title),
            body = stringResource(errorStringRes(kind)),
            kind = PillKind.BAD,
        ) {
            if (retryable) {
                NoteButton(onClick = onConfirm) { Text(stringResource(R.string.pairing_retry_button)) }
            }
        }
    }
    PrimaryButton(
        onClick = onConfirm,
        enabled = !state.submitting,
        icon = {
            if (state.submitting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(19.dp))
            }
        },
    ) {
        Text(stringResource(if (state.submitting) R.string.pairing_confirming else R.string.pairing_sas_confirm_button))
    }
    Spacer(Modifier.height(4.dp))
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
