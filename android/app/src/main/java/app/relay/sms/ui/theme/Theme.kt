package app.relay.sms.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val LightColorScheme = lightColorScheme(
    primary = RelayFire,
    onPrimary = Color.White,
    primaryContainer = RelayFireSoft,
    onPrimaryContainer = RelayFireSoftInk,
    secondary = RelayGreen,
    onSecondary = Color.White,
    secondaryContainer = RelayGreenContainer,
    onSecondaryContainer = RelayGreen,
    tertiary = RelayGreen,
    onTertiary = Color.White,
    tertiaryContainer = RelayGreenContainer,
    onTertiaryContainer = RelayGreen,
    error = RelayRed,
    onError = Color.White,
    errorContainer = RelayRedContainer,
    onErrorContainer = Color(0xFF7A1D18),
    background = RelayPageBg,
    onBackground = RelayInk,
    surface = Color.White,
    onSurface = RelayInk,
    surfaceVariant = RelayEtched,
    onSurfaceVariant = RelayMuted,
    outline = RelayButtonOutline,
    outlineVariant = RelayOutline,
)

private val DarkColorScheme = darkColorScheme(
    primary = RelayDarkFire,
    onPrimary = Color(0xFF451A00),
    primaryContainer = RelayDarkFireSoft,
    onPrimaryContainer = RelayDarkFireSoftInk,
    secondary = RelayDarkGreen,
    onSecondary = Color(0xFF003824),
    secondaryContainer = RelayDarkGreenContainer,
    onSecondaryContainer = RelayDarkGreen,
    tertiary = RelayDarkAmber,
    onTertiary = Color(0xFF402D00),
    tertiaryContainer = RelayDarkAmberContainer,
    onTertiaryContainer = RelayDarkAmber,
    error = RelayDarkRed,
    onError = Color(0xFF690005),
    errorContainer = RelayDarkRedContainer,
    onErrorContainer = RelayDarkRed,
    background = RelayDarkBg,
    onBackground = RelayDarkInk,
    surface = RelayDarkSurface,
    onSurface = RelayDarkInk,
    surfaceVariant = RelayDarkTileBg,
    onSurfaceVariant = RelayDarkMuted,
    outline = RelayDarkOutline,
    outlineVariant = RelayDarkOutline,
)

private val RelayShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(21.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun RelayTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Dynamic color stays OFF: the prototype palette is the brand palette.
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = RelayShapes,
        content = content
    )
}
