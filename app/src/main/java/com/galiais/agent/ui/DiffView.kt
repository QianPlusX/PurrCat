package com.galiais.agent.ui

import com.galiais.agent.engine.galiaisPreferences
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 聊天页 Diff 卡片协同动作回调：一键跳编辑器定位改动行 + 单文件一键撤回。 */
data class DiffActionCallbacks(
    val onOpenInEditor: ((path: String, lineNumber: Int) -> Unit)? = null,
    val onRevertFile: ((path: String) -> Unit)? = null,
)

val LocalDiffActions = compositionLocalOf<DiffActionCallbacks?> { null }

/** 全站 Diff 阅读模式偏好（整块横滚 vs 自动换行），跨卡片即时同步并异步持久化。 */
internal object DiffDisplayPrefs {
    private const val PREF_FILE = "galiais_diff_prefs"
    private const val KEY_SOFT_WRAP = "diff_soft_wrap"
    @Volatile private var hydrated = false
    var softWrap by mutableStateOf(false)
        private set

    fun hydrateIfNeeded(context: Context) {
        if (hydrated) return
        hydrated = true
        runCatching {
            val saved = context.applicationContext
                .galiaisPreferences(PREF_FILE)
                .getBoolean(KEY_SOFT_WRAP, false)
            softWrap = saved
        }
    }

    fun toggleSoftWrap(context: Context) {
        val next = !softWrap
        softWrap = next
        hydrated = true
        runCatching {
            context.applicationContext
                .galiaisPreferences(PREF_FILE)
                .edit()
                .putBoolean(KEY_SOFT_WRAP, next)
                .apply()
        }
    }
}

/** 单行代码视口修饰符：placement 阶段直接读取共享偏移量，零重组锁步横移，不写入任何 Compose State。 */
internal fun Modifier.syncedHorizontalViewport(controller: SyncedHorizontalScrollController): Modifier =
    this
        .clipToBounds()
        .layout { measurable, constraints ->
            val viewportW = constraints.maxWidth
            controller.reportViewportWidth(viewportW)
            val placeable = measurable.measure(
                constraints.copy(minWidth = viewportW, maxWidth = androidx.compose.ui.unit.Constraints.Infinity),
            )
            controller.reportContentWidth(placeable.width)
            layout(viewportW, placeable.height) {
                val offset = controller.clampedScrollPx(viewportW).roundToInt()
                placeable.placeRelative(x = -offset, y = 0)
            }
        }

/** 整块横向滚动容器修饰符：统一承接横向拖拽/惯性 Fling，并在单次 drawWithContent 中绘制左影/右渐隐/底部细滚动条。 */
@Composable
internal fun Modifier.syncedHorizontalContainer(
    controller: SyncedHorizontalScrollController,
    enabled: Boolean,
    gutterDividerOffset: Dp,
    surfaceColor: Color,
    isDark: Boolean,
    trackColor: Color,
    thumbColor: Color,
): Modifier {
    val layoutDirection = LocalLayoutDirection.current
    val reverseDirection = ScrollableDefaults.reverseDirection(
        layoutDirection = layoutDirection,
        orientation = Orientation.Horizontal,
        reverseScrolling = false,
    )
    val flingBehavior = ScrollableDefaults.flingBehavior()
    return this
        .scrollable(
            state = controller,
            orientation = Orientation.Horizontal,
            enabled = enabled,
            reverseDirection = reverseDirection,
            flingBehavior = flingBehavior,
        )
        .drawWithContent {
            drawContent()
            if (!enabled) return@drawWithContent
            val maxScroll = controller.maxScrollPx
            if (maxScroll <= 1f) return@drawWithContent
            val scroll = controller.clampedScrollPx()
            val gutterX = gutterDividerOffset.toPx().coerceIn(0f, size.width)
            val codeW = (size.width - gutterX).coerceAtLeast(1f)
            if (scroll > 1f) {
                val factor = (scroll / 24f).coerceIn(0f, 1f)
                val shadowW = 10.dp.toPx().coerceAtMost(codeW * 0.25f)
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Black.copy(alpha = factor * if (isDark) 0.30f else 0.12f), Color.Transparent),
                        startX = gutterX,
                        endX = gutterX + shadowW,
                    ),
                    topLeft = Offset(gutterX, 0f),
                    size = Size(shadowW, size.height),
                )
            }
            val remaining = maxScroll - scroll
            if (remaining > 1f) {
                val factor = (remaining / 24f).coerceIn(0f, 1f)
                val fadeW = 14.dp.toPx().coerceAtMost(codeW * 0.25f)
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Transparent, surfaceColor.copy(alpha = factor * if (isDark) 0.80f else 0.85f)),
                        startX = size.width - fadeW,
                        endX = size.width,
                    ),
                    topLeft = Offset(size.width - fadeW, 0f),
                    size = Size(fadeW, size.height),
                )
            }
            val trackInset = 6.dp.toPx()
            val trackW = (codeW - trackInset * 2f).coerceAtLeast(24f)
            val totalContentW = (codeW + maxScroll).coerceAtLeast(codeW)
            val thumbW = (trackW * (codeW / totalContentW)).coerceIn(28.dp.toPx().coerceAtMost(trackW), trackW)
            val progress = (scroll / maxScroll).coerceIn(0f, 1f)
            val thumbX = gutterX + trackInset + (trackW - thumbW) * progress
            val barH = 3.dp.toPx()
            val barY = size.height - barH - 2.dp.toPx()
            val corner = CornerRadius(barH / 2f, barH / 2f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(gutterX + trackInset, barY),
                size = Size(trackW, barH),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = thumbColor,
                topLeft = Offset(thumbX, barY),
                size = Size(thumbW, barH),
                cornerRadius = corner,
            )
        }
}

/** 识别 Agent 大范围覆写（非纯新增文件且删除 >= 200 行且总变更 >= 350 行），提醒用户注意核验或一键回滚。 */
internal fun isLargeOverwriteDiff(added: Int, removed: Int, kind: String): Boolean =
    kind != "add" && removed >= 200 && (added + removed) >= 350

/** 现代 IDE 风格 Diff 查看器：支持整块同步横滚（粘性行号与 +/- 符号、边缘阴影与细滚动条）与一键自动换行切换。 */
@Composable
fun DiffView(
    change: FileDiff,
    modifier: Modifier = Modifier,
    inlineCompact: Boolean = false,
    initiallyExpanded: Boolean = false,
    fillAvailableHeight: Boolean = false,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { DiffDisplayPrefs.hydrateIfNeeded(context) }
    val softWrap = DiffDisplayPrefs.softWrap

    val syncIndexed = remember(change.diff) {
        if (change.diff.length <= 16_000) indexDiff(change.diff) else null
    }
    val indexed = syncIndexed ?: produceState<IndexedDiff?>(null, change.diff) {
        value = withContext(Dispatchers.Default) {
            val jobContext = currentCoroutineContext()
            indexDiff(change.diff) { jobContext.ensureActive() }
        }
    }.value
    val parsed = indexed?.takeIf { it.source == change.diff }
    if (parsed == null) {
        Text("正在整理文件差异…", color = G.inkMuted, modifier = modifier.padding(12.dp))
        return
    }
    val initialLimit = if (inlineCompact) 16 else 28
    var expanded by remember(change.diff, inlineCompact, initiallyExpanded, fillAvailableHeight) {
        mutableStateOf(initiallyExpanded || fillAvailableHeight)
    }
    val visibleCount = if (expanded) parsed.size else minOf(parsed.size, initialLimit)
    val added = parsed.summary.added
    val removed = parsed.summary.removed
    val addedBg = G.diffAddedBg; val addedInk = G.diffAddedInk
    val removedBg = G.diffRemovedBg; val removedInk = G.diffRemovedInk
    val hunkBg = G.diffHunkBg; val hunkInk = G.diffHunkInk
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1300); copied = false } }

    val diffActions = LocalDiffActions.current
    val promptSender = LocalChatPromptSender.current
    var reviewMode by remember(change.path, change.diff) { mutableStateOf(false) }
    var activeCommentRow by remember(change.path, change.diff) { mutableStateOf<Int?>(null) }
    var commentDraft by remember(change.path, change.diff) { mutableStateOf("") }
    val rowComments = remember(change.path, change.diff) { mutableStateMapOf<Int, Pair<String, String>>() }
    val addedWordBg = if (G.dark) G.success.copy(alpha = 0.36f) else G.success.copy(alpha = 0.24f)
    val removedWordBg = if (G.dark) G.danger.copy(alpha = 0.36f) else G.danger.copy(alpha = 0.24f)
    val isRealFilePath = remember(change.path) {
        val p = change.path.trim()
        p.isNotEmpty() && !p.startsWith("本轮汇总") && p != "代码变更"
    }
    val largeOverwrite = remember(added, removed, change.kind) { isLargeOverwriteDiff(added, removed, change.kind) }
    val firstLine = parsed.summary.firstChangedLine

    val cleanPath = change.path.trimStart('/')
    val slash = cleanPath.lastIndexOf('/')
    val dir = if (slash >= 0) cleanPath.substring(0, slash + 1) else ""
    val fileName = if (slash >= 0) cleanPath.substring(slash + 1) else cleanPath

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val codeFontSize = D.codeSize(11.5f)
    val codeLineHeight = D.codeSize(16.5f)
    val charWidthPx = remember(codeFontSize, density) {
        textMeasurer.measure("M", TextStyle(fontFamily = Mono, fontSize = codeFontSize)).size.width.coerceAtLeast(1)
    }
    val estimatedContentWidthPx = remember(parsed, visibleCount, charWidthPx, density, softWrap) {
        if (softWrap) 0
        else {
            val maxCols = estimateDiffMaxDisplayColumns(parsed, visibleCount)
            val padPx = with(density) { 26.dp.roundToPx() }
            maxCols * charWidthPx + padPx
        }
    }
    val hController = remember(change.diff) { SyncedHorizontalScrollController(estimatedContentWidthPx) }
    SideEffect {
        if (!softWrap) hController.updateEstimatedContentWidth(estimatedContentWidthPx)
    }
    LaunchedEffect(softWrap) {
        if (softWrap) hController.reset()
    }

    Surface(
        modifier.fillMaxWidth(),
        shape = D.shape(11.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, if (largeOverwrite) G.warning.copy(alpha = 0.55f) else G.border),
    ) {
        Column {
            val badge = when (change.kind) { "add" -> "新增"; "delete" -> "删除"; else -> "修改" }
            val kindFg = when (change.kind) { "add" -> G.success; "delete" -> G.danger; else -> G.accent }
            val kindBg = when (change.kind) { "add" -> G.successTint; "delete" -> G.dangerTint; else -> G.accentContainer }
            val headerBg = if (G.dark) G.surfaceElevated else G.surfaceSubtle
            val hasActions = parsed.size > 0 ||
                (isRealFilePath && diffActions?.onOpenInEditor != null && change.kind != "delete") ||
                (isRealFilePath && diffActions?.onRevertFile != null) ||
                change.diff.isNotBlank()

            Column(Modifier.fillMaxWidth().background(headerBg)) {
                // 第一行：文件类型 + 文件路径（始终拥有充足水平空间）+ 增删行数徽章
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SolIcon(fileDiffIcon(change.kind), contentDescription = null, tint = kindFg, modifier = Modifier.size(13.5.dp))
                    TagPill(badge, fg = kindFg, bg = kindBg)
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        if (dir.isNotEmpty()) {
                            Text(
                                dir,
                                style = SolTextRole.CodeCaption.style(),
                                color = G.inkSubtle,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Text(
                            fileName,
                            style = SolTextRole.Code.style(),
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (added > 0) {
                        Text(
                            "+$added",
                            style = SolTextRole.CodeCaption.style(),
                            fontWeight = FontWeight.SemiBold,
                            color = addedInk,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(D.shape(5.dp))
                                .background(addedBg)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    if (removed > 0) {
                        Text(
                            "-$removed",
                            style = SolTextRole.CodeCaption.style(),
                            fontWeight = FontWeight.SemiBold,
                            color = removedInk,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(D.shape(5.dp))
                                .background(removedBg)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                // 第二行：独立轻量操作条（换行/横滚 / 批注 / 编辑 / 撤回 / 复制），可横向滚动防窄屏挤压，杜绝文字竖排或被挤出屏幕
                if (hasActions) {
                    Hairline()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (parsed.size > 0) {
                            DiffHeaderActionChip(
                                label = if (softWrap) "自动换行" else "整块横滚",
                                icon = GaliaisIcons.WrapText,
                                fg = if (softWrap) G.accent else G.inkMuted,
                                bg = if (softWrap) G.accentContainer else G.surface,
                                onClick = { DiffDisplayPrefs.toggleSoftWrap(context) },
                            )
                        }
                        if (promptSender != null && parsed.size > 0) {
                            DiffHeaderActionChip(
                                label = if (rowComments.isNotEmpty()) "批注 ${rowComments.size}" else if (reviewMode) "批注中" else "批注",
                                icon = GaliaisIcons.Quote,
                                fg = if (reviewMode || rowComments.isNotEmpty()) G.accent else G.inkMuted,
                                bg = if (reviewMode || rowComments.isNotEmpty()) G.accentContainer else G.surface,
                                onClick = { reviewMode = !reviewMode; if (!reviewMode) activeCommentRow = null },
                            )
                        }
                        if (isRealFilePath && diffActions?.onOpenInEditor != null && change.kind != "delete") {
                            DiffHeaderActionChip(
                                label = "编辑",
                                icon = GaliaisIcons.Edit,
                                fg = G.accent,
                                bg = G.surface,
                                onClick = { diffActions.onOpenInEditor.invoke(change.path, firstLine) },
                            )
                        }
                        if (isRealFilePath && diffActions?.onRevertFile != null) {
                            DiffHeaderActionChip(
                                label = "撤回",
                                icon = GaliaisIcons.Undo,
                                fg = G.warning,
                                bg = G.surface,
                                onClick = { diffActions.onRevertFile.invoke(change.path) },
                            )
                        }
                        if (change.diff.isNotBlank()) {
                            DiffHeaderActionChip(
                                label = if (copied) "已复制" else "复制",
                                icon = if (copied) GaliaisIcons.Check else GaliaisIcons.Copy,
                                fg = if (copied) G.success else G.inkMuted,
                                bg = if (copied) G.successTint else G.surface,
                                onClick = {
                                    scope.launch {
                                        clipboard.setClipEntry(ClipData.newPlainText("diff", change.diff).toClipEntry())
                                        copied = true
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (largeOverwrite) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(G.warningTint)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(13.dp))
                    Text(
                        "改动较多，请核对新增 $added 行和删除 $removed 行",
                        style = SolTextRole.Caption.style(),
                        fontWeight = FontWeight.Medium,
                        color = G.ink,
                        modifier = Modifier.weight(1f),
                    )
                    if (isRealFilePath && diffActions?.onRevertFile != null) {
                        TagPill("回滚此文件", fg = G.warning, bg = G.surface, border = G.warning.copy(alpha = 0.45f), onClick = {
                            diffActions.onRevertFile.invoke(change.path)
                        })
                    }
                }
            }
            Hairline()
            val maxLineNo = parsed.summary.maxLineNumber
            val compactGutter = LocalConfiguration.current.screenWidthDp < 520
            val numDigits = remember(maxLineNo) { maxLineNo.toString().length.coerceAtLeast(3) }
            val numColWidth = if (compactGutter) (numDigits * 6.4f + 7f).dp else (numDigits * 6.6f + 8f).dp
            val signColWidth = 14.dp
            val gutterDividerOffset = 3.dp + (if (compactGutter) numColWidth else numColWidth * 2) + signColWidth
            val dividerColor = G.border.copy(alpha = 0.65f)
            val scrollTrackColor = if (G.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.07f)
            val scrollThumbColor = if (G.dark) Color.White.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.28f)
            val bottomPad = if (!softWrap) 10.dp else 4.dp
            val renderDiffRow: @Composable (Int) -> Unit = { row ->
                DiffRowItem(
                    parsed = parsed,
                    row = row,
                    filePath = change.path,
                    softWrap = softWrap,
                    compactGutter = compactGutter,
                    numColWidth = numColWidth,
                    signColWidth = signColWidth,
                    gutterDividerOffset = gutterDividerOffset,
                    dividerColor = dividerColor,
                    codeFontSize = codeFontSize,
                    codeLineHeight = codeLineHeight,
                    addedBg = addedBg,
                    addedInk = addedInk,
                    removedBg = removedBg,
                    removedInk = removedInk,
                    hunkBg = hunkBg,
                    hunkInk = hunkInk,
                    addedWordBg = addedWordBg,
                    removedWordBg = removedWordBg,
                    hController = hController,
                    reviewMode = reviewMode,
                    existingNote = rowComments[row]?.second,
                    isActiveComment = activeCommentRow == row,
                    commentDraft = commentDraft,
                    onToggleCommentRow = {
                        activeCommentRow = if (activeCommentRow == row) null else row
                        commentDraft = rowComments[row]?.second.orEmpty()
                    },
                    onOpenExistingComment = {
                        activeCommentRow = row
                        commentDraft = rowComments[row]?.second.orEmpty()
                    },
                    onCommentDraftChange = { commentDraft = it },
                    onDeleteComment = {
                        rowComments.remove(row)
                        activeCommentRow = null
                    },
                    onCancelComment = { activeCommentRow = null },
                    onSaveComment = { loc, note ->
                        rowComments[row] = loc to note
                        activeCommentRow = null
                    },
                )
            }
            if (visibleCount > 0) {
                val viewportMod = (if (fillAvailableHeight) Modifier.fillMaxWidth().weight(1f, fill = false) else Modifier.fillMaxWidth())
                    .syncedHorizontalContainer(
                        controller = hController,
                        enabled = !softWrap,
                        gutterDividerOffset = gutterDividerOffset,
                        surfaceColor = G.surface,
                        isDark = G.dark,
                        trackColor = scrollTrackColor,
                        thumbColor = scrollThumbColor,
                    )
                Box(viewportMod) {
                    if (!fillAvailableHeight && visibleCount <= 32) {
                        Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = bottomPad)) {
                            for (row in 0 until visibleCount) renderDiffRow(row)
                        }
                    } else {
                        val listMod = if (fillAvailableHeight) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.fillMaxWidth().heightIn(max = if (expanded) 460.dp else 260.dp)
                        }
                        LazyColumn(
                            modifier = listMod,
                            contentPadding = PaddingValues(top = 4.dp, bottom = bottomPad),
                        ) {
                            items(visibleCount, key = { it }, contentType = { "diff-row" }) { row -> renderDiffRow(row) }
                        }
                    }
                }
            }
            if (rowComments.isNotEmpty() && promptSender != null) {
                Hairline()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(G.accentContainer.copy(alpha = 0.5f))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("已添加 ${rowComments.size} 条行级批注", style = SolTextRole.Supporting.style(), fontWeight = FontWeight.Medium, color = G.accent, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    CompactActionButton("发送给 Agent", primary = true, onClick = {
                        val msg = buildString {
                            append("请根据以下针对 `${change.path}` 的行级代码评审意见进行修改：\n")
                            rowComments.toSortedMap().values.forEach { (loc, note) ->
                                append("- $loc: $note\n")
                            }
                        }.trim()
                        promptSender(msg)
                        rowComments.clear()
                        reviewMode = false
                    })
                }
            }
            if (!fillAvailableHeight && parsed.size > initialLimit) {
                Hairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(G.surfaceSubtle.copy(alpha = 0.7f))
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (expanded) "收起至前 $initialLimit 行" else "展开全部 ${parsed.size} 行差异",
                        style = SolTextRole.Supporting.style(),
                        fontWeight = FontWeight.Medium,
                        color = G.accent,
                    )
                }
            }
            if (parsed.size == 0) Text("暂无改动", style = SolTextRole.Supporting.style(), color = G.inkMuted, modifier = Modifier.padding(10.dp))
        }
    }
}

@Composable
private fun DiffRowItem(
    parsed: IndexedDiff,
    row: Int,
    filePath: String,
    softWrap: Boolean,
    compactGutter: Boolean,
    numColWidth: Dp,
    signColWidth: Dp,
    gutterDividerOffset: Dp,
    dividerColor: Color,
    codeFontSize: androidx.compose.ui.unit.TextUnit,
    codeLineHeight: androidx.compose.ui.unit.TextUnit,
    addedBg: Color,
    addedInk: Color,
    removedBg: Color,
    removedInk: Color,
    hunkBg: Color,
    hunkInk: Color,
    addedWordBg: Color,
    removedWordBg: Color,
    hController: SyncedHorizontalScrollController,
    reviewMode: Boolean,
    existingNote: String?,
    isActiveComment: Boolean,
    commentDraft: String,
    onToggleCommentRow: () -> Unit,
    onOpenExistingComment: () -> Unit,
    onCommentDraftChange: (String) -> Unit,
    onDeleteComment: () -> Unit,
    onCancelComment: () -> Unit,
    onSaveComment: (loc: String, note: String) -> Unit,
) {
    val line = remember(parsed, row) { parsed[row] }
    val highlightSpan = remember(parsed, row) { pairedInlineHighlightForRow(parsed, row) }
    val (bg, fg, stripe) = when (line.kind) {
        '+' -> Triple(addedBg, addedInk, G.success)
        '-' -> Triple(removedBg, removedInk, G.danger)
        '@' -> Triple(hunkBg, hunkInk, G.accent)
        else -> Triple(Color.Transparent, G.ink, Color.Transparent)
    }
    val wordHiBg = when (line.kind) {
        '+' -> addedWordBg
        '-' -> removedWordBg
        else -> Color.Transparent
    }
    val lineLabel = when {
        line.newNumber != null -> "L${line.newNumber}"
        line.oldNumber != null -> "旧L${line.oldNumber}"
        else -> "行${row + 1}"
    }
    val numFontSize = D.codeSize(10f)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(bg)
                .then(
                    if (reviewMode && line.kind != '@') Modifier.clickable(onClick = onToggleCommentRow)
                    else Modifier,
                )
                .drawBehind {
                    if (stripe != Color.Transparent) {
                        drawRect(color = stripe, size = Size(3.dp.toPx(), size.height))
                    }
                    drawRect(
                        color = dividerColor,
                        topLeft = Offset(gutterDividerOffset.toPx(), 0f),
                        size = Size(0.75.dp.toPx(), size.height),
                    )
                }
                .padding(start = 3.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (line.kind == '@') {
                val hunkGutterWidth = (gutterDividerOffset - 3.dp).coerceAtLeast(24.dp)
                Text(
                    text = "···",
                    fontFamily = Mono,
                    fontSize = numFontSize,
                    lineHeight = codeLineHeight,
                    color = hunkInk.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.width(hunkGutterWidth).padding(vertical = 4.dp),
                )
                Text(
                    text = line.text,
                    fontFamily = Mono,
                    fontSize = D.codeSize(11f),
                    lineHeight = codeLineHeight,
                    fontWeight = FontWeight.Medium,
                    color = hunkInk,
                    softWrap = softWrap,
                    maxLines = if (softWrap) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 7.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                )
            } else {
                val numColor = when {
                    existingNote != null -> G.accent
                    line.kind == '+' -> addedInk.copy(alpha = 0.72f)
                    line.kind == '-' -> removedInk.copy(alpha = 0.72f)
                    else -> G.inkSubtle
                }
                if (compactGutter) {
                    val displayNo = when (line.kind) {
                        '-' -> line.oldNumber
                        else -> line.newNumber ?: line.oldNumber
                    }
                    Text(
                        text = displayNo?.toString() ?: "",
                        fontFamily = Mono,
                        fontSize = numFontSize,
                        lineHeight = codeLineHeight,
                        fontWeight = if (existingNote != null) FontWeight.SemiBold else FontWeight.Normal,
                        color = numColor,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(numColWidth).padding(start = 3.dp, end = 2.dp, top = 1.5.dp, bottom = 1.5.dp),
                    )
                } else {
                    Text(
                        text = line.oldNumber?.toString() ?: "",
                        fontFamily = Mono,
                        fontSize = numFontSize,
                        lineHeight = codeLineHeight,
                        color = if (line.kind == '-') removedInk.copy(alpha = 0.72f) else G.inkSubtle,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(numColWidth).padding(horizontal = 3.dp, vertical = 1.5.dp),
                    )
                    Text(
                        text = line.newNumber?.toString() ?: "",
                        fontFamily = Mono,
                        fontSize = numFontSize,
                        lineHeight = codeLineHeight,
                        fontWeight = if (existingNote != null) FontWeight.SemiBold else FontWeight.Normal,
                        color = numColor,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(numColWidth).padding(end = 3.dp, top = 1.5.dp, bottom = 1.5.dp),
                    )
                }
                val sign = when (line.kind) {
                    '+' -> "+"
                    '-' -> "-"
                    else -> ""
                }
                Text(
                    text = sign,
                    fontFamily = Mono,
                    fontSize = codeFontSize,
                    lineHeight = codeLineHeight,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(signColWidth).padding(vertical = 1.5.dp),
                )
                if (line.text.length > 8_000) {
                    CodeContent(
                        AnnotatedString(line.text, SpanStyle(color = fg)),
                        modifier = Modifier.weight(1f),
                        baseSize = 11.5f,
                        contentPadding = 4.dp,
                        softWrap = true,
                    )
                } else {
                    val styledLine = remember(line.text, highlightSpan, wordHiBg) {
                        if (highlightSpan == null || wordHiBg == Color.Transparent) {
                            AnnotatedString(line.text)
                        } else {
                            buildAnnotatedString {
                                append(line.text)
                                val s = highlightSpan.first.coerceIn(0, length)
                                val e = (highlightSpan.last + 1).coerceIn(s, length)
                                if (e > s) addStyle(SpanStyle(background = wordHiBg, fontWeight = FontWeight.SemiBold), s, e)
                            }
                        }
                    }
                    val forceWrap = softWrap || line.text.length > MAX_SYNC_PAN_LINE_CHARS
                    if (forceWrap) {
                        Text(
                            text = styledLine,
                            fontFamily = Mono,
                            fontSize = codeFontSize,
                            lineHeight = codeLineHeight,
                            color = fg,
                            softWrap = true,
                            modifier = Modifier.weight(1f).padding(start = 7.dp, end = 10.dp, top = 1.5.dp, bottom = 1.5.dp),
                        )
                    } else {
                        Box(Modifier.weight(1f).syncedHorizontalViewport(hController)) {
                            Text(
                                text = styledLine,
                                fontFamily = Mono,
                                fontSize = codeFontSize,
                                lineHeight = codeLineHeight,
                                color = fg,
                                softWrap = false,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 7.dp, end = 16.dp, top = 1.5.dp, bottom = 1.5.dp),
                            )
                        }
                    }
                }
            }
        }
        if (existingNote != null && !isActiveComment) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(G.accentContainer.copy(alpha = 0.65f))
                    .clickable(onClick = onOpenExistingComment)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("批注 $lineLabel", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
                Text(existingNote, style = SolTextRole.Caption.style(), color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        if (isActiveComment) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(G.surfaceSubtle)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GaliaisTextField(
                    value = commentDraft,
                    onValueChange = onCommentDraftChange,
                    placeholder = { Text("输入对 ${filePath.substringAfterLast('/')} $lineLabel 的修改意见…") },
                    singleLine = false,
                    maxLines = 3,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                SolActionStrip(spacing = 6.dp) {
                    if (existingNote != null) {
                        SolButton(
                            text = "删除",
                            onClick = onDeleteComment,
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Danger,
                            size = SolSize.Sm,
                        )
                    }
                    SolButton(
                        text = "取消",
                        onClick = onCancelComment,
                        variant = SolButtonVariant.Tonal,
                        tone = SolTone.Neutral,
                        size = SolSize.Sm,
                    )
                    SolButton(
                        text = "保存批注",
                        enabled = commentDraft.isNotBlank(),
                        onClick = { onSaveComment("$lineLabel · ${line.text.trim().take(60)}", commentDraft.trim()) },
                        variant = SolButtonVariant.Solid,
                        tone = SolTone.Accent,
                        size = SolSize.Sm,
                    )
                }
            }
        }
    }
}

/** 轻量行级 Pair<Char, String> Diff 视图（供双文件对比弹窗与编辑器 3-Way 冲突 Diff 共用），支持整块同步横滚与一键自动换行。 */
@Composable
internal fun LinePairDiffBox(
    lines: List<Pair<Char, String>>,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 440.dp,
    emptyText: String = "两个文件内容完全一致。",
    loading: Boolean = false,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { DiffDisplayPrefs.hydrateIfNeeded(context) }
    val softWrap = DiffDisplayPrefs.softWrap

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val codeFontSize = D.codeSize(11f)
    val codeLineHeight = D.codeSize(16f)
    val numFontSize = D.codeSize(9.5f)
    val charWidthPx = remember(codeFontSize, density) {
        textMeasurer.measure("M", TextStyle(fontFamily = Mono, fontSize = codeFontSize)).size.width.coerceAtLeast(1)
    }
    val (addedCount, removedCount) = remember(lines) {
        var a = 0; var r = 0
        for ((p, _) in lines) {
            if (p == '+') a++ else if (p == '-') r++
        }
        a to r
    }
    val estimatedWidthPx = remember(lines, charWidthPx, density, softWrap) {
        if (softWrap) 0
        else estimatePairDiffMaxDisplayColumns(lines) * charWidthPx + with(density) { 26.dp.roundToPx() }
    }
    val hController = remember(lines) { SyncedHorizontalScrollController(estimatedWidthPx) }
    SideEffect {
        if (!softWrap) hController.updateEstimatedContentWidth(estimatedWidthPx)
    }
    LaunchedEffect(softWrap) {
        if (softWrap) hController.reset()
    }

    val numDigits = remember(lines.size) { lines.size.coerceAtLeast(1).toString().length.coerceAtLeast(2) }
    val numColWidth = (numDigits * 6.4f + 7f).dp
    val signColWidth = 14.dp
    val gutterDividerOffset = 3.dp + numColWidth + signColWidth
    val dividerColor = G.codeBorder.copy(alpha = 0.7f)
    val addedBg = G.diffAddedBg; val addedInk = G.diffAddedInk
    val removedBg = G.diffRemovedBg; val removedInk = G.diffRemovedInk
    val addedWordBg = if (G.dark) G.success.copy(alpha = 0.36f) else G.success.copy(alpha = 0.24f)
    val removedWordBg = if (G.dark) G.danger.copy(alpha = 0.36f) else G.danger.copy(alpha = 0.24f)
    val scrollTrackColor = if (G.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.07f)
    val scrollThumbColor = if (G.dark) Color.White.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.28f)
    val bottomPad = if (!softWrap) 10.dp else 4.dp

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.codeShape,
        color = G.codeBg,
        border = BorderStroke(D.borderWidth, G.codeBorder),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(G.codeHeader)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (addedCount > 0) {
                    Text(
                        "+$addedCount",
                        style = SolTextRole.CodeCaption.style(),
                        fontWeight = FontWeight.SemiBold,
                        color = addedInk,
                        modifier = Modifier.clip(D.shape(5.dp)).background(addedBg).padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                if (removedCount > 0) {
                    Text(
                        "-$removedCount",
                        style = SolTextRole.CodeCaption.style(),
                        fontWeight = FontWeight.SemiBold,
                        color = removedInk,
                        modifier = Modifier.clip(D.shape(5.dp)).background(removedBg).padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                Text(
                    text = if (loading) "正在计算差异…" else "${lines.size} 行",
                    style = SolTextRole.CodeCaption.style(),
                    color = G.codeMuted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                DiffHeaderActionChip(
                    label = if (softWrap) "自动换行" else "整块横滚",
                    icon = GaliaisIcons.WrapText,
                    fg = if (softWrap) G.accent else G.inkMuted,
                    bg = if (softWrap) G.accentContainer else G.surface,
                    onClick = { DiffDisplayPrefs.toggleSoftWrap(context) },
                )
            }
            Hairline()
            if (loading) {
                Text("正在计算差异…", color = G.codeMuted, style = SolTextRole.Supporting.style(), modifier = Modifier.padding(12.dp))
            } else if (lines.isEmpty()) {
                Text(emptyText, color = G.codeMuted, style = SolTextRole.Supporting.style(), modifier = Modifier.padding(12.dp))
            } else {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .syncedHorizontalContainer(
                            controller = hController,
                            enabled = !softWrap,
                            gutterDividerOffset = gutterDividerOffset,
                            surfaceColor = G.codeBg,
                            isDark = G.dark,
                            trackColor = scrollTrackColor,
                            thumbColor = scrollThumbColor,
                        ),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight),
                        contentPadding = PaddingValues(top = 4.dp, bottom = bottomPad),
                    ) {
                        items(lines.size, key = { it }, contentType = { "pair-diff-line" }) { idx ->
                            val (prefix, text) = lines[idx]
                            val highlightSpan = remember(lines, idx) { pairedInlineHighlightForPairRow(lines, idx) }
                            val (bg, fg, stripe) = when (prefix) {
                                '+' -> Triple(addedBg, addedInk, G.success)
                                '-' -> Triple(removedBg, removedInk, G.danger)
                                else -> Triple(Color.Transparent, G.codeMuted, Color.Transparent)
                            }
                            val wordHiBg = when (prefix) {
                                '+' -> addedWordBg
                                '-' -> removedWordBg
                                else -> Color.Transparent
                            }
                            val styled = remember(text, highlightSpan, wordHiBg) {
                                if (highlightSpan == null || wordHiBg == Color.Transparent) {
                                    AnnotatedString(text)
                                } else {
                                    buildAnnotatedString {
                                        append(text)
                                        val s = highlightSpan.first.coerceIn(0, length)
                                        val e = (highlightSpan.last + 1).coerceIn(s, length)
                                        if (e > s) addStyle(SpanStyle(background = wordHiBg, fontWeight = FontWeight.SemiBold), s, e)
                                    }
                                }
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(bg)
                                    .drawBehind {
                                        if (stripe != Color.Transparent) {
                                            drawRect(color = stripe, size = Size(3.dp.toPx(), size.height))
                                        }
                                        drawRect(
                                            color = dividerColor,
                                            topLeft = Offset(gutterDividerOffset.toPx(), 0f),
                                            size = Size(0.75.dp.toPx(), size.height),
                                        )
                                    }
                                    .padding(start = 3.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = (idx + 1).toString(),
                                    fontFamily = Mono,
                                    fontSize = numFontSize,
                                    lineHeight = codeLineHeight,
                                    color = if (prefix == '+' || prefix == '-') fg.copy(alpha = 0.72f) else G.codeMuted.copy(alpha = 0.7f),
                                    textAlign = TextAlign.End,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.width(numColWidth).padding(start = 3.dp, end = 2.dp, top = 1.5.dp, bottom = 1.5.dp),
                                )
                                Text(
                                    text = if (prefix == '+' || prefix == '-') prefix.toString() else "",
                                    fontFamily = Mono,
                                    fontSize = codeFontSize,
                                    lineHeight = codeLineHeight,
                                    fontWeight = FontWeight.SemiBold,
                                    color = fg,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.width(signColWidth).padding(vertical = 1.5.dp),
                                )
                                if (softWrap || text.length > MAX_SYNC_PAN_LINE_CHARS) {
                                    Text(
                                        text = styled,
                                        fontFamily = Mono,
                                        fontSize = codeFontSize,
                                        lineHeight = codeLineHeight,
                                        color = fg,
                                        softWrap = true,
                                        modifier = Modifier.weight(1f).padding(start = 7.dp, end = 10.dp, top = 1.5.dp, bottom = 1.5.dp),
                                    )
                                } else {
                                    Box(Modifier.weight(1f).syncedHorizontalViewport(hController)) {
                                        Text(
                                            text = styled,
                                            fontFamily = Mono,
                                            fontSize = codeFontSize,
                                            lineHeight = codeLineHeight,
                                            color = fg,
                                            softWrap = false,
                                            maxLines = 1,
                                            modifier = Modifier.padding(start = 7.dp, end = 16.dp, top = 1.5.dp, bottom = 1.5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffHeaderActionChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    fg: Color,
    bg: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = D.shape(6.dp),
        color = bg,
        border = BorderStroke(D.hairline, G.border.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SolIcon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(11.5.dp))
            Text(
                text = label,
                style = SolTextRole.Caption.style(),
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
