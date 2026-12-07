package me.meocoder.quickshare.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF086A60), onPrimary = Color.White,
    primaryContainer = Color(0xFFD0F3E8), onPrimaryContainer = Color(0xFF073C34),
    secondary = Color(0xFF356676), secondaryContainer = Color(0xFFDDEFF5),
    background = Color(0xFFF8FAF8), surface = Color(0xFFF8FAF8),
    surfaceContainer = Color(0xFFEDF2EF), onSurface = Color(0xFF17201D),
    onSurfaceVariant = Color(0xFF4B625A), outline = Color(0xFF73877E)
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF83D7C5), onPrimary = Color(0xFF00382F),
    primaryContainer = Color(0xFF124D42), onPrimaryContainer = Color(0xFFB7F1E1),
    secondary = Color(0xFFA3CEDD), secondaryContainer = Color(0xFF244B58),
    background = Color(0xFF101815), surface = Color(0xFF101815),
    surfaceContainer = Color(0xFF1B2923), onSurface = Color(0xFFE3EBE5),
    onSurfaceVariant = Color(0xFFB8CAC0), outline = Color(0xFF81968A)
)
@Composable
fun MyApplicationTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography, content = content)
}
