package tech.devline.scropy_ui.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val ConsoleColorScheme = darkColorScheme(
    primary = ConsoleTeal,
    onPrimary = Color(0xFF00382D),
    primaryContainer = Color(0xFF153E38),
    onPrimaryContainer = Color(0xFFA8F5E2),
    secondary = Color(0xFFA9C9DE),
    onSecondary = Color(0xFF16303F),
    secondaryContainer = Color(0xFF253A49),
    onSecondaryContainer = ConsoleText,
    tertiary = Color(0xFFB7BCFF),
    background = ConsoleBackground,
    onBackground = ConsoleText,
    surface = ConsoleSurface,
    onSurface = ConsoleText,
    surfaceVariant = ConsoleRaised,
    onSurfaceVariant = ConsoleMuted,
    surfaceTint = ConsoleTeal,
    surfaceDim = ConsoleBackground,
    surfaceBright = Color(0xFF2A3D4A),
    surfaceContainerLowest = Color(0xFF080E14),
    surfaceContainerLow = ConsoleSurface,
    surfaceContainer = Color(0xFF16232E),
    surfaceContainerHigh = ConsoleRaised,
    surfaceContainerHighest = Color(0xFF243744),
    outline = ConsoleOutline,
    outlineVariant = Color(0xFF253744),
    error = ConsoleError,
    onError = Color(0xFF530C1A),
    errorContainer = Color(0xFF3A1D28),
    onErrorContainer = Color(0xFFFFDADA),
)

@Composable
fun ScropyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ConsoleColorScheme,
        typography = Typography,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(6.dp),
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(20.dp),
            extraLarge = RoundedCornerShape(24.dp),
        ),
        content = content,
    )
}