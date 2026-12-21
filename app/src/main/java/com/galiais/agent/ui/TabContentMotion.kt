package com.galiais.agent.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.galiais.agent.ui.ds.SolMotionTokens

internal fun tabDirection(from: Int, to: Int, layout: LayoutDirection): Int {
    val logical = if (to < from) -1 else 1
    return if (layout == LayoutDirection.Rtl) -logical else logical
}

internal fun <T : Any> tabPosition(tab: T, order: List<T>?): Int =
    order?.indexOf(tab)?.takeIf { it >= 0 } ?: when (tab) {
        is Int -> tab
        is Enum<*> -> tab.ordinal
        is Boolean -> if (tab) 1 else 0
        else -> 0
    }

// Opacity settles before the motion does so the last frames show only the incoming text.
internal fun tabOpacity(progress: Float): Float {
    val t = (progress / 0.76f).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun tabTravel(progress: Float): Float {
    val remaining = 1f - progress
    return 1f - remaining * remaining * remaining
}

internal data class TabFrame<T : Any>(val tab: T, val offset: Float, val alpha: Float)

/** Positions are fractions of a short travel distance, independent of the number of tabs skipped. */
internal class TabChange<T : Any>(
    val outgoing: T,
    private val direction: Int,
    private val exitStart: Float = 0f,
    private val enterStart: Float = direction.toFloat(),
    private val startOpacity: Float = 0f,
    val outgoingOnTop: Boolean = false,
    private val label: String = "tabContent",
    val trailing: TabFrame<T>? = null,
) {
    val progress = Animatable(0f, Float.VectorConverter, label = label)
    var finished by mutableStateOf(false)
    val incomingAlpha get() = startOpacity + (1f - startOpacity) * tabOpacity(progress.value)
    val trailingAlpha get() = (trailing?.alpha ?: 0f) * (1f - tabOpacity(progress.value))
    val outgoingAlpha get() = (1f - incomingAlpha - trailingAlpha).coerceAtLeast(0f)
    val incomingOffset get() = enterStart * (1f - tabTravel(progress.value))
    private fun leavingOffset(start: Float) = start + (-direction * 0.65f - start) * tabTravel(progress.value)
    val outgoingOffset get() = leavingOffset(exitStart)
    val trailingOffset get() = leavingOffset(trailing?.offset ?: 0f)

    fun redirect(current: T, next: T, sign: Int, keepInterrupted: Boolean = true): TabChange<T> {
        if (next == outgoing && trailing == null) {
            return TabChange(current, sign, incomingOffset, outgoingOffset, outgoingAlpha, !outgoingOnTop, label)
        }
        // When a third tab interrupts a blend, both old pages are still visible. Keep at
        // most two departures, even during a burst of selections. Never retain bitmaps.
        val visible = listOfNotNull(
            TabFrame(current, incomingOffset, incomingAlpha),
            TabFrame(outgoing, outgoingOffset, outgoingAlpha),
            trailing?.let { TabFrame(it.tab, trailingOffset, trailingAlpha) },
        )
        val returning = visible.firstOrNull { it.tab == next }
        val leaving = visible.filterNot { it.tab == next }.sortedByDescending { it.alpha }
        val main = leaving.first()
        return TabChange(
            main.tab, sign, exitStart = main.offset, enterStart = returning?.offset ?: sign.toFloat(),
            startOpacity = returning?.alpha ?: 0f, label = label,
            trailing = leaving.getOrNull(1)?.takeIf { keepInterrupted && it.alpha > 0f },
        )
    }
}

private class TabSelection<T : Any>(var tab: T, var index: Int) {
    var change: TabChange<T>? = null
    var previewing = false
}

/** Commit the selection only after successful composition. Layers read progress without recomposing. */
@Composable
internal fun <T : Any> rememberTabChange(
    active: T,
    index: Int,
    previewing: Boolean = false,
    validTabs: Set<T>? = null,
    keepInterrupted: Boolean = false,
    isBack: ((T) -> Boolean)? = null,
    label: String = "tabContent",
): TabChange<T>? {
    val layout = LocalLayoutDirection.current
    val enabled = !LocalReducedMotion.current && LocalPageAnimationsActive.current && !previewing
    val last = remember { TabSelection(active, index) }
    val change = remember(active, enabled, layout) {
        if (!enabled || last.previewing || last.tab == active ||
            (validTabs != null && last.tab !in validTabs)
        ) {
            null
        } else {
            val sign = if (isBack?.invoke(last.tab) == true) tabDirection(1, 0, layout)
            else tabDirection(last.index, index, layout)
            last.change?.takeUnless { it.finished }?.redirect(last.tab, active, sign, keepInterrupted)
                ?: TabChange(last.tab, sign, label = label)
        }
    }
    val running = change?.takeUnless { it.finished || (validTabs != null && it.outgoing !in validTabs) }
    SideEffect {
        last.tab = active
        last.index = index
        last.change = running
        last.previewing = previewing
    }
    LaunchedEffect(running) {
        if (running != null) {
            SmartRefreshRateController.boostInteractive()
            running.progress.animateTo(1f, tween(SolMotionTokens.TAB_CONTENT_MS, easing = LinearEasing))
            running.finished = true
        }
    }
    return running
}
