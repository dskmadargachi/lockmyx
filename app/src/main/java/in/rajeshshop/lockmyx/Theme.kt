package `in`.rajeshshop.lockmyx

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Concept 4 — Minimal Light, with matching dark mode. */
object Brand {
    val Orange = Color(0xFFEA580C)
    val OrangeDark = Color(0xFFC2410C)
    val BgLight = Color(0xFFF7F9FC)
    val CardLight = Color.White
    val Navy = Color(0xFF0F172A)
    val MutedLight = Color(0xFF64748B)
    val BgDark = Color(0xFF0B1120)
    val CardDark = Color(0xFF151E32)
    val TextDark = Color(0xFFF1F5F9)
    val MutedDark = Color(0xFF94A3B8)
}

private val LightColors = lightColorScheme(
    primary = Brand.Orange, onPrimary = Color.White,
    background = Brand.BgLight, onBackground = Brand.Navy,
    surface = Brand.CardLight, onSurface = Brand.Navy,
    surfaceVariant = Color(0xFFEEF2F7), onSurfaceVariant = Brand.MutedLight,
    outline = Color(0xFFE2E8F0)
)
private val DarkColors = darkColorScheme(
    primary = Brand.Orange, onPrimary = Color.White,
    background = Brand.BgDark, onBackground = Brand.TextDark,
    surface = Brand.CardDark, onSurface = Brand.TextDark,
    surfaceVariant = Color(0xFF1E293B), onSurfaceVariant = Brand.MutedDark,
    outline = Color(0xFF263449)
)

private val Type = Typography(
    headlineMedium = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 15.sp),
    bodySmall = TextStyle(fontSize = 13.sp)
)

@Composable
fun LockMyXTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) DarkColors else LightColors,
        typography = Type, content = content)
}

@Composable
fun rememberDark(prefs: Prefs): Boolean =
    if (prefs.followSystemTheme) isSystemInDarkTheme() else prefs.darkMode
