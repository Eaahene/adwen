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

/**
 * "Exercise book" look: warm paper, navy ink, a red margin line for the teacher's
 * notes, a serif for headings. Dark mode is a chalkboard. No gradients, no glow.
 */
object Brand {
    val Ink = Color(0xFF1B2A41)
    val InkSoft = Color(0xFF3A4A63)
    val Paper = Color(0xFFF7F3EA)
    val Sheet = Color(0xFFFFFDF8)
    val Rule = Color(0xFFD9E2EE)
    val Margin = Color(0xFFB83A2E)
    val Pencil = Color(0xFF5F6673)
    val Leaf = Color(0xFF2E6B3F)
    val Ochre = Color(0xFF9A5B12)
    val Board = Color(0xFF1E2622)
    val BoardSheet = Color(0xFF263029)
    val Chalk = Color(0xFFECEAE2)
    val ChalkRed = Color(0xFFE38B73)

    // Older names used around the app
    val Green = Ink
    val GreenDark = InkSoft
    val GreenLight = Chalk
    val Gold = Margin
    val GoldLight = ChalkRed
    val Night = Board
    val NightSurface = BoardSheet
}

val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

val Serif = FontFamily(
    Font(R.font.source_serif_regular, FontWeight.Normal),
    Font(R.font.source_serif_semibold, FontWeight.SemiBold),
)

private val Light = lightColorScheme(
    primary = Brand.Ink, onPrimary = Color.White,
    primaryContainer = Color(0xFFE3E8F0), onPrimaryContainer = Brand.Ink,
    secondary = Brand.Margin, onSecondary = Color.White,
    secondaryContainer = Color(0xFFF6DEDA), onSecondaryContainer = Color(0xFF5A1610),
    tertiary = Brand.Leaf,
    background = Brand.Paper, onBackground = Brand.Ink,
    surface = Brand.Sheet, onSurface = Brand.Ink,
    surfaceVariant = Color(0xFFEFEBE1), onSurfaceVariant = Brand.Pencil,
    surfaceContainer = Color(0xFFF2EEE5), surfaceContainerHigh = Color(0xFFECE8DE),
    surfaceContainerLow = Color(0xFFFAF7F0), surfaceContainerHighest = Color(0xFFE7E2D7),
    outline = Color(0xFFCFC8B8), outlineVariant = Color(0xFFE4DED1),
    error = Brand.Margin,
)

private val Dark = darkColorScheme(
    primary = Brand.Chalk, onPrimary = Brand.Board,
    primaryContainer = Color(0xFF34403A), onPrimaryContainer = Brand.Chalk,
    secondary = Brand.ChalkRed, onSecondary = Brand.Board,
    secondaryContainer = Color(0xFF4A2C25), onSecondaryContainer = Color(0xFFF7D5CB),
    tertiary = Color(0xFF8FC79B),
    background = Brand.Board, onBackground = Brand.Chalk,
    surface = Brand.BoardSheet, onSurface = Brand.Chalk,
    surfaceVariant = Color(0xFF2F3A33), onSurfaceVariant = Color(0xFFAEB5AC),
    surfaceContainer = Color(0xFF29332C), surfaceContainerHigh = Color(0xFF303B34),
    surfaceContainerLow = Color(0xFF222A25), surfaceContainerHighest = Color(0xFF36423A),
    outline = Color(0xFF48544C), outlineVariant = Color(0xFF39443D),
    error = Brand.ChalkRed,
)

private fun sans(size: Int, weight: FontWeight, line: Int, spacing: Double = 0.0) =
    TextStyle(fontFamily = Inter, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.sp)

private fun serif(size: Int, line: Int, weight: FontWeight = FontWeight.SemiBold) =
    TextStyle(fontFamily = Serif, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

private val AppType = Typography(
    displaySmall = serif(32, 40),
    headlineLarge = serif(30, 36),
    headlineMedium = serif(26, 32),
    headlineSmall = serif(22, 28),
    titleLarge = serif(20, 26),
    titleMedium = sans(16, FontWeight.SemiBold, 22),
    titleSmall = sans(14, FontWeight.SemiBold, 20),
    bodyLarge = sans(16, FontWeight.Normal, 25),
    bodyMedium = sans(14, FontWeight.Normal, 21),
    bodySmall = sans(12, FontWeight.Normal, 17),
    labelLarge = sans(14, FontWeight.SemiBold, 20),
    labelMedium = sans(12, FontWeight.Medium, 16, 0.2),
    labelSmall = sans(11, FontWeight.Medium, 14, 0.3),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp), small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp), large = RoundedCornerShape(10.dp), extraLarge = RoundedCornerShape(14.dp),
)

@Composable
fun LocAiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = AppType, shapes = AppShapes, content = content,
    )
}
