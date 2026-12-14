package io.github.hypercar.ui.components

import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.theme.LocalAppPalette

private fun interface Refraction {
    fun draw(canvas: Canvas, origin: Offset, size: Size, radius: Float)
}

private val LocalRefraction = staticCompositionLocalOf<Refraction?> { null }
private val LocalFrost = staticCompositionLocalOf<ShaderBrush?> { null }

@Composable
internal fun GlassLightSource(lights: Shader?, frosted: Boolean, content: @Composable () -> Unit) {
    val dark = LocalAppPalette.current.dark
    val hardware = LocalView.current.isHardwareAccelerated
    val refraction = remember(lights, hardware, dark) {
        if (lights != null && Build.VERSION.SDK_INT >= 33 && useGlassShaders(Build.VERSION.SDK_INT, hardware)) {
            glassOrNull { glassRefraction(lights, dark) }
        } else null
    }
    val frost = remember(lights, frosted) { if (frosted && lights != null) ShaderBrush(lights) else null }
    CompositionLocalProvider(LocalRefraction provides refraction, LocalFrost provides frost, content = content)
}

/**
 * 液态玻璃共享氛围光场（克制的冰蓝/银白与深海蓝宝石色阶，去紫去荧光青）：
 * 供页面背景与所有 [liquidSurface] 的 Android 13+ AGSL 曲面边缘折射共享同一光场。
 */
@Composable
internal fun GlassLighting(content: @Composable () -> Unit) {
    val dark = LocalAppPalette.current.dark
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val lights = remember(width, height, dark) {
            fun light(x: Float, y: Float, radius: Float, color: Int) = RadialGradient(
                x * width, y * height, (radius * minOf(width, height)).coerceAtLeast(1f),
                color, color and 0x00ffffff, Shader.TileMode.CLAMP,
            )
            ComposeShader(
                ComposeShader(
                    light(0.08f, 0.10f, 0.92f, if (dark) 0x381D5FD6 else 0x548EC5FF),
                    light(0.94f, 0.42f, 0.84f, if (dark) 0x2E24488A else 0x42A8D8EA),
                    PorterDuff.Mode.SRC_OVER,
                ),
                light(0.18f, 0.86f, 0.86f, if (dark) 0x28125B6E else 0x3CB5DBDA),
                PorterDuff.Mode.SRC_OVER,
            )
        }
        Box(Modifier.fillMaxSize().background(remember(lights) { ShaderBrush(lights) }))
        GlassLightSource(lights, frosted = false, content)
    }
}

@RequiresApi(33)
private fun glassRefraction(lights: Shader, dark: Boolean): Refraction {
    val shader = RuntimeShader(SURFACE_SHADER).apply {
        setInputShader("lights", lights)
        setFloatUniform("shineScale", if (dark) 0.50f else 1f)
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    var usable = true
    // Canvas records the shader uniforms with each draw. No per-card offscreen buffer.
    return Refraction { canvas, origin, size, radius ->
        if (usable) {
            usable = glassOrNull {
                shader.setFloatUniform("origin", origin.x, origin.y)
                shader.setFloatUniform("extent", size.width, size.height)
                shader.setFloatUniform("radius", radius)
                paint.shader = shader
                // The centre already shows the page lighting through the tint. Shade
                // just the curved rim, especially on panels taller than the screen.
                val inset = radius * 0.32f
                paint.strokeWidth = inset * 2
                canvas.drawRoundRect(inset, inset, size.width - inset, size.height - inset,
                    radius - inset, radius - inset, paint)
            } != null
        }
    }
}

/**
 * 液态玻璃表面：半透磨砂底 + Android 13+ 曲面边缘折射 + 顶部弯月面高光 + 方向性镜面亮边。
 */
@Composable
internal fun Modifier.liquidSurface(
    radius: Dp,
    tint: Color,
    rim: Color,
    stroke: Dp = 1.dp,
    frosted: Boolean = false,
    refract: Boolean = true,
    localLight: Boolean = false,
): Modifier {
    val lens = if (refract) LocalRefraction.current else null
    val frost = if (frosted) LocalFrost.current else null
    val origin = remember(localLight) { mutableStateOf(if (localLight) Offset.Zero else Offset.Unspecified) }
    val sampleStep = with(LocalDensity.current) { 12.dp.toPx() }
    val dark = LocalAppPalette.current.dark
    val shape = RoundedCornerShape(radius)
    val topSpec = Color.White.copy(alpha = if (dark) 0.30f else 0.94f)
    val bottomSpec = if (dark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.62f)
    val border = remember(rim, topSpec, bottomSpec) {
        Brush.linearGradient(listOf(topSpec, rim.copy(alpha = rim.alpha * 0.72f), bottomSpec))
    }
    return clip(shape)
        .then(if (localLight || (lens == null && frost == null)) Modifier else Modifier.onGloballyPositioned {
            val position = it.positionInRoot()
            val previous = origin.value
            if (!previous.isSpecified || frost != null || (position - previous).getDistanceSquared() >= sampleStep * sampleStep) {
                origin.value = position
            }
        })
        .drawWithCache {
            val r = minOf(radius.toPx(), size.minDimension / 2f)
            val sheen = Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = if (dark) 0.11f else 0.34f),
                    Color.White.copy(alpha = if (dark) 0.02f else 0.06f),
                    Color.Transparent,
                ),
                endY = (size.height * 0.48f).coerceAtLeast(r.coerceAtLeast(1f)),
            )
            onDrawBehind {
                if (frost != null && origin.value.isSpecified) {
                    val pos = origin.value
                    withTransform({ translate(-pos.x, -pos.y) }) {
                        drawRect(frost, topLeft = pos, size = size)
                    }
                }
                if (r > 0f && lens != null && origin.value.isSpecified &&
                    drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                    lens.draw(drawContext.canvas.nativeCanvas, origin.value, size, r)
                }
                drawRect(tint)
                drawRect(sheen)
            }
        }
        .border(stroke, border, shape)
}

@Composable
internal fun GlassSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true) {
    val p = LocalAppPalette.current
    Switch(
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedTrackColor = p.accent.copy(alpha = if (p.dark) 0.88f else 0.92f),
            checkedBorderColor = Color.White.copy(alpha = if (p.dark) 0.25f else 0.55f),
            checkedThumbColor = Color.White,
            uncheckedTrackColor = if (p.dark) Color(0x662B3548) else Color(0x80CFD9E8),
            uncheckedBorderColor = if (p.dark) Color(0x38FFFFFF) else Color(0xCCFFFFFF),
            uncheckedThumbColor = if (p.dark) p.text else Color.White,
        ),
        thumbContent = {
            Box(
                Modifier
                    .size(SwitchDefaults.IconSize)
                    .background(
                        Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.52f), Color.Transparent)),
                        CircleShape,
                    ),
            )
        },
    )
}

private const val SURFACE_SHADER = """
uniform shader lights;
uniform float2 origin;
uniform float2 extent;
uniform float radius;
uniform float shineScale;

half4 main(float2 xy) {
    float2 p = xy - extent * 0.5;
    float2 q = abs(p) - (extent * 0.5 - float2(radius));
    float2 corner = max(q, float2(0.0));
    float dist = radius - length(corner) - min(max(q.x, q.y), 0.0);
    float edge = 1.0 - smoothstep(0.0, radius * 0.64, dist);
    float2 normal = sign(p) * corner / max(length(corner), 0.001);
    half4 c = lights.eval(origin + xy - normal * radius * edge * edge * 1.5);
    half shine = half(shineScale * (0.12 + 0.22 * abs(dot(normal, float2(0.6, 0.8)))));
    return mix(c, half4(1.0), shine) * half(edge);
}
"""
