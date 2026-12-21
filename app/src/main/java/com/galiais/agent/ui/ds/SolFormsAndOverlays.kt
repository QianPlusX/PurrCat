package com.galiais.agent.ui.ds

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Text
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.rememberGaliaisHaptics
import java.math.BigDecimal

/**
 * Galiais 扩展包 A（Part 1）：表单、数值微调、OTP 验证码、可搜索组合选择与锚定浮层。
 * 吸收 Base UI `Field / Input / NumberField / OTPField / Combobox / Popover` 与 Cilo 架构。
 */

/** 纯函数数值步进并安全钳位到 `[min, max]`，避免浮点尾差与异常边界。 */
fun stepSolNumber(
    current: Double,
    deltaSteps: Int,
    min: Double = Double.NEGATIVE_INFINITY,
    max: Double = Double.POSITIVE_INFINITY,
    step: Double = 1.0,
): Double {
    val safeMin = if (min.isNaN()) Double.NEGATIVE_INFINITY else min
    val safeMax = if (max.isNaN()) Double.POSITIVE_INFINITY else max
    val lo = minOf(safeMin, safeMax).coerceAtLeast(-Double.MAX_VALUE).coerceAtMost(Double.MAX_VALUE)
    val hi = maxOf(safeMin, safeMax).coerceAtMost(Double.MAX_VALUE).coerceAtLeast(-Double.MAX_VALUE)
    val base = if (current.isFinite()) current.coerceIn(lo, hi) else 0.0.coerceIn(lo, hi)
    val safeStep = if (step > 0.0 && step.isFinite()) step else 1.0
    // Decimal arithmetic preserves non-zero origins and avoids Int saturation for small steps.
    return BigDecimal.valueOf(base).add(BigDecimal.valueOf(safeStep).multiply(BigDecimal.valueOf(deltaSteps.toLong())))
        .toDouble().coerceIn(lo, hi)
}

/** 纯函数清洗 OTP 验证码输入：默认仅保留数字并截断至指定位数。 */
fun sanitizeSolOtp(raw: String, length: Int, digitsOnly: Boolean = true): String {
    val safeLen = length.coerceIn(1, 12)
    return buildString(safeLen) {
        for (ch in raw) {
            if (if (digitsOnly) ch.isDigit() else ch.isLetterOrDigit()) append(ch)
            if (this.length >= safeLen) break
        }
    }
}

@Immutable
data class SolSelectOption(
    val id: String,
    val label: String,
    val description: String = "",
    val keywords: String = "",
    val badge: String? = null,
)

/** 纯函数过滤组合选择项（匹配标签、说明与关键字，忽略大小写）。 */
fun filterSolOptions(options: List<SolSelectOption>, query: String): List<SolSelectOption> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return options
    return options.filter { opt ->
        opt.label.lowercase().contains(q) ||
            opt.description.lowercase().contains(q) ||
            opt.keywords.lowercase().contains(q) ||
            opt.id.lowercase().contains(q)
    }
}

/** 统一表单字段框架（对标 Base UI `Field`）：标签 + 必填 `*` + 控件槽位 + 帮助/错误文案。 */
@Composable
fun SolField(
    label: String,
    modifier: Modifier = Modifier,
    required: Boolean = false,
    helperText: String? = null,
    errorText: String? = null,
    trailingLabel: @Composable (() -> Unit)? = null,
    control: @Composable () -> Unit,
) {
    val g = G
    val d = D
    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                val err = errorText?.takeIf { it.isNotBlank() }
                if (err != null) error(err)
            },
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Xs)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                SolSingleLineText(
                    text = label,
                    modifier = Modifier.weight(1f, fill = false),
                    color = if (!errorText.isNullOrBlank()) g.danger else g.ink,
                    style = SolTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (required) {
                    SolSingleLineText(
                        text = "*",
                        color = g.danger,
                        style = SolTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            trailingLabel?.invoke()
        }
        control()
        val message = errorText?.takeIf { it.isNotBlank() } ?: helperText?.takeIf { it.isNotBlank() }
        if (message != null) {
            SolText(
                text = message,
                role = SolTextRole.Caption,
                color = if (!errorText.isNullOrBlank()) g.danger else g.inkMuted,
            )
        }
    }
}

enum class SolInputStyle { Standard, Search }

@Composable
fun SolSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    SolTextInput(
        value, onValueChange, modifier, placeholder,
        leadingIcon = GaliaisIcons.Search, clearable = true,
        enabled = enabled, inputStyle = SolInputStyle.Search,
    )
}

@Composable
fun SolTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    leadingIcon: ImageVector? = null,
    trailing: @Composable (() -> Unit)? = null,
    clearable: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 6,
    monospace: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    accessibilityLabel: String = placeholder,
    inputStyle: SolInputStyle = SolInputStyle.Standard,
) {
    val g = G
    val d = D
    var focused by remember { mutableStateOf(false) }
    val search = inputStyle == SolInputStyle.Search
    val shape = if (search) d.shape(SolControlSpec.SearchRadius) else d.fieldShape
    val duration = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, LocalReducedMotion.current)
    val background = animateColorAsState(
        when {
            !search -> if (g.dark) g.surfaceSubtle.copy(alpha = 0.72f) else g.surface
            focused -> g.surface
            else -> g.solFieldIdleFill()
        }, tween(duration), label = "inputBackground",
    )
    val borderColor = animateColorAsState(
        when {
            isError -> g.danger
            focused -> g.accent
            !search -> g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.78f)
            else -> g.border.copy(alpha = if (g.dark) 0.85f else 0.88f)
        }, tween(duration), label = "inputBorder",
    )
    val padding = if (search) PaddingValues(start = SolSpacing.Md, end = SolSpacing.Xs)
        else PaddingValues(horizontal = d.space(11.dp), vertical = d.space(7.dp))
    val strokeW = if (focused || isError) d.borderFocused else d.borderWidth
    val textStyle = (if (monospace) SolTextRole.Code else SolTextRole.Body).style()
        .copy(color = if (enabled) g.ink else g.inkSubtle)

    val minHeight = if (search) SolControlSpec.SearchMinHeight else SolControlSpec.InputMinHeight
    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.56f)
            .solAnimatedSurface(shape, background, borderColor, strokeW),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            maxLines = if (singleLine) 1 else maxLines.coerceAtLeast(1),
            textStyle = textStyle,
            cursorBrush = SolidColor(g.accent),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            modifier = Modifier.weight(1f)
                .onFocusChanged { focused = it.isFocused }
                .semantics {
                    if (accessibilityLabel.isNotBlank()) contentDescription = accessibilityLabel
                    if (isError) error("输入有误")
                },
            decorationBox = { editor ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = minHeight).padding(padding),
                    verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                ) {
                    if (leadingIcon != null) {
                        SolIcon(
                            imageVector = leadingIcon,
                            contentDescription = null,
                            tint = if (focused) g.accent else g.inkMuted,
                            modifier = Modifier.size(if (search) SolControlSpec.SearchIconSize else SolControlSpec.InputIconSize),
                        )
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(
                                text = placeholder,
                                color = rememberSolToneColors(SolTone.Neutral, SolButtonVariant.Ghost).content,
                                style = textStyle,
                                maxLines = if (singleLine) 1 else maxLines.coerceAtLeast(1),
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clearAndSetSemantics { },
                            )
                        }
                        editor()
                    }
                }
            },
        )
        if (clearable && enabled && value.isNotEmpty()) {
            SolIconButton(
                icon = GaliaisIcons.Close,
                contentDescription = if (search) "清除搜索" else "清空输入",
                onClick = { onValueChange("") },
                modifier = Modifier.padding(end = SolSpacing.Xxs),
                size = SolSize.Xs,
                variant = SolButtonVariant.Ghost,
            )
        }
        trailing?.invoke()
    }
}

/** 数值步进器（对标 Base UI / Cilo `Number Field`）：支持上下限钳位、等宽读数与触觉刻度。 */
@Composable
fun SolNumberField(
    value: Double,
    onValueChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    min: Double = 0.0,
    max: Double = 100.0,
    step: Double = 1.0,
    unit: String = "",
    enabled: Boolean = true,
    formatValue: (Double) -> String = { v ->
        if (!v.isFinite()) "0"
        else BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    },
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val current = stepSolNumber(value, 0, min, max, step)
    val previous = stepSolNumber(current, -1, min, max, step)
    val next = stepSolNumber(current, 1, min, max, step)
    val canDec = enabled && previous < current
    val canInc = enabled && next > current
    val shape = d.fieldShape

    Row(
        modifier = modifier
            .defaultMinSize(minHeight = SolTouchTargets.StandardMinHeight)
            .clip(shape)
            .background(if (g.dark) g.surfaceSubtle.copy(alpha = 0.72f) else g.surface)
            .border(d.borderWidth, g.borderStrong.copy(alpha = 0.72f), shape)
            .padding(horizontal = 3.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
    ) {
        SolIconButton(
            icon = GaliaisIcons.MinusCircle,
            contentDescription = "减少",
            onClick = {
                haptics.segmentTick()
                onValueChange(previous)
            },
            enabled = canDec,
            size = SolSize.Sm,
            variant = SolButtonVariant.Ghost,
        )
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .widthIn(min = 56.dp)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            val display = buildString {
                append(formatValue(current))
                if (unit.isNotBlank()) {
                    append(" ")
                    append(unit)
                }
            }
            SolSingleLineText(
                text = display,
                color = if (enabled) g.ink else g.inkSubtle,
                style = SolTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                tabularNumbers = true,
            )
        }
        SolIconButton(
            icon = GaliaisIcons.Add,
            contentDescription = "增加",
            onClick = {
                haptics.segmentTick()
                onValueChange(next)
            },
            enabled = canInc,
            size = SolSize.Sm,
            variant = SolButtonVariant.Ghost,
        )
    }
}

/** 分格验证码输入框（对标 Base UI `OTP Field` / Rare UI `OTP Input`）：支持掩码与激活格高亮。 */
@Composable
fun SolOtpField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    length: Int = 6,
    digitsOnly: Boolean = true,
    masked: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
) {
    val g = G
    val d = D
    val safeLen = length.coerceIn(4, 8)
    val sanitized = sanitizeSolOtp(value, safeLen, digitsOnly)
    var focused by remember { mutableStateOf(false) }

    BasicTextField(
        value = sanitized,
        visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
        onValueChange = { onValueChange(sanitizeSolOtp(it, safeLen, digitsOnly)) },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (digitsOnly) KeyboardType.NumberPassword else if (masked) KeyboardType.Password else KeyboardType.Ascii,
        ),
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .semantics {
                contentDescription = "验证码，共 $safeLen 位"
                if (masked) password()
                if (isError) error("验证码有误")
            },
        decorationBox = { editor ->
            Box(Modifier.fillMaxWidth()) {
                // The real editable node owns focus, IME input, selection and accessibility.
                Box(Modifier.matchParentSize().alpha(0f)) { editor() }
                Row(
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics { },
                    horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (i in 0 until safeLen) {
                        val ch = sanitized.getOrNull(i)
                        val isActive = focused && (i == sanitized.length || (sanitized.length == safeLen && i == safeLen - 1))
                        val border = when {
                            isError -> g.danger
                            isActive -> g.accent
                            ch != null -> g.borderStrong
                            else -> g.border
                        }
                        val shape = d.shape(10.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = SolControlSpec.OtpCellHeight)
                                .clip(shape)
                                .background(if (g.dark) g.surfaceSubtle else g.surface)
                                .border(if (isActive || isError) d.borderFocused else d.borderWidth, border, shape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    ch == null -> ""
                                    masked -> "•"
                                    else -> ch.toString()
                                },
                                color = g.ink,
                                style = SolTheme.typography.titleMedium.copy(
                                    fontFamily = Mono,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        },
    )
}

/** 可搜索单选/多选组合框（对标 Base UI `Combobox` + affectUI `Tag Input`）：支持已选芯片条与实时过滤。 */
@Composable
fun SolCombobox(
    options: List<SolSelectOption>,
    selectedIds: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean = false,
    placeholder: String = "搜索或选择…",
    emptyTitle: String = "未找到匹配项",
    maxListHeightDp: Int = 220,
    enabled: Boolean = true,
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    var query by remember { mutableStateOf("") }
    val filtered = remember(options, query) { filterSolOptions(options, query) }
    val selectedOptions = remember(options, selectedIds) { options.filter { it.id in selectedIds } }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(d.space(SolSpacing.Sm)),
    ) {
        if (multiSelect && selectedOptions.isNotEmpty()) {
            SolActionStrip(wrap = true, spacing = SolSpacing.Xs) {
                selectedOptions.forEach { opt ->
                    SolChip(
                        text = opt.label,
                        selected = true,
                        tone = SolTone.Accent,
                        size = SolSize.Xs,
                        leadingIcon = GaliaisIcons.Close,
                        enabled = enabled,
                        onClick = {
                            haptics.clockTick()
                            onSelectionChange(selectedIds - opt.id)
                        },
                    )
                }
            }
        }
        SolTextInput(
            value = query,
            onValueChange = { query = it },
            placeholder = placeholder,
            leadingIcon = GaliaisIcons.Search,
            clearable = true,
            enabled = enabled,
            singleLine = true,
        )
        SolSurface(role = SolSurfaceRole.Subtle, shape = d.shape(12.dp)) {
            if (filtered.isEmpty()) {
                SolEmptyState(title = emptyTitle, icon = GaliaisIcons.Search)
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxListHeightDp.coerceAtLeast(48).dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp),
                ) {
                    items(filtered) { opt ->
                        val isSelected = opt.id in selectedIds
                        val choice = if (multiSelect) {
                            Modifier.toggleable(value = isSelected, role = Role.Checkbox, enabled = enabled) { want ->
                                haptics.segmentTick()
                                onSelectionChange(if (want) selectedIds + opt.id else selectedIds - opt.id)
                            }
                        } else {
                            Modifier.selectable(selected = isSelected, role = Role.RadioButton, enabled = enabled) {
                                if (!isSelected) {
                                    haptics.segmentTick()
                                    onSelectionChange(setOf(opt.id))
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = SolControlSpec.ComboboxRowMinHeight)
                                .then(choice)
                                .background(if (isSelected) g.accentContainer.copy(alpha = 0.45f) else Color.Transparent)
                                .padding(horizontal = d.space(12.dp), vertical = d.space(7.dp)),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                SolSingleLineText(
                                    text = opt.label,
                                    color = if (isSelected) g.accent else g.ink,
                                    style = SolTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                                if (opt.description.isNotBlank()) {
                                    SolSingleLineText(
                                        text = opt.description,
                                        color = g.inkMuted,
                                        style = SolTheme.typography.labelSmall,
                                    )
                                }
                            }
                            if (!opt.badge.isNullOrBlank()) {
                                SolBadge(text = opt.badge, tone = SolTone.Neutral)
                            }
                            if (isSelected) {
                                SolIcon(
                                    imageVector = GaliaisIcons.Check,
                                    contentDescription = null,
                                    tint = g.accent,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 锚定浮层原语（对标 Base UI `Popover` / `Tooltip`）：支持减弱动效瞬间显隐与点击外部关闭。 */
@Composable
fun SolPopover(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopStart,
    offset: IntOffset = IntOffset(0, 0),
    focusable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val isHardware = d.cardStyle == "hardware_tactile"
    val popTokens = resolveSolPopoverSurfaceTokens(g)
    val popShadow = if (isHardware) 2.dp else 8.dp
    Popup(
        alignment = alignment,
        offset = offset,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = focusable, dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        val surfaceContent: @Composable () -> Unit = {
            SolSurface(
                modifier = modifier
                    .solDismissOnEscape(onDismissRequest)
                    .padding(4.dp)
                    .widthIn(min = SolControlSpec.MenuMinWidth, max = SolControlSpec.MenuMaxWidth)
                    .width(IntrinsicSize.Max)
                    .shadow(popShadow, d.popupShape, clip = false),
                role = SolSurfaceRole.Elevated,
                shape = d.popupShape,
                borderColor = popTokens.border,
                containerColor = popTokens.background,
                content = content,
            )
        }
        if (reducedMotion) {
            surfaceContent()
        } else {
            val visibleState = remember { MutableTransitionState(false) }.apply { targetState = true }
            AnimatedVisibility(
                visibleState = visibleState,
                enter = fadeIn(tween(SolMotionTokens.PRESS_MS)) + scaleIn(
                    tween(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.EaseOut),
                    initialScale = 0.95f,
                ),
                exit = fadeOut(tween(SolMotionTokens.PRESS_MS)) + scaleOut(
                    tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit),
                    targetScale = 0.95f,
                ),
            ) {
                surfaceContent()
            }
        }
    }
}
