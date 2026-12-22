package app.share2stik.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.share2stik.R

/*
 * Every value of Magpie's look: colour, type, shape, spacing. Screens take them from MaterialTheme or
 * from [Magpie]; none has its own colours. (The launch screen repeats Ground in res/values/colors.xml.)
 *
 * The colours follow the bird. Blue-black is the ground, and surfaces are the same hue, lighter. White
 * is for the one thing that matters on a screen. Teal means "you can press this" or "this is on".
 * Wing blue means one thing only: this pack is in WhatsApp.
 */
internal object Palette {
    val Ground = Color(0xFF0D1117)
    val Lowest = Color(0xFF080B10)
    val Low = Color(0xFF131A23)
    val Container = Color(0xFF18212C)
    val High = Color(0xFF202B38)
    val Highest = Color(0xFF2A3746)

    val White = Color(0xFFF5F7F8)
    val Quiet = Color(0xFFA7B4C3)
    val Line = Color(0xFF74859A)
    val FaintLine = Color(0xFF313F50)

    val Teal = Color(0xFF2EC4B6)
    val OnTeal = Color(0xFF03211E)
    val TealDeep = Color(0xFF134843)
    val OnTealDeep = Color(0xFFB4F1EB)

    val Blue = Color(0xFF2B7FD9)
    /** The same blue for text: the wing's own is too dark to read at small sizes. */
    val BlueText = Color(0xFF7CB5F2)

    val Red = Color(0xFFFFB4AB)
    val RedDeep = Color(0xFF5C1A16)
}

private val Scheme = with(Palette) {
    darkColorScheme(
        primary = Teal, onPrimary = OnTeal, primaryContainer = TealDeep, onPrimaryContainer = OnTealDeep,
        secondary = Quiet, onSecondary = Ground, secondaryContainer = High, onSecondaryContainer = White,
        tertiary = BlueText, onTertiary = Ground, tertiaryContainer = Blue, onTertiaryContainer = White,
        background = Ground, onBackground = White, surface = Ground, onSurface = White,
        surfaceVariant = High, onSurfaceVariant = Quiet, surfaceTint = Container,
        surfaceDim = Ground, surfaceBright = Highest,
        surfaceContainerLowest = Lowest, surfaceContainerLow = Low, surfaceContainer = Container,
        surfaceContainerHigh = High, surfaceContainerHighest = Highest,
        inverseSurface = White, inverseOnSurface = Ground, inversePrimary = TealDeep,
        outline = Line, outlineVariant = FaintLine,
        error = Red, onError = RedDeep, errorContainer = RedDeep, onErrorContainer = Red,
    )
}

/** Google Sans Flex (SIL Open Font License, res/raw/google_sans_flex_ofl.txt), four fixed cuts; the display one has rounded ends. */
private val Sans = FontFamily(
    Font(R.font.gsans_regular, FontWeight.Normal),
    Font(R.font.gsans_medium, FontWeight.Medium),
    Font(R.font.gsans_semibold, FontWeight.SemiBold),
)
private val Display = FontFamily(Font(R.font.gsans_display, FontWeight.Bold))

private fun type(size: TextUnit, line: TextUnit, weight: FontWeight, family: FontFamily = Sans) =
    TextStyle(fontFamily = family, fontWeight = weight, fontSize = size, lineHeight = line)

private val Type = Typography(
    displayLarge = type(44.sp, 50.sp, FontWeight.Bold, Display),
    displayMedium = type(38.sp, 44.sp, FontWeight.Bold, Display),
    displaySmall = type(32.sp, 38.sp, FontWeight.Bold, Display),
    headlineLarge = type(28.sp, 34.sp, FontWeight.Bold, Display),
    headlineMedium = type(24.sp, 30.sp, FontWeight.Bold, Display),
    headlineSmall = type(21.sp, 27.sp, FontWeight.Bold, Display),
    titleLarge = type(20.sp, 26.sp, FontWeight.SemiBold),
    titleMedium = type(16.sp, 22.sp, FontWeight.SemiBold),
    titleSmall = type(14.sp, 19.sp, FontWeight.SemiBold),
    bodyLarge = type(16.sp, 23.sp, FontWeight.Normal),
    bodyMedium = type(14.sp, 20.sp, FontWeight.Normal),
    bodySmall = type(13.sp, 18.sp, FontWeight.Normal),
    labelLarge = type(15.sp, 20.sp, FontWeight.SemiBold),
    labelMedium = type(13.sp, 17.sp, FontWeight.Medium),
    labelSmall = type(12.sp, 16.sp, FontWeight.Medium),
)

/** What Material has no slot for. */
object Magpie {
    /** Screen edge, gap between tiles, padding inside a tile, gap between groups. */
    val Edge = 16.dp
    val Gap = 8.dp
    val Pad = 14.dp
    val Group = 20.dp

    /** The least height of anything you press. */
    val Touch = 48.dp
    val ButtonHeight = 52.dp

    /** A sticker with sound sits in a tile that "talks": its lower left corner is a speech bubble's. */
    val Talking = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp, bottomEnd = 26.dp, bottomStart = 6.dp)
    val Silent = RoundedCornerShape(26.dp)
    /** The pane that rises from the bottom edge and holds a screen's controls. */
    val Pane = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)
}

@Composable
fun MagpieTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Scheme,
        typography = Type,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(12.dp),
            small = RoundedCornerShape(14.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(26.dp),
            extraLarge = RoundedCornerShape(30.dp),
        ),
        content = content,
    )
}
