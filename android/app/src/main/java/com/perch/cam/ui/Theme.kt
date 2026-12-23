package com.perch.cam.ui

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.perch.cam.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

@Immutable
data class Palette(
    val dark: Boolean,
    val background: Color,
    val ink: Color,
    val muted: Color,
    val line: Color,
    val accent: Color,
    val onAccent: Color,
    /** Background of the mode switch and of quiet buttons. */
    val quiet: Color,
    val selected: Color,
    val bar: Color,
    val danger: Color
)

private val LightPalette = Palette(
    dark = false, background = Color(0xFFF4F8F6), ink = Color(0xFF14231D), muted = Color(0xFF51635B),
    line = Color(0xFFDCE3E0), accent = Color(0xFF0B6B4B), onAccent = Color.White, quiet = Color(0xFFDCE6E1),
    selected = Color.White, bar = Color(0xFFB9C7C1), danger = Color(0xFFA3271B)
)

private val DarkPalette = Palette(
    dark = true, background = Color(0xFF101714), ink = Color(0xFFE8F0EC), muted = Color(0xFF9DB0A7),
    line = Color(0xFF26322D), accent = Color(0xFF5CC79F), onAccent = Color(0xFF06281C), quiet = Color(0xFF202B26),
    selected = Color(0xFF3A4842), bar = Color(0xFF3A4842), danger = Color(0xFFF2998F)
)

/** Behind live pictures and clips, whatever the phone's own theme is. */
private val VideoPalette = Palette(
    dark = true, background = Color(0xFF0C0D0C), ink = Color.White, muted = Color(0xFFAEB3B0),
    line = Color(0xFF2B2E2C), accent = Color(0xFFFFD02E), onAccent = Color(0xFF2B2200), quiet = Color(0xFF222523),
    selected = Color(0xFF454A47), bar = Color(0xFF454A47), danger = Color(0xFFF2998F)
)

/** The same letters on every phone, whatever the maker's own font is. */
@OptIn(ExperimentalTextApi::class)
private val Figtree = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold).map {
        Font(R.font.figtree, it, variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)))
    }
)

private val PerchType = Typography().run {
    fun TextStyle.own() = copy(fontFamily = Figtree, letterSpacing = 0.sp)
    Typography(
        displayLarge.own(), displayMedium.own(), displaySmall.own(), headlineLarge.own(), headlineMedium.own(), headlineSmall.own(),
        titleLarge.own(), titleMedium.own(), titleSmall.own(), bodyLarge.own(), bodyMedium.own(), bodySmall.own(),
        labelLarge.own(), labelMedium.own(), labelSmall.own()
    )
}

private val LocalPalette = staticCompositionLocalOf { LightPalette }

val palette: Palette @Composable get() = LocalPalette.current

/** One full screen: its colours, the matching status bar icons, and room for the system bars. */
@Composable
fun Screen(video: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val p = if (video) VideoPalette else if (isSystemInDarkTheme()) DarkPalette else LightPalette
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val bars = {
            WindowCompat.getInsetsController(window, view).run {
                isAppearanceLightStatusBars = !p.dark
                isAppearanceLightNavigationBars = !p.dark
            }
        }
        bars()
        // Android sets the icons again itself when dark mode switches while the screen is open.
        view.post(bars)
    }
    val base = if (p.dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = p.accent, onPrimary = p.onAccent, background = p.background, onBackground = p.ink,
        surface = p.background, onSurface = p.ink, onSurfaceVariant = p.muted, outline = p.muted, outlineVariant = p.line,
        surfaceContainer = p.background, surfaceContainerLow = p.background, surfaceContainerHigh = if (p.dark) p.quiet else p.background, surfaceContainerHighest = p.quiet, error = p.danger
    )
    MaterialTheme(colorScheme = scheme, typography = PerchType) {
        CompositionLocalProvider(LocalPalette provides p, LocalContentColor provides p.ink, LocalTextStyle provides PerchType.bodyLarge) {
            Column(
                Modifier.fillMaxSize().background(p.background).windowInsetsPadding(WindowInsets.safeDrawing),
                content = content
            )
        }
    }
}
