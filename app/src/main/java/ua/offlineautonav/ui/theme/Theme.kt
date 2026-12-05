package ua.offlineautonav.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import ua.offlineautonav.core.ThemeMode

/** Палітра автомобільної теми (темна — Dark Slate, світла — для денного сонця). */
@Immutable
data class NavColors(
    val dark: Boolean,
    val bg: Color,
    val card: Color,
    val cardHigh: Color,
    val border: Color,
    val text: Color,
    val sub: Color,
    val green: Color,
    val cyan: Color,
    val orange: Color,
    val red: Color,
    val yellow: Color,
    val brown: Color,
    val gray: Color,
    val blue: Color,
    val lime: Color
)

val DarkNav = NavColors(
    dark = true,
    bg = Color(0xFF12161F), card = Color(0xFF1C222E), cardHigh = Color(0xFF262E3D), border = Color(0xFF2E3747),
    text = Color(0xFFE8ECF2), sub = Color(0xFF8A94A6),
    green = Color(0xFF00E676), cyan = Color(0xFF00E5FF), orange = Color(0xFFFF9100), red = Color(0xFFFF4D4D),
    yellow = Color(0xFFFFD600), brown = Color(0xFFD4A35A), gray = Color(0xFF90A4AE), blue = Color(0xFF3D8BFF),
    lime = Color(0xFFC6FF00)
)

val LightNav = NavColors(
    dark = false,
    bg = Color(0xFFEEF1F6), card = Color(0xFFFFFFFF), cardHigh = Color(0xFFF3F5F9), border = Color(0xFFD3DAE5),
    text = Color(0xFF111722), sub = Color(0xFF5A6475),
    green = Color(0xFF00A152), cyan = Color(0xFF0097A7), orange = Color(0xFFE65100), red = Color(0xFFD50000),
    yellow = Color(0xFFF9A825), brown = Color(0xFF8D6E3F), gray = Color(0xFF607D8B), blue = Color(0xFF1565C0),
    lime = Color(0xFF7CB300)
)

val LocalNav = staticCompositionLocalOf { DarkNav }

@Composable
fun OfflineNavTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.AUTO -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }
    val c = if (dark) DarkNav else LightNav
    val scheme = if (dark) darkColorScheme(
        primary = c.cyan, secondary = c.green, background = c.bg, surface = c.card,
        onBackground = c.text, onSurface = c.text, error = c.red
    ) else lightColorScheme(
        primary = c.cyan, secondary = c.green, background = c.bg, surface = c.card,
        onBackground = c.text, onSurface = c.text, error = c.red
    )
    CompositionLocalProvider(LocalNav provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
