package io.github.hypercar.ui.components

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.LocalGlass

/**
 * 玻璃拟态表面 Modifier：
 * 半透面板填充 + 1px 渐变描边 + 圆角（默认 20dp）+ 可选外辉光。
 * 不带内容，只负责“面”；内容用 [GlassPanel] 或直接叠加。
 */
@Composable
fun Modifier.glassPanel(
    cornerRadius: Dp = LocalGlass.current.cornerRadius,
    glow: Boolean = false,
    glowColor: Color = LocalGlass.current.glowColor,
): Modifier {
    val glass = LocalGlass.current
    val dark = LocalAppPalette.current.dark
    val rim = if (glow) {
        glowColor.copy(alpha = if (dark) 0.56f else 0.44f)
    } else {
        glass.strokeColor
    }
    val shadowPaint = remember(dark) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = (if (dark) Color(0x2A000000) else Color(0x10122444)).toArgb()
        }
    }
    val elevationShadow = Modifier.drawWithCache {
        val insetX = 2.dp.toPx()
        val blur = 12.dp.toPx()
        val canDraw = size.width > insetX * 2f && size.height > 0f && blur > 0f
        val radiusPx = minOf(cornerRadius.toPx(), size.minDimension / 2f).coerceAtLeast(0f)
        val dy = 4.dp.toPx()
        if (canDraw) {
            shadowPaint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.OUTER)
        }
        val rect = RectF(insetX, dy, size.width - insetX, size.height + dy * 0.35f)
        onDrawBehind {
            if (!canDraw || rect.width() <= 0f || rect.height() <= 0f) return@onDrawBehind
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRoundRect(rect, radiusPx, radiusPx, shadowPaint)
            }
        }
    }
    return this
        .then(elevationShadow)
        .liquidSurface(
            radius = cornerRadius,
            tint = glass.panelTint,
            rim = rim,
            stroke = glass.strokeWidth,
            refract = glow,
        )
}

/** 液态玻璃卡片：半透磨砂 + AGSL 曲面边缘折射 + 方向性高光描边 + 柔和悬浮投影。 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = LocalGlass.current.cornerRadius,
    glow: Boolean = false,
    glowColor: Color = LocalGlass.current.glowColor,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.glassPanel(cornerRadius = cornerRadius, glow = glow, glowColor = glowColor)
            .padding(contentPadding),
        content = content,
    )
}

/** 章节小标题（设置页 / 首页区块）。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = LocalAppPalette.current.secondaryText,
        modifier = modifier.padding(start = 6.dp, top = 4.dp),
    )
}

/**
 * 液态玻璃胶囊按钮（全胶囊圆角 + 顶部弯月面高光 + 半透磨砂次要态）。
 */
@Composable
fun CapsuleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    filled: Boolean = true,
    containerColor: Color = ElectricCyan,
    contentColor: Color = Color.Unspecified,
    borderColor: Color = ElectricCyan,
    leadingIcon: ImageVector? = null,
    horizontalPadding: Dp = 20.dp,
) {
    val palette = LocalAppPalette.current
    val resolvedContent = if (contentColor == Color.Unspecified) {
        if (filled) palette.onAccent else containerColor
    } else {
        contentColor
    }
    val tint = resolvedContent.copy(alpha = if (enabled) 1f else 0.42f)
    val effectiveBorder = if (filled) {
        Color.White.copy(alpha = if (palette.dark) 0.28f else 0.55f)
    } else {
        borderColor.copy(alpha = if (enabled) (borderColor.alpha.coerceAtLeast(0.42f)) else 0.22f)
    }
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.965f else 1f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 520f),
        label = "capsule-btn-press",
    )
    val pressBoost = if (pressed && enabled) 0.14f else 0f
    val fillTint = if (filled) {
        containerColor.copy(alpha = if (enabled) (0.90f + pressBoost * 0.5f).coerceAtMost(1f) else 0.34f)
    } else {
        if (palette.dark) Color(0x521B2436).copy(alpha = (0.32f + pressBoost).coerceAtMost(0.55f))
        else Color(0xC8FFFFFF)
    }
    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .heightIn(min = 50.dp)
            .liquidSurface(
                radius = 100.dp,
                tint = fillTint,
                rim = effectiveBorder,
                stroke = 0.85.dp,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 微信 / iOS 26 风格通透液态玻璃弹窗：
 * 大圆角（28dp）+ 半透磨砂折射 + 方向性高光边 + 轻盈间距，替换厚重实底 AlertDialog。
 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val palette = LocalAppPalette.current
    val surfaceTint = if (palette.dark) Color(0xDA182132) else Color(0xEBFFFFFF)
    val surfaceRim = if (palette.dark) Color(0x46FFFFFF) else Color(0xE6FFFFFF)
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 360.dp)
                .liquidSurface(
                    radius = 28.dp,
                    tint = surfaceTint,
                    rim = surfaceRim,
                    stroke = 1.dp,
                    refract = true,
                    localLight = true,
                )
                .padding(horizontal = 22.dp, vertical = 20.dp),
        ) {
            ProvideTextStyle(
                MaterialTheme.typography.titleMedium.copy(color = palette.text),
            ) {
                title()
            }
            Spacer(Modifier.height(10.dp))
            ProvideTextStyle(
                MaterialTheme.typography.bodyMedium.copy(color = palette.secondaryText),
            ) {
                Box(Modifier.fillMaxWidth().weight(1f, fill = false)) { text() }
            }
            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dismissButton != null) dismissButton()
                confirmButton()
            }
        }
    }
}

/** 状态小圆点（统计芯片 / 状态条用）。 */
@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, dotSize: Dp = 8.dp) {
    Canvas(modifier = modifier.size(dotSize)) {
        drawCircle(color = color.copy(alpha = 0.22f))
        drawCircle(color = color, radius = dotSize.toPx() / 3.2f)
    }
}
