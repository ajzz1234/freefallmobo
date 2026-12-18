package dev.freefall.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Material 3 Expressive in lavender, with pink accents. */
private val Light = lightColorScheme(
    primary = Color(0xFF65558F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE9DDFF),
    onPrimaryContainer = Color(0xFF4D3D75),
    secondary = Color(0xFF625B71),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4DCF7),
    onSecondaryContainer = Color(0xFF3F3850),
    tertiary = Color(0xFF8E4A8A),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF7B6F2),
    onTertiaryContainer = Color(0xFF4A1747),
    background = Color(0xFFFBF7FF),
    onBackground = Color(0xFF1D1B22),
    surface = Color(0xFFFBF7FF),
    onSurface = Color(0xFF1D1B22),
    surfaceVariant = Color(0xFFE5DEF3),
    onSurfaceVariant = Color(0xFF4A4458),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F0FC),
    surfaceContainer = Color(0xFFEEE8F8),
    surfaceContainerHigh = Color(0xFFE6E0F5),
    surfaceContainerHighest = Color(0xFFDDD6EF),
    outline = Color(0xFF7A7489),
    outlineVariant = Color(0xFFCBC4DB),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFF3B0EE),
    onTertiary = Color(0xFF55205A),
    tertiaryContainer = Color(0xFF703A6E),
    onTertiaryContainer = Color(0xFFFFD7F8),
    background = Color(0xFF131118),
    onBackground = Color(0xFFE7E0EB),
    surface = Color(0xFF131118),
    onSurface = Color(0xFFE7E0EB),
    surfaceVariant = Color(0xFF49454F),
    onSurfaceVariant = Color(0xFFCAC4D0),
    surfaceContainerLowest = Color(0xFF0E0C12),
    surfaceContainerLow = Color(0xFF1C1A21),
    surfaceContainer = Color(0xFF221F27),
    surfaceContainerHigh = Color(0xFF2C2932),
    surfaceContainerHighest = Color(0xFF37333D),
    outline = Color(0xFF948F99),
    outlineVariant = Color(0xFF49454F),
)

private val base = Typography()

/** Big, confident headings; a mono face for small labels (as in the Expressive samples). */
private val Type = base.copy(
    displayMedium = base.displayMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
    displaySmall = base.displaySmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.SemiBold),
    headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
    titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, letterSpacing = 0.4.sp),
)

private val Shape = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

@Composable
fun FreefallTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        motionScheme = MotionScheme.expressive(),
        shapes = Shape,
        typography = Type,
        content = content,
    )
}
