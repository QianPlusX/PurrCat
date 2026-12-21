package com.galiais.agent.ui.ds

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.rememberGaliaisHaptics
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
internal fun SolFeedbackIcon(
    tone: SolTone,
    icon: ImageVector? = null,
    compact: Boolean = false,
) {
    val colors = rememberSolToneColors(tone, SolButtonVariant.Tonal)
    val glyph = icon ?: when (tone) {
        SolTone.Success -> GaliaisIcons.CheckCircle
        SolTone.Warning -> GaliaisIcons.AlertTriangle
        SolTone.Danger -> GaliaisIcons.XCircle
        else -> GaliaisIcons.Info
    }
    Box(
        Modifier.size(if (compact) 26.dp else 30.dp)
            .background(colors.container, D.shape(if (compact) 9.dp else 11.dp)),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(glyph, contentDescription = null, tint = colors.content, modifier = Modifier.size(if (compact) 16.dp else 18.dp))
    }
}

/** The drag offset only invalidates the graphics layer. A short swipe springs back. */
@Composable
private fun Modifier.noticeDismiss(onDismiss: () -> Unit): Modifier {
    val dismissNotice by rememberUpdatedState(onDismiss)
    val reduced = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val scope = rememberCoroutineScope()
    var offset by remember { mutableFloatStateOf(0f) }
    return semantics {
        liveRegion = LiveRegionMode.Polite
        dismiss { dismissNotice(); true }
    }.graphicsLayer {
        translationX = offset
        alpha = (1f - abs(offset) / size.width.coerceAtLeast(1f)).coerceIn(0.25f, 1f)
    }.pointerInput(reduced) {
        var settling: Job? = null
        fun reset() {
            if (reduced) offset = 0f
            else settling = scope.launch {
                animate(offset, 0f, animationSpec = tween(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.EaseOut)) { value, _ ->
                    offset = value
                }
            }
        }
        detectHorizontalDragGestures(
            onDragStart = { settling?.cancel() },
            onDragCancel = ::reset,
            onDragEnd = {
                if (abs(offset) > size.width * 0.35f) {
                    haptics.threshold()
                    dismissNotice()
                } else reset()
            },
            onHorizontalDrag = { _, change -> offset += change },
        )
    }
}

@Composable
internal fun SolFloatingNotice(
    title: String,
    tone: SolTone,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    showClose: Boolean = false,
) {
    val colors = rememberSolToneColors(tone, SolButtonVariant.Tonal)
    val hasBody = !description.isNullOrBlank()
    val d = D
    Surface(
        modifier = modifier.widthIn(max = 480.dp).noticeDismiss(onDismiss),
        shape = d.shape(18.dp),
        color = G.surfaceElevated,
        shadowElevation = 5.dp,
        border = BorderStroke(d.borderWidth, colors.border ?: G.border),
    ) {
        Row(
            modifier = Modifier.padding(start = d.space(10.dp), end = d.space(if (showClose) 6.dp else 16.dp),
                top = d.space(8.dp), bottom = d.space(8.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(d.space(10.dp)),
        ) {
            SolFeedbackIcon(tone)
            Column(Modifier.weight(1f, fill = false).heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SolText(title, SolTextRole.Body, color = G.ink,
                    weight = if (hasBody) FontWeight.SemiBold else FontWeight.Medium)
                if (!description.isNullOrBlank()) SolText(description, SolTextRole.Supporting)
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    SolButton(text = actionLabel, onClick = onAction, variant = SolButtonVariant.Tonal, tone = tone, size = SolSize.Sm)
                }
            }
            if (showClose) {
                SolIconButton(GaliaisIcons.Close, "关闭通知", onDismiss, size = SolSize.Md)
            }
        }
    }
}
