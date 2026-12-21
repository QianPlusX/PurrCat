package com.galiais.agent.ui.ds

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import com.galiais.sol.SolPlatform
import com.galiais.sol.primaryShortcut
import com.galiais.sol.SolTokens

/** Foundation owns click and focus semantics. A decoration must never add another click target. */
@Composable
internal fun Modifier.solFocusIndicator(
    source: MutableInteractionSource,
    shape: Shape,
    color: Color,
    enabled: Boolean,
): Modifier {
    if (!enabled) return this
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val base = pointerHoverIcon(PointerIcon.Hand)
    return when {
        focused -> base.border(SolTokens.FOCUS_RING.dp, color, shape)
        hovered -> base.border(1.dp, color.copy(alpha = 0.55f), shape)
        else -> base
    }
}

@Composable
fun Modifier.solShortcut(
    key: Key,
    platform: SolPlatform = LocalSolPlatform.current?.platform ?: SolPlatform.ANDROID,
    action: () -> Unit,
): Modifier = onPreviewKeyEvent { event ->
    if (event.key != key || event.isShiftPressed ||
        !platform.primaryShortcut(event.isCtrlPressed, event.isMetaPressed, event.isAltPressed)) false
    else {
        if (event.type == KeyEventType.KeyUp) action()
        true
    }
}

@Composable
fun Modifier.solContextTrigger(onOpen: () -> Unit): Modifier {
    val open by rememberUpdatedState(onOpen)
    return onPreviewKeyEvent {
        if (it.key == Key.Menu || (it.key == Key.F10 && it.isShiftPressed)) {
            if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0) open()
            true
        } else false
    }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    event.changes.forEach { it.consume() }
                    open()
                }
            }
        }
    }
}

internal fun Modifier.solDismissOnEscape(dismiss: () -> Unit) = onKeyEvent { event ->
    if (event.key != Key.Escape) false else {
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) dismiss()
        true
    }
}
