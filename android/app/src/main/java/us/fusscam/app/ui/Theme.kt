package us.fusscam.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AppleBlue = Color(0xFF0071E3)
val AppleGreen = Color(0xFF30D158)
val ApplePurple = Color(0xFFBF5AF2)
val AppleRed = Color(0xFFFF453A)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF0A84FF),
    secondary = ApplePurple,
    background = Color(0xFF0B0D12),
    surface = Color(0xFF161922),
    surfaceVariant = Color(0xFF222634),
    onBackground = Color(0xFFF5F5F7),
    onSurface = Color(0xFFF5F5F7),
    error = AppleRed,
)

private val LightColors = lightColorScheme(
    primary = AppleBlue,
    secondary = Color(0xFF8944AB),
    background = Color(0xFFF5F5F7),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE8E8ED),
    onBackground = Color(0xFF1D1D1F),
    onSurface = Color(0xFF1D1D1F),
    error = Color(0xFFD70015),
)

@Composable
fun FussCamTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
