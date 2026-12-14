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

val DarkAppPalette = AppPalette(
    dark = true,
    background = Color(0xFF0A0E16),
    panel = Color(0xFF151C28),
    outline = Color(0xFF2B3548),
    accent = Color(0xFF5E9BFF),
    secondary = Color(0xFF3E7BFA),
    success = Color(0xFF34C38F),
    warning = Color(0xFFE6A23C),
    error = Color(0xFFF06565),
    text = Color(0xFFF1F4F9),
    secondaryText = Color(0xFF96A3B8),
    onAccent = Color(0xFF080C14),
    inset = Color(0xFF1C2535),
    navigation = Color(0xFF121824),
    scrim = Color(0xBA060910),
)

val LightAppPalette = AppPalette(
    dark = false,
    background = Color(0xFFF1F4F9),
    panel = Color.White,
    outline = Color(0xFFD9E1EE),
    accent = Color(0xFF1459D1),
    secondary = Color(0xFF2B6DE0),
    success = Color(0xFF0F7652),
    warning = Color(0xFF945B00),
    error = Color(0xFFC42B31),
    text = Color(0xFF131720),
    secondaryText = Color(0xFF545F71),
    onAccent = Color.White,
    inset = Color(0xFFEAF0F8),
    navigation = Color.White,
    scrim = Color(0x8A101622),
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
