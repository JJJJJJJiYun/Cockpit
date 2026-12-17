package io.github.hypercar.ui.components

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import io.github.hypercar.ui.theme.BmwMDeepBlue
import io.github.hypercar.ui.theme.BmwMLightBlue
import io.github.hypercar.ui.theme.BmwMRed
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.LocalAppPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 悬浮液态玻璃底栏为各页面滚动容器预留的底部安全高度，
 * 让内容既能自然滚动穿过底栏后方产生实时折射，又能在滚到底部时完整露出。
 */
val LocalFloatingNavBarClearance = compositionLocalOf { 0.dp }

/**
 * 悬浮液态玻璃顶栏为各页面滚动容器预留的顶部安全高度，
 * 让页面全屏铺开、内容滚动时自然从顶栏胶囊后方渐隐穿过。
 */
val LocalFloatingTopBarClearance = compositionLocalOf { 0.dp }

/**
 * Cockpit 微型 E2 矢量徽标（///M 三色左仪表 + 右侧屏幕，日间自动翻墨黑、夜间纯白）。
 */
@Composable
internal fun CockpitBrandMark(
    dark: Boolean,
    modifier: Modifier = Modifier.size(width = 24.dp, height = 14.dp),
) {
    val screenColor = if (dark) Color.White else Color(0xFF0D0F14)
    Canvas(modifier = modifier) {
        // Maps E2 viewBox x=[27.2..80.8], y=[41..67] (53.6 x 26) into Canvas with -20° slant.
        val vw = 53.6f
        val vh = 26.0f
        val scale = minOf(size.width / vw, size.height / vh)
        val ox = (size.width - vw * scale) * 0.5f - 27.2f * scale
        val oy = (size.height - vh * scale) * 0.5f - 41.0f * scale
        val k = -0.36397023f // tan(-20°)

        fun drawSkewedBar(x0: Float, w: Float, color: Color) {
            val y0 = 41.0f
            val y1 = 67.0f
            val topDx = k * (y0 - 54.0f)
            val botDx = k * (y1 - 54.0f)
            val path = Path().apply {
                moveTo(ox + (x0 + topDx) * scale, oy + y0 * scale)
                lineTo(ox + (x0 + w + topDx) * scale, oy + y0 * scale)
                lineTo(ox + (x0 + w + botDx) * scale, oy + y1 * scale)
                lineTo(ox + (x0 + botDx) * scale, oy + y1 * scale)
                close()
            }
            drawPath(path = path, color = color)
        }

        drawSkewedBar(32.2f, 4.2f, BmwMLightBlue)
        drawSkewedBar(37.8f, 4.2f, BmwMDeepBlue)
        drawSkewedBar(43.4f, 4.2f, BmwMRed)
        drawSkewedBar(51.2f, 24.6f, screenColor)
    }
}

/**
 * 整条悬浮液态玻璃顶栏：
 * 顶部柔和边缘渐隐 + 整宽通透折射玻璃胶囊（左侧 ///█ 徽标与标题，右侧内嵌连接状态胶囊），
 * 采样 [backdropLayer] 实时模糊下方滚过的卡片内容。
 */
@Composable
fun FloatingGlassTopBar(
    title: String,
    statusText: String,
    statusColor: Color,
    statusIdle: Boolean,
    backdropLayer: GraphicsLayer,
    backdropOriginInRoot: Offset,
    projectionBusy: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val dark = palette.dark
    val bg = palette.background
    val topFade = remember(bg, dark) {
        Brush.verticalGradient(
            0.0f to bg.copy(alpha = if (dark) 0.90f else 0.92f),
            0.58f to bg.copy(alpha = if (dark) 0.48f else 0.50f),
            1.0f to Color.Transparent,
        )
    }
    val innerChipBg = if (dark) Color(0x16FFFFFF) else Color(0x0A0D0F14)
    val innerChipBorder = if (dark) Color(0x1EFFFFFF) else Color(0x120D0F14)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(topFade)
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
    ) {
        BackdropGlassPill(
            backdropLayer = backdropLayer,
            backdropOriginInRoot = backdropOriginInRoot,
            projectionBusy = projectionBusy,
            height = 44.dp,
            startPadding = 14.dp,
            endPadding = 8.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CockpitBrandMark(dark = dark)
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            letterSpacing = (-0.2).sp,
                        ),
                        color = palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Row(
                    modifier = Modifier
                        .widthIn(max = 186.dp)
                        .clip(CircleShape)
                        .background(innerChipBg, CircleShape)
                        .border(0.75.dp, innerChipBorder, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(statusColor, CircleShape),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (statusIdle) palette.secondaryText else palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun BackdropGlassPill(
    backdropLayer: GraphicsLayer,
    backdropOriginInRoot: Offset,
    projectionBusy: Boolean,
    height: androidx.compose.ui.unit.Dp = 36.dp,
    startPadding: androidx.compose.ui.unit.Dp = 14.dp,
    endPadding: androidx.compose.ui.unit.Dp = startPadding,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalAppPalette.current
    val dark = palette.dark
    val density = LocalDensity.current
    val hardware = LocalView.current.isHardwareAccelerated
    var pillOriginInRoot by remember { mutableStateOf(Offset.Unspecified) }

    val blurEffect = remember(density, dark, hardware, projectionBusy) {
        val radius = with(density) { (if (projectionBusy) 6.dp else if (dark) 12.dp else 10.dp).toPx() }
        if (hardware && Build.VERSION.SDK_INT >= 31) {
            glassOrNull {
                AndroidRenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
            }
        } else null
    }
    val rimBrush = remember(dark) {
        if (dark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.09f)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFCFFFFFF), Color(0x99D8DCE4), Color(0xECFFFFFF)))
        }
    }
    val tint = if (dark) Color(0xAA111319) else Color(0xC8FFFFFF)
    val shadowPaint = remember(dark) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = (if (dark) Color(0x56000000) else Color(0x160D0F14)).toArgb()
        }
    }

    Box(
        modifier = modifier
            .height(height)
            .onGloballyPositioned { coords -> pillOriginInRoot = coords.positionInRoot() }
            .drawWithCache {
                val insetX = 1.dp.toPx()
                val blur = 12.dp.toPx()
                val canDraw = size.width > insetX * 2f && size.height > 0f && blur > 0f
                val r = (size.height / 2f).coerceAtLeast(0f)
                val dy = if (dark) 4.dp.toPx() else 5.dp.toPx()
                if (canDraw) {
                    shadowPaint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.OUTER)
                }
                val rect = RectF(insetX, dy, size.width - insetX, size.height + dy * 0.4f)
                onDrawBehind {
                    if (!canDraw || rect.width() <= 0f || rect.height() <= 0f) return@onDrawBehind
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawRoundRect(rect, r, r, shadowPaint)
                    }
                }
            }
            .clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (blurEffect != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { renderEffect = blurEffect }
                    .drawBehind {
                        if (!pillOriginInRoot.isSpecified) return@drawBehind
                        val relX = pillOriginInRoot.x - backdropOriginInRoot.x
                        val relY = pillOriginInRoot.y - backdropOriginInRoot.y
                        translate(left = -relX, top = -relY) {
                            drawLayer(backdropLayer)
                        }
                    },
            )
        }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(tint, CircleShape)
                .border(0.85.dp, rimBrush, CircleShape)
                .padding(start = startPadding, end = endPadding),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Immutable
data class LiquidGlassNavItem(
    val label: String,
    val icon: ImageVector,
)

/**
 * 真·液态玻璃（Liquid Glass）悬浮底栏：
 * 1. 通过 [backdropLayer] 实时捕获页面底层画面，在 Android 13+ 上运行原生 AGSL RuntimeShader
 *    实现胶囊边缘曲面折射、微量色散与柔和模糊（Android 12 自动降级为原生 BlurEffect）。
 * 2. 将底栏背景与 Tab 图标记录到 [barContentLayer]，在顶层叠加一颗可按住拖动的 AGSL 凸透镜：
 *    手指左右拖动时透镜实时跟随并微微放大隆起，对经过的图标、文字和底层卡片产生实时折射变形。
 */
@Composable
fun LiquidGlassNavBar(
    items: List<LiquidGlassNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backdropLayer: GraphicsLayer,
    backdropOriginInRoot: Offset,
    projectionBusy: Boolean,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val clampedSelected = selectedIndex.coerceIn(items.indices)
    val palette = LocalAppPalette.current
    val dark = palette.dark
    val accent = palette.accent
    val inactive = palette.secondaryText
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val touchSlop = LocalViewConfiguration.current.touchSlop

    val currentOnSelect by rememberUpdatedState(onSelect)
    var barOriginInRoot by remember { mutableStateOf(Offset.Unspecified) }
    var isDragging by remember { mutableStateOf(false) }
    var dragCenterX by remember { mutableFloatStateOf(0f) }
    var hoveredIndex by remember(clampedSelected) { mutableIntStateOf(clampedSelected) }

    val barContentLayer = rememberGraphicsLayer()
    val hardware = LocalView.current.isHardwareAccelerated
    val shaders = remember(hardware) {
        if (Build.VERSION.SDK_INT >= 33 && useGlassShaders(Build.VERSION.SDK_INT, hardware)) {
            glassOrNull { NavShaders() }
        } else null
    }

    val ambientShadowPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val contactShadowPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    val outerRim = remember(dark) {
        if (dark) {
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.28f),
                    Color.White.copy(alpha = 0.14f),
                    Color.White.copy(alpha = 0.09f),
                ),
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    Color(0xFCFFFFFF),
                    Color(0x90D8DCE4),
                    Color(0xE8FFFFFF),
                ),
            )
        }
    }
    val outerHairline = if (dark) Color.White.copy(alpha = 0.10f) else Color(0x1C0D0F14)
    val bottomFade = remember(palette.background, dark) {
        Brush.verticalGradient(
            0.0f to Color.Transparent,
            0.55f to palette.background.copy(alpha = if (dark) 0.45f else 0.46f),
            1.0f to palette.background.copy(alpha = if (dark) 0.86f else 0.88f),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(bottomFade)
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .onGloballyPositioned { coords ->
                    barOriginInRoot = coords.positionInRoot()
                },
        ) {
            val barWidthPx = with(density) { maxWidth.toPx() }
            val barHeightPx = with(density) { maxHeight.toPx() }
            val innerPadDp = 4.dp
            val innerPadPx = with(density) { innerPadDp.toPx() }
            val contentWidthPx = barWidthPx - innerPadPx * 2f
            if (contentWidthPx <= 0f) return@BoxWithConstraints
            val slotWidthPx = contentWidthPx / items.size
            val slotWidthDp = (maxWidth - innerPadDp * 2) / items.size

            val selectedSlot = logicalTab(clampedSelected, items.size, rtl)
            val targetCenterX = innerPadPx + slotWidthPx * (selectedSlot + 0.5f)
            val blur = remember(density, dark, hardware, projectionBusy) {
                val radius = with(density) {
                    (if (projectionBusy) 7.dp else if (dark) 14.dp else 11.dp).toPx()
                }
                if (hardware) glassOrNull {
                    AndroidRenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                } else null
            }
            val outerEffect = remember(shaders, blur, barWidthPx, barHeightPx, dark) {
                if (Build.VERSION.SDK_INT >= 33 && shaders != null && blur != null && barHeightPx > 0) {
                    glassOrNull { shaders.outer(blur, barWidthPx, barHeightPx, dark) }
                } else null
            }
            val backdropEffect = outerEffect ?: remember(blur) { blur?.asComposeRenderEffect() }
            val animatedCenterX by animateFloatAsState(
                targetValue = if (isDragging) dragCenterX else targetCenterX,
                animationSpec = if (isDragging) {
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2400f)
                } else {
                    spring(dampingRatio = 0.68f, stiffness = 380f)
                },
                label = "liquid-lens-center-x",
            )
            val lift by animateFloatAsState(
                targetValue = if (isDragging) 1f else 0f,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f),
                label = "liquid-lens-drag-progress",
            )
            val tapMorph = remember { Animatable(0f) }
            var previousSelected by remember { mutableIntStateOf(clampedSelected) }
            LaunchedEffect(isDragging) {
                if (isDragging && tapMorph.value != 0f) tapMorph.snapTo(0f)
            }
            LaunchedEffect(clampedSelected) {
                if (clampedSelected != previousSelected) {
                    previousSelected = clampedSelected
                    if (!isDragging) {
                        tapMorph.snapTo(0f)
                        tapMorph.animateTo(1f, tween(durationMillis = 115))
                        tapMorph.animateTo(0f, spring(dampingRatio = 0.52f, stiffness = 420f))
                    }
                }
            }

            val dragProgress = lensStrength(lift)
            val tapPulse = if (isDragging) 0f else tapMorph.value.coerceIn(-0.04f, 1f)
            val lensWidthDp = slotWidthDp * (1f + 0.08f * dragProgress + 0.14f * tapPulse)
            val lensHeightDp = minOf(maxHeight, 46.dp * (1f + 0.18f * dragProgress - 0.06f * tapPulse))
            val lensWidthPx = with(density) { lensWidthDp.toPx() }
            val lensHeightPx = with(density) { lensHeightDp.toPx() }
            val lensEffect = remember(shaders, lensWidthPx, lensHeightPx, dark, dragProgress) {
                if (Build.VERSION.SDK_INT >= 33 && shaders != null && dragProgress > 0f && lensHeightPx > 0f) {
                    glassOrNull { shaders.lens(lensWidthPx, lensHeightPx, dark, dragProgress) }
                } else null
            }
            val activeTabIndex = if (isDragging) hoveredIndex else clampedSelected

            // 1. 胶囊外投影（画在最底层，不被 clip）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithCache {
                        val radius = size.height / 2f
                        val ambientDy = if (dark) 6.dp.toPx() else 8.dp.toPx()
                        val ambientBlur = if (dark) 16.dp.toPx() else 18.dp.toPx()
                        val contactDy = 2.dp.toPx()
                        val contactBlur = 4.dp.toPx()

                        ambientShadowPaint.color = (if (dark) Color(0x70000000) else Color(0x22182946)).toArgb()
                        ambientShadowPaint.maskFilter = BlurMaskFilter(ambientBlur, BlurMaskFilter.Blur.NORMAL)
                        contactShadowPaint.color = (if (dark) Color(0x40000000) else Color(0x10182946)).toArgb()
                        contactShadowPaint.maskFilter = BlurMaskFilter(contactBlur, BlurMaskFilter.Blur.NORMAL)

                        val ambientRect = RectF(4.dp.toPx(), ambientDy, size.width - 4.dp.toPx(), size.height + ambientDy)
                        val contactRect = RectF(1.dp.toPx(), contactDy, size.width - 1.dp.toPx(), size.height + contactDy)
                        onDrawBehind {
                            drawIntoCanvas { canvas ->
                                canvas.nativeCanvas.drawRoundRect(ambientRect, radius, radius, ambientShadowPaint)
                                canvas.nativeCanvas.drawRoundRect(contactRect, radius, radius, contactShadowPaint)
                            }
                        }
                    },
            )

            // 2. 底栏内容层（底层实时折射背景 + Tab 图标文字），记录到 barContentLayer 供顶层拖动透镜实时折射
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        // A stationary lens is just a highlight. Don't replay the page,
                        // blur and all four labels a second time on each scroll frame.
                        if (lensEffect != null) {
                            barContentLayer.record { this@drawWithContent.drawContent() }
                            drawLayer(barContentLayer)
                        } else {
                            drawContent()
                        }
                    }
                    .clip(CircleShape),
            ) {
                // 2a. 实时采样底层画面 + AGSL 胶囊液态玻璃折射
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { renderEffect = backdropEffect }
                        .drawBehind {
                            if (backdropEffect == null || !barOriginInRoot.isSpecified || !backdropOriginInRoot.isSpecified) return@drawBehind
                            val relX = barOriginInRoot.x - backdropOriginInRoot.x
                            val relY = barOriginInRoot.y - backdropOriginInRoot.y
                            translate(left = -relX, top = -relY) {
                                drawLayer(backdropLayer)
                            }
                        },
                )

                // API 31-32 降级玻璃底色（API 33+ 由 AGSL 负责主着色，这里只补极淡过渡层）
                if (outerEffect == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    if (dark) {
                                        listOf(Color(0xF5191C23), Color(0xF014171D))
                                    } else {
                                        listOf(Color(0xFAFFFFFF), Color(0xF5F6F6F4))
                                    },
                                ),
                            ),
                    )
                }

                // 2b. 胶囊边缘高光亮边
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .border(0.5.dp, outerHairline, CircleShape)
                        .border(1.25.dp, outerRim, CircleShape),
                )

                // 2c. 四个等宽标签项（会被顶层拖动透镜实时放大和折射）
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .selectableGroup()
                        .pointerInput(items.size, barWidthPx, barHeightPx, innerPadPx, rtl, clampedSelected, touchSlop) {
                            // Intercept drags before selectable receives the up event. Leave
                            // normal taps, accessibility and keyboard actions to selectable.
                            awaitEachGesture {
                                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                                var gesture = TabGesture.Tap
                                try {
                                    if (abs(down.position.x - targetCenterX) <= slotWidthPx / 2f) {
                                        dragCenterX = targetCenterX
                                        hoveredIndex = clampedSelected
                                        isDragging = true
                                    }
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.singleOrNull()
                                        val position = change?.position ?: down.position
                                        val delta = position - down.position
                                        gesture = gesture.advance(
                                            delta.x, delta.y, touchSlop,
                                            inside = position.y in -touchSlop..(barHeightPx + touchSlop) &&
                                                position.x in -touchSlop..(barWidthPx + touchSlop),
                                            exclusive = change != null && change.id == down.id && !change.isConsumed,
                                        )
                                        if (gesture == TabGesture.Cancel || change == null) {
                                            isDragging = false
                                            event.changes.forEach { it.consume() }
                                            if (event.changes.none { it.pressed }) break
                                            continue
                                        }
                                        if (gesture == TabGesture.Drag) {
                                            change.consume()
                                            val end = innerPadPx + slotWidthPx / 2f
                                            dragCenterX = change.position.x.coerceIn(end, barWidthPx - end)
                                            isDragging = true
                                            val slot = ((dragCenterX - innerPadPx) / slotWidthPx).toInt()
                                            val next = logicalTab(slot, items.size, rtl)
                                            if (next != hoveredIndex) {
                                                hoveredIndex = next
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                            if (!change.pressed && next != clampedSelected) currentOnSelect(next)
                                        }
                                        if (!change.pressed) break
                                    }
                                } finally {
                                    isDragging = false
                                    hoveredIndex = clampedSelected
                                }
                            }
                        }
                        .padding(horizontal = innerPadDp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEachIndexed { index, item ->
                        val isHighlighted = index == activeTabIndex
                        var focused by remember { mutableStateOf(false) }
                        val tint by animateColorAsState(
                            targetValue = if (isHighlighted) accent else inactive,
                            animationSpec = tween(durationMillis = 150),
                            label = "liquid-glass-tint-$index",
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (isHighlighted && !isDragging) 1.05f else 1.0f,
                            animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
                            label = "liquid-glass-scale-$index",
                        )

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .onFocusChanged { focused = it.isFocused }
                                .then(if (focused) Modifier.border(1.dp, accent, CircleShape) else Modifier)
                                .selectable(
                                    selected = index == clampedSelected,
                                    // 触摸反馈由玻璃胶囊绘制，避免整格矩形波纹被透镜一起采样。
                                    interactionSource = null,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = {
                                        if (index != clampedSelected) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onSelect(index)
                                        }
                                    },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier
                                    .size(20.dp)
                                    .graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                            )
                            Spacer(modifier = Modifier.height(1.dp))
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = tint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // 3. 顶层可拖动液态玻璃凸透镜（实时折射下方背景 + 经过的图标文字）
            val lensShadow = remember(density) {
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    maskFilter = BlurMaskFilter(with(density) { 12.dp.toPx() }, BlurMaskFilter.Blur.NORMAL)
                }
            }
            // Read the animated position during layout and draw, outside composition.
            fun lensLeftPx() = animatedCenterX - lensWidthPx / 2f
            val lensTopPx = (barHeightPx - lensHeightPx) / 2f

            val lensRimBrush = remember(dark, accent, dragProgress) {
                if (dark) {
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.42f + 0.24f * dragProgress),
                            accent.copy(alpha = 0.30f + 0.18f * dragProgress),
                            Color.White.copy(alpha = 0.16f),
                        ),
                    )
                } else {
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.96f),
                            accent.copy(alpha = 0.28f + 0.20f * dragProgress),
                            Color.White.copy(alpha = 0.86f),
                        ),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .absoluteOffset { IntOffset(lensLeftPx().roundToInt(), lensTopPx.roundToInt()) }
                    .width(lensWidthDp)
                    .height(lensHeightDp)
                    .drawWithCache {
                        if (dragProgress > 0.02f) {
                            val r = size.height / 2f
                            lensShadow.color = (if (dark) Color(0x55000000) else Color(0x1E1265E8))
                                .copy(alpha = (if (dark) 0.34f else 0.14f) * dragProgress)
                                .toArgb()
                            val rect = RectF(2.dp.toPx(), 4.dp.toPx(), size.width - 2.dp.toPx(), size.height + 4.dp.toPx())
                            onDrawBehind {
                                drawIntoCanvas { canvas ->
                                    canvas.nativeCanvas.drawRoundRect(rect, r, r, lensShadow)
                                }
                            }
                        } else {
                            onDrawBehind {}
                        }
                    }
                    .clip(CircleShape)
                    .graphicsLayer { renderEffect = lensEffect }
                    .drawBehind {
                        // 把底栏内容（含折射背景和 4 个 Tab 图标）1:1 对齐透镜位置，交给 AGSL 做凸透镜折射
                        if (lensEffect == null) return@drawBehind
                        translate(left = -lensLeftPx(), top = -lensTopPx) {
                            drawLayer(barContentLayer)
                        }
                    }
                    .then(
                        if (lensEffect == null) {
                            Modifier.background(
                                accent.copy(alpha = (if (dark) 0.16f else 0.10f) + 0.05f * dragProgress),
                            )
                        } else {
                            Modifier
                        },
                    )
                    .border(1.1.dp, lensRimBrush, CircleShape),
            )
        }
    }
}

@RequiresApi(33)
private class NavShaders {
    private val outer = RuntimeShader(OUTER_LIQUID_GLASS_AGSL)
    private val lens = RuntimeShader(LENS_LIQUID_GLASS_AGSL)

    fun outer(blur: AndroidRenderEffect, width: Float, height: Float, dark: Boolean): androidx.compose.ui.graphics.RenderEffect {
        outer.setFloatUniform("resolution", width, height)
        outer.setFloatUniform("darkMode", if (dark) 1f else 0f)
        val effect = AndroidRenderEffect.createRuntimeShaderEffect(outer, "content")
        return AndroidRenderEffect.createChainEffect(effect, blur).asComposeRenderEffect()
    }

    fun lens(width: Float, height: Float, dark: Boolean, progress: Float): androidx.compose.ui.graphics.RenderEffect {
        lens.setFloatUniform("resolution", width, height)
        lens.setFloatUniform("darkMode", if (dark) 1f else 0f)
        lens.setFloatUniform("dragProgress", progress)
        return AndroidRenderEffect.createRuntimeShaderEffect(lens, "content").asComposeRenderEffect()
    }
}

/**
 * 外层液态玻璃胶囊着色器：
 * 通过胶囊距离场（SDF）在边缘 28% 厚壁区域产生柱面折射偏移与轻微色散，
 * 叠加物理菲涅尔高光与通透玻璃底色。
 */
private const val OUTER_LIQUID_GLASS_AGSL = """
uniform shader content;
uniform float2 resolution;
uniform float darkMode;

float sdCapsule(float2 p, float2 halfSize, float radius) {
    float2 q = abs(p) - (halfSize - float2(radius));
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
}

half4 main(float2 fragCoord) {
    float2 halfSize = resolution * 0.5;
    float radius = min(halfSize.x, halfSize.y);
    float2 p = fragCoord - halfSize;

    float d = sdCapsule(p, halfSize, radius);
    float edgeDist = max(-d, 0.0);
    float rimWidth = radius * 0.55;
    float edgeFactor = clamp(1.0 - edgeDist / max(rimWidth, 1.0), 0.0, 1.0);
    float curve = edgeFactor * edgeFactor;

    // 数值梯度求胶囊边缘法线
    float eps = 1.5;
    float2 grad = float2(
        sdCapsule(p + float2(eps, 0.0), halfSize, radius) - sdCapsule(p - float2(eps, 0.0), halfSize, radius),
        sdCapsule(p + float2(0.0, eps), halfSize, radius) - sdCapsule(p - float2(0.0, eps), halfSize, radius)
    );
    float2 normal = grad / max(length(grad), 0.0001);

    // 边缘柱面折射 + 轻微 RGB 色散
    float refractPx = curve * radius * 0.34;
    float dispersion = curve * 1.8;
    float2 baseUv = fragCoord - normal * refractPx;
    float2 minUv = float2(0.5);
    float2 maxUv = max(resolution - float2(0.5), float2(1.0));

    half r = content.eval(clamp(baseUv - normal * dispersion, minUv, maxUv)).r;
    half g = content.eval(clamp(baseUv, minUv, maxUv)).g;
    half b = content.eval(clamp(baseUv + normal * dispersion, minUv, maxUv)).b;
    half3 refracted = half3(r, g, b);

    // 通透液态玻璃染色（冰白珠光 / 烟熏黑曜石）
    half3 tint = mix(half3(0.965, 0.98, 1.0), half3(0.08, 0.11, 0.16), half(darkMode));
    half tintAlpha = mix(half(0.66), half(0.76), half(darkMode));
    half3 color = mix(refracted, tint, tintAlpha);

    // 上半弧曲面高光 + 菲涅尔亮边
    float topHighlight = smoothstep(0.0, radius * 0.95, -p.y) * mix(0.24, 0.10, darkMode);
    float fresnel = pow(edgeFactor, 3.0) * mix(0.32, 0.22, darkMode);
    color += half3(topHighlight + fresnel);

    return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
}
"""

/**
 * 顶层可拖动液态玻璃凸透镜着色器：
 * 静止时呈现克制的透明玻璃高光；拖动时增强凸透镜放大（1.14x）、
 * 边缘强弯折折射与棱镜色散，扫过图标与文字时呈现真实水滴折射感。
 */
private const val LENS_LIQUID_GLASS_AGSL = """
uniform shader content;
uniform float2 resolution;
uniform float darkMode;
uniform float dragProgress;

float sdCapsule(float2 p, float2 halfSize, float radius) {
    float2 q = abs(p) - (halfSize - float2(radius));
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
}

half4 main(float2 fragCoord) {
    float2 halfSize = resolution * 0.5;
    float radius = min(halfSize.x, halfSize.y);
    float2 p = fragCoord - halfSize;

    float d = sdCapsule(p, halfSize, radius);
    float edgeDist = max(-d, 0.0);
    float rimWidth = radius * 0.65;
    float edgeFactor = clamp(1.0 - edgeDist / max(rimWidth, 1.0), 0.0, 1.0);
    float edgeCurve = edgeFactor * edgeFactor;

    // 凸透镜中心放大 + 边缘法线折射
    float eps = 1.5;
    float2 grad = float2(
        sdCapsule(p + float2(eps, 0.0), halfSize, radius) - sdCapsule(p - float2(eps, 0.0), halfSize, radius),
        sdCapsule(p + float2(0.0, eps), halfSize, radius) - sdCapsule(p - float2(0.0, eps), halfSize, radius)
    );
    float2 normal = grad / max(length(grad), 0.0001);

    float magStrength = mix(0.04, 0.13, dragProgress);
    float refractStrength = mix(0.18, 0.42, dragProgress);
    float dispersion = mix(0.8, 2.6, dragProgress) * edgeCurve;

    float2 magnified = halfSize + p * (1.0 - magStrength * (1.0 - edgeCurve));
    float2 refractedUv = magnified - normal * (edgeCurve * radius * refractStrength);
    float2 minUv = float2(0.5);
    float2 maxUv = max(resolution - float2(0.5), float2(1.0));

    half r = content.eval(clamp(refractedUv - normal * dispersion, minUv, maxUv)).r;
    half g = content.eval(clamp(refractedUv, minUv, maxUv)).g;
    half b = content.eval(clamp(refractedUv + normal * dispersion, minUv, maxUv)).b;
    half3 color = half3(r, g, b);

    // 克制钴蓝玻璃染色（去除高饱和青色）
    half3 tint = mix(half3(0.88, 0.92, 0.99), half3(0.37, 0.61, 1.0), half(darkMode));
    half tintAlpha = mix(
        mix(half(0.24), half(0.12), half(dragProgress)),
        mix(half(0.18), half(0.10), half(dragProgress)),
        half(darkMode)
    );
    color = mix(color, tint, tintAlpha);

    // 顶部水滴高光弧 + 边缘菲涅尔亮光
    float topArc = smoothstep(0.0, radius * 0.88, -p.y) * mix(0.16, 0.28, dragProgress) * mix(1.0, 0.55, darkMode);
    float rimGlow = pow(edgeFactor, 2.6) * mix(0.22, 0.42, dragProgress) * mix(1.0, 0.72, darkMode);
    color += half3(topArc + rimGlow);

    return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
}
"""
