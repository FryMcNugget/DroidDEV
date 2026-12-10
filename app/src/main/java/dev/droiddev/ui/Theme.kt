package dev.droiddev.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

class Palette(
    val background: Color, val surface: Color, val surfaceVariant: Color, val line: Color, val line2: Color,
    val onBackground: Color, val onSurfaceVariant: Color,
    val primary: Color, val primary2: Color, val onPrimary: Color, val signal: Color,
    val good: Color, val error: Color = Color(0xFFFF8A80), val warning: Color = Color(0xFFFFB547),
)

val DevPalette = Palette(
    background = Color(0xFF0B0E0C), surface = Color(0xFF121714), surfaceVariant = Color(0xFF1A211C), line = Color(0xFF26302A), line2 = Color(0xFF344038),
    onBackground = Color(0xFFF0F5F1), onSurfaceVariant = Color(0xFF98A69C),
    primary = Color(0xFF3DDC84), primary2 = Color(0xFF2EB86C), onPrimary = Color(0xFF04140A), signal = Color(0xFF3DDC84),
    good = Color(0xFF4CD37F),
)

val LocalPalette = staticCompositionLocalOf { DevPalette }

val Palette.onSignal: Color get() = if (signal.luminance() > 0.18f) Color(0xFF03111F) else Color.White

@Composable
fun DroidDevTheme(content: @Composable () -> Unit) {
    val p = DevPalette
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = p.primary, onPrimary = p.onPrimary, secondary = p.onSurfaceVariant,
                background = p.background, onBackground = p.onBackground,
                surface = p.surface, onSurface = p.onBackground,
                surfaceVariant = p.surfaceVariant, onSurfaceVariant = p.onSurfaceVariant,
                error = p.error,
            ),
            content = content,
        )
    }
}

@Composable
internal fun SolidSurfaces(content: @Composable () -> Unit) = content()
