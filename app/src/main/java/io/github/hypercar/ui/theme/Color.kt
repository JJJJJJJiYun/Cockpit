package io.github.hypercar.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Semantic colors scoped to this composition, including dialogs and inactive tabs. */
@Immutable
data class AppPalette(
    val dark: Boolean,
    val background: Color,
    val panel: Color,
    val outline: Color,
    val accent: Color,
    val secondary: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val text: Color,
    val secondaryText: Color,
    val onAccent: Color,
    val inset: Color,
    val navigation: Color,
    val scrim: Color,
)

/** BMW ///M signature palette tokens (aligned with the Cockpit E2 icon). */
val BmwMLightBlue = Color(0xFF009FE3)
val BmwMDeepBlue = Color(0xFF2348B5)
val BmwMRed = Color(0xFFE21E26)

val DarkAppPalette = AppPalette(
    dark = true,
    background = Color(0xFF000000),
    panel = Color(0xFF0E1015),
    outline = Color(0xFF242832),
    accent = BmwMLightBlue,
    secondary = BmwMDeepBlue,
    success = Color(0xFF34C38F),
    warning = Color(0xFFE6A23C),
    error = Color(0xFFFF5C62),
    text = Color(0xFFF6F7FA),
    secondaryText = Color(0xFF8C93A0),
    onAccent = Color(0xFF07080B),
    inset = Color(0xFF15181F),
    navigation = Color(0xFF0C0E12),
    scrim = Color(0xC8000000),
)

val LightAppPalette = AppPalette(
    dark = false,
    background = Color(0xFFF4F5F7),
    panel = Color.White,
    outline = Color(0xFFDCDEE4),
    accent = Color(0xFF0070B0),
    secondary = BmwMDeepBlue,
    success = Color(0xFF0F7652),
    warning = Color(0xFF9A5E00),
    error = Color(0xFFC81E25),
    text = Color(0xFF0D0F14),
    secondaryText = Color(0xFF5A606E),
    onAccent = Color.White,
    inset = Color(0xFFECEEF2),
    navigation = Color.White,
    scrim = Color(0x8A0D0F14),
)

val LocalAppPalette = staticCompositionLocalOf { LightAppPalette }

// Preserve the existing component API while resolving colors per composition.
val DeepSpace: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.background

val PanelGlass: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.panel

val StrokeGlass: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.outline

val ElectricCyan: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.accent

val NebulaViolet: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.secondary

val MintGreen: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.success

val AmberWarning: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.warning

val CoralError: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.error

val TextPrimary: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.text

val TextSecondary: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.secondaryText

val InkBlack: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.onAccent

val SurfaceInset: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.inset

val SurfaceNavBar: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.navigation

val ScrimDeepSpace: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.scrim
