package app.relay.sms.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.relay.sms.R
import app.relay.sms.ui.theme.RelayAmber
import app.relay.sms.ui.theme.RelayAmberContainer
import app.relay.sms.ui.theme.RelayBrandOrange
import app.relay.sms.ui.theme.RelayCaption
import app.relay.sms.ui.theme.RelayDivider
import app.relay.sms.ui.theme.RelayGreen
import app.relay.sms.ui.theme.RelayGreenContainer
import app.relay.sms.ui.theme.RelayRed
import app.relay.sms.ui.theme.RelayRedContainer

/** Orange three-slash Relay mark (prototype brand SVG), drawn as parallelograms. */
@Composable
fun RelayBrandMark(modifier: Modifier = Modifier, color: Color = RelayBrandOrange) {
    Canvas(modifier = modifier) {
        // ViewBox 36x32 from the prototype; scale uniformly into the box.
        val sx = size.width / 36f
        val sy = size.height / 32f
        val s = minOf(sx, sy)
        fun slash(x1: Float, x2: Float, x3: Float, x4: Float) {
            val path = androidx.compose.ui.graphics.Path().apply {
                moveTo(x1 * s, 27f * s)
                lineTo(x2 * s, 5f * s)
                lineTo(x3 * s, 5f * s)
                lineTo(x4 * s, 27f * s)
                close()
            }
            drawPath(path, color)
        }
        slash(0f, 10f, 18f, 8f)
        slash(11f, 21f, 29f, 19f)
        slash(22f, 28f, 36f, 28f)
    }
}

/** Brand header: mark + wordmark (Pairing / Home / Loading). */
@Composable
fun RelayBrandHeader(modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RelayBrandMark(modifier = Modifier.size(34.dp, 31.dp))
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineSmall.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize * 1.15f),
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Section caption (prototype .cap): quiet bold grey label above a card. */
@Composable
fun SectionCaption(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
        color = RelayCaption,
        modifier = modifier.padding(start = 3.dp, end = 3.dp, top = 8.dp, bottom = 2.dp),
    )
}

/** White 21dp card with a 1dp outline (prototype .card). */
@Composable
fun RelayCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(21.dp)),
        shape = RoundedCornerShape(21.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(content = content)
    }
}

/** Divider between rows inside one card (prototype .item+.item). */
@Composable
fun RelayCardDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier = modifier.fillMaxWidth(), thickness = 1.dp, color = RelayDivider)
}

/** Back arrow + screen title header (prototype .top), 48dp touch target. */
@Composable
fun BackHeader(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.ArrowBack,
                contentDescription = stringResource(R.string.common_back),
                modifier = Modifier.size(24.dp),
            )
        }
        Text(title, style = MaterialTheme.typography.headlineSmall)
    }
}

enum class PillKind { GOOD, WARN, BAD, NEUTRAL }

/** Status pill (prototype .tag): tinted container + ink, check/alert glyph on state pills. */
@Composable
fun StatusPill(text: String, kind: PillKind, modifier: Modifier = Modifier) {
    val (bg, fg) = when (kind) {
        PillKind.GOOD -> RelayGreenContainer to RelayGreen
        PillKind.WARN -> RelayAmberContainer to RelayAmber
        PillKind.BAD -> RelayRedContainer to RelayRed
        PillKind.NEUTRAL -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(modifier = modifier, shape = RoundedCornerShape(12.dp), color = bg, contentColor = fg) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            when (kind) {
                PillKind.GOOD -> Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(15.dp), tint = fg)
                PillKind.WARN, PillKind.BAD -> Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(15.dp), tint = fg)
                PillKind.NEUTRAL -> Unit
            }
            Text(text, style = MaterialTheme.typography.labelMedium.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize * 0.92f), color = fg)
        }
    }
}

/** Tinted notice panel (prototype .note) with optional action slot. */
@Composable
fun NoteCard(
    title: String,
    body: String,
    kind: PillKind = PillKind.WARN,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {},
) {
    val (bg, fg) = when (kind) {
        PillKind.BAD -> RelayRedContainer to RelayRed
        PillKind.GOOD -> RelayGreenContainer to RelayGreen
        else -> RelayAmberContainer to RelayAmber
    }
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(17.dp), color = bg, contentColor = fg) {
        Column(modifier = Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold), color = fg)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = fg)
            Row { action() }
        }
    }
}

/** Full-width pill primary button (prototype .act) with optional leading icon slot. */
@Composable
fun PrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    buttonModifier: Modifier = Modifier,
    icon: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = minHeight).then(buttonModifier),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
        content = {
            if (icon != null) {
                icon()
                Spacer(Modifier.size(10.dp))
            }
            content()
        },
    )
}

/** Soft primary-tint pill button (prototype .soft). */
@Composable
fun SoftButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            disabledContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            disabledContentColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.55f),
        ),
        content = {
            if (icon != null) {
                icon()
                Spacer(Modifier.size(10.dp))
            }
            content()
        },
    )
}

/** Outlined pill button (prototype .line). */
@Composable
fun LineButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        content = {
            if (icon != null) {
                icon()
                Spacer(Modifier.size(10.dp))
            }
            content()
        },
    )
}

/** Soft-danger pill button (prototype .danger). */
@Composable
fun DangerSoftButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.error,
            disabledContainerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
            disabledContentColor = MaterialTheme.colorScheme.error.copy(alpha = 0.55f),
        ),
        content = content,
    )
}

/** White button inside a tinted note (prototype .note .act). */
@Composable
fun NoteButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        content = content,
    )
}

