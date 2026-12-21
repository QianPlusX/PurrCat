package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.ssh.ModifierKeyState
import com.galiais.agent.engine.ssh.StickyModifierManager
import com.galiais.agent.engine.terminal.PsReadLinePredictor
import com.galiais.agent.engine.terminal.TerminalChromePalette
import com.galiais.agent.engine.terminal.TerminalColorScheme
import com.galiais.agent.engine.terminal.TerminalKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// 保留兼容性语义常量供媒体浮层等暗色组件引用
internal val TermMuted = DarkOverlayTokens.inkSubtle
internal val TermGreen = DarkOverlayTokens.success
internal val TermAmber = DarkOverlayTokens.warning
internal val TermRed = DarkOverlayTokens.danger

/** 扩展键副栏子页模式：符号/导航 与 F1–F12 功能排原地切换，永不堆叠 3 排占位。 */
internal enum class ExtraKeysSubPage { SYMBOLS_NAV, FUNCTION_KEYS }

private val ALL_FN_KEYS: List<Pair<String, TerminalKey>> = listOf(
    "F1" to TerminalKey.F1, "F2" to TerminalKey.F2, "F3" to TerminalKey.F3, "F4" to TerminalKey.F4,
    "F5" to TerminalKey.F5, "F6" to TerminalKey.F6, "F7" to TerminalKey.F7, "F8" to TerminalKey.F8,
    "F9" to TerminalKey.F9, "F10" to TerminalKey.F10, "F11" to TerminalKey.F11, "F12" to TerminalKey.F12,
)

/**
 * 紧凑单排优先 + 可折叠单层扩展副栏的终端快捷键底座：
 * - 默认仅展示 1 排精炼高频键（ESC / TAB / CTRL / ALT / ^C / ↑ / ↓ / 扩展 / ⌨），大幅释放正文视野；
 * - 点击扩展键平滑展开 1 排副栏，支持「符号/方向/历史/片段」与「SHIFT / HOME / END / PGUP / PGDN / F1–F12」原地切换；
 * - 全部颜色由当前 `TerminalColorScheme` 动态派生，深浅 12 套主题统一协调无刺眼撞色。
 */
@Composable
internal fun TerminalExtraKeysDock(
    scheme: TerminalColorScheme,
    usable: Boolean,
    imeOpen: Boolean,
    deckExpanded: Boolean,
    deckSubPage: ExtraKeysSubPage,
    showCommandBar: Boolean,
    commandLine: String,
    onCommandLineChange: (String) -> Unit,
    onSubmitCommandLine: () -> Unit,
    onHistoryPrev: () -> Unit,
    onHistoryNext: () -> Unit,
    modifiers: StickyModifierManager,
    onToggleDeck: () -> Unit,
    onSelectSubPage: (ExtraKeysSubPage) -> Unit,
    onDispatchKey: (TerminalKey) -> Unit,
    onSendRaw: (String) -> Unit,
    onToggleIme: () -> Unit,
    onOpenSnippets: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val palette = remember(scheme) { TerminalChromePalette.from(scheme) }
    val psHighlightTransform = remember(scheme) {
        VisualTransformation { input ->
            val raw = input.text
            val tokens = PsReadLinePredictor.tokenize(raw)
            val annotated = buildAnnotatedString {
                append(raw)
                for (t in tokens) {
                    val color = when (t.kind) {
                        PsReadLinePredictor.TokenKind.COMMAND -> Color(if (scheme.isLight) scheme.ansi16[3] else scheme.ansi16[11])
                        PsReadLinePredictor.TokenKind.FLAG -> Color(scheme.ansi16[7])
                        PsReadLinePredictor.TokenKind.STRING -> Color(if (scheme.isLight) scheme.ansi16[2] else scheme.ansi16[10])
                        PsReadLinePredictor.TokenKind.OPERATOR -> Color(if (scheme.isLight) scheme.ansi16[5] else scheme.ansi16[13])
                        PsReadLinePredictor.TokenKind.PATH -> Color(if (scheme.isLight) scheme.ansi16[6] else scheme.ansi16[14])
                        PsReadLinePredictor.TokenKind.VARIABLE -> Color(if (scheme.isLight) scheme.ansi16[4] else scheme.ansi16[12])
                        PsReadLinePredictor.TokenKind.NORMAL -> scheme.fgColor
                    }
                    addStyle(SpanStyle(color = color), t.start, t.end.coerceAtMost(raw.length))
                }
            }
            TransformedText(annotated, OffsetMapping.Identity)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.chromeColor),
    ) {
        // 可选中文输入法友好 + PowerShell 语法着色命令行直发栏
        if (showCommandBar) {
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(palette.divider))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(scheme.chromeColor)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                IconKeyCell(GaliaisIcons.ArrowUp, "上一条命令", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.size(32.dp), onClick = onHistoryPrev)
                IconKeyCell(GaliaisIcons.ArrowDown, "下一条命令", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.size(32.dp), onClick = onHistoryNext)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(scheme.bgColor)
                        .border(0.6.dp, palette.divider, RoundedCornerShape(7.dp))
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (commandLine.isEmpty()) {
                        Text("命令行直发", style = SolTextRole.CodeCaption.style(), color = palette.mutedFg, maxLines = 1)
                    }
                    BasicTextField(
                        value = commandLine,
                        onValueChange = onCommandLineChange,
                        enabled = usable,
                        singleLine = true,
                        textStyle = SolTextRole.Code.style().copy(color = scheme.fgColor),
                        cursorBrush = SolidColor(scheme.accentColor),
                        visualTransformation = psHighlightTransform,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSubmitCommandLine() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (usable && commandLine.isNotEmpty()) scheme.accentColor else scheme.keyColor)
                        .clickable(enabled = usable && commandLine.isNotEmpty(), onClick = onSubmitCommandLine)
                        .padding(horizontal = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "执行",
                        style = SolTextRole.Supporting.style(),
                        fontWeight = FontWeight.SemiBold,
                        color = if (usable && commandLine.isNotEmpty()) scheme.bgColor else palette.disabledFg,
                    )
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(0.5.dp).background(palette.divider))

        // 可折叠单层扩展副栏（符号/方向/工具 与 F1–F12 原地切换，绝不叠 3 排）
        AnimatedVisibility(
            visible = deckExpanded,
            enter = if (LocalReducedMotion.current) EnterTransition.None else expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
            exit = if (LocalReducedMotion.current) ExitTransition.None else shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
        ) {
            AnimatedTabContent(deckSubPage, Modifier.fillMaxWidth(), animateSize = false, label = "terminalKeys") { page ->
                if (page == ExtraKeysSubPage.SYMBOLS_NAV) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 1.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RepeatableIconKeyCell(GaliaisIcons.ArrowLeft, "左方向键", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.95f), onFire = { onDispatchKey(TerminalKey.LEFT) })
                        RepeatableIconKeyCell(GaliaisIcons.ArrowRight, "右方向键", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.95f), onFire = { onDispatchKey(TerminalKey.RIGHT) })
                        ExtraKeyCell("/", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.8f), onClick = { onSendRaw("/") })
                        ExtraKeyCell("-", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.8f), onClick = { onSendRaw("-") })
                        ExtraKeyCell("|", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.8f), onClick = { onSendRaw("|") })
                        ExtraKeyCell("~", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.8f), onClick = { onSendRaw("~") })
                        ExtraKeyCell("^D", scheme = scheme, palette = palette, enabled = usable, fontSize = 10f, modifier = Modifier.weight(0.95f), onClick = { onSendRaw("\u0004") })
                        ExtraKeyCell("历史", scheme = scheme, palette = palette, enabled = true, subtleAccent = true, fontSize = 10f, modifier = Modifier.weight(1.1f), onClick = onOpenHistory)
                        ExtraKeyCell("片段", scheme = scheme, palette = palette, enabled = true, subtleAccent = true, fontSize = 10f, modifier = Modifier.weight(1.1f), onClick = onOpenSnippets)
                        ExtraKeyCell("Fn", scheme = scheme, palette = palette, enabled = true, fontSize = 10f, modifier = Modifier.weight(0.95f), onClick = { onSelectSubPage(ExtraKeysSubPage.FUNCTION_KEYS) })
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 1.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModifierKeyCell("SHIFT", scheme = scheme, palette = palette, state = modifiers.shiftState, enabled = usable, modifier = Modifier.widthIn(min = 46.dp), onClick = modifiers::tapShift)
                        LazyRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item(key = "nav-home") {
                                ExtraKeyCell("HOME", scheme = scheme, palette = palette, enabled = usable, fontSize = 9.5f, modifier = Modifier.widthIn(min = 40.dp), onClick = { onDispatchKey(TerminalKey.HOME) })
                            }
                            item(key = "nav-end") {
                                ExtraKeyCell("END", scheme = scheme, palette = palette, enabled = usable, fontSize = 9.5f, modifier = Modifier.widthIn(min = 36.dp), onClick = { onDispatchKey(TerminalKey.END) })
                            }
                            item(key = "nav-pgup") {
                                ExtraKeyCell("PGUP", scheme = scheme, palette = palette, enabled = usable, fontSize = 9.5f, modifier = Modifier.widthIn(min = 40.dp), onClick = { onDispatchKey(TerminalKey.PAGE_UP) })
                            }
                            item(key = "nav-pgdn") {
                                ExtraKeyCell("PGDN", scheme = scheme, palette = palette, enabled = usable, fontSize = 9.5f, modifier = Modifier.widthIn(min = 40.dp), onClick = { onDispatchKey(TerminalKey.PAGE_DOWN) })
                            }
                            items(ALL_FN_KEYS, key = { it.first }) { (label, key) ->
                                ExtraKeyCell(label, scheme = scheme, palette = palette, enabled = usable, fontSize = 10f, modifier = Modifier.widthIn(min = 34.dp), onClick = { onDispatchKey(key) })
                            }
                        }
                        ExtraKeyCell("符号", scheme = scheme, palette = palette, enabled = true, subtleAccent = true, fontSize = 10f, modifier = Modifier.widthIn(min = 40.dp), onClick = { onSelectSubPage(ExtraKeysSubPage.SYMBOLS_NAV) })
                    }
                }
            }
        }

        // 常驻紧凑主排（9 个宽裕键帽，单排即覆盖终端核心操作）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtraKeyCell("ESC", scheme = scheme, palette = palette, enabled = usable, fontSize = 10f, modifier = Modifier.weight(1.05f), onClick = { onDispatchKey(TerminalKey.ESCAPE) })
            ExtraKeyCell("TAB", scheme = scheme, palette = palette, enabled = usable, fontSize = 10f, modifier = Modifier.weight(1.05f), onClick = { onDispatchKey(TerminalKey.TAB) })
            ModifierKeyCell("CTRL", scheme = scheme, palette = palette, state = modifiers.ctrlState, enabled = usable, modifier = Modifier.weight(1.2f), onClick = modifiers::tapCtrl)
            ModifierKeyCell("ALT", scheme = scheme, palette = palette, state = modifiers.altState, enabled = usable, modifier = Modifier.weight(1.0f), onClick = modifiers::tapAlt)
            ExtraKeyCell("^C", scheme = scheme, palette = palette, enabled = usable, danger = true, fontSize = 10.5f, modifier = Modifier.weight(0.95f), onClick = { onSendRaw("\u0003") })
            RepeatableIconKeyCell(GaliaisIcons.ArrowUp, "上方向键", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.9f), onFire = { onDispatchKey(TerminalKey.UP) })
            RepeatableIconKeyCell(GaliaisIcons.ArrowDown, "下方向键", scheme = scheme, palette = palette, enabled = usable, modifier = Modifier.weight(0.9f), onFire = { onDispatchKey(TerminalKey.DOWN) })
            Box(
                modifier = Modifier
                    .weight(0.95f)
                    .height(32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (deckExpanded) palette.accentSurface else scheme.keyColor)
                    .border(0.6.dp, if (deckExpanded) scheme.accentColor.copy(alpha = 0.65f) else palette.divider, RoundedCornerShape(7.dp))
                    .clickable(onClick = onToggleDeck)
                    .semantics { contentDescription = if (deckExpanded) "收起扩展键排" else "展开符号与功能键" },
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(
                    GaliaisIcons.ChevronDown,
                    contentDescription = null,
                    tint = if (deckExpanded) palette.accentFgOnSurface else palette.iconFg,
                    modifier = Modifier.size(16.dp).rotate(if (deckExpanded) 0f else 180f),
                )
            }
            Box(
                modifier = Modifier
                    .weight(1.0f)
                    .height(32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (imeOpen) palette.accentSurface else scheme.keyColor)
                    .border(0.6.dp, if (imeOpen) scheme.accentColor.copy(alpha = 0.65f) else palette.divider, RoundedCornerShape(7.dp))
                    .clickable(onClick = onToggleIme),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(
                    GaliaisIcons.Keyboard,
                    contentDescription = if (imeOpen) "收起键盘" else "展开键盘",
                    tint = if (imeOpen) palette.accentFgOnSurface else palette.iconFg,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun IconKeyCell(
    icon: ImageVector,
    description: String,
    scheme: TerminalColorScheme,
    palette: TerminalChromePalette,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(scheme.keyColor)
            .border(0.6.dp, palette.divider, RoundedCornerShape(7.dp))
            .semantics { contentDescription = description }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(
            icon,
            contentDescription = null,
            tint = if (enabled) palette.iconFg else palette.disabledFg,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun ModifierKeyCell(
    label: String,
    scheme: TerminalColorScheme,
    palette: TerminalChromePalette,
    state: ModifierKeyState,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = when (state) {
        ModifierKeyState.LOCKED -> scheme.accentColor
        ModifierKeyState.TRANSIENT -> palette.accentSurface
        ModifierKeyState.OFF -> scheme.keyColor
    }
    val borderColor = when (state) {
        ModifierKeyState.LOCKED -> scheme.accentColor
        ModifierKeyState.TRANSIENT -> scheme.accentColor.copy(alpha = 0.72f)
        ModifierKeyState.OFF -> palette.divider
    }
    val textColor = when {
        !enabled -> palette.disabledFg
        state == ModifierKeyState.LOCKED -> scheme.bgColor
        state == ModifierKeyState.TRANSIENT -> palette.accentFgOnSurface
        else -> scheme.fgColor.copy(alpha = 0.92f)
    }
    Box(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(if (state == ModifierKeyState.OFF) 0.6.dp else 0.9.dp, borderColor, RoundedCornerShape(7.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (state == ModifierKeyState.LOCKED) "$label*" else label,
            style = SolTextRole.CodeCaption.style().copy(
                fontWeight = FontWeight.SemiBold,
                color = textColor,
                textAlign = TextAlign.Center,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun ExtraKeyCell(
    label: String,
    scheme: TerminalColorScheme,
    palette: TerminalChromePalette,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    subtleAccent: Boolean = false,
    danger: Boolean = false,
    fontSize: Float = 11.5f,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> scheme.keyColor
        danger -> palette.dangerSurface
        subtleAccent -> palette.accentSurface
        else -> scheme.keyColor
    }
    val border = when {
        !enabled -> palette.divider
        danger -> palette.danger.copy(alpha = 0.35f)
        subtleAccent -> scheme.accentColor.copy(alpha = 0.35f)
        else -> palette.divider
    }
    val fg = when {
        !enabled -> palette.disabledFg
        danger -> palette.danger
        subtleAccent -> palette.accentFgOnSurface
        else -> scheme.fgColor.copy(alpha = 0.92f)
    }
    Box(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(0.6.dp, border, RoundedCornerShape(7.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = Mono,
                fontSize = fontSize.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                textAlign = TextAlign.Center,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun RepeatableIconKeyCell(
    icon: ImageVector,
    description: String,
    scheme: TerminalColorScheme,
    palette: TerminalChromePalette,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onFire: () -> Unit,
) {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestFire by rememberUpdatedState(onFire)
    val repeatScope = rememberCoroutineScope()
    Box(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(scheme.keyColor)
            .border(0.6.dp, palette.divider, RoundedCornerShape(7.dp))
            .semantics { contentDescription = description }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    if (!latestEnabled) {
                        waitForUpOrCancellation()
                        return@awaitEachGesture
                    }
                    latestFire()
                    val repeatJob = repeatScope.launch {
                        delay(340L)
                        while (true) {
                            latestFire()
                            delay(68L)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeatJob.cancel()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(
            icon,
            contentDescription = null,
            tint = if (enabled) palette.iconFg else palette.disabledFg,
            modifier = Modifier.size(15.dp),
        )
    }
}
