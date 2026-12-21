package com.galiais.agent.ui.ds

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.GaliaisMotion
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun slideTabIndicator(from: Float, target: Int, reduced: Boolean): Boolean =
    !reduced && target >= 0 && from >= 0f && from != target.toFloat()

/** Keep the indicator moving across a jump. Only the target receives selected semantics. */
@Composable
internal fun rememberTabIndicator(index: Int, count: Int, reduced: Boolean): State<Float> {
    val position = remember(count, reduced) { Animatable(index.toFloat()) }
    val slide = remember(position, index) { slideTabIndicator(position.value, index, reduced) }
    LaunchedEffect(position, index) {
        if (slide) {
            val duration = if (abs(index - position.value) > 1f) SolMotionTokens.TAB_CONTENT_MS else SolMotionTokens.MICRO_MS
            position.animateTo(index.toFloat(), tween(duration, easing = GaliaisMotion.NavEasing))
        } else {
            position.snapTo(index.toFloat())
        }
    }
    return if (slide) position.asState() else rememberUpdatedState(index.toFloat())
}

internal fun tabSlotLeft(start: Float, width: Float, container: Float, direction: LayoutDirection): Float =
    if (direction == LayoutDirection.Rtl) container - start - width else start

internal fun DrawScope.drawSolTabPillIndicator(
    leftPx: Float,
    slotW: Float,
    innerRadius: Dp,
    activeBg: Color,
    activeBorder: Color,
    borderWidth: Dp,
) {
    if (slotW <= 0f || size.width <= 0f || size.height <= 0f) return
    val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
    val cr = CornerRadius(rPx, rPx)
    val tl = Offset(tabSlotLeft(leftPx, slotW, size.width, layoutDirection), 0f)
    drawRoundRect(color = activeBg, topLeft = tl, size = Size(slotW, size.height), cornerRadius = cr)
    if (activeBorder.alpha > 0f) {
        val strokeW = borderWidth.toPx()
        val half = strokeW / 2f
        val insetR = (rPx - half).coerceAtLeast(0f)
        drawRoundRect(
            color = activeBorder,
            topLeft = Offset(tl.x + half, tl.y + half),
            size = Size((slotW - strokeW).coerceAtLeast(0f), (size.height - strokeW).coerceAtLeast(0f)),
            cornerRadius = CornerRadius(insetR, insetR),
            style = Stroke(width = strokeW),
        )
    }
}

internal class SolVariableTabGeometry {
    var lefts = FloatArray(0)
    var widths = FloatArray(0)
    var selectedBounds by mutableStateOf(IntRange.EMPTY)
        private set

    fun updateSelection(index: Int) {
        selectedBounds = if (index in lefts.indices && index in widths.indices) {
            val start = lefts[index].roundToInt()
            start until start + widths[index].roundToInt()
        } else IntRange.EMPTY
    }

    fun record(placeables: List<Placeable>, gapPx: Int, selectedIndex: Int? = null): Int {
        val count = placeables.size
        val ls = if (lefts.size == count) lefts else FloatArray(count).also { lefts = it }
        val ws = if (widths.size == count) widths else FloatArray(count).also { widths = it }
        var x = 0
        for (i in 0 until count) {
            ls[i] = x.toFloat()
            ws[i] = placeables[i].width.toFloat()
            x += placeables[i].width
            if (i < count - 1) x += gapPx
        }
        if (selectedIndex != null) updateSelection(selectedIndex)
        return x
    }
}

/** All dimensions are measured from logical start, as in horizontalScroll and placeRelative. */
internal fun tabRevealOffset(bounds: IntRange, offset: Int, viewport: Int, max: Int): Int {
    if (bounds.isEmpty() || viewport <= 0 || max <= 0 || max == Int.MAX_VALUE) return offset
    val start = bounds.first
    val end = bounds.last + 1
    return when {
        end - start > viewport -> offset.coerceIn(start, end - viewport)
        start < offset -> start
        end > offset + viewport -> end - viewport
        else -> offset
    }.coerceIn(0, max)
}

@Composable
internal fun rememberTabScroll(geometry: SolVariableTabGeometry, reduced: Boolean): ScrollState {
    val scroll = rememberScrollState()
    val bounds = geometry.selectedBounds
    LaunchedEffect(bounds, scroll.viewportSize, scroll.maxValue, reduced) {
        val target = tabRevealOffset(bounds, scroll.value, scroll.viewportSize, scroll.maxValue)
        if (target != scroll.value) {
            if (reduced || abs(target - scroll.value) > scroll.viewportSize) scroll.scrollTo(target)
            else scroll.animateScrollTo(target, tween(SolMotionTokens.MICRO_MS, easing = GaliaisMotion.NavEasing))
        }
    }
    return scroll
}

/**
 * 规划水平可变宽标签槽位，消除近乎贴边溢出与末端空段/残字死区：
 * - 全部标签在最小舒适内距下即可放入视口时直接填满或贴合视口，不产生多余滚动与尾部空段；
 * - 确实需要横向滚动时，统一微调每项内距使首个溢出项要么清晰露出可读文字（>= [minPeekTextPx]），
 *   要么让末个完整项齐平贴边，避免“选中项后空出一截加半笔残字”的视觉瑕疵。
 */
internal fun planScrollableTabWidths(
    minWidthsPx: IntArray,
    viewportWidthPx: Int,
    gapPx: Int,
    minSidePadPx: Int,
    extraPreferredPerTabPx: Int,
    minPeekTextPx: Int,
    fillViewport: Boolean = true,
    maxFlushExpandPerTabPx: Int = 0,
    fillTargetWidthPx: Int = 0,
    floorWidthPx: Int = 0,
): IntArray {
    val count = minWidthsPx.size
    if (count == 0) return IntArray(0)
    val safeGap = gapPx.coerceAtLeast(0)
    val safeMinSide = minSidePadPx.coerceAtLeast(0)
    val prefExtra = extraPreferredPerTabPx.coerceAtLeast(0)
    val safePeek = minPeekTextPx.coerceAtLeast(0)
    val maxFlush = maxFlushExpandPerTabPx.coerceAtLeast(0)
    val floor = floorWidthPx.coerceAtLeast(0)
    val rawMins = IntArray(count) { minWidthsPx[it].coerceAtLeast(0) }
    val mins = IntArray(count) { maxOf(floor, rawMins[it]) }
    fun widthAt(idx: Int, extra: Int): Int = maxOf(floor, rawMins[idx] + extra)
    if (viewportWidthPx <= 0) {
        return IntArray(count) { widthAt(it, prefExtra) }
    }
    val totalGap = if (count > 1) safeGap * (count - 1) else 0
    var minSum = totalGap
    var prefSum = totalGap.toLong()
    for (i in 0 until count) {
        minSum += mins[i]
        prefSum += widthAt(i, prefExtra).toLong()
    }
    val targetFill = if (fillViewport) viewportWidthPx else fillTargetWidthPx.coerceIn(0, viewportWidthPx)
    if (minSum <= viewportWidthPx) {
        val desiredTotal = when {
            fillViewport -> viewportWidthPx
            prefSum > viewportWidthPx.toLong() -> viewportWidthPx
            targetFill > 0 && prefSum < targetFill.toLong() -> targetFill
            else -> return IntArray(count) { widthAt(it, prefExtra) }
        }
        if (desiredTotal.toLong() >= prefSum) {
            val baseWidths = IntArray(count) { widthAt(it, prefExtra) }
            val extra = desiredTotal - prefSum.toInt()
            val base = extra / count
            val rem = extra % count
            return IntArray(count) { idx -> baseWidths[idx] + base + if (idx < rem) 1 else 0 }
        }
        if (floor == 0) {
            val extra = desiredTotal - minSum
            val base = extra / count
            val rem = extra % count
            return IntArray(count) { idx -> mins[idx] + base + if (idx < rem) 1 else 0 }
        }
        var lo = 0
        var hi = prefExtra
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            var sumMid = totalGap.toLong()
            for (i in 0 until count) sumMid += widthAt(i, mid).toLong()
            if (sumMid <= desiredTotal.toLong()) lo = mid else hi = mid
        }
        var sumLo = totalGap
        val result = IntArray(count) { i -> widthAt(i, lo).also { sumLo += it } }
        var rem = desiredTotal - sumLo
        for (i in 0 until count) {
            if (rem <= 0) break
            if (rawMins[i] + lo >= floor) {
                result[i]++
                rem--
            }
        }
        return result
    }

    var prefOverflowIdx = -1
    var prefLastFitEnd = 0
    fun inspect(extra: Int): Int {
        // Returns Int.MAX_VALUE if acceptable (no dead-zone stub), otherwise visible text px of first overflowing tab.
        var x = 0
        for (i in 0 until count) {
            val w = widthAt(i, extra)
            val end = x + w
            if (end > viewportWidthPx) {
                if (extra == prefExtra) {
                    prefOverflowIdx = i
                    prefLastFitEnd = if (i > 0) x - safeGap else 0
                }
                if (i == 0) return Int.MAX_VALUE
                val trailing = viewportWidthPx - (x - safeGap)
                if (trailing <= 0) return Int.MAX_VALUE
                val textW = (rawMins[i] - 2 * safeMinSide).coerceAtLeast(0)
                val sidePad = (w - textW) / 2
                val reqPeek = minOf(safePeek, (textW * 0.7f).roundToInt().coerceAtLeast(1))
                val visText = viewportWidthPx - (x + sidePad)
                return if (visText >= reqPeek) Int.MAX_VALUE else visText
            }
            x = end + safeGap
        }
        return Int.MAX_VALUE
    }

    val prefScore = inspect(prefExtra)
    if (prefScore == Int.MAX_VALUE) {
        return IntArray(count) { widthAt(it, prefExtra) }
    }
    var bestExtra = prefExtra
    var bestVis = prefScore
    for (e in prefExtra - 1 downTo 0) {
        val score = inspect(e)
        if (score == Int.MAX_VALUE) {
            return IntArray(count) { widthAt(it, e) }
        }
        if (score > bestVis) {
            bestVis = score
            bestExtra = e
        }
    }
    if (prefOverflowIdx > 0 && maxFlush > 0) {
        val needed = viewportWidthPx - prefLastFitEnd
        if (needed in 1..(maxFlush * prefOverflowIdx)) {
            val add = needed / prefOverflowIdx
            val rem = needed - add * prefOverflowIdx
            if (rem <= safeGap) {
                return IntArray(count) { widthAt(it, prefExtra) + add }
            }
        }
    }
    return IntArray(count) { widthAt(it, bestExtra) }
}

/** 零离屏 FBO 的轨道端渐隐遮罩：在可滚动端平滑过渡至不透明轨道底色，杜绝裁切边残影。 */
internal fun Modifier.solScrollableTabEdgeFade(
    scrollState: ScrollState,
    trackBg: Color,
    fadeWidth: Dp = 14.dp,
): Modifier = drawWithCache {
    if (trackBg.alpha <= 0f) {
        return@drawWithCache onDrawWithContent { drawContent() }
    }
    val fadePx = fadeWidth.toPx().coerceAtMost(size.width * 0.16f)
    val transparentTrack = trackBg.copy(alpha = 0f)
    val midTrack = trackBg.copy(alpha = trackBg.alpha * 0.72f)
    val startBrush = if (fadePx > 1f) {
        Brush.horizontalGradient(
            0f to trackBg,
            0.45f to midTrack,
            1f to transparentTrack,
            startX = 0f,
            endX = fadePx,
        )
    } else null
    val endStartX = (size.width - fadePx).coerceAtLeast(0f)
    val endBrush = if (fadePx > 1f) {
        Brush.horizontalGradient(
            0f to transparentTrack,
            0.55f to midTrack,
            1f to trackBg,
            startX = endStartX,
            endX = size.width,
        )
    } else null
    onDrawWithContent {
        drawContent()
        val maxV = scrollState.maxValue
        if (maxV > 0 && maxV < Int.MAX_VALUE && fadePx > 1f) {
            val startDistance = if (layoutDirection == LayoutDirection.Rtl) maxV - scrollState.value else scrollState.value
            if (startDistance > 0 && startBrush != null) {
                val s = (startDistance.toFloat() / fadePx).coerceIn(0f, 1f)
                drawRect(
                    brush = startBrush,
                    topLeft = Offset.Zero,
                    size = Size(fadePx, size.height),
                    alpha = s,
                )
            }
            val remaining = maxV - startDistance
            if (remaining > 0 && endBrush != null) {
                val s = (remaining.toFloat() / fadePx).coerceIn(0f, 1f)
                drawRect(
                    brush = endBrush,
                    topLeft = Offset(endStartX, 0f),
                    size = Size(fadePx, size.height),
                    alpha = s,
                )
            }
        }
    }
}
