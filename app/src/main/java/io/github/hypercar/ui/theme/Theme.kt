package io.github.hypercar.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.remember
import io.github.hypercar.settings.AppThemeMode
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 渐变集合：全局通过 [LocalGradients] 提供，组件用它保持视觉一致。 */
@Immutable
data class GradientSpecs(
    /** 主强调渐变（实心主按钮等）。 */
    val accent: Brush,
    /** 待机态英雄卡渐变。 */
    val heroIdle: Brush,
    /** 协商态英雄卡渐变。 */
    val heroNegotiating: Brush,
    /** 已连接英雄卡渐变。 */
    val heroConnected: Brush,
    /** 失败态英雄卡渐变。 */
    val heroFailed: Brush,
    /** 屏幕底色渐变。 */
    val screenBase: Brush,
)

/** 玻璃拟态参数：全局通过 [LocalGlass] 提供。 */
@Immutable
data class GlassSpecs(
    /** 面板半透填充。 */
    val panelTint: Color,
    /** 1px 描边基色。 */
    val strokeColor: Color,
    /** 描边宽度。 */
    val strokeWidth: Dp = 1.dp,
    /** 圆角。 */
    val cornerRadius: Dp = 20.dp,
    /** 辉光颜色（可选发光）。 */
    val glowColor: Color,
    /** 遮罩色（弹窗）。 */
    val scrimColor: Color,
)

private fun gradientsFor(p: AppPalette) = GradientSpecs(
    accent = Brush.horizontalGradient(listOf(p.accent, p.secondary)),
    heroIdle = Brush.linearGradient(listOf(p.accent, p.accent.copy(alpha = 0.72f))),
    heroNegotiating = Brush.linearGradient(listOf(p.accent, p.secondary)),
    heroConnected = Brush.linearGradient(listOf(p.success, p.accent)),
    heroFailed = Brush.linearGradient(listOf(p.error, p.warning)),
    screenBase = Brush.verticalGradient(
        if (p.dark) listOf(Color(0xFF0D1320), p.background, Color(0xFF070A10))
        else listOf(Color(0xFFF4F7FC), p.background, Color(0xFFEAEEF6)),
    ),
)

private fun glassFor(p: AppPalette) = GlassSpecs(
    panelTint = if (p.dark) Color(0xB8171F2E) else Color(0xE0FFFFFF),
    strokeColor = if (p.dark) Color(0x28FFFFFF) else Color(0x160F172A),
    strokeWidth = 0.75.dp,
    glowColor = p.accent,
    scrimColor = p.scrim,
    cornerRadius = 24.dp,
)

val LocalGradients = staticCompositionLocalOf { gradientsFor(LightAppPalette) }
val LocalGlass = staticCompositionLocalOf { glassFor(LightAppPalette) }

@Composable
fun HyperCarTheme(
    mode: AppThemeMode = AppThemeMode.System,
    content: @Composable () -> Unit,
) {
    val dark = mode.isDark(isSystemInDarkTheme())
    val p = if (dark) DarkAppPalette else LightAppPalette
    val gradients = remember(dark) { gradientsFor(p) }
    val glass = remember(dark) { glassFor(p) }
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val colorScheme = base.copy(
        primary = p.accent,
        onPrimary = p.onAccent,
        primaryContainer = p.accent.copy(alpha = if (dark) 0.16f else 0.10f),
        onPrimaryContainer = p.accent,
        secondary = p.secondary,
        onSecondary = p.onAccent,
        secondaryContainer = p.secondary.copy(alpha = if (dark) 0.16f else 0.10f),
        onSecondaryContainer = p.secondary,
        tertiary = p.success,
        onTertiary = p.onAccent,
        tertiaryContainer = p.success.copy(alpha = 0.12f),
        onTertiaryContainer = p.success,
        error = p.error,
        onError = p.onAccent,
        errorContainer = p.error.copy(alpha = 0.12f),
        onErrorContainer = p.error,
        background = p.background,
        onBackground = p.text,
        surface = p.panel,
        onSurface = p.text,
        surfaceVariant = p.inset,
        onSurfaceVariant = p.secondaryText,
        surfaceTint = Color.Transparent,
        inverseSurface = p.text,
        inverseOnSurface = p.background,
        inversePrimary = if (dark) Color(0xFF175CD3) else Color(0xFFB0CCFF),
        outline = p.outline,
        outlineVariant = p.outline,
        scrim = Color.Black,
        surfaceContainerLowest = if (dark) Color(0xFF0E1014) else Color.White,
        surfaceContainerLow = if (dark) Color(0xFF14171C) else Color(0xFFFAF9F6),
        surfaceContainer = if (dark) Color(0xFF181B21) else Color(0xFFF3F3EF),
        surfaceContainerHigh = if (dark) Color(0xFF1F232B) else Color(0xFFECECE7),
        surfaceContainerHighest = if (dark) Color(0xFF262B35) else Color(0xFFE5E5DF),
    )
    CompositionLocalProvider(
        LocalAppPalette provides p,
        LocalGradients provides gradients,
        LocalGlass provides glass,
    ) {
        MaterialTheme(colorScheme = colorScheme, typography = HyperCarTypography, content = content)
    }
}

@Composable
fun HyperCarBackground(modifier: Modifier = Modifier) {
    val base = LocalGradients.current.screenBase
    val p = LocalAppPalette.current
    Canvas(modifier = modifier.fillMaxSize()) {
        drawRect(base)
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        if (p.dark) {
            drawRect(Brush.radialGradient(
                listOf(Color(0x281D5FD6), Color.Transparent),
                center = Offset(size.width * 0.88f, size.height * 0.06f),
                radius = (size.width * 0.85f).coerceAtLeast(1f),
            ))
            drawRect(Brush.radialGradient(
                listOf(Color(0x20155E75), Color.Transparent),
                center = Offset(size.width * 0.10f, size.height * 0.82f),
                radius = (size.width * 0.90f).coerceAtLeast(1f),
            ))
        } else {
            drawRect(Brush.radialGradient(
                listOf(Color(0x45B7D4FF), Color.Transparent),
                center = Offset(size.width * 0.86f, size.height * 0.08f),
                radius = (size.width * 0.90f).coerceAtLeast(1f),
            ))
            drawRect(Brush.radialGradient(
                listOf(Color(0x3AC2E5EE), Color.Transparent),
                center = Offset(size.width * 0.12f, size.height * 0.78f),
                radius = (size.width * 0.88f).coerceAtLeast(1f),
            ))
        }
    }
}
