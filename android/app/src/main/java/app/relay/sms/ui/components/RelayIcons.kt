package app.relay.sms.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke

/** Heartbeat pulse glyph (prototype Health icon), stroke style like Material icons. */
@Composable
fun PulseIcon(modifier: Modifier = Modifier, color: Color) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val path = Path().apply {
            moveTo(2f * s, 12f * s)
            lineTo(7f * s, 12f * s)
            lineTo(10f * s, 3f * s)
            lineTo(14f * s, 21f * s)
            lineTo(17f * s, 12f * s)
            lineTo(22f * s, 12f * s)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 1.85f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/** Filled stop square (prototype Stop gateway icon). */
@Composable
fun StopIcon(modifier: Modifier = Modifier, color: Color) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        drawRect(color = color, topLeft = Offset(6f * s, 6f * s), size = androidx.compose.ui.geometry.Size(12f * s, 12f * s))
    }
}

/** QR corner-bracket glyph (prototype scanner icon), stroke style. */
@Composable
fun QrScanIcon(modifier: Modifier = Modifier, color: Color) {
    Canvas(modifier = modifier) {
        val s = size.minDimension / 24f
        val w = 2f * s
        fun corner(x: Float, y: Float, dx: Float, dy: Float) {
            val path = Path().apply {
                moveTo((x + dx * 7f) * s, y * s)
                lineTo(x * s, y * s)
                lineTo(x * s, (y + dy * 7f) * s)
            }
            drawPath(path, color, style = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        corner(3f, 3f, 1f, 1f)
        corner(21f, 3f, -1f, 1f)
        corner(3f, 21f, 1f, -1f)
        corner(21f, 21f, -1f, -1f)
        drawLine(color, Offset(3f * s, 12f * s), Offset(21f * s, 12f * s), strokeWidth = w, cap = StrokeCap.Round)
    }
}
