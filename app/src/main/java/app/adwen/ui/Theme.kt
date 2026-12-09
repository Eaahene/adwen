package app.adwen.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.adwen.R

// Brand: deep forest green + kente gold on warm paper.
object Brand {
    val Green = Color(0xFF0E6B47)
    val GreenDark = Color(0xFF094A31)
    val GreenLight = Color(0xFF3FC489)
    val Gold = Color(0xFFE8A317)
    val GoldLight = Color(0xFFF6C453)
    val Paper = Color(0xFFF6F4EE)
    val Ink = Color(0xFF17201B)
    val Night = Color(0xFF0E1412)
    val NightSurface = Color(0xFF17201C)
}

val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

private val Light = lightColorScheme(
    primary = Brand.Green, onPrimary = Color.White,
    primaryContainer = Color(0xFFD5EFE2), onPrimaryContainer = Brand.GreenDark,
    secondary = Brand.Gold, onSecondary = Color(0xFF2A1D00),
    secondaryContainer = Color(0xFFFFEDC2), onSecondaryContainer = Color(0xFF3D2A00),
    background = Brand.Paper, onBackground = Brand.Ink,
    surface = Color.White, onSurface = Brand.Ink,
    surfaceVariant = Color(0xFFEDEAE2), onSurfaceVariant = Color(0xFF5B635E),
    surfaceContainer = Color(0xFFF1EEE7), surfaceContainerHigh = Color(0xFFEBE8E0),
    surfaceContainerLow = Color(0xFFFBFAF7),
    outline = Color(0xFFD6D2C8), outlineVariant = Color(0xFFE6E2D9),
    error = Color(0xFFB3261E),
)

private val Dark = darkColorScheme(
    primary = Brand.GreenLight, onPrimary = Color(0xFF00391F),
    primaryContainer = Color(0xFF12452F), onPrimaryContainer = Color(0xFFBFF0D6),
    secondary = Brand.GoldLight, onSecondary = Color(0xFF3D2A00),
    secondaryContainer = Color(0xFF4A3708), onSecondaryContainer = Color(0xFFFFE3A3),
    background = Brand.Night, onBackground = Color(0xFFE6ECE8),
    surface = Brand.NightSurface, onSurface = Color(0xFFE6ECE8),
    surfaceVariant = Color(0xFF222C27), onSurfaceVariant = Color(0xFFA9B5AE),
    surfaceContainer = Color(0xFF1B2420), surfaceContainerHigh = Color(0xFF222C27),
    surfaceContainerLow = Color(0xFF141B18),
    outline = Color(0xFF34413A), outlineVariant = Color(0xFF29332E),
)

private fun t(size: Int, weight: FontWeight, line: Int, spacing: Double = 0.0) =
    TextStyle(fontFamily = Inter, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.sp)

private val AppType = Typography(
    displaySmall = t(32, FontWeight.Bold, 40, -0.5),
    headlineMedium = t(26, FontWeight.Bold, 32, -0.3),
    headlineSmall = t(22, FontWeight.Bold, 28, -0.2),
    titleLarge = t(20, FontWeight.SemiBold, 26),
    titleMedium = t(16, FontWeight.SemiBold, 22),
    titleSmall = t(14, FontWeight.SemiBold, 20),
    bodyLarge = t(16, FontWeight.Normal, 24),
    bodyMedium = t(14, FontWeight.Normal, 20),
    bodySmall = t(12, FontWeight.Normal, 17),
    labelLarge = t(14, FontWeight.SemiBold, 20),
    labelMedium = t(12, FontWeight.Medium, 16),
    labelSmall = t(11, FontWeight.Medium, 14, 0.2),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun AdwenTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = AppType, shapes = AppShapes, content = content,
    )
}
