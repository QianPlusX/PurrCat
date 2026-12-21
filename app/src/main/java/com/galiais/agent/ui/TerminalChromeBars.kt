package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.engine.terminal.PsReadLinePredictor
import com.galiais.agent.engine.terminal.SecretRedactionMode
import com.galiais.agent.engine.terminal.TerminalChromePalette
import com.galiais.agent.engine.terminal.TerminalColorScheme
import com.galiais.agent.engine.terminal.TerminalCursorStyle
import com.galiais.agent.engine.terminal.TerminalLayoutCalculator
import com.galiais.agent.engine.terminal.TerminalLayoutMode
import com.galiais.agent.engine.terminal.TerminalSearchOptions
import com.galiais.agent.engine.terminal.TerminalThemes
import kotlinx.coroutines.delay
import java.util.regex.PatternSyntaxException

internal fun validateTerminalSearchRegex(query: String, useRegex: Boolean): String? {
    if (!useRegex || query.isBlank()) return null
    return try {
        Regex(query)
        null
    } catch (error: PatternSyntaxException) {
        "正则表达式语法有误：${error.description?.takeIf { it.isNotBlank() } ?: "请检查括号或转义"}"
    }
}

internal data class TerminalSearchPalette(
    val placeholderFg: Color,
    val counterFg: Color,
    val chipInactiveFg: Color,
    val chipActiveBg: Color,
    val chipActiveFg: Color,
    val navEnabledFg: Color,
    val navDisabledFg: Color,
    val errorFg: Color,
)

internal fun resolveTerminalSearchPalette(scheme: TerminalColorScheme): TerminalSearchPalette {
    fun contrasting(foreground: Color, background: Color): Color {
        // Contrast checks use the rendered, opaque color, including any muted alpha.
        val rendered = foreground.compositeOver(background)
        return if (ColorEngine.contrastRatio(rendered, background) >= 4.5) rendered
        else ColorEngine.ensureTextContrast(rendered, background, preferDarker = scheme.isLight)
    }

    val muted = scheme.fgColor.copy(alpha = 0.65f)
    val activeBackground = scheme.accentColor.copy(alpha = 0.22f).compositeOver(scheme.keyColor)
    return TerminalSearchPalette(
        placeholderFg = contrasting(muted, scheme.bgColor),
        counterFg = contrasting(scheme.accentColor, scheme.barColor),
        chipInactiveFg = contrasting(muted, scheme.keyColor),
        chipActiveBg = activeBackground,
        chipActiveFg = contrasting(scheme.accentColor, activeBackground),
        navEnabledFg = contrasting(scheme.fgColor, scheme.keyColor),
        navDisabledFg = scheme.fgColor.copy(alpha = 0.36f).compositeOver(scheme.keyColor),
        errorFg = contrasting(Color(scheme.ansi16[1]), scheme.barColor),
    )
}

/** 紧凑两行回滚搜索条：输入与导航在首行（36dp），模式标志与匹配计数在次行（26dp），避免遮挡终端正文。 */
@Composable
internal fun TerminalSearchBar(
    scheme: TerminalColorScheme,
    query: String,
    options: TerminalSearchOptions,
    matchCount: Int,
    activeIndex: Int,
    onQueryChange: (String) -> Unit,
    onOptionsChange: (TerminalSearchOptions) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val palette = remember(scheme) { resolveTerminalSearchPalette(scheme) }
    val regexError = remember(query, options.useRegex) {
        validateTerminalSearchRegex(query, options.useRegex)
    }
    val canNavigate = query.isNotBlank() && regexError == null && matchCount > 0
    LaunchedEffect(Unit) {
        delay(40L)
        runCatching { focusRequester.requestFocus() }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.barColor)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(scheme.bgColor)
                    .border(0.75.dp, scheme.borderColor, RoundedCornerShape(7.dp))
                    .clickable { runCatching { focusRequester.requestFocus() } }
                    .padding(start = 9.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            if (options.useRegex) "输入正则表达式…" else "搜索终端输出…",
                            style = SolTextRole.CodeCaption.style(),
                            color = palette.placeholderFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = SolTextRole.Code.style().copy(color = scheme.fgColor),
                        cursorBrush = SolidColor(scheme.accentColor),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .semantics {
                                contentDescription = "搜索终端输出"
                                regexError?.let { error(it) }
                            },
                    )
                }
                if (query.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(role = Role.Button) { onQueryChange("") }
                            .semantics { contentDescription = "清除终端搜索" },
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(GaliaisIcons.Close, contentDescription = null, tint = palette.placeholderFg, modifier = Modifier.size(13.dp))
                    }
                }
            }
            TerminalSearchButton(
                scheme = scheme,
                icon = GaliaisIcons.ArrowUp,
                description = "上一匹配",
                tint = if (canNavigate) palette.navEnabledFg else palette.navDisabledFg,
                enabled = canNavigate,
                onClick = onPrev,
            )
            TerminalSearchButton(
                scheme = scheme,
                icon = GaliaisIcons.ArrowDown,
                description = "下一匹配",
                tint = if (canNavigate) palette.navEnabledFg else palette.navDisabledFg,
                enabled = canNavigate,
                onClick = onNext,
            )
            TerminalSearchButton(
                scheme = scheme,
                icon = GaliaisIcons.Close,
                description = "关闭搜索",
                tint = palette.navEnabledFg,
                onClick = onClose,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SearchFlagChip("Aa", "区分大小写", options.caseSensitive, scheme, palette) {
                onOptionsChange(options.copy(caseSensitive = !options.caseSensitive))
            }
            SearchFlagChip(".*", "正则表达式", options.useRegex, scheme, palette) {
                onOptionsChange(options.copy(useRegex = !options.useRegex))
            }
            SearchFlagChip("W", "全词匹配", options.wholeWord, scheme, palette) {
                onOptionsChange(options.copy(wholeWord = !options.wholeWord))
            }
            Text(
                text = regexError ?: when {
                    query.isBlank() -> ""
                    matchCount == 0 -> "无匹配"
                    else -> "${activeIndex + 1} / $matchCount"
                },
                style = SolTextRole.CodeCaption.style(),
                color = if (regexError != null) palette.errorFg else palette.counterFg,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TerminalSearchButton(
    scheme: TerminalColorScheme,
    icon: ImageVector,
    description: String,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(scheme.keyColor)
            .border(0.75.dp, scheme.borderColor, RoundedCornerShape(7.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun SearchFlagChip(
    label: String,
    description: String,
    active: Boolean,
    scheme: TerminalColorScheme,
    palette: TerminalSearchPalette,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .widthIn(min = 32.dp)
            .height(26.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) palette.chipActiveBg else scheme.keyColor)
            .border(0.75.dp, if (active) scheme.accentColor else scheme.borderColor, RoundedCornerShape(6.dp))
            .toggleable(value = active, role = Role.Checkbox, onValueChange = { onClick() })
            .semantics {
                selected = active
                role = Role.Checkbox
                contentDescription = description
            }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = SolTextRole.CodeCaption.style(),
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) palette.chipActiveFg else palette.chipInactiveFg,
        )
    }
}

/**
 * 零高度抖动的类 PowerShell PSReadLine 悬浮预测建议胶囊：
 * 叠加于终端视口底部，出现/消失绝不改变终端行列高度，彻底根治打字时触发 SIGWINCH 重排。
 */
@Composable
internal fun PsReadLineOverlayPill(
    scheme: TerminalColorScheme,
    liveDraft: String,
    prediction: String,
    onAccept: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mutedFg = scheme.fgColor.copy(alpha = 0.68f)
    val trimmed = liveDraft.trimStart()
    if (prediction.length <= trimmed.length) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 5.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(scheme.chromeColor.copy(alpha = 0.94f))
            .border(0.85.dp, scheme.accentColor.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
            .clickable { onAccept(prediction) }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("PS>", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.Bold, color = scheme.accentColor)
        Text(
            text = buildAnnotatedString {
                val prefixLen = trimmed.length.coerceAtMost(prediction.length)
                pushStyle(SpanStyle(color = Color(scheme.ansi16[11]), fontWeight = FontWeight.SemiBold))
                append(prediction.substring(0, prefixLen))
                pop()
                pushStyle(SpanStyle(color = mutedFg))
                append(prediction.substring(prefixLen))
                pop()
            },
            style = SolTextRole.Code.style(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(5.dp))
                .background(scheme.keyColor)
                .border(0.75.dp, scheme.accentColor.copy(alpha = 0.65f), RoundedCornerShape(5.dp))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Text("→ 补全", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = scheme.accentColor)
        }
    }
}

/** 分屏窗格顶部 24dp 紧凑状态栏（聚焦指示、动态标题、尺寸、方向切换、放大/还原与关闭）。 */
@Composable
internal fun TerminalSplitPaneHeader(
    title: String,
    dims: Pair<Int, Int>,
    scheme: TerminalColorScheme,
    focused: Boolean,
    isHorizontalSplit: Boolean,
    isZoomed: Boolean,
    broadcastActive: Boolean,
    onFocus: () -> Unit,
    onToggleAxis: () -> Unit,
    onToggleZoom: () -> Unit,
    onClosePane: () -> Unit,
) {
    val palette = remember(scheme) { TerminalChromePalette.from(scheme) }
    val mutedFg = palette.mutedFg
    val disabledFg = palette.disabledFg
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .background(if (focused) scheme.keyColor else scheme.barColor)
            .clickable(onClick = onFocus)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (focused) scheme.accentColor else disabledFg),
        )
        Text(
            title,
            style = SolTextRole.CodeCaption.style(),
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            color = if (focused) scheme.fgColor else mutedFg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (broadcastActive) {
            Text("广播", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.Bold, color = palette.warning)
        }
        Text("${dims.first}×${dims.second}", style = SolTextRole.CodeCaption.style(), color = mutedFg)
        Box(
            modifier = Modifier.size(28.dp).clip(D.shape(4.dp)).clickable(onClick = onToggleAxis),
            contentAlignment = Alignment.Center,
        ) {
            SolIcon(
                if (isHorizontalSplit) GaliaisIcons.SplitVertical else GaliaisIcons.SplitHorizontal,
                contentDescription = if (isHorizontalSplit) "切为上下分屏" else "切为左右分屏",
                tint = mutedFg,
                modifier = Modifier.size(14.dp),
            )
        }
        Box(
            modifier = Modifier.size(28.dp).clip(D.shape(4.dp)).clickable(onClick = onToggleZoom),
            contentAlignment = Alignment.Center,
        ) {
            SolIcon(
                if (isZoomed) GaliaisIcons.Minimize else GaliaisIcons.Maximize,
                contentDescription = if (isZoomed) "还原分屏" else "放大窗格",
                tint = if (isZoomed) scheme.accentColor else mutedFg,
                modifier = Modifier.size(14.dp),
            )
        }
        Box(
            modifier = Modifier.size(28.dp).clip(D.shape(4.dp)).clickable(onClick = onClosePane),
            contentAlignment = Alignment.Center,
        ) {
            SolIcon(GaliaisIcons.Close, contentDescription = "关闭此窗格", tint = mutedFg, modifier = Modifier.size(13.dp))
        }
    }
}

/** Windows Terminal / PowerShell / Warp 外观、自适应排版、语义配色与安全设置面板。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TerminalAppearanceSheet(
    currentTheme: TerminalColorScheme,
    currentCursor: TerminalCursorStyle,
    layoutMode: TerminalLayoutMode,
    currentDims: Pair<Int, Int>,
    boxDrawingEnabled: Boolean,
    minContrastEnabled: Boolean,
    semanticHighlightEnabled: Boolean,
    secretRedactionMode: SecretRedactionMode,
    safeGuardEnabled: Boolean,
    bellHapticEnabled: Boolean,
    visualBellEnabled: Boolean,
    fontSizeSp: Float,
    onSelectTheme: (TerminalColorScheme) -> Unit,
    onSelectCursor: (TerminalCursorStyle) -> Unit,
    onSelectLayoutMode: (TerminalLayoutMode) -> Unit,
    onToggleBoxDrawing: (Boolean) -> Unit,
    onToggleMinContrast: (Boolean) -> Unit,
    onToggleSemanticHighlight: (Boolean) -> Unit,
    onSelectSecretMode: (SecretRedactionMode) -> Unit,
    onToggleSafeGuard: (Boolean) -> Unit,
    onToggleBellHaptic: (Boolean) -> Unit,
    onToggleVisualBell: (Boolean) -> Unit,
    onFontDelta: (Float) -> Unit,
    onFontReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("终端外观与自适应排版", style = SolTheme.typography.titleMedium, color = G.ink)

            // 实时配色与语义高亮预览卡片
            TerminalThemePreviewCard(
                scheme = currentTheme,
                cursorStyle = currentCursor,
                semanticHighlight = semanticHighlightEnabled,
                dims = currentDims,
                layoutMode = layoutMode,
            )

            Text("排版与列宽适配", style = SolTheme.typography.labelMedium, color = G.inkMuted)
            SegmentedPillBar(
                options = TerminalLayoutMode.entries.map { it.id to it.label },
                selected = layoutMode.id,
                onSelect = { id -> onSelectLayoutMode(TerminalLayoutMode.fromId(id)) },
            )
            Text(
                text = when (layoutMode) {
                    TerminalLayoutMode.AUTO_FIT -> "竖屏自动缩放字号以容纳 80 列，横屏恢复原字号"
                    TerminalLayoutMode.WIDE_PAN -> "保持大字号与 ≥100 列宽屏缓冲，支持左右滑动"
                    TerminalLayoutMode.MANUAL -> "按设定字号显示，双指缩放自动换行"
                },
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val formattedSp = String.format(java.util.Locale.US, "%.1f", fontSizeSp)
                Column(Modifier.weight(1f)) {
                    Text("偏好字号 ${formattedSp}sp", style = SolTheme.typography.bodyMedium, color = G.ink)
                    Text("当前视口 ${currentDims.first}×${currentDims.second}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
                CompactActionButton(text = "A−", onClick = { onFontDelta(-0.5f) })
                CompactActionButton(
                    text = "默认",
                    ghost = true,
                    enabled = kotlin.math.abs(fontSizeSp - TerminalLayoutCalculator.DEFAULT_FONT_SIZE_SP) > 0.05f,
                    onClick = onFontReset,
                )
                CompactActionButton(text = "A+", onClick = { onFontDelta(0.5f) })
            }

            Text("配色方案", style = SolTheme.typography.labelMedium, color = G.inkMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TerminalThemes.ALL.forEach { preset ->
                    val selected = preset.id == currentTheme.id
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) G.accentContainer else G.surfaceSubtle)
                            .border(if (selected) 1.25.dp else 0.75.dp, if (selected) G.accent else G.border, RoundedCornerShape(10.dp))
                            .clickable { onSelectTheme(preset) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(preset.bgColor)
                                .border(1.dp, preset.accentColor, CircleShape),
                        )
                        Text(
                            preset.label,
                            style = SolTextRole.Supporting.style(),
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) G.accent else G.ink,
                        )
                    }
                }
            }

            Text("光标形态", style = SolTheme.typography.labelMedium, color = G.inkMuted)
            SegmentedPillBar(
                options = TerminalCursorStyle.entries.map { it.id to it.label },
                selected = currentCursor.id,
                onSelect = { id -> onSelectCursor(TerminalCursorStyle.fromId(id)) },
            )

            Text("自动隐藏敏感凭据，点按可临时显示", style = SolTheme.typography.labelMedium, color = G.inkMuted)
            SegmentedPillBar(
                options = SecretRedactionMode.entries.map { it.id to it.label },
                selected = secretRedactionMode.id,
                onSelect = { id -> onSelectSecretMode(SecretRedactionMode.fromId(id)) },
            )

            SettingsToggleRow(
                title = "纯文本语义高亮",
                subtitle = "为无色提示符、IP、URL 与告警自动分色，不覆盖远端配色",
                checked = semanticHighlightEnabled,
                onCheckedChange = onToggleSemanticHighlight,
            )
            SettingsToggleRow(
                title = "最小对比度护眼增强",
                subtitle = "提升低对比度 ANSI 文本对比度至 4.2:1",
                checked = minContrastEnabled,
                onCheckedChange = onToggleMinContrast,
            )
            SettingsToggleRow(
                title = "绘制终端线框字符",
                subtitle = "矢量绘制制表符、块元素与 Powerline 符号",
                checked = boxDrawingEnabled,
                onCheckedChange = onToggleBoxDrawing,
            )
            SettingsToggleRow(
                title = "高危命令二次确认拦截",
                subtitle = "提交 rm -rf /、dd、mkfs 等破坏命令前弹窗确认",
                checked = safeGuardEnabled,
                onCheckedChange = onToggleSafeGuard,
            )
            SettingsToggleRow(
                title = "终端响铃振动",
                subtitle = "收到远端响铃信号时轻微振动",
                checked = bellHapticEnabled,
                onCheckedChange = onToggleBellHaptic,
            )
            SettingsToggleRow(
                title = "视觉响铃闪光提示",
                subtitle = "收到远端响铃时在终端画布柔光闪烁一次，静音环境不易遗漏",
                checked = visualBellEnabled,
                onCheckedChange = onToggleVisualBell,
            )
        }
    }
}

@Composable
private fun TerminalThemePreviewCard(
    scheme: TerminalColorScheme,
    cursorStyle: TerminalCursorStyle,
    semanticHighlight: Boolean,
    dims: Pair<Int, Int>,
    layoutMode: TerminalLayoutMode,
) {
    val light = scheme.isLight
    val cRed = Color(if (light) scheme.ansi16[1] else scheme.ansi16[9])
    val cGreen = Color(if (light) scheme.ansi16[2] else scheme.ansi16[10])
    val cYellow = Color(if (light) scheme.ansi16[3] else scheme.ansi16[11])
    val cBlue = Color(if (light) scheme.ansi16[4] else scheme.ansi16[12])
    val cMagenta = Color(if (light) scheme.ansi16[5] else scheme.ansi16[13])
    val cCyan = Color(if (light) scheme.ansi16[6] else scheme.ansi16[14])
    val cMuted = scheme.fgColor.copy(alpha = 0.62f)
    val cursorGlyph = when (cursorStyle) {
        TerminalCursorStyle.BAR -> "▏"
        TerminalCursorStyle.BLOCK -> "█"
        TerminalCursorStyle.UNDERLINE -> "▁"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(scheme.bgColor)
            .border(0.8.dp, scheme.borderColor, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("${scheme.label} · ${layoutMode.shortLabel} ${dims.first}×${dims.second}", style = SolTextRole.CodeCaption.style(), color = cMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(cRed, cYellow, cGreen, cCyan, cBlue, cMagenta).forEach { swatch ->
                    Box(Modifier.size(7.dp).clip(CircleShape).background(swatch))
                }
            }
        }
        Text(
            text = buildAnnotatedString {
                pushStyle(SpanStyle(color = if (semanticHighlight) cMuted else scheme.fgColor))
                append("Usage of /: ")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cYellow else scheme.fgColor))
                append("7.7% ")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cMuted else scheme.fgColor))
                append("IPv4: ")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cCyan else scheme.fgColor))
                append("172.16.145.80 ")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cGreen else scheme.fgColor, fontWeight = FontWeight.SemiBold))
                append("ACTIVE")
                pop()
            },
            style = SolTextRole.CodeCaption.style(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = buildAnnotatedString {
                pushStyle(SpanStyle(color = if (semanticHighlight) cRed else scheme.fgColor, fontWeight = FontWeight.Bold))
                append("root")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cMuted else scheme.fgColor))
                append("@")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cCyan else scheme.fgColor, fontWeight = FontWeight.Bold))
                append("ecs-prod")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cMuted else scheme.fgColor))
                append(":")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cBlue else scheme.fgColor, fontWeight = FontWeight.Bold))
                append("~/app")
                pop()
                pushStyle(SpanStyle(color = if (semanticHighlight) cYellow else scheme.fgColor, fontWeight = FontWeight.Bold))
                append("# ")
                pop()
                pushStyle(SpanStyle(color = scheme.fgColor))
                append("ls -la ")
                pop()
                pushStyle(SpanStyle(color = scheme.cursorColor))
                append(cursorGlyph)
                pop()
            },
            style = SolTextRole.CodeCaption.style(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Warp 风格模糊历史检索面板（支持智能大小写、通配符 `*`/`?` 与命中字符高亮，一键填充或直接执行）。 */
@Composable
internal fun TerminalHistorySearchSheet(
    scheme: TerminalColorScheme,
    history: List<String>,
    onFill: (String) -> Unit,
    onRun: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val results = remember(query, history) { PsReadLinePredictor.searchHistoryFuzzy(query, history, limit = 60) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(50L)
        runCatching { focusRequester.requestFocus() }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("搜索命令历史 · Ctrl+Shift+R", style = SolTheme.typography.titleMedium, color = G.ink)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(G.surfaceSubtle)
                    .border(0.75.dp, G.border, RoundedCornerShape(9.dp))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text("输入关键词或通配符…", style = SolTextRole.Code.style(), color = G.inkMuted)
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = SolTextRole.Code.style().copy(color = G.ink),
                    cursorBrush = SolidColor(scheme.accentColor),
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                )
            }
            if (results.isEmpty()) {
                Text("未匹配到历史命令", style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(results, key = { it.first }, contentType = { "history-cmd" }) { (cmd, hitIndices) ->
                        val hitSet = remember(hitIndices) { hitIndices.toHashSet() }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(G.surfaceSubtle)
                                .border(0.75.dp, G.border, RoundedCornerShape(8.dp))
                                .clickable { onFill(cmd) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = buildAnnotatedString {
                                    for (i in cmd.indices) {
                                        if (i in hitSet) {
                                            pushStyle(SpanStyle(color = scheme.accentColor, fontWeight = FontWeight.Bold))
                                            append(cmd[i])
                                            pop()
                                        } else {
                                            append(cmd[i])
                                        }
                                    }
                                },
                                style = SolTextRole.Code.style(),
                                color = G.ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TagPill("执行", fg = scheme.bgColor, bg = scheme.accentColor, border = scheme.accentColor, onClick = { onRun(cmd) })
                        }
                    }
                }
            }
        }
    }
}
