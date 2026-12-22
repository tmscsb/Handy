package app.handy.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import app.handy.core.ThemeMode
import app.handy.overlay.Palette

/** [Palette] as Compose colors. */
class HandyColors(palette: Palette) {
    val text = Color(palette.text)
    val background = Color(palette.background)
    val pink = Color(palette.pink)
    val accent = Color(palette.accent)
    val error = Color(palette.error)
    val moss = Color(palette.moss)
    val logoStroke = Color(palette.logoStroke)
    val ink2 = Color(palette.ink2)
    val ink3 = Color(palette.ink3)
    val line = Color(palette.line)
    val lineStrong = Color(palette.lineStrong)
    val wash = Color(palette.wash)
}

val LocalColors = staticCompositionLocalOf { HandyColors(Palette.Light) }

val colors: HandyColors @Composable get() = LocalColors.current

@Composable
fun isDark(mode: ThemeMode) = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
fun HandyTheme(dark: Boolean, content: @Composable () -> Unit) {
    val c = HandyColors(Palette.of(dark))
    val base = if (dark) darkColorScheme() else lightColorScheme()
    CompositionLocalProvider(LocalColors provides c) {
        MaterialTheme(
            colorScheme = base.copy(
                primary = c.accent, onPrimary = Color.White,
                background = c.background, onBackground = c.text,
                surface = c.background, onSurface = c.text, onSurfaceVariant = c.ink2,
                surfaceContainer = c.background, surfaceContainerLow = c.background, surfaceContainerHigh = c.background,
                outline = c.lineStrong, outlineVariant = c.line, error = c.error,
            ),
            content = content,
        )
    }
}
