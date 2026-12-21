package com.galiais.agent.ui.ds

import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalWindowInfo

import com.galiais.agent.ui.Surface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.CardGroupPos
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.LocalFlatCardContext
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberGaliaisHaptics
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 基础表面、操作与标签。 */

/** 语义表面容器：自动适配宿主 7 维外观与 `LocalFlatCardContext` 嵌套降级，杜绝杂乱投影。 */
@Composable
fun SolSurface(
    modifier: Modifier = Modifier,
    role: SolSurfaceRole = SolSurfaceRole.Card,
    shape: Shape? = null,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
    borderColor: Color = Color.Unspecified,
    flat: Boolean = LocalFlatCardContext.current,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    containerColor: Color = Color.Unspecified,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    verticalSpacing: Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val resolvedShape = shape ?: when (role) {
        SolSurfaceRole.Code -> d.codeShape
        SolSurfaceRole.Card -> d.cardShapeFor(groupPosition)
        else -> d.cardShape
    }
    val tokens = resolveSolSurfaceTokens(g, d, role, flat, containerColor, borderColor)
    Surface(
        modifier = modifier,
        shape = resolvedShape,
        color = tokens.background,
        border = tokens.border?.let { BorderStroke(tokens.width, it) },
        shadowElevation = 0.dp,
    ) {
        val input = if (onClick != null || onLongClick != null) {
            Modifier.combinedClickable(onClick = onClick ?: {}, onLongClick = onLongClick)
        } else Modifier
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Column(
                modifier = input.padding(contentPadding),
                verticalArrangement = if (verticalSpacing == 0.dp) Arrangement.Top else Arrangement.spacedBy(d.space(verticalSpacing)),
                content = content,
            )
        }
    }
}

/** 统一变体按钮（`SolButtonVariant × SolSize × SolTone`）：强制单行不竖排、自带触觉与减弱动效适配。 */
@Composable
fun SolButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SolButtonVariant = SolButtonVariant.Solid,
    tone: SolTone = SolTone.Accent,
    size: SolSize = SolSize.Md,
    leadingIcon: ImageVector? = null,
    trailingIcon: ImageVector? = null,
    enabled: Boolean = true,
    loading: Boolean = false,
    hapticFeedback: Boolean = true,
    shape: Shape? = null,
) {
    SolLabeledButton(
        text = text, onClick = onClick, modifier = modifier,
        variant = variant, tone = tone, enabled = enabled,
        leadingIcon = leadingIcon, trailingIcon = trailingIcon,
        layout = SolButtonLayout.Standard, size = size, loading = loading, shape = shape,
        feedback = when {
            !hapticFeedback -> SolActionFeedback.Silent
            tone == SolTone.Danger -> SolActionFeedback.Reject
            else -> SolActionFeedback.Confirm
        },
    )
}

/** 语义图标按钮：强制触控下限、无障碍 `contentDescription` 与统一按压微反馈。 */
@Composable
fun SolIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SolButtonVariant = SolButtonVariant.Ghost,
    tone: SolTone = SolTone.Neutral,
    size: SolSize = SolSize.Md,
    enabled: Boolean = true,
    hapticFeedback: Boolean = false,
    shape: Shape? = null,
) {
    val boxSize = when (size) {
        SolSize.Xs -> SolTouchTargets.MicroIconButtonSize
        SolSize.Sm -> SolTouchTargets.SmallIconButtonSize
        SolSize.Md -> SolTouchTargets.IconButtonSize
        SolSize.Lg -> SolSize.Lg.minHeight
    }
    SolActionSurface(
        modifier = modifier,
        visualModifier = Modifier.size(boxSize),
        onClick = onClick,
        state = SolActionState(enabled, loading = false),
        colors = rememberSolToneColors(tone, variant, enabled),
        shape = shape ?: D.chipShape,
        feedback = if (hapticFeedback) SolActionFeedback.Tick else SolActionFeedback.Silent,
        pressedScale = 0.93f, padding = PaddingValues(0.dp), gap = 0.dp,
        description = contentDescription,
    ) { fg ->
        SolIcon(icon, contentDescription = null, tint = fg.value, modifier = Modifier.size(size.iconSize + 1.5.dp))
    }
}

/**
 * 通用长按防误触按钮（吸收 beUI `Hold Action Button` + Inspora `Hold to Delete`）：
 * - 轻按（`< spec.holdDurationMs` 松手）：触发可选 [onTap]（如暂停或弹出长按提示）；
 * - 长按满 [SolHoldSpec.holdDurationMs]：按压底轨从左至右平滑填充，每秒给触觉节拍，满时立即触发 [onHoldComplete]；
 * - 拖离控件范围：立即复位取消，不触发任何动作；
 * - 内置 TalkBack [CustomAccessibilityAction] 保障无障碍可用性。
 */
@Composable
fun SolHoldActionButton(
    text: String,
    holdingText: String = text,
    onHoldComplete: () -> Unit,
    modifier: Modifier = Modifier,
    onTap: (() -> Unit)? = null,
    onProgressChange: ((Float) -> Unit)? = null,
    icon: ImageVector? = null,
    tone: SolTone = SolTone.Danger,
    size: SolSize = SolSize.Md,
    spec: SolHoldSpec = SolHoldSpec(),
    enabled: Boolean = true,
    accessibilityHoldLabel: String = text,
    targetKey: Any = text,
) = androidx.compose.runtime.key(targetKey, spec) {
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val latestOnHold by rememberUpdatedState(onHoldComplete)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnProgress by rememberUpdatedState(onProgressChange)
    val window = LocalWindowInfo.current
    val windowFocused = window.isWindowFocused
    val latestEnabled by rememberUpdatedState(enabled && windowFocused)

    val tonalColors = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Tonal, enabled = enabled)
    val solidColors = rememberSolToneColors(tone = tone, variant = SolButtonVariant.Solid, enabled = enabled)
    val shape = if (size == SolSize.Xs || size == SolSize.Sm) d.chipShape else d.buttonShape

    var progress by remember { mutableFloatStateOf(0f) }
    var holding by remember { mutableStateOf(false) }

    val interaction = remember { MutableInteractionSource() }
    var heldKey by remember { mutableStateOf<Key?>(null) }
    var keyCompleted by remember { mutableStateOf(false) }
    LaunchedEffect(heldKey, enabled, windowFocused) {
        if (!enabled || !windowFocused) heldKey = null
        if (heldKey == null) return@LaunchedEffect
        val started = System.nanoTime()
        holding = true
        try {
            while (heldKey != null && latestEnabled && window.isWindowFocused) {
                delay(spec.frameStepMs.coerceAtMost(spec.holdDurationMs))
                progress = ((System.nanoTime() - started) / 1_000_000f / spec.holdDurationMs).coerceIn(0f, 1f)
                latestOnProgress?.invoke(progress)
                if (progress == 1f) {
                    if (heldKey != null && latestEnabled && window.isWindowFocused) {
                        keyCompleted = true
                        haptics.reject()
                        latestOnHold()
                    }
                    break
                }
            }
        } finally {
            holding = false
            progress = 0f
            latestOnProgress?.invoke(0f)
        }
    }
    DisposableEffect(Unit) {
        onDispose { latestOnProgress?.invoke(0f) }
    }

    val activeFg = if (progress > 0.55f) solidColors.content else tonalColors.content
    val textStyle = size.labelRole.style()

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = d.space(size.minHeight).coerceAtLeast(size.minHeight))
            .clip(shape)
            .background(tonalColors.container)
            .let { mod ->
                val border = tonalColors.border
                if (border != null) mod.border(d.hairline, border, shape) else mod
            }
            .solFocusIndicator(interaction, shape, activeFg, enabled)
            .onFocusChanged { if (!it.isFocused) heldKey = null }
            .onPreviewKeyEvent { event ->
                when {
                    event.key == Key.Escape && heldKey != null -> { heldKey = null; true }
                    event.key != Key.Enter && event.key != Key.Spacebar -> false
                    else -> {
                        if (event.type == KeyEventType.KeyUp && heldKey == event.key) {
                            heldKey = null
                            if (!keyCompleted && latestEnabled && window.isWindowFocused) latestOnTap?.let { tap ->
                                haptics.confirm()
                                tap()
                            }
                        } else if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 &&
                            latestEnabled && !holding && heldKey == null) {
                            keyCompleted = false
                            heldKey = event.key
                        }
                        true
                    }
                }
            }
            .focusable(enabled, interaction)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
                stateDescription = when {
                    holding -> "长按确认中 ${(progress * 100).toInt()}%"
                    latestOnTap != null -> "轻按操作，长按确认"
                    else -> "长按确认"
                }
                latestOnTap?.let { tap ->
                    onClick(label = text) {
                        if (latestEnabled) {
                            haptics.confirm()
                            tap()
                            true
                        } else {
                            false
                        }
                    }
                }
                if (enabled) customActions = listOf(
                    CustomAccessibilityAction(accessibilityHoldLabel) {
                        if (latestEnabled) {
                            haptics.reject()
                            latestOnHold()
                            true
                        } else {
                            false
                        }
                    },
                )
            }
            .pointerInput(spec, enabled, windowFocused) {
                if (!enabled || !windowFocused) return@pointerInput
                detectTapGestures(
                    onPress = { coroutineScope {
                        if (holding || heldKey != null) return@coroutineScope
                        holding = true
                        progress = 0f
                        latestOnProgress?.invoke(0f)
                        val startNs = System.nanoTime()
                        var completed = false
                        var lastTickBucket = 0L
                        val ticker = launch {
                            while (true) {
                                delay(spec.frameStepMs.coerceAtMost(spec.holdDurationMs))
                                if (!latestEnabled || !window.isWindowFocused) break
                                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                                val frac = (elapsedMs.toFloat() / spec.holdDurationMs.toFloat()).coerceIn(0f, 1f)
                                progress = frac
                                latestOnProgress?.invoke(frac)
                                val bucket = elapsedMs / spec.tickIntervalMs
                                if (bucket > lastTickBucket && elapsedMs < spec.holdDurationMs) {
                                    lastTickBucket = bucket
                                    haptics.segmentTick()
                                }
                                if (elapsedMs >= spec.holdDurationMs) {
                                    completed = true
                                    haptics.reject()
                                    latestOnHold()
                                    break
                                }
                            }
                        }
                        val releasedInside = try {
                            tryAwaitRelease()
                        } finally {
                            ticker.cancel()
                            holding = false
                            progress = 0f
                            latestOnProgress?.invoke(0f)
                        }
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        val outcome = resolveSolHoldOutcome(
                            heldMs = elapsedMs,
                            completedHold = completed,
                            releasedInside = releasedInside,
                            holdDurationMs = spec.holdDurationMs,
                        )
                        if (latestEnabled && window.isWindowFocused) when (outcome) {
                            SolHoldOutcome.HOLD_COMPLETED -> if (!completed) {
                                haptics.reject()
                                latestOnHold()
                            }
                            SolHoldOutcome.TAP -> latestOnTap?.let { tap ->
                                haptics.confirm()
                                tap()
                            }
                            SolHoldOutcome.CANCELLED -> Unit
                        }
                    } },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (progress > 0f) {
            Canvas(Modifier.matchParentSize()) {
                val fillW = if (reducedMotion) this.size.width else this.size.width * progress
                drawRect(
                    color = solidColors.container.copy(alpha = if (reducedMotion) 0.25f + 0.65f * progress else 0.92f),
                    topLeft = Offset(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) this.size.width - fillW else 0f, 0f),
                    size = Size(fillW, this.size.height),
                )
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = d.space(size.horizontalPadding), vertical = size.verticalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(size.contentGap),
        ) {
            if (icon != null) {
                SolIcon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = activeFg,
                    modifier = Modifier.size(size.iconSize),
                )
            }
            SolSingleLineText(
                text = if (holding) holdingText else text,
                color = activeFg,
                style = textStyle,
                fontWeight = FontWeight.SemiBold,
                tabularNumbers = true,
            )
        }
    }
}

/** 静态语义徽标（不可折行、自动对比度配对，支持可选前缀图标或状态点）。 */
@Composable
fun SolBadge(
    text: String,
    modifier: Modifier = Modifier,
    tone: SolTone = SolTone.Neutral,
    variant: SolButtonVariant = SolButtonVariant.Tonal,
    leadingIcon: ImageVector? = null,
    tabularNumbers: Boolean = false,
) {
    val colors = rememberSolToneColors(tone, variant)
    SolBadgeLabel(text, modifier, colors.content, colors.container, colors.border, leadingIcon, tabularNumbers)
}

/** Static badges have no interaction source or animation state. */
@Composable
internal fun SolBadgeLabel(
    text: String,
    modifier: Modifier,
    foreground: Color,
    background: Color,
    border: Color?,
    leadingIcon: ImageVector? = null,
    tabularNumbers: Boolean = false,
    weight: FontWeight = FontWeight.SemiBold,
    alignment: Alignment.Horizontal = Alignment.Start,
) {
    val d = D
    val shape = d.microShape
    val container = modifier
        .clip(shape)
        .background(background)
        .let { if (border != null && border.alpha > 0f) it.border(d.hairline, border, shape) else it }
        .padding(horizontal = 7.dp, vertical = 2.5.dp)
    if (leadingIcon == null && alignment == Alignment.Start) {
        SolSingleLineText(
            text, modifier = container.wrapContentSize(Alignment.CenterStart), color = foreground,
            style = SolTextRole.Caption.style(), fontWeight = weight, tabularNumbers = tabularNumbers,
        )
        return
    }
    Row(
        modifier = container,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xxs, alignment),
    ) {
        if (leadingIcon != null) {
            SolIcon(leadingIcon, contentDescription = null, tint = foreground, modifier = Modifier.size(12.dp))
        }
        SolSingleLineText(
            text, color = foreground, style = SolTextRole.Caption.style(),
            fontWeight = weight, tabularNumbers = tabularNumbers,
        )
    }
}

@Composable
internal fun SolTagAction(
    text: String,
    modifier: Modifier,
    foreground: Color,
    background: Color,
    border: Color?,
    onClick: () -> Unit,
) {
    val g = G
    val colors = SolResolvedToneColors(
        background, foreground, border, lerp(background, if (g.dark) Color.White else g.ink, 0.08f),
    )
    SolActionSurface(
        modifier = modifier, visualModifier = Modifier.defaultMinSize(minHeight = SolTouchTargets.MicroHeight), onClick = onClick,
        state = SolActionState(enabled = true, loading = false),
        colors = colors, shape = D.chipShape, feedback = SolActionFeedback.Tick,
        pressedScale = 0.96f, padding = PaddingValues(horizontal = 8.dp, vertical = 3.5.dp), gap = 0.dp,
    ) { fg ->
        SolAnimatedSingleLineText(
            text, fg, style = SolTextRole.Caption.style(),
            fontWeight = FontWeight.SemiBold, tabularNumbers = true,
        )
    }
}

enum class SolChipStyle { Standard, Filter }

/** 可交互紧凑动作/筛选芯片（强制单行防挤压，统一用于操作条、筛选栏与多选标签）。 */
@Composable
fun SolChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    selected: Boolean = false,
    tone: SolTone = if (selected) SolTone.Accent else SolTone.Neutral,
    size: SolSize = SolSize.Sm,
    enabled: Boolean = true,
    role: Role = Role.Button,
    tabularNumbers: Boolean = false,
    style: SolChipStyle = SolChipStyle.Standard,
) {
    val d = D
    val filter = style == SolChipStyle.Filter
    val variant = when {
        selected && filter && d.buttonStyle != "tonal_soft" -> SolButtonVariant.Solid
        selected || filter -> SolButtonVariant.Tonal
        else -> SolButtonVariant.Outline
    }
    val colors = rememberSolToneColors(tone, variant, enabled)
    val minHeight = size.minHeight.coerceIn(SolTouchTargets.MicroHeight, SolTouchTargets.StandardMinHeight)
    val padding = if (filter) PaddingValues(horizontal = 10.dp, vertical = 4.5.dp)
        else PaddingValues(horizontal = size.horizontalPadding, vertical = size.verticalPadding)
    SolActionSurface(
        modifier = modifier,
        visualModifier = Modifier.defaultMinSize(minWidth = if (filter) 38.dp else Dp.Unspecified, minHeight = minHeight),
        onClick = onClick, state = SolActionState(enabled, loading = false), colors = colors,
        shape = d.chipShape, feedback = if (filter) SolActionFeedback.Select else SolActionFeedback.Silent,
        pressedScale = if (filter) 0.965f else 0.96f, padding = padding, gap = size.contentGap,
        role = role, selected = selected, alignment = if (filter) Alignment.CenterHorizontally else Alignment.Start,
    ) { fg ->
        if (leadingIcon != null) {
            SolIcon(leadingIcon, contentDescription = null, tint = fg.value, modifier = Modifier.size(size.iconSize))
        }
        SolAnimatedSingleLineText(
            text, fg,
            style = SolTextRole.Caption.style(),
            fontWeight = FontWeight.Medium, tabularNumbers = tabularNumbers,
        )
    }
}

/**
 * 卡片专用抗挤压动作条：配合双行头部布局（标题行 + 动作条），
 * 默认支持平滑横向滚动，彻底避免窄屏或长统计数值把“复制”等按钮挤扁或截断。
 */
@Composable
fun SolActionStrip(
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
    spacing: Dp = SolSpacing.Xs,
    content: @Composable RowScope.() -> Unit,
) {
    SolAdaptiveActionRow(
        modifier = modifier.fillMaxWidth(),
        wrap = wrap,
        spacing = spacing,
        content = content,
    )
}
