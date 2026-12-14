package io.github.hypercar.ui.components

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
            color = (if (dark) Color(0x48000000) else Color(0x18122444)).toArgb()
        }
    }
    val elevationShadow = Modifier.drawWithCache {
        val insetX = 2.dp.toPx()
        val blur = if (dark) 16.dp.toPx() else 18.dp.toPx()
        val canDraw = size.width > insetX * 2f && size.height > 0f && blur > 0f
        val radiusPx = minOf(cornerRadius.toPx(), size.minDimension / 2f).coerceAtLeast(0f)
        val dy = if (dark) 6.dp.toPx() else 8.dp.toPx()
        if (canDraw) {
            shadowPaint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.OUTER)
        }
        val rect = RectF(insetX, dy, size.width - insetX, size.height + dy * 0.4f)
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
    val fillTint = if (filled) {
        containerColor.copy(alpha = if (enabled) 0.90f else 0.34f)
    } else {
        if (palette.dark) Color(0x521B2436) else Color(0xB8FFFFFF)
    }
    Row(
        modifier = modifier
            .heightIn(min = 50.dp)
            .liquidSurface(
                radius = 100.dp,
                tint = fillTint,
                rim = effectiveBorder,
                stroke = 1.dp,
            )
            .clickable(enabled = enabled, onClick = onClick)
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
        )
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
