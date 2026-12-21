package com.galiais.agent.ui.ds

import com.galiais.sol.solMoveIndex
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager

import com.galiais.agent.ui.SolTheme
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import kotlin.math.roundToLong
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.galiais.agent.R
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.yarnStamp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberGaliaisHaptics

/**
 * Galiais 内置组件库补全包（Part 1）：
 * 开关/复选/单选控件、分段控制、标签栏、多步进度条、面包屑与结构化弹出菜单。
 * 全部原生消费 `G`、`D`、`LocalReducedMotion`、`GaliaisHaptics` 与 `SolSingleLineText`。
 */

@Immutable
data class SolBreadcrumbEntry(
    val originalIndex: Int,
    val label: String,
    val isEllipsis: Boolean = false,
)

/** 纯函数将面包屑路径截断为安全展示条目，完整保留原始段索引以避免折叠后回调错位。 */
fun resolveSolBreadcrumbEntries(segments: List<String>, maxVisible: Int = 4): List<SolBreadcrumbEntry> {
    val clean = segments.mapIndexedNotNull { idx, raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) null else SolBreadcrumbEntry(originalIndex = idx, label = trimmed)
    }
    val limit = maxVisible.coerceAtLeast(2)
    if (clean.size <= limit) return clean
    if (limit == 2) return listOf(clean.first(), clean.last())
    val tailCount = limit - 2
    return buildList {
        add(clean.first())
        add(SolBreadcrumbEntry(originalIndex = -1, label = "…", isEllipsis = true))
        addAll(clean.takeLast(tailCount))
    }
}

/** 纯函数将面包屑路径截断为安全展示段（过长路径保留首段 + `…` + 尾部若干段，防止窄屏失控）。 */
fun collapseSolBreadcrumbs(segments: List<String>, maxVisible: Int = 4): List<String> =
    resolveSolBreadcrumbEntries(segments, maxVisible).map { it.label }

/** 纯函数计算当前步骤条状态（已完/进行/待办）。 */
fun resolveSolStepStatus(index: Int, activeIndex: Int, failed: Boolean = false): SolStatusKind = when {
    index < activeIndex -> SolStatusKind.Completed
    index == activeIndex -> if (failed) SolStatusKind.Failed else SolStatusKind.Running
    else -> SolStatusKind.Pending
}

/** 纯函数将触摸点 X 坐标映射为滑块归一化比例 `[0f, 1f]`（自动扣除两端滑块半径，越界与 NaN 安全钳位）。 */
fun resolveSolSliderFraction(xPx: Float, widthPx: Float, thumbRadiusPx: Float = 0f): Float {
    if (!xPx.isFinite() || !widthPx.isFinite() || !thumbRadiusPx.isFinite() || widthPx <= 0f) return 0f
    val pad = thumbRadiusPx.coerceIn(0f, widthPx * 0.45f)
    val trackW = (widthPx - pad * 2f).coerceAtLeast(1f)
    return ((xPx - pad) / trackW).coerceIn(0f, 1f)
}

/** 纯函数将滑块数值安全钳位并按 `steps` 吸附到离散档位（与 Compose Slider 语义一致：`steps` 表示区间内中间档点数）。 */
fun snapSolSliderValue(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
): Float {
    val start = valueRange.start
    val end = valueRange.endInclusive
    if (!start.isFinite() || !end.isFinite()) return 0f
    val lo = minOf(start, end)
    val hi = maxOf(start, end)
    if (lo == hi) return lo
    val clamped = (if (value.isFinite()) value else lo).coerceIn(lo, hi)
    if (steps <= 0 || clamped == lo || clamped == hi) return clamped
    val intervals = steps.toLong() + 1L
    val span = hi.toDouble() - lo
    val index = ((clamped.toDouble() - lo) / span * intervals).roundToLong().coerceIn(0L, intervals)
    return (lo + span * (index.toDouble() / intervals)).toFloat().coerceIn(lo, hi)
}

/**
 * 主题感知连续滑块（彻底替代 Material 3 1.5 带断层与右侧停止圆点的裸 `Slider`）：
 * - 连续圆角轨道零断层、零停止圆点；拖动或轻点轨道即刻定位并支持离散刻度触觉；
 * - 硬件触感主题自动切为直角刻度块，支持自定义 `activeColor` / `inactiveTrackColor`（兼容暗底视频进度条）。
 */
@Composable
fun SolSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = G.accent,
    inactiveTrackColor: Color = G.surfaceSubtle,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val isHardware = d.cardStyle == "hardware_tactile"

    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val valid = valueRange.start.isFinite() && valueRange.endInclusive.isFinite()
    val lo = if (valid) minOf(valueRange.start, valueRange.endInclusive) else 0f
    val hi = if (valid) maxOf(valueRange.start, valueRange.endInclusive) else 0f
    val active = enabled && lo < hi
    val span = hi.toDouble() - lo
    val safeValue = snapSolSliderValue(value, lo..hi, steps)
    val fraction = if (span > 0.0) ((safeValue.toDouble() - lo) / span).toFloat() else 0f

    var dragging by remember { mutableStateOf(false) }
    val thumbScaleState = animateFloatAsState(
        targetValue = if (dragging && active && !reducedMotion) 1.15f else 1f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.80f, stiffness = 780f),
        label = "solSliderThumbScale",
    )

    val latestRange by rememberUpdatedState(lo..hi)
    val latestSteps by rememberUpdatedState(steps)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestValue by rememberUpdatedState(safeValue)

    val trackBorderColor = g.borderStrong.copy(alpha = if (g.dark) 0.32f else 0.28f)
    val ball = yarnStamp(R.drawable.sol_yarn_ball, activeColor)
    val thumbCoreColor = if (g.dark) g.surfaceElevated else Color.White
    val activeTickColor = Color.White.copy(alpha = 0.60f)
    val inactiveTickColor = g.inkSubtle.copy(alpha = 0.50f)

    fun setValueAndFinish(target: Float): Boolean {
        if (!active || !target.isFinite()) return false
        val next = snapSolSliderValue(target, latestRange, latestSteps)
        if (next == latestValue) return false
        latestOnChange(next)
        latestOnFinished?.invoke()
        return true
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SolControlSpec.SliderMinHeight)
            .alpha(if (active) 1f else 0.52f)
            .progressSemantics(safeValue, lo..hi, steps.coerceIn(0, Int.MAX_VALUE - 1))
            .semantics {
                if (!active) disabled()
                else setProgress { setValueAndFinish(it) }
            }
            .onKeyEvent { event ->
                if (!active || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val delta = span / (if (steps > 0) steps.toLong() + 1L else 100L)
                val target = when (event.key) {
                    Key.DirectionLeft -> safeValue + if (rtl) delta else -delta
                    Key.DirectionRight -> safeValue + if (rtl) -delta else delta
                    Key.DirectionUp -> safeValue + delta
                    Key.DirectionDown -> safeValue - delta
                    Key.MoveHome -> lo.toDouble()
                    Key.MoveEnd -> hi.toDouble()
                    else -> return@onKeyEvent false
                }
                setValueAndFinish(target.coerceIn(lo.toDouble(), hi.toDouble()).toFloat())
                true
            }
            .focusable(enabled = active)
            .pointerInput(active, rtl, lo, hi, steps) {
                if (!active) return@pointerInput
                val pad = (SolControlSpec.SliderThumbRadius + 2.dp).toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var lastEmitted = latestValue
                    fun dispatchAt(xPx: Float) {
                        val width = size.width.toFloat()
                        val x = if (rtl) width - xPx else xPx
                        val frac = resolveSolSliderFraction(x, width, pad.coerceAtMost(width * 0.4f))
                        val raw = if (frac >= 1f) hi else (lo + span * frac).toFloat()
                        val next = snapSolSliderValue(raw, latestRange, latestSteps)
                        if (next != lastEmitted) {
                            lastEmitted = next
                            if (latestSteps > 0) haptics.segmentTick()
                            latestOnChange(next)
                        }
                    }
                    // Wait for a tap or horizontal intent so vertical scrolling never adjusts a setting.
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.singleOrNull()?.takeIf { it.id == down.id } ?: break
                            if (change.isConsumed) break
                            val delta = change.position - down.position
                            if (!dragging && delta.getDistance() > viewConfiguration.touchSlop) {
                                if (kotlin.math.abs(delta.y) >= kotlin.math.abs(delta.x)) break
                                dragging = true
                            }
                            if (!change.pressed) {
                                change.consume()
                                dispatchAt(change.position.x)
                                latestOnFinished?.invoke()
                                break
                            }
                            if (dragging) {
                                change.consume()
                                dispatchAt(change.position.x)
                            }
                        }
                    } finally {
                        dragging = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(24.dp)) {
            val thumbBaseR = SolControlSpec.SliderThumbRadius.toPx()
            val pad = (thumbBaseR + 2.dp.toPx()).coerceAtMost(size.width * 0.4f)
            val trackLeft = pad
            val trackRight = (size.width - pad).coerceAtLeast(trackLeft + 1f)
            val trackW = trackRight - trackLeft
            val trackH = SolControlSpec.SliderTrackHeight.toPx()
            val centerY = size.height / 2f
            val trackTop = centerY - trackH / 2f
            val trackCorner = if (isHardware) CornerRadius(2.dp.toPx(), 2.dp.toPx()) else CornerRadius(trackH / 2f, trackH / 2f)

            drawRoundRect(
                color = inactiveTrackColor,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH),
                cornerRadius = trackCorner,
            )
            drawRoundRect(
                color = trackBorderColor,
                topLeft = Offset(trackLeft, trackTop),
                size = Size(trackW, trackH),
                cornerRadius = trackCorner,
                style = Stroke(width = 0.65.dp.toPx()),
            )
            val activeW = (trackW * fraction).coerceIn(0f, trackW)
            if (activeW > 0.5f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(if (rtl) trackRight - activeW else trackLeft, trackTop),
                    size = Size(activeW, trackH),
                    cornerRadius = trackCorner,
                )
            }
            if (steps in 1..20) {
                val intervals = steps + 1
                val dotR = 1.25.dp.toPx()
                for (i in 1 until intervals) {
                    val f = i.toFloat() / intervals.toFloat()
                    val tx = trackLeft + trackW * if (rtl) 1f - f else f
                    drawCircle(
                        color = if (f <= fraction) activeTickColor else inactiveTickColor,
                        radius = dotR,
                        center = Offset(tx, centerY),
                    )
                }
            }

            val thumbX = if (rtl) trackRight - activeW else trackLeft + activeW
            val thumbScale = thumbScaleState.value
            val scaledR = thumbBaseR * thumbScale
            if (dragging) {
                drawCircle(
                    color = activeColor.copy(alpha = 0.18f),
                    radius = scaledR + 4.dp.toPx(),
                    center = Offset(thumbX, centerY),
                )
            }
            if (ball != null) {
                val middle = Offset(thumbX, centerY)
                drawCircle(thumbCoreColor, scaledR, middle)
                ball.draw(this, middle, scaledR * 2.4f)
            } else if (isHardware) {
                val w = 13.dp.toPx() * thumbScale
                val h = 17.dp.toPx() * thumbScale
                val r = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                drawRoundRect(
                    color = thumbCoreColor,
                    topLeft = Offset(thumbX - w / 2f, centerY - h / 2f),
                    size = Size(w, h),
                    cornerRadius = r,
                )
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(thumbX - w / 2f, centerY - h / 2f),
                    size = Size(w, h),
                    cornerRadius = r,
                    style = Stroke(width = 2.dp.toPx()),
                )
            } else {
                drawCircle(
                    color = thumbCoreColor,
                    radius = scaledR,
                    center = Offset(thumbX, centerY),
                )
                drawCircle(
                    color = activeColor,
                    radius = scaledR,
                    center = Offset(thumbX, centerY),
                    style = Stroke(width = 2.25.dp.toPx()),
                )
            }
        }
    }
}

/** 全站唯一开关视觉内核（单 Canvas 绘制：42×24dp 轨道 + 18dp 滑块 + 3dp 呼吸边距 + 按压伸展，切换全程 0 重组 / 0 重排）。 */
@Composable
fun SolSwitchVisual(
    checked: Boolean,
    enabled: Boolean = true,
    pressed: Boolean = false,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)
    val trackBgState = animateColorAsState(
        targetValue = when {
            checked -> solid.container
            g.dark -> g.surfaceElevated
            else -> lerp(g.surfaceSubtle, g.borderStrong, 0.34f)
        },
        animationSpec = tween(dur),
        label = "solSwitchTrack",
    )
    val trackBorderState = animateColorAsState(
        targetValue = if (checked) g.borderStrong.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.62f else 0.52f),
        animationSpec = tween(dur),
        label = "solSwitchBorder",
    )
    val thumbWDpState = animateFloatAsState(
        targetValue = if (pressed && enabled && !reducedMotion) SolControlSpec.SwitchThumbPressedWidth.value else SolControlSpec.SwitchThumbSize.value,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.85f, stiffness = 860f),
        label = "solSwitchThumbW",
    )
    val checkedFractionState = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.84f, stiffness = 820f),
        label = "solSwitchFrac",
    )
    val thumbColorState = animateColorAsState(
        targetValue = if (checked) solid.content else if (g.dark) g.ink.copy(alpha = 0.92f) else Color.White,
        animationSpec = tween(dur),
        label = "solSwitchThumbColor",
    )
    val isHardware = d.cardStyle == "hardware_tactile"
    val trackRadiusDp = if (isHardware) d.radius(5.dp) else SolControlSpec.SwitchHeight / 2f
    val thumbRadiusDp = if (isHardware) d.radius(3.dp) else SolControlSpec.SwitchThumbSize / 2f
    val borderWidthDp = if (isHardware) 1.dp else 0.75.dp
    val eyes = yarnStamp(
        if (checked) R.drawable.sol_yarn_awake else R.drawable.sol_yarn_sleep,
        if (checked) solid.container else g.inkMuted,
    )
    val thumbEdgeColor = if (!checked && !g.dark) Color.Black.copy(alpha = 0.10f) else Color.Transparent

    Canvas(
        modifier = modifier
            .size(width = SolControlSpec.SwitchWidth, height = SolControlSpec.SwitchHeight)
            .alpha(if (enabled) 1f else 0.44f),
    ) {
        val trackCorner = CornerRadius(trackRadiusDp.toPx(), trackRadiusDp.toPx())
        drawRoundRect(
            color = trackBgState.value,
            size = size,
            cornerRadius = trackCorner,
        )
        val borderColor = trackBorderState.value
        if (borderColor.alpha > 0f) {
            val bw = borderWidthDp.toPx()
            val half = bw / 2f
            drawRoundRect(
                color = borderColor,
                topLeft = Offset(half, half),
                size = Size((size.width - bw).coerceAtLeast(0f), (size.height - bw).coerceAtLeast(0f)),
                cornerRadius = CornerRadius((trackRadiusDp.toPx() - half).coerceAtLeast(0f)),
                style = Stroke(width = bw),
            )
        }
        val insetPx = SolControlSpec.SwitchInset.toPx()
        val thumbH = SolControlSpec.SwitchThumbSize.toPx()
        val thumbW = thumbWDpState.value.dp.toPx()
        val maxTravel = (size.width - insetPx * 2f - thumbW).coerceAtLeast(0f)
        val travelFraction = checkedFractionState.value.coerceIn(0f, 1f)
        val thumbX = insetPx + maxTravel * if (layoutDirection == LayoutDirection.Rtl) 1f - travelFraction else travelFraction
        val thumbY = (size.height - thumbH) / 2f
        val thumbCorner = CornerRadius(thumbRadiusDp.toPx(), thumbRadiusDp.toPx())
        drawRoundRect(
            color = thumbColorState.value,
            topLeft = Offset(thumbX, thumbY),
            size = Size(thumbW, thumbH),
            cornerRadius = thumbCorner,
        )
        eyes?.draw(this, Offset(thumbX + thumbW / 2f, thumbY + thumbH / 2f), thumbH * 0.8f)
        if (thumbEdgeColor.alpha > 0f) {
            val eb = 0.5.dp.toPx()
            drawRoundRect(
                color = thumbEdgeColor,
                topLeft = Offset(thumbX + eb / 2f, thumbY + eb / 2f),
                size = Size((thumbW - eb).coerceAtLeast(0f), (thumbH - eb).coerceAtLeast(0f)),
                cornerRadius = thumbCorner,
                style = Stroke(width = eb),
            )
        }
    }
}

/** 主题感知轻量开关（对标 Base UI `Switch` / shadcn `Switch`）：单一精修内核 + 触觉反馈与减弱动效降级。 */
@Composable
fun SolSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val d = D
    val haptics = rememberGaliaisHaptics()
    val trackShape = if (d.cardStyle == "hardware_tactile") d.shape(5.dp) else CircleShape
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = SolControlSpec.SwitchWidth, minHeight = SolControlSpec.SwitchTouchHeight)
            .clip(trackShape)
            .semantics { if (!enabled) disabled() }
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = interaction,
                indication = null,
                onValueChange = { next ->
                    if (enabled) {
                        haptics.segmentTick()
                        onCheckedChange(next)
                    }
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SolSwitchVisual(checked = checked, enabled = enabled, pressed = pressed, tone = tone)
    }
}

/** 全站唯一复选框视觉内核（18dp 精细框 + `D.microShape` + 弹簧对勾），由 [SolCheckbox] 与 `GaliaisCheckbox` 共用。 */
@Composable
fun SolCheckboxVisual(
    checked: Boolean,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = if (checked) solid.container else solid.container.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "solCheckBg",
    )
    val borderState = animateColorAsState(
        targetValue = if (checked) solid.container.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.84f else 0.74f),
        animationSpec = tween(dur),
        label = "solCheckBorder",
    )
    val markScaleState = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.82f, stiffness = 860f),
        label = "solCheckMark",
    )
    Box(
        modifier = modifier
            .size(SolControlSpec.ChoiceVisualSize)
            .alpha(if (enabled) 1f else 0.44f)
            .solAnimatedSurface(shape = d.microShape, backgroundColor = bgState, borderColor = borderState, borderWidth = 1.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(
            imageVector = GaliaisIcons.Check,
            contentDescription = null,
            tint = solid.content,
            modifier = Modifier
                .size(SolControlSpec.CheckboxIconSize)
                .graphicsLayer {
                    val s = markScaleState.value
                    scaleX = s
                    scaleY = s
                    alpha = s.coerceIn(0f, 1f)
                },
        )
    }
}

/** 语义复选框（对标 Base UI `Checkbox`）：单一精修内核 + 单行标签与辅助说明，整行触控无障碍。 */
@Composable
fun SolCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    description: String? = null,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val d = D
    val haptics = rememberGaliaisHaptics()
    val interaction = remember { MutableInteractionSource() }

    val standalone = label.isNullOrBlank()
    val area = modifier
        .defaultMinSize(minWidth = SolControlSpec.ChoiceTouchSize, minHeight = SolControlSpec.ChoiceTouchSize)
        .solPressScale(interaction, enabled = enabled, pressedScale = if (standalone) 0.90f else 0.97f)
        .clip(d.controlShape)
        .semantics { if (!enabled) disabled() }
        .toggleable(
            value = checked, enabled = enabled, role = Role.Checkbox,
            interactionSource = interaction, indication = null,
            onValueChange = { next ->
                if (enabled) {
                    haptics.clockTick()
                    onCheckedChange(next)
                }
            },
        )
    if (standalone) {
        Box(area, contentAlignment = Alignment.Center) {
            SolCheckboxVisual(checked = checked, enabled = enabled, tone = tone)
        }
    } else {
        Row(
            modifier = area.padding(vertical = 4.dp, horizontal = 2.dp).solNaturalRowWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
        ) {
            SolCheckboxVisual(checked = checked, enabled = enabled, tone = tone)
            SolLabelBlock(
                label.orEmpty(), Modifier.weight(1f, fill = false), description,
                titleRole = SolTextRole.Body, subtitleRole = SolTextRole.Caption,
                titleWeight = FontWeight.Medium, subtitleLines = 1, gap = 1.dp, enabled = enabled,
            )
        }
    }
}

/** 全站唯一单选框视觉内核（单 Canvas 零重组绘制：18dp 圆环 + 7dp 反白中心点），由 [SolRadio] 与 `GaliaisRadio` 共用。 */
@Composable
fun SolRadioVisual(
    selected: Boolean,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
    modifier: Modifier = Modifier,
) {
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val solid = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val fillState = animateColorAsState(
        targetValue = if (selected) solid.container else solid.container.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "solRadioFill",
    )
    val borderState = animateColorAsState(
        targetValue = if (selected) solid.container.copy(alpha = 0f) else g.borderStrong.copy(alpha = if (g.dark) 0.84f else 0.74f),
        animationSpec = tween(dur),
        label = "solRadioBorder",
    )
    val paw = yarnStamp(R.drawable.sol_yarn_paw, solid.content)
    val dotScaleState = animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.82f, stiffness = 860f),
        label = "solRadioDot",
    )
    Canvas(
        modifier = modifier
            .size(SolControlSpec.ChoiceVisualSize)
            .alpha(if (enabled) 1f else 0.44f),
    ) {
        val radius = size.minDimension / 2f
        val fill = fillState.value
        if (fill.alpha > 0f) {
            drawCircle(color = fill, radius = radius)
        }
        val border = borderState.value
        if (border.alpha > 0f) {
            val bw = 1.5.dp.toPx()
            drawCircle(
                color = border,
                radius = (radius - bw / 2f).coerceAtLeast(0f),
                style = Stroke(width = bw),
            )
        }
        val dotScale = dotScaleState.value
        if (dotScale > 0.02f && paw != null) {
            paw.draw(this, center, radius * 1.35f * dotScale)
        } else if (dotScale > 0.02f) {
            drawCircle(
                color = solid.content,
                radius = (SolControlSpec.RadioInnerDotSize.toPx() / 2f) * dotScale,
            )
        }
    }
}

/** 语义单选框（对标 Base UI `RadioGroup` 项）：单一精修内核 + 触觉刻度 + 整行触控。 */
@Composable
fun SolRadio(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    tone: SolTone = SolTone.Accent,
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val interaction = remember { MutableInteractionSource() }

    val standalone = label.isNullOrBlank()
    val area = modifier
        .defaultMinSize(minWidth = SolControlSpec.ChoiceTouchSize, minHeight = SolControlSpec.ChoiceTouchSize)
        .solPressScale(interaction, enabled = enabled, pressedScale = if (standalone) 0.90f else 0.97f)
        .clip(d.controlShape)
        .semantics {
            this.selected = selected
            if (!enabled) disabled()
        }
        .selectable(
            selected = selected, enabled = enabled, role = Role.RadioButton,
            interactionSource = interaction, indication = null,
            onClick = {
                if (enabled) {
                    haptics.segmentTick()
                    onClick()
                }
            },
        )
    if (standalone) {
        Box(area, contentAlignment = Alignment.Center) {
            SolRadioVisual(selected = selected, enabled = enabled, tone = tone)
        }
    } else {
        Row(
            modifier = area.padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
        ) {
            SolRadioVisual(selected = selected, enabled = enabled, tone = tone)
            SolText(
                label.orEmpty(), SolTextRole.Body, maxLines = 1,
                color = if (enabled) g.ink else g.inkSubtle,
                weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
    }
}

@Immutable
data class SolSegmentItem<T>(
    val value: T,
    val label: String,
    val icon: ImageVector? = null,
    val badge: String? = null,
)

/** 抗挤压分段控制器（对标 Base UI `ToggleGroup` + shadcn `Tabs`）：等宽态与滚动态统一采用零子组合 `drawBehind` 滑动指示器与文本色彩同步过渡。 */
@Composable
fun <T> SolSegmentedControl(
    items: List<SolSegmentItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    if (items.isEmpty()) return
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val outerShape = d.segmentedShape
    val innerShape = d.segmentedInnerShape
    val innerRadius = d.segmentedInnerRadius
    val segTokens = resolveSolSegmentedTokens(g, d)
    val activeBg = segTokens.activeBg
    val activeBorder = segTokens.activeBorder
    val gap = SolControlSpec.SegmentedItemGap

    if (!scrollable) {
        val selectedIndex = items.indexOfFirst { it.value == selected }
        val animatedIndexState = rememberTabIndicator(selectedIndex, items.size, reducedMotion)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .selectableGroup()
                .clip(outerShape)
                .background(segTokens.trackBg)
                .border(d.hairline, segTokens.trackBorder, outerShape)
                .padding(SolControlSpec.SegmentedTrackPadding)
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeSlidingIndicatorBoundsPx(
                            containerWidthPx = size.width,
                            slotCount = items.size,
                            gapPx = gap.toPx(),
                            animatedIndex = animatedIndexState.value,
                        )
                        drawSolTabPillIndicator(leftPx, slotW, innerRadius, activeBg, activeBorder, d.hairline)
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            items.forEach { item ->
                val isSelected = item.value == selected
                val fgState = animateColorAsState(if (isSelected) segTokens.activeFg else segTokens.inactiveFg, tween(dur), label = "solSegFg")
                val badgeFgState = animateColorAsState(if (isSelected) g.accent else g.inkSubtle, tween(dur), label = "solSegBadge")
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                        .clip(innerShape)
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                if (!isSelected) {
                                    haptics.segmentTick()
                                    onSelect(item.value)
                                }
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                ) {
                    if (item.icon != null) {
                        SolIcon(item.icon, contentDescription = null, tint = fgState.value, modifier = Modifier.size(14.dp))
                    }
                    SolAnimatedSingleLineText(
                        text = item.label,
                        colorState = fgState,
                        style = SolTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!item.badge.isNullOrBlank()) {
                        SolAnimatedSingleLineText(
                            text = item.badge,
                            colorState = badgeFgState,
                            style = SolTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
            }
        }
        return
    }

    val scrollSelectedIndex = items.indexOfFirst { it.value == selected }
    val scrollAnimatedIndex = rememberTabIndicator(scrollSelectedIndex, items.size, reducedMotion)
    val scrollGeom = remember { SolVariableTabGeometry() }
    val scrollState = rememberTabScroll(scrollGeom, reducedMotion)
    val viewportWidthRef = remember { IntArray(1) }
    val viewportMeasurePolicy = remember {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                viewportWidthRef[0] = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val child = measurables.firstOrNull()?.measure(constraints)
                val w = (child?.width ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
                val h = (child?.height ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
                return layout(w, h) { child?.placeRelative(0, 0) }
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) =
                measurables.firstOrNull()?.minIntrinsicWidth(height) ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) =
                measurables.firstOrNull()?.maxIntrinsicWidth(height) ?: 0
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) =
                measurables.firstOrNull()?.minIntrinsicHeight(width) ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) =
                measurables.firstOrNull()?.maxIntrinsicHeight(width) ?: 0
        }
    }
    val stripMeasurePolicy = remember(scrollSelectedIndex, gap) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val gapPx = gap.roundToPx()
                val loose = constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
                val count = measurables.size
                val minWidths = IntArray(count) { measurables[it].maxIntrinsicWidth(Constraints.Infinity) }
                val plannedWidths = planScrollableTabWidths(
                    minWidthsPx = minWidths,
                    viewportWidthPx = viewportWidthRef[0].coerceAtLeast(constraints.minWidth),
                    gapPx = gapPx,
                    minSidePadPx = 6.dp.roundToPx(),
                    extraPreferredPerTabPx = 8.dp.roundToPx(),
                    minPeekTextPx = 18.dp.roundToPx(),
                    fillViewport = false,
                    maxFlushExpandPerTabPx = 12.dp.roundToPx(),
                    fillTargetWidthPx = constraints.minWidth,
                )
                val placeables = measurables.mapIndexed { idx, m ->
                    val w = plannedWidths[idx]
                    m.measure(loose.copy(minWidth = w, maxWidth = w))
                }
                val rowH = placeables.maxOfOrNull { it.height } ?: 0
                val totalW = scrollGeom.record(placeables, gapPx, scrollSelectedIndex).coerceAtLeast(constraints.minWidth)
                return layout(totalW, rowH) {
                    for (i in 0 until count) {
                        val p = placeables[i]
                        p.placeRelative(scrollGeom.lefts[i].roundToInt(), (rowH - p.height) / 2)
                    }
                }
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                if (count == 0) return 0
                val totalGap = if (count > 1) gap.roundToPx() * (count - 1) else 0
                return measurables.sumOf { it.minIntrinsicWidth(height) } + totalGap
            }
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                if (count == 0) return 0
                val prefExtraPx = 8.dp.roundToPx()
                val totalGap = if (count > 1) gap.roundToPx() * (count - 1) else 0
                return measurables.sumOf { it.maxIntrinsicWidth(height) + prefExtraPx } + totalGap
            }
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.minIntrinsicHeight(Constraints.Infinity) } ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.maxIntrinsicHeight(Constraints.Infinity) } ?: 0
        }
    }

    Layout(
        modifier = modifier
            .clip(outerShape)
            .background(segTokens.trackBg)
            .border(d.hairline, segTokens.trackBorder, outerShape)
            .padding(SolControlSpec.SegmentedTrackPadding)
            .clip(innerShape)
            .solScrollableTabEdgeFade(scrollState = scrollState, trackBg = segTokens.trackBg),
        measurePolicy = viewportMeasurePolicy,
        content = {
            Layout(
                modifier = Modifier
                    .horizontalScroll(scrollState)
                    .selectableGroup()
                    .drawBehind {
                        if (scrollSelectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                            val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                                itemLeftsPx = scrollGeom.lefts,
                                itemWidthsPx = scrollGeom.widths,
                                animatedIndex = scrollAnimatedIndex.value,
                            )
                            drawSolTabPillIndicator(leftPx, slotW, innerRadius, activeBg, activeBorder, d.hairline)
                        }
                    },
                measurePolicy = stripMeasurePolicy,
                content = {
                    items.forEach { item ->
                        val isSelected = item.value == selected
                        val fgState = animateColorAsState(if (isSelected) segTokens.activeFg else segTokens.inactiveFg, tween(dur), label = "solSegScrollFg")
                        val badgeFgState = animateColorAsState(if (isSelected) g.accent else g.inkSubtle, tween(dur), label = "solSegScrollBadge")
                        Row(
                            modifier = Modifier
                                .defaultMinSize(minHeight = SolControlSpec.SegmentedItemHeight)
                                .clip(innerShape)
                                .selectable(
                                    selected = isSelected,
                                    role = Role.Tab,
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {
                                        if (!isSelected) {
                                            haptics.segmentTick()
                                            onSelect(item.value)
                                        }
                                    },
                                )
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                        ) {
                            if (item.icon != null) {
                                SolIcon(item.icon, contentDescription = null, tint = fgState.value, modifier = Modifier.size(14.dp))
                            }
                            SolAnimatedSingleLineText(
                                text = item.label,
                                colorState = fgState,
                                style = SolTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            if (!item.badge.isNullOrBlank()) {
                                SolAnimatedSingleLineText(
                                    text = item.badge,
                                    colorState = badgeFgState,
                                    style = SolTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    tabularNumbers = true,
                                )
                            }
                        }
                    }
                },
            )
        },
    )
}

/** 滚动标签仅在选中项被遮挡时移动。 */
@Composable
fun <T> SolTabs(
    items: List<SolSegmentItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    minTabWidth: Dp = Dp.Unspecified,
) {
    if (items.isEmpty()) return
    val g = G
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val selectedIndex = items.indexOfFirst { it.value == selected }
    val animatedIndex = rememberTabIndicator(selectedIndex, items.size, reducedMotion)
    val tabGeom = remember { SolVariableTabGeometry() }
    val scrollState = rememberTabScroll(tabGeom, reducedMotion)
    val gap = SolSpacing.Xxs
    val explicitMinWidth = minTabWidth != Dp.Unspecified
    val resolvedFloor = (if (explicitMinWidth) minTabWidth else SolControlSpec.TabMinWidth).coerceAtLeast(SolControlSpec.TabMinWidth)
    val tabMinSidePad = if (explicitMinWidth) SolLayoutSpec.RowGap else 6.dp
    val tabsMeasurePolicy = remember(selectedIndex, explicitMinWidth, resolvedFloor, tabMinSidePad, gap) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val gapPx = gap.roundToPx()
                val loose = constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
                val count = measurables.size
                val minWidths = IntArray(count) { measurables[it].maxIntrinsicWidth(Constraints.Infinity) }
                val plannedWidths = planScrollableTabWidths(
                    minWidthsPx = minWidths,
                    viewportWidthPx = constraints.minWidth,
                    gapPx = gapPx,
                    minSidePadPx = tabMinSidePad.roundToPx(),
                    extraPreferredPerTabPx = if (explicitMinWidth) 0 else ((SolLayoutSpec.RowGap - tabMinSidePad) * 2).roundToPx(),
                    minPeekTextPx = 18.dp.roundToPx(),
                    fillViewport = false,
                    maxFlushExpandPerTabPx = if (explicitMinWidth) 0 else 12.dp.roundToPx(),
                    floorWidthPx = resolvedFloor.roundToPx(),
                )
                val placeables = measurables.mapIndexed { idx, m ->
                    val w = plannedWidths[idx]
                    m.measure(loose.copy(minWidth = w, maxWidth = w))
                }
                val rowH = placeables.maxOfOrNull { it.height } ?: 0
                val totalW = tabGeom.record(placeables, gapPx, selectedIndex).coerceAtLeast(constraints.minWidth)
                return layout(totalW, rowH) {
                    for (i in 0 until count) {
                        val p = placeables[i]
                        p.placeRelative(tabGeom.lefts[i].roundToInt(), (rowH - p.height) / 2)
                    }
                }
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                if (count == 0) return 0
                val floorPx = resolvedFloor.roundToPx()
                val totalGap = if (count > 1) gap.roundToPx() * (count - 1) else 0
                return measurables.sumOf { maxOf(floorPx, it.minIntrinsicWidth(height)) } + totalGap
            }
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
                val count = measurables.size
                if (count == 0) return 0
                val floorPx = resolvedFloor.roundToPx()
                val prefExtraPx = if (explicitMinWidth) 0 else ((SolLayoutSpec.RowGap - tabMinSidePad) * 2).roundToPx()
                val totalGap = if (count > 1) gap.roundToPx() * (count - 1) else 0
                return measurables.sumOf { maxOf(floorPx, it.maxIntrinsicWidth(height) + prefExtraPx) } + totalGap
            }
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.minIntrinsicHeight(Constraints.Infinity) } ?: 0
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                measurables.maxOfOrNull { it.maxIntrinsicHeight(Constraints.Infinity) } ?: 0
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .selectableGroup()
                .drawBehind {
                    if (selectedIndex >= 0 && size.width > 0f && size.height > 0f) {
                        val (leftPx, slotW) = computeVariableSlidingIndicatorBoundsPx(
                            itemLeftsPx = tabGeom.lefts,
                            itemWidthsPx = tabGeom.widths,
                            animatedIndex = animatedIndex.value,
                        )
                        if (slotW > 0f) {
                            val barH = 2.dp.toPx()
                            val barW = (slotW - 16.dp.toPx()).coerceIn(20.dp.toPx().coerceAtMost(slotW), slotW)
                            val barX = tabSlotLeft(leftPx, slotW, size.width, layoutDirection) + (slotW - barW) / 2f
                            drawRoundRect(
                                color = g.accent,
                                topLeft = Offset(barX, size.height - barH),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barH / 2f, barH / 2f),
                            )
                        }
                    }
                },
            measurePolicy = tabsMeasurePolicy,
            content = {
                items.forEach { item ->
                    val isSelected = item.value == selected
                    val fgState = animateColorAsState(if (isSelected) g.ink else g.inkMuted, tween(dur), label = "solTabFg")
                    Row(
                        modifier = Modifier
                            .selectable(
                                selected = isSelected,
                                role = Role.Tab,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {
                                    if (!isSelected) {
                                        haptics.segmentTick()
                                        onSelect(item.value)
                                    }
                                },
                            )
                            .defaultMinSize(minHeight = SolControlSpec.TabMinHeight)
                            .padding(horizontal = tabMinSidePad, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                    ) {
                        if (item.icon != null) {
                            val iconTintState = animateColorAsState(if (isSelected) g.accent else g.inkMuted, tween(dur), label = "solTabIcon")
                            SolIcon(item.icon, contentDescription = null, tint = iconTintState.value, modifier = Modifier.size(14.dp))
                        }
                        SolAnimatedSingleLineText(
                            text = item.label,
                            colorState = fgState,
                            style = SolTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        if (!item.badge.isNullOrBlank()) {
                            SolBadge(
                                text = item.badge,
                                tone = if (isSelected) SolTone.Accent else SolTone.Neutral,
                                tabularNumbers = true,
                            )
                        }
                    }
                }
            },
        )
        Hairline()
    }
}

@Immutable
data class SolStepItem(
    val id: String,
    val title: String,
    val subtitle: String = "",
)

/** 多步进度指示器（对标 Cilo `Stepper` + beUI `Adaptive Stepper`）：自动处理完成/当前/失败/待办状态。 */
@Composable
fun SolStepper(
    steps: List<SolStepItem>,
    activeIndex: Int,
    modifier: Modifier = Modifier,
    failed: Boolean = false,
    onStepClick: ((Int, SolStepItem) -> Unit)? = null,
) {
    if (steps.isEmpty()) return
    val g = G
    val d = D
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        steps.forEachIndexed { idx, step ->
            val status = resolveSolStepStatus(idx, activeIndex, failed)
            val tone = solStatusTone(status)
            val colors = rememberSolToneColors(tone = tone, variant = if (status == SolStatusKind.Pending) SolButtonVariant.Outline else SolButtonVariant.Tonal)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(d.shape(10.dp))
                    .semantics(mergeDescendants = true) { stateDescription = status.accessibleLabel }
                    .let { if (onStepClick != null) it.clickable(role = Role.Button) { onStepClick(idx, step) } else it }
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.container)
                        .let { m -> colors.border?.let { m.border(d.hairline, it, CircleShape) } ?: m },
                    contentAlignment = Alignment.Center,
                ) {
                    if (status == SolStatusKind.Completed) {
                        SolIcon(GaliaisIcons.Check, contentDescription = null, tint = colors.content, modifier = Modifier.size(12.dp))
                    } else if (status == SolStatusKind.Failed) {
                        SolIcon(GaliaisIcons.Close, contentDescription = null, tint = colors.content, modifier = Modifier.size(12.dp))
                    } else {
                        SolSingleLineText(
                            text = "${idx + 1}",
                            color = colors.content,
                            style = SolTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            tabularNumbers = true,
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    SolSingleLineText(
                        text = step.title,
                        color = if (status == SolStatusKind.Pending) g.inkMuted else g.ink,
                        style = SolTheme.typography.labelMedium,
                        fontWeight = if (idx == activeIndex) FontWeight.SemiBold else FontWeight.Medium,
                    )
                    if (step.subtitle.isNotBlank()) {
                        SolSingleLineText(
                            text = step.subtitle,
                            color = g.inkSubtle,
                            style = SolTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/** 横向可滚路径面包屑（对标 shadcn `Breadcrumb` + beUI `Animated Breadcrumb`），自动折叠超长层级。 */
@Composable
fun SolBreadcrumb(
    segments: List<String>,
    onSelect: (index: Int, segment: String) -> Unit,
    modifier: Modifier = Modifier,
    maxVisible: Int = 5,
) {
    val entries = remember(segments, maxVisible) { resolveSolBreadcrumbEntries(segments, maxVisible) }
    if (entries.isEmpty()) return
    val g = G
    val d = D
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        entries.forEachIndexed { idx, entry ->
            val isLast = idx == entries.lastIndex
            val clickable = !isLast && !entry.isEllipsis
            Box(
                modifier = Modifier
                    .clip(d.shape(6.dp))
                    .let { if (clickable) it.clickable(role = Role.Button) { onSelect(entry.originalIndex, entry.label) } else it }
                    .padding(horizontal = 5.dp, vertical = 3.dp),
            ) {
                SolSingleLineText(
                    text = entry.label,
                    color = if (isLast) g.ink else g.inkMuted,
                    style = SolTheme.typography.labelSmall,
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
            if (!isLast) {
                SolIcon(
                    imageVector = GaliaisIcons.ChevronRight,
                    contentDescription = null,
                    tint = g.inkSubtle,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
    }
}

@Immutable
data class SolMenuAction(
    val id: String,
    val label: String,
    val icon: ImageVector? = null,
    val shortcut: String? = null,
    val tone: SolTone = SolTone.Neutral,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val dividerBefore: Boolean = false,
    val onClick: () -> Unit,
)

/** 结构化语义弹出菜单（基于 [SolPopover]，对标 Base UI `Menu` / shadcn `DropdownMenu`）。 */
@Composable
fun SolMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    items: List<SolMenuAction>,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopEnd,
    offset: IntOffset = IntOffset(0, 0),
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    SolPopover(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        alignment = alignment,
        offset = offset,
    ) {
        val actions = items.map { it.enabled }
        val targets = remember(items.map { it.id }) { List(items.size) { FocusRequester() } }
        val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
        androidx.compose.runtime.LaunchedEffect(targets, actions, keyboard) {
            if (keyboard) targets.getOrNull(solMoveIndex(-1, 1, actions))?.requestFocus()
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(SolControlSpec.MenuContainerPadding),
            verticalArrangement = Arrangement.spacedBy(SolControlSpec.MenuItemGap),
        ) {
            items.forEachIndexed { index, item ->
                if (item.dividerBefore) {
                    Hairline(Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
                }
                val fg = when {
                    !item.enabled -> g.inkSubtle
                    item.tone == SolTone.Danger -> g.danger
                    item.tone == SolTone.Accent -> g.accent
                    else -> g.ink
                }
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val pressedBg = if (item.tone == SolTone.Danger) g.dangerTint.copy(alpha = 0.65f) else g.surfaceSubtle.copy(alpha = 0.84f)
                val rowBgState = animateColorAsState(
                    targetValue = if (item.enabled && pressed) pressedBg else g.surfaceSubtle.copy(alpha = 0f),
                    animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, LocalReducedMotion.current)),
                    label = "solMenuRowBg",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = SolControlSpec.MenuRowMinHeight)
                        .alpha(if (item.enabled) 1f else 0.52f)
                        .focusRequester(targets[index])
                        .onPreviewKeyEvent { event ->
                            val next = when (event.key) {
                                Key.DirectionDown -> solMoveIndex(index, 1, actions)
                                Key.DirectionUp -> solMoveIndex(index, -1, actions)
                                Key.MoveHome -> solMoveIndex(-1, 1, actions)
                                Key.MoveEnd -> solMoveIndex(-1, -1, actions)
                                else -> return@onPreviewKeyEvent false
                            }
                            if (event.type == KeyEventType.KeyDown) targets.getOrNull(next)?.requestFocus()
                            true
                        }
                        .solFocusIndicator(interaction, d.menuRowShape, fg, item.enabled)
                        .semantics { if (item.checked) selected = true }
                        .solAnimatedSurface(shape = d.menuRowShape, backgroundColor = rowBgState)
                        .clickable(
                            enabled = item.enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                        ) {
                            if (item.tone == SolTone.Danger) haptics.reject() else haptics.clockTick()
                            onDismissRequest()
                            item.onClick()
                        }
                        .padding(horizontal = SolControlSpec.MenuRowHorizontalPadding, vertical = SolControlSpec.MenuRowVerticalPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    if (item.icon != null) {
                        Box(Modifier.size(SolControlSpec.MenuIconSlotSize), contentAlignment = Alignment.Center) {
                            SolIcon(item.icon, contentDescription = null, tint = if (item.tone == SolTone.Neutral && !item.checked) g.inkMuted else fg, modifier = Modifier.size(SolControlSpec.MenuIconSize))
                        }
                    }
                    SolSingleLineText(
                        text = item.label,
                        color = fg,
                        style = SolTheme.typography.bodyMedium,
                        fontWeight = if (item.checked) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    if (!item.shortcut.isNullOrBlank()) {
                        SolKbd(keys = item.shortcut)
                    }
                    if (item.checked) {
                        SolIcon(GaliaisIcons.Check, contentDescription = null, tint = g.accent, modifier = Modifier.size(15.dp))
                    }
                }
            }
        }
    }
}
