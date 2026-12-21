package com.galiais.agent.ui.ds

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberGaliaisHaptics

internal enum class SolActionFeedback { Silent, Tick, Select, Confirm, Reject }
internal enum class SolButtonLayout { Standard, Compact, Primary, Secondary }

internal val SolSize.labelRole: SolTextRole
    get() = when (this) {
        SolSize.Xs -> SolTextRole.ActionSmall
        SolSize.Sm, SolSize.Md -> SolTextRole.Action
        SolSize.Lg -> SolTextRole.ActionLarge
    }

@Immutable
data class SolActionState(
    val enabled: Boolean,
    val loading: Boolean,
) {
    val interactive: Boolean get() = enabled && !loading
    internal fun background(colors: SolResolvedToneColors, pressed: Boolean): Color =
        if (interactive && pressed) colors.pressedContainer else colors.container
}

/** One press target owns click, keyboard, accessibility and haptic feedback. */
@Composable
internal fun SolActionSurface(
    modifier: Modifier,
    onClick: () -> Unit,
    state: SolActionState,
    colors: SolResolvedToneColors,
    shape: Shape,
    feedback: SolActionFeedback,
    pressedScale: Float,
    padding: PaddingValues,
    gap: Dp,
    visualModifier: Modifier = Modifier,
    borderWidth: Dp = D.hairline,
    description: String? = null,
    role: Role = Role.Button,
    selected: Boolean = false,
    alignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    content: @Composable RowScope.(State<Color>) -> Unit,
) {
    val haptics = rememberGaliaisHaptics()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val duration = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, LocalReducedMotion.current)
    val bg = animateColorAsState(state.background(colors, pressed), tween(duration), label = "actionBackground")
    val border = animateColorAsState(colors.border ?: G.border.copy(alpha = 0f), tween(duration), label = "actionBorder")
    val fg = animateColorAsState(colors.content, tween(duration), label = "actionContent")
    val activate: () -> Unit = {
        if (state.interactive) {
            when (feedback) {
                SolActionFeedback.Silent -> Unit
                SolActionFeedback.Tick -> haptics.clockTick()
                SolActionFeedback.Select -> haptics.segmentTick()
                SolActionFeedback.Confirm -> haptics.confirm()
                SolActionFeedback.Reject -> haptics.reject()
            }
            onClick()
        }
    }
    val behavior = when (role) {
        Role.Checkbox, Role.Switch -> Modifier.toggleable(
            value = selected, enabled = state.interactive, role = role,
            interactionSource = interaction, indication = null, onValueChange = { activate() },
        )
        Role.Tab, Role.RadioButton -> Modifier.selectable(
            selected = selected, enabled = state.interactive, role = role,
            interactionSource = interaction, indication = null, onClick = activate,
        )
        else -> Modifier.clickable(
            enabled = state.interactive, role = role,
            interactionSource = interaction, indication = null, onClick = activate,
        )
    }
    Row(
        modifier = modifier
            .semantics {
                if (description != null) contentDescription = description
                if (selected && role == Role.Button) this.selected = true
                if (!state.interactive) disabled()
                if (state.loading) stateDescription = "处理中"
            }
            .solFocusIndicator(interaction, shape, colors.content, state.interactive)
            .then(behavior)
            .then(visualModifier)
            .solPressScale(interaction, enabled = state.interactive, pressedScale = pressedScale)
            .solAnimatedSurface(shape, bg, border, borderWidth)
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap, alignment),
    ) { content(fg) }
}

/** Scoped to actions on a code surface, which can be dark even in a light app. */
internal val LocalSolCodeActions = staticCompositionLocalOf { false }

internal fun resolveCodeActionColors(g: GaliaisColors, codeDark: Boolean, tone: SolTone): SolResolvedToneColors {
    val label = when (tone) {
        SolTone.Neutral -> g.codeInk
        SolTone.Success -> g.codeSuccess
        SolTone.Danger -> g.codeDanger
        else -> g.codeAccent
    }
    // The pressed fill is closer to the label than the resting fill.
    val pressed = lerp(g.codeBg, g.codeInk, 0.15f)
    return SolResolvedToneColors(
        container = lerp(g.codeBg, g.codeInk, 0.07f),
        pressedContainer = pressed,
        content = ColorEngine.ensureTextContrast(label, pressed, 4.55, preferDarker = !codeDark),
        border = lerp(g.codeBorder, g.codeInk, 0.12f),
    )
}

/** Preserve the density, shape and icon spacing of existing call sites. */
@Composable
internal fun SolLabeledButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    variant: SolButtonVariant,
    tone: SolTone,
    enabled: Boolean,
    leadingIcon: ImageVector?,
    layout: SolButtonLayout,
    size: SolSize = SolSize.Md,
    trailingIcon: ImageVector? = null,
    loading: Boolean = false,
    shape: Shape? = null,
    feedback: SolActionFeedback = SolActionFeedback.Silent,
) {
    val d = D
    val g = G
    val compact = layout == SolButtonLayout.Compact
    val pill = layout == SolButtonLayout.Primary || layout == SolButtonLayout.Secondary
    val tactile = pill && d.buttonStyle == "chamfer_tactile"
    val minHeight = when {
        compact -> d.space(SolSize.Sm.minHeight).coerceIn(28.dp, 34.dp)
        pill -> d.space(38.dp).coerceIn(36.dp, 40.dp)
        else -> d.space(size.minHeight).coerceIn((size.minHeight - 2.dp).coerceAtLeast(24.dp), size.minHeight + 4.dp)
    }
    val shapeToken = shape ?: when {
        compact -> d.controlShape
        pill -> d.buttonShape
        size == SolSize.Xs || size == SolSize.Sm -> d.chipShape
        else -> d.buttonShape
    }
    val padding = when {
        compact -> PaddingValues(horizontal = if (variant == SolButtonVariant.Ghost) 8.dp else 10.dp, vertical = 4.5.dp)
        pill -> PaddingValues(horizontal = 14.dp, vertical = 7.dp)
        else -> PaddingValues(horizontal = d.space(size.horizontalPadding), vertical = size.verticalPadding)
    }
    val gap = when (layout) {
        SolButtonLayout.Compact -> 5.dp
        SolButtonLayout.Primary -> 6.dp
        SolButtonLayout.Secondary -> 5.5.dp
        SolButtonLayout.Standard -> size.contentGap
    }
    val labelRole = if (pill) SolTextRole.ActionLarge else size.labelRole
    val iconSize = when {
        compact -> 13.5.dp
        pill -> 15.dp
        else -> size.iconSize
    }
    val base = if (enabled && variant == SolButtonVariant.Tonal && LocalSolCodeActions.current) {
        remember(g, d.code.dark, tone) { resolveCodeActionColors(g, d.code.dark, tone) }
    } else {
        rememberSolToneColors(tone, variant, enabled)
    }
    val colors = when {
        !enabled || layout == SolButtonLayout.Standard -> base
        tactile && tone != SolTone.Danger -> base.copy(border = g.borderStrong)
        tone != SolTone.Neutral -> base.copy(border = null)
        else -> base
    }
    SolActionSurface(
        modifier = modifier,
        visualModifier = Modifier.defaultMinSize(minHeight = minHeight).solNaturalRowWidth(),
        onClick = onClick,
        state = SolActionState(enabled, loading),
        colors = colors,
        shape = shapeToken,
        feedback = feedback,
        pressedScale = when {
            compact -> 0.96f
            pill -> 0.975f
            size == SolSize.Lg -> 0.97f
            else -> 0.955f
        },
        padding = padding,
        gap = gap,
        borderWidth = when {
            tactile -> 1.dp
            layout == SolButtonLayout.Secondary -> 0.65.dp
            else -> d.hairline
        },
    ) { fg ->
        if (loading) {
            SolProgressArc(color = fg.value, size = iconSize, strokeWidth = 1.7.dp, decorative = true)
        } else if (leadingIcon != null) {
            SolIcon(leadingIcon, contentDescription = null, tint = fg.value, modifier = Modifier.size(iconSize))
        }
        SolAnimatedSingleLineText(
            text = text,
            modifier = Modifier.weight(1f, fill = false),
            colorState = fg,
            style = labelRole.style(),
            fontWeight = FontWeight.SemiBold,
        )
        if (!loading && trailingIcon != null) {
            SolIcon(trailingIcon, contentDescription = null, tint = fg.value, modifier = Modifier.size(iconSize))
        }
    }
}
