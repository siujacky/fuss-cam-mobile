package us.fusscam.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val AppleBlue = Color(0xFF0071E3)
val AppleBlueDark = Color(0xFF0A84FF)
val AppleGreen = Color(0xFF34C759)
val AppleGreenDark = Color(0xFF30D158)
val ApplePurple = Color(0xFFAF52DE)
val ApplePurpleDark = Color(0xFFBF5AF2)
val AppleRed = Color(0xFFFF3B30)
val AppleRedDark = Color(0xFFFF453A)

data class ApplePalette(
    val isDark: Boolean,
    val canvas: Color,
    val card: Color,
    val cardBorder: Color,
    val frostedBar: Color,
    val segTrack: Color,
    val segActive: Color,
    val label: Color,
    val secondaryLabel: Color,
    val hairline: Color,
    val accent: Color,
    val green: Color,
    val purple: Color,
    val red: Color,
)

private val AppleLightPalette = ApplePalette(
    isDark = false,
    canvas = Color(0xFFF5F5F7),
    card = Color(0xFFFFFFFF),
    cardBorder = Color(0xFFE5E5EA),
    frostedBar = Color(0xE8FFFFFF),
    segTrack = Color(0xFFE8E8ED),
    segActive = Color(0xFFFFFFFF),
    label = Color(0xFF1D1D1F),
    secondaryLabel = Color(0xFF6E6E73),
    hairline = Color(0xFFD2D2D7),
    accent = AppleBlue,
    green = AppleGreen,
    purple = ApplePurple,
    red = AppleRed,
)

private val AppleDarkPalette = ApplePalette(
    isDark = true,
    canvas = Color(0xFF000000),
    card = Color(0xFF1C1C1E),
    cardBorder = Color(0xFF2C2C2E),
    frostedBar = Color(0xE81C1C1E),
    segTrack = Color(0xFF2C2C2E),
    segActive = Color(0xFF3A3A3C),
    label = Color(0xFFF5F5F7),
    secondaryLabel = Color(0xFF98989F),
    hairline = Color(0xFF38383A),
    accent = AppleBlueDark,
    green = AppleGreenDark,
    purple = ApplePurpleDark,
    red = AppleRedDark,
)

val LocalApplePalette = staticCompositionLocalOf { AppleLightPalette }

private val AppleTypography = Typography(
    headlineLarge = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    bodyMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Normal, lineHeight = 18.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
)

private val DarkColors = darkColorScheme(
    primary = AppleBlueDark,
    secondary = ApplePurpleDark,
    background = Color(0xFF000000),
    surface = Color(0xFF1C1C1E),
    surfaceVariant = Color(0xFF2C2C2E),
    onPrimary = Color.White,
    onBackground = Color(0xFFF5F5F7),
    onSurface = Color(0xFFF5F5F7),
    outline = Color(0xFF38383A),
    error = AppleRedDark,
)

private val LightColors = lightColorScheme(
    primary = AppleBlue,
    secondary = ApplePurple,
    background = Color(0xFFF5F5F7),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE8E8ED),
    onPrimary = Color.White,
    onBackground = Color(0xFF1D1D1F),
    onSurface = Color(0xFF1D1D1F),
    outline = Color(0xFFD2D2D7),
    error = AppleRed,
)

@Composable
fun FussCamTheme(
    themeMode: String = "system",
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    val palette = if (darkTheme) AppleDarkPalette else AppleLightPalette
    CompositionLocalProvider(LocalApplePalette provides palette) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = AppleTypography,
            content = content,
        )
    }
}
