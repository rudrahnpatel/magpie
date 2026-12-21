package app.share2stik.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Neutral warm-dark ground, surfaces stepped from the same hue, one accent for interactive state.
val Accent = Color(0xFF25D0A0)
private val Ground = Color(0xFF101314)

private val Scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF0F4B3B),
    onPrimaryContainer = Color(0xFFB6F2DC),
    secondary = Color(0xFFB4CBC3),
    onSecondary = Color(0xFF1F352F),
    secondaryContainer = Color(0xFF2A3A35),
    onSecondaryContainer = Color(0xFFD0E7DF),
    background = Ground,
    onBackground = Color(0xFFE1E3E2),
    surface = Ground,
    onSurface = Color(0xFFE1E3E2),
    surfaceVariant = Color(0xFF242A29),
    onSurfaceVariant = Color(0xFFBFC9C5),
    surfaceContainerLowest = Color(0xFF0B0E0F),
    surfaceContainerLow = Color(0xFF171B1C),
    surfaceContainer = Color(0xFF1B2021),
    surfaceContainerHigh = Color(0xFF232829),
    surfaceContainerHighest = Color(0xFF2D3334),
    outline = Color(0xFF89938F),
    outlineVariant = Color(0xFF3F4946),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
)

@Composable
fun Share2stikTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Scheme,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(24.dp),
        ),
        content = content,
    )
}
