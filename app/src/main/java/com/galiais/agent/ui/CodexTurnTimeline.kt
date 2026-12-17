package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.ds.solPressScale
import com.galiais.agent.ui.ds.solVerticalScrollFade
import com.galiais.agent.engine.extractArtifactsFromItems
import com.galiais.agent.engine.isMidTurnTraceNotice
import com.galiais.agent.engine.isSyntheticNonUserTimelineMessage
import com.galiais.agent.engine.normalizeSoftErrorTimelineItems
import com.galiais.agent.engine.stripSoftErrorPrefix
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val TIMELINE_WS_RE = Regex("\\s+")

/** 单文件变更汇总（按路径去重合并）。 */
@Immutable
data class FileChangeSummary(
    val path: String,
    val added: Int,
    val removed: Int,
    val diffs: List<FileDiff>,
)

@Immutable
internal data class EditedFilesPartition(
    val primary: List<FileChangeSummary>,
    val inlineOverflow: List<FileChangeSummary>,
    val remainingInOverviewCount: Int,
)

/** Keep inline composition bounded; the searchable overview owns the remaining files. */
internal fun partitionEditedFiles(
    files: List<FileChangeSummary>,
    primaryLimit: Int = 3,
    inlineOverflowLimit: Int = 12,
): EditedFilesPartition {
    require(primaryLimit >= 0) { "primaryLimit must be non-negative" }
    require(inlineOverflowLimit >= 0) { "inlineOverflowLimit must be non-negative" }
    val primaryCount = minOf(files.size, primaryLimit)
    val inlineCount = minOf(files.size - primaryCount, inlineOverflowLimit)
    val inlineEnd = primaryCount + inlineCount
    return EditedFilesPartition(
        primary = files.take(primaryCount),
        inlineOverflow = files.subList(primaryCount, inlineEnd).toList(),
        remainingInOverviewCount = files.size - inlineEnd,
    )
}

/** Codex 风格轮次分组模型：将一轮的用户消息、可折叠执行轨迹、内联交互组件、最终答复与变更文件汇总打包。 */
@Immutable
data class TurnBlock(
    val id: String,
    val userMessage: TimelineItem.UserMessage?,
    val traceItems: List<TimelineItem>,
    val planItems: List<TimelineItem.Plan> = emptyList(),
    val receipts: List<TimelineItem.InteractionReceipt> = emptyList(),
    val visualToolCalls: List<TimelineItem.ToolCall> = emptyList(),
    val finalMessage: TimelineItem.AgentMessage?,
    val trailingNotices: List<TimelineItem.Notice>,
    val editedFiles: List<FileChangeSummary>,
    val durationMs: Long?,
    val inProgress: Boolean,
    val questionMessages: List<TimelineItem.AgentMessage> = emptyList(),
    val finalMessageChunks: List<Pair<Int, String>> = finalMessage?.let { msg ->
        if (msg.text.length > 1800) {
            val maxFreeze = if (msg.streaming) StreamRevealProgressRegistry.maxRevealed(msg.id) else Int.MAX_VALUE
            splitMarkdownVirtualChunksIndexed(msg.text, maxFreezeOffset = maxFreeze)
        } else {
            listOf(0 to msg.text)
        }
    }.orEmpty(),
)

// Keep the shared property name so all timeline callers follow the selected density.
internal val ChatTimelineItemSpacing: Dp
    @Composable get() = D.space(6.dp)

private val VISUAL_TOOL_NAMES = setOf("show_widget", "visualize", "render_artifact", "create_artifact")

private fun isVisualToolCallWithArtifact(item: TimelineItem): Boolean =
    item is TimelineItem.ToolCall && item.status != ItemStatus.FAILED && item.name in VISUAL_TOOL_NAMES &&
        extractArtifactsFromItems(listOf(item)).isNotEmpty()

internal fun TimelineItem.isFailedExecution(): Boolean = when (this) {
    is TimelineItem.CommandRun -> status == ItemStatus.FAILED ||
        (status == ItemStatus.COMPLETED && exitCode != null && exitCode != 0)
    is TimelineItem.FileEdit -> status == ItemStatus.FAILED
    is TimelineItem.ToolCall -> status == ItemStatus.FAILED
    is TimelineItem.Delegation -> status == ItemStatus.FAILED
    else -> false
}

/** 供 LazyColumn 使用的稳定回调聚合体，避免在非 Composable 的 LazyListScope 中反复分配闭包触发整屏重组。 */
@Stable
class ChatTimelineActions(
    val onOpenConversation: (ConversationKey) -> Unit,
    val onCancelDelegation: (String) -> Unit,
    val onQuote: ((String) -> Unit)?,
    val onEditResend: ((TimelineItem.UserMessage) -> Unit)? = null,
    val onRegenerate: ((TimelineItem.UserMessage) -> Unit)? = null,
    val onUndoTurn: ((TimelineItem.UserMessage) -> Unit)? = null,
    val onRewindFiles: ((TimelineItem.UserMessage) -> Unit)? = null,
    val onForkAt: ((TimelineItem.UserMessage) -> Unit)? = null,
    val onInspectDiffs: (List<FileDiff>) -> Unit,
    val onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    val onInspectSubagent: ((SubagentInspectTarget?) -> Unit)? = null,
    val onApprovePlan: ((TimelineItem.Plan) -> Unit)? = null,
    val onRevisePlan: ((TimelineItem.Plan, String) -> Unit)? = null,
)

/**
 * 复用内容和状态相同的轮次，只为变化的轮次保留新的条目快照。
 */
class TurnBlockIncrementalCache {
    private data class CachedTurn(
        val id: String,
        val user: TimelineItem.UserMessage?,
        val body: List<TimelineItem>,
        val durationMs: Long?,
        val inProgress: Boolean,
        val block: TurnBlock,
    )

    private var previous: Map<String, CachedTurn> = emptyMap()

    @Synchronized
    fun group(
        items: List<TimelineItem>,
        turnDurations: Map<String, Long>,
        running: Boolean,
        checkCancelled: () -> Unit = {},
    ): List<TurnBlock> {
        val visibleItems = if (items.any {
                it is TimelineItem.UserMessage &&
                    it.images.isEmpty() &&
                    it.imageCount == 0 &&
                    it.documents.isEmpty() &&
                    isSyntheticNonUserTimelineMessage(it.text)
            }
        ) {
            items.filterNot {
                it is TimelineItem.UserMessage &&
                    it.images.isEmpty() &&
                    it.imageCount == 0 &&
                    it.documents.isEmpty() &&
                    isSyntheticNonUserTimelineMessage(it.text)
            }
        } else {
            items
        }
        if (visibleItems.isEmpty()) {
            previous = emptyMap()
            return emptyList()
        }
        val cap = maxOf(previous.size, 8)
        val nextCache = HashMap<String, CachedTurn>(cap)
        val out = ArrayList<TurnBlock>(cap)
        var cursor = 0
        while (cursor < visibleItems.size) {
            checkCancelled()
            val idx = out.size
            val user = visibleItems[cursor] as? TimelineItem.UserMessage
            if (user != null) cursor++
            val start = cursor
            while (cursor < visibleItems.size && visibleItems[cursor] !is TimelineItem.UserMessage) cursor++
            val inProgress = running && cursor == visibleItems.size
            val durMs = user?.durationMs
                ?: user?.turnId?.let { turnDurations[it] }
                ?: user?.id?.let { turnDurations[it] }
            val stableId = user?.id
                ?: visibleItems.getOrNull(start)?.id?.let { "turn-head-$it" }
                ?: "turn-head-$idx"
            val prev = previous[stableId]
            val turn = if (prev != null && (prev.user === user || prev.user == user) && prev.inProgress == inProgress &&
                prev.durationMs == durMs && prev.body.size == cursor - start &&
                prev.body.indices.all {
                    val cached = prev.body[it]
                    val current = visibleItems[start + it]
                    cached === current || cached == current
                }
            ) {
                prev
            } else {
                val body = visibleItems.subList(start, cursor).toList()
                CachedTurn(stableId, user, body, durMs, inProgress, buildSingleTurnBlock(stableId, user, body, durMs, inProgress))
            }
            nextCache[stableId] = turn
            out += turn.block
        }
        previous = nextCache
        return out
    }
}

private fun buildSingleTurnBlock(
    stableId: String,
    user: TimelineItem.UserMessage?,
    body: List<TimelineItem>,
    durMs: Long?,
    inProgress: Boolean,
): TurnBlock {
    // 清理空推理摘要块（GPT/Claude 省略摘要时常产生空占位，不应展示空白折叠行），并兜底将未归类的软错误正文升格为错误卡片
    val cleaned = normalizeSoftErrorTimelineItems(
        body.filterNot { it is TimelineItem.Reasoning && it.summaryText.isBlank() && !it.streaming },
        allTurns = true,
    )

    val finalCandidate: TimelineItem.AgentMessage? = run {
        val msgs = cleaned.filterIsInstance<TimelineItem.AgentMessage>().filter { it.questions.isEmpty() }
        val explicitFinal = msgs.lastOrNull { it.phase == "final_answer" && (it.text.isNotBlank() || it.streaming) }
        if (explicitFinal != null) explicitFinal
        else {
            val lastMsg = msgs.lastOrNull { it.text.isNotBlank() || it.streaming }
            if (lastMsg == null) null
            else {
                val lastMsgIdx = cleaned.indexOfLast { it.id == lastMsg.id }
                val hasWorkAfter = cleaned.drop(lastMsgIdx + 1).any {
                    it is TimelineItem.CommandRun || it is TimelineItem.FileEdit || it is TimelineItem.ToolCall || it is TimelineItem.Delegation
                }
                if (!hasWorkAfter && lastMsg.phase != "commentary") lastMsg
                else null
            }
        }
    }

    // 仅将真正位于轮次末端的致命报错提升到 trailingNotices（底部红色告警卡）；
    // 轮次执行过程中产生的后台任务通知、单次权限/Hook 拦截或后续仍有继续执行步骤的通知一律留在 traceItems 原始时间位，
    // 防止长任务期间底部堆积成片红框、顺序倒置或把最终成功的轮次误标为失败。
    val trailingNotices = run {
        // 从尾部一次反向扫描：只有位于末尾（其后没有任何执行/思考/正文工作项）的错误 Notice 才提升到底部告警卡，避免 O(N²)。
        val out = ArrayList<TimelineItem.Notice>()
        var workAfter = false
        for (idx in cleaned.indices.reversed()) {
            val item = cleaned[idx]
            when {
                item is TimelineItem.Notice && item.error && !isMidTurnTraceNotice(item) -> if (!workAfter) out += item
                item is TimelineItem.CommandRun || item is TimelineItem.FileEdit ||
                    item is TimelineItem.ToolCall || item is TimelineItem.Delegation ||
                    item is TimelineItem.Reasoning ||
                    (item is TimelineItem.AgentMessage && (item.text.isNotBlank() || item.streaming)) -> workAfter = true
            }
        }
        out.reverse()
        out
    }
    val planItems = cleaned.filterIsInstance<TimelineItem.Plan>().filter { it.text.isNotBlank() || it.streaming }
    val visualTools = cleaned.filter(::isVisualToolCallWithArtifact).filterIsInstance<TimelineItem.ToolCall>()
    val questionMessages = cleaned.filterIsInstance<TimelineItem.AgentMessage>().filter { it.questions.isNotEmpty() }
    val nonTraceIds = buildSet {
        questionMessages.forEach { add(it.id) }
        finalCandidate?.id?.let(::add)
        trailingNotices.forEach { add(it.id) }
        planItems.forEach { add(it.id) }
        visualTools.forEach { add(it.id) }
    }
    val lastTraceWorkIdx = cleaned.indexOfLast { it !is TimelineItem.InteractionReceipt && it.id !in nonTraceIds }
    // 执行中或后续仍有思考/工具/编辑步骤的表单与提问回执，必须保留在 traceItems 原始时间位，
    // 绝不能被提到整个执行轨迹之后导致提交后一直挂在最底部；仅在轮次结束且其后无更多执行步骤时浮出到折叠轨迹外。
    val receipts = if (inProgress) {
        emptyList()
    } else {
        cleaned.withIndex()
            .filter { (idx, item) -> item is TimelineItem.InteractionReceipt && idx > lastTraceWorkIdx }
            .map { it.value as TimelineItem.InteractionReceipt }
    }
    val excludedIds = buildSet {
        addAll(nonTraceIds)
        receipts.forEach { add(it.id) }
    }
    val traceItems = cleaned.filterNot { it.id in excludedIds }

    val byPath = linkedMapOf<String, MutableList<FileDiff>>()
    for (it in cleaned) {
        if (it is TimelineItem.FileEdit) {
            for (c in it.changes) {
                byPath.getOrPut(c.path) { mutableListOf() } += c
            }
        }
    }
    val editedFiles = byPath.map { (path, diffs) ->
        var add = 0
        var rem = 0
        for (d in diffs) {
            val (a, r) = diffStats(d.diff)
            add += a
            rem += r
        }
        FileChangeSummary(path = path, added = add, removed = rem, diffs = diffs)
    }

    return TurnBlock(
        id = stableId,
        userMessage = user,
        traceItems = traceItems,
        planItems = planItems,
        receipts = receipts,
        visualToolCalls = visualTools,
        finalMessage = finalCandidate,
        questionMessages = questionMessages,
        trailingNotices = trailingNotices,
        editedFiles = editedFiles,
        durationMs = durMs,
        inProgress = inProgress,
    )
}

/** 将平铺的时间线条目归组为 Codex 风格轮次块，自动区分过程旁白（commentary）与最终答复（final_answer）。 */
fun groupIntoTurnBlocks(
    items: List<TimelineItem>,
    turnDurations: Map<String, Long>,
    running: Boolean,
): List<TurnBlock> {
    if (items.isEmpty()) return emptyList()
    return TurnBlockIncrementalCache().group(items, turnDurations, running)
}

fun formatTurnDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(1L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return when {
        min >= 60L -> "${min / 60L}小时 ${min % 60L}分钟"
        min > 0L -> if (sec > 0L) "${min}分钟 ${sec}秒" else "${min}分钟"
        else -> "${sec}秒"
    }
}

/**
 * 将长篇 Markdown 文本按安全块边界（共用统一 CommonMark 分块器，完整保护围栏长度、缩进续行、有序列表、数学块、表格与 `<antArtifact>`）
 * 切分为 ~1.2KB 虚拟化块，并附带每块在原文中的精确字符起始偏移。
 * 流式模式下通过 [maxFreezeOffset] 确保仅冻结已被揭示偏移越过的前置块，杜绝未揭示字符提前静态化突现。
 */
internal fun splitMarkdownVirtualChunksIndexed(
    text: String,
    targetChunkChars: Int = 1200,
    maxFreezeOffset: Int = Int.MAX_VALUE,
): List<Pair<Int, String>> = splitMarkdownSafeChunksIndexed(
    text = text,
    targetChunkChars = targetChunkChars,
    minTextLengthToSplit = targetChunkChars + 601,
    maxFreezeOffset = maxFreezeOffset,
    includeTrailingTail = true,
)

internal fun splitMarkdownVirtualChunks(text: String, targetChunkChars: Int = 1200): List<String> =
    splitMarkdownVirtualChunksIndexed(text, targetChunkChars).map { it.second }

/**
 * 细粒度铺平单轮 LazyColumn 项：
 * 将用户气泡、执行轨迹、内联组件、长回复虚拟化切片、变更汇总拆分为独立 key 的 LazyColumn 子项，
 * 并通过 [ChatTimelineActions] 将每项闭包收敛到 @Composable 内部，杜绝非 Composable 作用域闭包抖动。
 */
fun LazyListScope.turnBlockItems(
    block: TurnBlock,
    activeTurnStartedAt: Long?,
    expandByDefault: Boolean,
    cwd: String? = null,
    focusText: String? = null,
    editingUserMessageId: String? = null,
    awaitingApproval: Boolean = false,
    enablePlanActions: Boolean = false,
    showExecutionPlanOutput: Boolean = true,
    traceExpanded: Boolean,
    onTraceExpansionChange: (String, Boolean) -> Unit,
    actions: ChatTimelineActions,
    expandedContentMaxHeight: Dp? = null,
    /** 定高折叠区的滚动状态回报：true=在底部（恢复整页跟随），false=手动滑到别处（暂停跟随）。 */
    onTraceFollowChange: ((Boolean) -> Unit)? = null,
) {
    val editableUser = block.userMessage?.takeIf { !it.id.startsWith("steer-") }
    block.userMessage?.let { user ->
        val canEdit = editableUser != null
        val canRetry = canEdit && (user.text.isNotBlank() || user.imageCount > 0 || user.images.isNotEmpty())
        item(key = "u-${block.id}-${user.id}", contentType = "user_msg") {
            val editCb = remember(canEdit, user, actions.onEditResend) {
                if (canEdit && actions.onEditResend != null) ({ actions.onEditResend.invoke(user) }) else null
            }
            val retryCb = remember(canRetry, user, actions.onRegenerate) {
                if (canRetry && actions.onRegenerate != null) ({ actions.onRegenerate.invoke(user) }) else null
            }
            val revertCb: ((String) -> Unit)? = remember(canEdit, user, actions.onUndoTurn) {
                if (canEdit && actions.onUndoTurn != null) ({ _: String -> actions.onUndoTurn.invoke(user) }) else null
            }
            val forkAtCb: (() -> Unit)? = remember(canEdit, user, block.inProgress, actions.onForkAt) {
                if (canEdit && !block.inProgress && !user.submissionUnknown && actions.onForkAt != null) ({ actions.onForkAt.invoke(user) }) else null
            }
            UserMessageBubble(
                item = user,
                onQuote = actions.onQuote,
                onEditResend = editCb,
                onRegenerate = retryCb,
                onRevert = revertCb,
                onForkAt = forkAtCb,
                isEditing = editingUserMessageId == user.id,
            )
        }
    }

    if (block.traceItems.isNotEmpty() || block.inProgress) {
        item(key = "t-${block.id}", contentType = "turn_trace") {
            CodexTurnTraceHeader(
                block = block,
                activeTurnStartedAt = activeTurnStartedAt,
                focusText = if (block.inProgress) focusText else null,
                open = traceExpanded,
                awaitingApproval = awaitingApproval,
                onToggle = { onTraceExpansionChange(block.id, !traceExpanded) },
            )
        }
        if (traceExpanded) {
            val cap = expandedContentMaxHeight
            if (cap != null) {
                // 受限模式：整段执行记录收进定高滚动容器，展开后不再把整页对话顶出屏幕。
                item(key = "trace-body-${block.id}", contentType = "turn_trace_body") {
                    val traceScroll = rememberScrollState()
                    // 展开后停在底部（最新一步）；内容增长时若已贴底继续贴底。
                    // 同时把“是否在底部”上报：手动滑到其它位置即暂停整页跟随，滑回底部自动恢复。
                    LaunchedEffect(traceScroll) {
                        var pinned = false
                        snapshotFlow { traceScroll.maxValue to traceScroll.value }
                            .collect { (max, value) ->
                                if (max <= 0) return@collect
                                val atBottom = value >= max - 1
                                if (!pinned) {
                                    pinned = true
                                    traceScroll.scrollTo(max)
                                    onTraceFollowChange?.invoke(true)
                                } else {
                                    if (atBottom) traceScroll.scrollTo(max)
                                    onTraceFollowChange?.invoke(atBottom)
                                }
                            }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = cap),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = cap)
                                // 还能滑动时上下各压一层「不透明→透明」的覆盖渐变，提示上下还有内容；
                                // 滚到顶部/底部时强度归零，覆盖自动隐藏。
                                .solVerticalScrollFade(
                                    state = traceScroll,
                                    topFadeHeight = 20.dp,
                                    bottomFadeHeight = 24.dp,
                                    rampDistance = 20.dp,
                                    overlay = G.surface,
                                )
                                .verticalScroll(traceScroll),
                            verticalArrangement = Arrangement.spacedBy(ChatTimelineItemSpacing),
                        ) {
                            block.traceItems.forEach { traceItem ->
                                key(traceItem.id) {
                                    TraceItemRow(
                                        item = traceItem,
                                        cwd = cwd,
                                        expandThinking = expandByDefault,
                                        onOpenConversation = actions.onOpenConversation,
                                        onCancelDelegation = actions.onCancelDelegation,
                                        onOpenArtifact = actions.onOpenArtifact,
                                        onInspectSubagent = actions.onInspectSubagent,
                                        turnRunning = block.inProgress,
                                        awaitingApproval = awaitingApproval,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                // Tools are independent lazy items: long executions must not compose every row at once.
                items(block.traceItems, key = { "trace-${block.id}-${it.id}" }, contentType = { "trace-${it.javaClass.simpleName}" }) { traceItem ->
                    TraceItemRow(
                        item = traceItem,
                        cwd = cwd,
                        expandThinking = expandByDefault,
                        onOpenConversation = actions.onOpenConversation,
                        onCancelDelegation = actions.onCancelDelegation,
                        onOpenArtifact = actions.onOpenArtifact,
                        onInspectSubagent = actions.onInspectSubagent,
                        turnRunning = block.inProgress,
                        awaitingApproval = awaitingApproval,
                    )
                }
            }
        }
    }

    if (showExecutionPlanOutput) block.userMessage?.takeIf { it.executionPlan != null }?.let { user ->
        item(key = "execution-plan-${block.id}", contentType = "execution_plan_output") {
            ExecutionPlanOutputView(user)
        }
    }

    block.receipts.forEach { receipt ->
        item(key = "r-${receipt.id}", contentType = "interaction_receipt") {
            InteractionReceiptCard(receipt)
        }
    }

    block.planItems.forEachIndexed { idx, plan ->
        val isLatestPlan = idx == block.planItems.lastIndex
        val actionable = enablePlanActions && !block.inProgress && (isLatestPlan || plan.requestFeedback || plan.status == ItemStatus.RUNNING)
        item(key = "p-${plan.id}", contentType = "plan_artifact") {
            val approveCb = remember(actionable, plan, actions.onApprovePlan) {
                if (actionable && actions.onApprovePlan != null) ({ actions.onApprovePlan.invoke(plan) }) else null
            }
            val reviseCb = remember(actionable, plan, actions.onRevisePlan) {
                if (actionable && actions.onRevisePlan != null) ({ fb: String -> actions.onRevisePlan.invoke(plan, fb) }) else null
            }
            PlanArtifactCard(
                item = plan,
                onOpenArtifact = actions.onOpenArtifact,
                onApprovePlan = approveCb,
                onRevisePlan = reviseCb,
            )
        }
    }

    block.visualToolCalls.forEach { tc ->
        item(key = "v-${tc.id}", contentType = "visual_widget") {
            val widget = remember(tc.id, tc.input) { extractArtifactsFromItems(listOf(tc)).firstOrNull() }
            if (widget != null) {
                InlineVisualArtifactCard(artifact = widget, onOpenStudio = actions.onOpenArtifact)
            }
        }
    }

    block.questionMessages.forEach { question ->
        item(key = "q-${question.id}", contentType = "async_question") {
            AsyncQuestionCard(question)
        }
    }

    block.finalMessage?.let { msg ->
        // 流式与已定稿统一使用预计算并随 TurnBlock 增量缓存的稳定切片键 `m-${block.id}-${msg.id}-c$cIdx`
        val chunks = block.finalMessageChunks.ifEmpty { listOf(0 to msg.text) }
        chunks.forEachIndexed { cIdx, (chunkOffset, chunk) ->
            val isLastChunk = cIdx == chunks.lastIndex
            item(key = "m-${block.id}-${msg.id}-c$cIdx", contentType = "agent_msg_chunk") {
                if (!isLastChunk) {
                    Column(Modifier.fillMaxWidth().padding(vertical = D.space(1.dp))) {
                        if (RPrefs.assistantRichRender) {
                            Markdown(
                                text = chunk,
                                sourceItemId = "${msg.id}:$chunkOffset",
                                streaming = false,
                                onOpenArtifact = actions.onOpenArtifact,
                            )
                        } else {
                            SelectionContainer {
                                Text(chunk, style = SolTheme.typography.bodyLarge, color = G.ink)
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth().padding(vertical = D.space(1.dp))) {
                        val tailItem = if (chunks.size == 1) msg else msg.copy(text = chunk)
                        AgentMessageView(
                            item = tailItem,
                            onQuote = actions.onQuote,
                            showFooterActions = false,
                            onOpenArtifact = actions.onOpenArtifact,
                            globalOffset = chunkOffset,
                        )
                        if (!msg.streaming) {
                            val pluginFooter = LocalPluginMessageFooter.current
                            if (pluginFooter != null && pluginFooter.first.isNotEmpty() && msg.text.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = D.space(6.dp)),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    pluginFooter.first.forEach { slot ->
                                        CompactActionButton(text = slot.badge.ifBlank { slot.label.ifBlank { slot.id } }, tonal = true, onClick = { pluginFooter.second(slot, msg) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    block.trailingNotices.forEach { notice ->
        item(key = "n-${notice.id}", contentType = "notice") {
            TimelineItemView(
                item = notice,
                onOpenConversation = actions.onOpenConversation,
                onCancelDelegation = actions.onCancelDelegation,
            )
        }
    }

    if (block.editedFiles.isNotEmpty() && !block.inProgress) {
        item(key = "f-${block.id}", contentType = "edited_files") {
            val undoFilesAction = remember(editableUser, actions.onRewindFiles, actions.onUndoTurn) {
                editableUser?.let { u -> (actions.onRewindFiles ?: actions.onUndoTurn)?.let { cb -> ({ cb(u) }) } }
            }
            val viewAllCb = remember(block.editedFiles, actions.onInspectDiffs) {
                { actions.onInspectDiffs(block.editedFiles.flatMap { it.diffs }) }
            }
            val viewFileCb = remember(actions.onInspectDiffs) {
                { file: FileChangeSummary -> actions.onInspectDiffs(file.diffs) }
            }
            EditedFilesSummaryCard(
                files = block.editedFiles,
                cwd = cwd,
                onUndo = undoFilesAction,
                onViewAll = viewAllCb,
                onViewFile = viewFileCb,
            )
        }
    }

    val answerText = block.finalMessage?.takeIf { !it.streaming && it.text.isNotBlank() }?.text
    val canEditUser = editableUser != null && actions.onEditResend != null
    val regenUser = editableUser?.takeIf {
        it.text.isNotBlank() || it.imageCount > 0 || it.images.isNotEmpty()
    }
    val canRegenUser = regenUser != null && actions.onRegenerate != null
    val turnFailed = block.trailingNotices.any { it.error }
    val hasFooterTrigger = answerText != null || canEditUser || canRegenUser
    if (!block.inProgress && hasFooterTrigger) {
        item(key = "a-${block.id}", contentType = "turn_footer") {
            val quoteCb = remember(answerText, actions.onQuote) {
                if (answerText != null && actions.onQuote != null) ({
                    val snippet = answerText.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: answerText.take(120)
                    actions.onQuote.invoke("> $snippet\n\n")
                }) else null
            }
            val editCb = remember(editableUser, actions.onEditResend) {
                editableUser?.let { u -> actions.onEditResend?.let { cb -> ({ cb(u) }) } }
            }
            val regenCb = remember(regenUser, actions.onRegenerate) {
                regenUser?.let { u -> actions.onRegenerate?.let { cb -> ({ cb(u) }) } }
            }
            val forkCb = remember(editableUser, actions.onForkAt) {
                editableUser?.takeUnless { it.submissionUnknown }?.let { u -> actions.onForkAt?.let { cb -> ({ cb(u) }) } }
            }
            TurnFooterActionBar(
                copyText = answerText,
                onQuote = quoteCb,
                onForkAt = forkCb,
                onEditResend = editCb,
                onRegenerate = regenCb,
                emphasizeRetry = turnFailed,
            )
        }
    }
}

/** Codex 风格单轮渲染：用户气泡 → 可折叠执行轨迹（用时 X分Y秒 >）→ 最终回复 → 轮末文件变更汇总卡 → 底部轻量操作栏。 */
@Composable
fun TurnBlockView(
    block: TurnBlock,
    activeTurnStartedAt: Long?,
    expandByDefault: Boolean,
    cwd: String? = null,
    editingUserMessageId: String? = null,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (String) -> Unit,
    onQuote: ((String) -> Unit)?,
    onEditResend: ((TimelineItem.UserMessage) -> Unit)? = null,
    onRegenerate: ((TimelineItem.UserMessage) -> Unit)? = null,
    onUndoTurn: ((TimelineItem.UserMessage) -> Unit)?,
    onRewindFiles: ((TimelineItem.UserMessage) -> Unit)? = null,
    onInspectDiffs: (List<FileDiff>) -> Unit,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onApprovePlan: ((TimelineItem.Plan) -> Unit)? = null,
    onRevisePlan: ((TimelineItem.Plan, String) -> Unit)? = null,
) {
    val editableUser = block.userMessage?.takeIf { !it.id.startsWith("steer-") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ChatTimelineItemSpacing)) {
        block.userMessage?.let { user ->
            val canEdit = editableUser != null
            val canRetry = canEdit && (user.text.isNotBlank() || user.imageCount > 0 || user.images.isNotEmpty())
            UserMessageBubble(
                item = user,
                onQuote = onQuote,
                onEditResend = if (canEdit && onEditResend != null) ({ onEditResend(user) }) else null,
                onRegenerate = if (canRetry && onRegenerate != null) ({ onRegenerate(user) }) else null,
                onRevert = if (canEdit && onUndoTurn != null) ({ onUndoTurn(user) }) else null,
                isEditing = editingUserMessageId == user.id,
            )
        }

        if (block.traceItems.isNotEmpty() || block.inProgress) {
            CodexTurnTrace(
                block = block,
                activeTurnStartedAt = activeTurnStartedAt,
                expandByDefault = expandByDefault,
                cwd = cwd,
                onOpenConversation = onOpenConversation,
                onCancelDelegation = onCancelDelegation,
                onOpenArtifact = onOpenArtifact,
            )
        }

        block.userMessage?.takeIf { it.executionPlan != null }?.let { ExecutionPlanOutputView(it) }

        block.receipts.forEach { receipt ->
            InteractionReceiptCard(receipt)
        }

        block.planItems.forEachIndexed { idx, plan ->
            val isLatestPlan = idx == block.planItems.lastIndex
            val actionable = !block.inProgress && (isLatestPlan || plan.requestFeedback || plan.status == ItemStatus.RUNNING)
            PlanArtifactCard(
                item = plan,
                onOpenArtifact = onOpenArtifact,
                onApprovePlan = if (actionable && onApprovePlan != null) ({ onApprovePlan(plan) }) else null,
                onRevisePlan = if (actionable && onRevisePlan != null) ({ fb -> onRevisePlan(plan, fb) }) else null,
            )
        }

        block.visualToolCalls.forEach { tc ->
            val widget = remember(tc.id, tc.input) { extractArtifactsFromItems(listOf(tc)).firstOrNull() }
            if (widget != null) {
                InlineVisualArtifactCard(artifact = widget, onOpenStudio = onOpenArtifact)
            }
        }

        block.finalMessage?.let { msg ->
            AgentMessageView(item = msg, onQuote = onQuote, showFooterActions = false, onOpenArtifact = onOpenArtifact)
        }

        block.trailingNotices.forEach { notice ->
            TimelineItemView(
                item = notice,
                onOpenConversation = onOpenConversation,
                onCancelDelegation = onCancelDelegation,
            )
        }

        if (block.editedFiles.isNotEmpty() && !block.inProgress) {
            EditedFilesSummaryCard(
                files = block.editedFiles,
                cwd = cwd,
                onUndo = editableUser?.let { u -> (onRewindFiles ?: onUndoTurn)?.let { cb -> ({ cb(u) }) } },
                onViewAll = { onInspectDiffs(block.editedFiles.flatMap { it.diffs }) },
                onViewFile = { file -> onInspectDiffs(file.diffs) },
            )
        }

        val answerText = block.finalMessage?.takeIf { !it.streaming && it.text.isNotBlank() }?.text
        val canEditUser = editableUser != null && onEditResend != null
        val regenUser = editableUser?.takeIf {
            it.text.isNotBlank() || it.imageCount > 0 || it.images.isNotEmpty()
        }
        val canRegenUser = regenUser != null && onRegenerate != null
        val turnFailed = block.trailingNotices.any { it.error }
        val hasFooterTrigger = answerText != null || canEditUser || canRegenUser
        if (!block.inProgress && hasFooterTrigger) {
            TurnFooterActionBar(
                copyText = answerText,
                onQuote = if (answerText != null && onQuote != null) ({
                    val snippet = answerText.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: answerText.take(120)
                    onQuote("> $snippet\n\n")
                }) else null,
                onEditResend = editableUser?.let { u -> onEditResend?.let { cb -> ({ cb(u) }) } },
                onRegenerate = regenUser?.let { u -> onRegenerate?.let { cb -> ({ cb(u) }) } },
                emphasizeRetry = turnFailed,
            )
        }
    }
}

@Composable
private fun ExecutionPlanOutputView(user: TimelineItem.UserMessage) {
    val output = user.executionPlan ?: return
    PlanChecklistCard(
        steps = output.steps,
        explanation = output.explanation,
        archived = true,
        modifier = Modifier.testTag("plan-output-${user.id}"),
    )
}

/** 独立叶节点计时标题，避免每秒计时刷新触发整个执行轨迹与子项重组。 */
@Composable
private fun LiveTraceHeaderText(
    inProgress: Boolean,
    awaitingApproval: Boolean,
    activeTurnStartedAt: Long?,
    liveAction: String?,
    staticLabel: String,
    modifier: Modifier = Modifier,
) {
    val ticking = inProgress && !awaitingApproval && activeTurnStartedAt != null
    val sharedNowMs by rememberSharedSecondClockMs(active = ticking)
    val liveElapsedMs = if (activeTurnStartedAt != null) (sharedNowMs - activeTurnStartedAt).coerceAtLeast(0L) else 0L
    val text = when {
        !inProgress -> staticLabel
        awaitingApproval -> "等待确认"
        activeTurnStartedAt == null -> liveAction ?: "正在处理"
        else -> "${liveAction ?: "正在处理"} · ${formatTurnDuration(liveElapsedMs)}"
    }
    ActivityStatusText(
        text = text,
        active = inProgress && !awaitingApproval,
        modifier = modifier,
    )
}

/** Codex 风格可折叠执行轨迹：完成后默认折叠为「用时 X分Y秒 >」，尊重用户手动展开/折叠意图且每秒计时零父级重组。 */
@Composable
private fun CodexTurnTrace(
    block: TurnBlock,
    activeTurnStartedAt: Long?,
    expandByDefault: Boolean,
    cwd: String?,
    focusText: String? = null,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (String) -> Unit,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onInspectSubagent: ((SubagentInspectTarget?) -> Unit)? = null,
) {
    var userOverride by rememberSaveable(block.id) { mutableStateOf<Boolean?>(null) }
    val open = userOverride ?: block.traceExpandedByDefault(expandByDefault)
    Column(Modifier.fillMaxWidth()) {
        CodexTurnTraceHeader(block, activeTurnStartedAt, focusText, open) { userOverride = !open }
        AnimatedExpandable(expanded = open && block.traceItems.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(ChatTimelineItemSpacing)) {
                block.traceItems.forEach { item ->
                    key(item.id) {
                        TraceItemRow(item, cwd, expandByDefault, onOpenConversation, onCancelDelegation, onOpenArtifact, onInspectSubagent,
                            turnRunning = block.inProgress)
                    }
                }
            }
        }
    }
}

internal fun TurnBlock.traceExpandedByDefault(expandByDefault: Boolean): Boolean =
    inProgress || expandByDefault || finalMessage == null

internal fun formatTurnTraceStaticLabel(traceItems: List<TimelineItem>, durationMs: Long?): String {
    var reasoningCount = 0
    var actionCount = 0
    for (item in traceItems) {
        when (item) {
            is TimelineItem.Reasoning -> if (item.summaryText.isNotBlank()) reasoningCount++
            is TimelineItem.CommandRun,
            is TimelineItem.FileEdit,
            is TimelineItem.ToolCall,
            is TimelineItem.Delegation -> actionCount++
            else -> Unit
        }
    }
    val parts = mutableListOf("执行记录")
    when {
        reasoningCount == 1 -> parts += "思考"
        reasoningCount > 1 -> parts += "思考 ${reasoningCount} 次"
    }
    if (actionCount > 0) parts += "${actionCount} 步操作"
    durationMs?.takeIf { it >= 1000L }?.let { parts += formatTurnDuration(it) }
    return parts.joinToString(" · ")
}

@Composable
private fun CodexTurnTraceHeader(
    block: TurnBlock,
    activeTurnStartedAt: Long?,
    focusText: String?,
    open: Boolean,
    awaitingApproval: Boolean = false,
    onToggle: () -> Unit,
) {
    val liveAction = remember(block, focusText, awaitingApproval) {
        turnActivityLabel(block, focusText, awaitingApproval)
    }
    val durationMs = block.durationMs
    val hasDurationHeader = !block.inProgress && durationMs != null && durationMs >= 1000L
    val staticHeaderLabel = remember(block.traceItems, durationMs) {
        formatTurnTraceStaticLabel(block.traceItems, durationMs)
    }
    Row(
        modifier = Modifier
            .testTag("trace-toggle-${block.id}")
            .semantics { stateDescription = if (open) "已展开" else "已折叠" }
            .clickable(interactionSource = null, indication = null, enabled = block.traceItems.isNotEmpty(), role = Role.Button, onClick = onToggle)
            .heightIn(min = 28.dp)
            .padding(vertical = D.space(2.dp), horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!block.inProgress) {
            SolIcon(
                if (hasDurationHeader) GaliaisIcons.Clock else GaliaisIcons.Sparkles,
                contentDescription = null,
                tint = G.inkSubtle,
                modifier = Modifier.size(13.5.dp),
            )
        }
        LiveTraceHeaderText(
            inProgress = block.inProgress,
            awaitingApproval = awaitingApproval,
            activeTurnStartedAt = activeTurnStartedAt,
            liveAction = liveAction,
            staticLabel = staticHeaderLabel,
            modifier = Modifier.weight(1f, fill = false).testTag("trace-status-${block.id}"),
        )
        if (block.traceItems.isNotEmpty()) {
            AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 14.dp)
        }
    }

}

@Composable
private fun TraceItemRow(
    item: TimelineItem,
    cwd: String?,
    expandThinking: Boolean,
    onOpenConversation: (ConversationKey) -> Unit,
    onCancelDelegation: (String) -> Unit,
    onOpenArtifact: ((ChatArtifact) -> Unit)?,
    onInspectSubagent: ((SubagentInspectTarget?) -> Unit)?,
    turnRunning: Boolean,
    awaitingApproval: Boolean = false,
) {
    val guideColor = G.border
    val itemSpacing = ChatTimelineItemSpacing
    Box(Modifier.testTag("trace-item-${item.id}").fillMaxWidth().drawBehind {
        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - 8.dp.toPx() else 8.dp.toPx()
        val halfGap = itemSpacing.toPx() / 2
        drawLine(guideColor, Offset(x, -halfGap), Offset(x, size.height + halfGap), strokeWidth = 1.dp.toPx())
    }.padding(start = 24.dp)) {
        when (item) {
            is TimelineItem.CommandRun -> CompactCommandRow(item, cwd)
            is TimelineItem.FileEdit -> CompactFileEditRow(item, cwd)
            is TimelineItem.ToolCall -> if (item.name in VISUAL_TOOL_NAMES && !item.isFailedExecution()) {
                TimelineItemView(item, onOpenConversation, onCancelDelegation, onOpenArtifact = onOpenArtifact, onInspectSubagent = onInspectSubagent)
            } else CompactToolRow(item, cwd, onOpenArtifact, onInspectSubagent)
            is TimelineItem.AgentMessage -> if (item.text.isNotBlank()) {
                Markdown(item.text, sourceItemId = item.id, streaming = item.streaming, onOpenArtifact = onOpenArtifact)
            }
            is TimelineItem.Reasoning -> ThinkingBlock(
                if (turnRunning) item else item.copy(streaming = false),
                initiallyOpen = expandThinking,
                awaitingApproval = awaitingApproval,
            )
            is TimelineItem.InteractionReceipt -> InteractionReceiptCard(item, initiallyExpanded = false)
            is TimelineItem.Notice -> CompactTraceNoticeRow(item)
            else -> TimelineItemView(item, onOpenConversation, onCancelDelegation, expandThinking = expandThinking,
                onOpenArtifact = onOpenArtifact, onInspectSubagent = onInspectSubagent)
        }
    }
}

@Composable
private fun CompactTraceNoticeRow(item: TimelineItem.Notice) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(item.id, item.text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1200); copied = false } }
    val fullText = remember(item.text, item.error) {
        if (item.error) stripSoftErrorPrefix(item.text).ifBlank { item.text } else item.text
    }
    val oneLinePreview = remember(fullText) {
        fullText.replace(TIMELINE_WS_RE, " ").trim().ifBlank { if (item.error) "执行告警" else "系统提示" }
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .testTag("trace-notice-toggle-${item.id}")
                .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                .clickable(interactionSource = null, indication = null, role = Role.Button) { expanded = !expanded }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SolIcon(
                if (item.error) GaliaisIcons.AlertTriangle else GaliaisIcons.Info,
                contentDescription = null,
                tint = if (item.error) G.danger else G.inkSubtle,
                modifier = Modifier.size(13.5.dp),
            )
            Text(
                text = oneLinePreview,
                style = SolTextRole.Supporting.style(),
                color = if (item.error) G.danger else G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            AnimatedChevron(
                expanded = expanded,
                tint = if (item.error) G.danger.copy(alpha = 0.72f) else G.inkSubtle,
                size = 12.5.dp,
            )
        }
        AnimatedExpandable(expanded = expanded) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 1.dp),
                shape = D.shape(8.dp),
                color = if (item.error) G.dangerTint else G.surfaceSubtle,
                border = BorderStroke(
                    D.borderWidth,
                    if (item.error) G.danger.copy(alpha = 0.30f) else G.border,
                ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SelectionContainer(modifier = Modifier.weight(1f)) {
                        Text(
                            text = fullText,
                            style = SolTheme.typography.bodySmall,
                            color = if (item.error) G.danger else G.inkMuted,
                        )
                    }
                    if (fullText.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(D.shape(6.dp))
                                .semantics { contentDescription = if (copied) "已复制通知" else "复制通知" }
                                .clickable(role = Role.Button) {
                                    scope.launch {
                                        clipboard.setClipEntry(ClipData.newPlainText("notice", fullText).toClipEntry())
                                        copied = true
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            SolIcon(
                                if (copied) GaliaisIcons.Check else GaliaisIcons.Copy,
                                contentDescription = null,
                                tint = if (copied) G.success else if (item.error) G.danger.copy(alpha = 0.72f) else G.inkSubtle,
                                modifier = Modifier.size(12.5.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactCommandRow(item: TimelineItem.CommandRun, sessionCwd: String?) {
    var showOutput by rememberSaveable(item.id) { mutableStateOf(false) }
    val failed = item.isFailedExecution()
    val oneLinePreview = remember(item.command, item.actionSummary, failed) {
        item.actionSummary?.takeIf { !failed && it.isNotBlank() }
            ?: item.command.replace(TIMELINE_WS_RE, " ").trim().ifBlank { "执行命令" }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .testTag("activity-toggle-${item.id}")
                .semantics { stateDescription = if (showOutput) "已展开" else "已折叠" }
                .clickable(interactionSource = null, indication = null, role = Role.Button) { showOutput = !showOutput }
                .padding(vertical = 5.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (item.status == ItemStatus.RUNNING) PulsingDot(G.warning, size = 6.dp)
            SolIcon(
                commandRunIcon(item),
                contentDescription = null,
                tint = if (failed) G.danger else if (item.status == ItemStatus.RUNNING) G.warning else G.inkSubtle,
                modifier = Modifier.size(13.5.dp),
            )
            Text(
                text = oneLinePreview,
                style = SolTextRole.Code.style(),
                color = if (showOutput) G.ink else G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            AnimatedChevron(expanded = showOutput, tint = G.inkSubtle, size = 12.5.dp)
            item.durationMs?.takeIf { it >= 200L }?.let { ms ->
                Text(formatCompactDuration(ms), style = SolTextRole.CodeCaption.style(), color = G.inkSubtle, maxLines = 1, softWrap = false)
            }
            if (failed) TagPill(item.exitCode?.let { "退出码 $it" } ?: "失败", fg = G.danger, bg = G.dangerTint)
        }
        AnimatedExpandable(expanded = showOutput) {
            Surface(
                modifier = Modifier.testTag("activity-details-${item.id}").fillMaxWidth().padding(top = 3.dp, bottom = 1.dp),
                shape = D.codeShape,
                color = G.codeBg,
                border = BorderStroke(D.borderWidth, G.codeBorder),
            ) {
                CommandDetails(item, compact = true, sessionCwd = sessionCwd)
            }
        }
    }
}

@Composable
private fun CompactFileEditRow(item: TimelineItem.FileEdit, cwd: String?) {
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    val names = remember(item.changes, cwd) {
        item.changes.joinToString("、") { stripCwdPrefix(it.path, cwd).substringAfterLast('/') }.ifBlank { "文件修改" }
    }
    val syncStats = remember(item.changes) {
        val totalLen = item.changes.sumOf { it.diff.length }
        if (totalLen <= 48_000) {
            var a = 0; var r = 0
            for (c in item.changes) { val (ca, cr) = diffStats(c.diff); a += ca; r += cr }
            a to r
        } else null
    }
    val stats = syncStats ?: rememberBackgroundValue(0 to 0, item.changes) {
        var a = 0; var r = 0
        for (c in item.changes) { val (ca, cr) = diffStats(c.diff); a += ca; r += cr }
        a to r
    }.value
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .testTag("activity-toggle-${item.id}")
                .semantics { stateDescription = if (open) "已展开" else "已折叠" }
                .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }
                .padding(vertical = 5.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            val rowIcon = if (item.changes.size == 1) fileDiffIcon(item.changes.first().kind) else GaliaisIcons.FilePen
            if (item.status == ItemStatus.RUNNING) PulsingDot(G.warning, size = 6.dp)
            SolIcon(
                rowIcon,
                contentDescription = null,
                tint = if (item.status == ItemStatus.FAILED) G.danger else if (item.status == ItemStatus.RUNNING) G.warning else G.accent,
                modifier = Modifier.size(13.5.dp),
            )
            Text(names, style = SolTextRole.Code.style(), color = if (open) G.ink else G.inkMuted, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 12.5.dp)
            if (item.isFailedExecution()) TagPill("失败", fg = G.danger, bg = G.dangerTint)
            if (stats.first > 0) {
                Text("+${stats.first}", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.diffAddedInk, maxLines = 1, softWrap = false, modifier = Modifier.clip(D.shape(4.dp)).background(G.diffAddedBg).padding(horizontal = 4.dp, vertical = 1.dp))
            }
            if (stats.second > 0) {
                Text("-${stats.second}", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.diffRemovedInk, maxLines = 1, softWrap = false, modifier = Modifier.clip(D.shape(4.dp)).background(G.diffRemovedBg).padding(horizontal = 4.dp, vertical = 1.dp))
            }
        }
        AnimatedExpandable(expanded = open) {
            Column(Modifier.testTag("activity-details-${item.id}").padding(top = 3.dp, bottom = 1.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InlineDiffList(item.changes)
            }
        }
    }
}

@Composable
private fun CompactToolRow(
    item: TimelineItem.ToolCall,
    cwd: String?,
    onOpenArtifact: ((ChatArtifact) -> Unit)? = null,
    onInspectSubagent: ((SubagentInspectTarget?) -> Unit)? = null,
) {
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    val meta = remember(item.name, item.input, item.kind) { describeToolCall(item.name, item.input, item.kind) }
    val widgetArtifact = remember(item.id, item.name, item.input) { extractArtifactsFromItems(listOf(item)).firstOrNull() }
    val summary = remember(meta.summary, cwd) { stripCwdPrefix(meta.summary, cwd) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .testTag("activity-toggle-${item.id}")
                .semantics { stateDescription = if (open) "已展开" else "已折叠" }
                .clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open }
                .padding(vertical = 5.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (item.status == ItemStatus.RUNNING) PulsingDot(G.warning, size = 6.dp)
            SolIcon(
                meta.icon(),
                contentDescription = null,
                tint = when (item.status) {
                    ItemStatus.FAILED -> G.danger
                    ItemStatus.RUNNING -> G.warning
                    else -> G.inkSubtle
                },
                modifier = Modifier.size(13.5.dp),
            )
            Text(meta.badge, style = SolTheme.typography.labelSmall, color = G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
            Text(summary, style = SolTextRole.Code.style(), color = if (open) G.ink else G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 12.5.dp)
            if (widgetArtifact != null && onOpenArtifact != null) {
                CompactActionButton(text = "预览", tonal = true, onClick = { onOpenArtifact(widgetArtifact) })
            }
            if (meta.kind == ToolCallKind.SUBAGENT && isInspectableSubagentToolCall(item) && onInspectSubagent != null) {
                val target = remember(item.id, item.name, item.input, item.result, item.status) {
                    extractSubagentInspectTarget(item)
                }
                TagPill("查看记录", fg = G.claude, bg = G.claudeTint, onClick = { onInspectSubagent(target) })
            }
            if (item.status == ItemStatus.FAILED) {
                TagPill("失败", fg = G.danger, bg = G.dangerTint)
            }
        }
        val recallPreview = remember(item.name, item.input, item.result, item.status) {
            if (meta.kind == ToolCallKind.SUBAGENT && (item.status == ItemStatus.COMPLETED || item.status == ItemStatus.FAILED)) {
                extractSubagentRecallPreview(item)
            } else null
        }
        if (!open && recallPreview != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, top = 2.dp, bottom = 3.dp)
                    .clip(D.shape(7.dp))
                    .background(G.surfaceSubtle)
                    .clickable(interactionSource = null, indication = null, role = Role.Button) { open = true }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    "↩ 召回",
                    style = SolTheme.typography.labelSmall,
                    color = if (item.status == ItemStatus.FAILED) G.danger else G.claude,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    recallPreview,
                    style = SolTheme.typography.bodySmall,
                    color = G.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        AnimatedExpandable(expanded = open) {
            Column(Modifier.testTag("activity-details-${item.id}").padding(top = 3.dp, bottom = 1.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ToolCallDetails(item, meta)
            }
        }
    }
}

/** 图 1 风格的轮末「已编辑 N 个文件 +A -B」汇总卡，内置撤销与查看变更直达入口；长路径优先保留完整文件名。 */
@Composable
fun EditedFilesSummaryCard(
    files: List<FileChangeSummary>,
    cwd: String? = null,
    onUndo: (() -> Unit)?,
    onViewAll: () -> Unit,
    onViewFile: (FileChangeSummary) -> Unit,
) {
    var expanded by remember(files.size) { mutableStateOf(false) }
    val totalAdded = remember(files) { files.sumOf { it.added } }
    val totalRemoved = remember(files) { files.sumOf { it.removed } }
    val partition = remember(files) { partitionEditedFiles(files) }

    CrispCard(padding = PaddingValues(0.dp)) {
        // 顶栏：± 图标盒 + 已编辑 N 个文件 +A -B + 撤销 + 查看变更
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(D.shape(9.dp))
                    .background(G.surfaceSubtle)
                    .border(0.75.dp, G.border, D.shape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(GaliaisIcons.FileDiff, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(17.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    "已编辑 ${files.size} 个文件",
                    style = SolTheme.typography.titleSmall,
                    color = G.ink,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("+$totalAdded", style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.success, maxLines = 1, softWrap = false)
                    Text("-$totalRemoved", style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.danger, maxLines = 1, softWrap = false)
                }
            }
            if (onUndo != null) {
                Row(
                    modifier = Modifier
                        .clip(D.shape(8.dp))
                        .clickable(onClick = onUndo)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolIcon(GaliaisIcons.Undo, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(13.5.dp))
                    Text("撤销", style = SolTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                }
            }
            TagPill("查看变更", fg = G.ink, bg = G.surfaceSubtle, border = G.borderStrong, onClick = onViewAll)
        }

        Hairline()

        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            partition.primary.forEach { file ->
                EditedFileSummaryRow(file = file, cwd = cwd, onViewFile = onViewFile)
            }
            if (partition.inlineOverflow.isNotEmpty()) {
                AnimatedExpandable(expanded = expanded) {
                    partition.inlineOverflow.forEach { file ->
                        EditedFileSummaryRow(file = file, cwd = cwd, onViewFile = onViewFile)
                    }
                    if (partition.remainingInOverviewCount > 0) {
                        Hairline(Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp)
                                .clip(D.shape(8.dp))
                                .clickable(role = Role.Button, onClick = onViewAll)
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SolIcon(GaliaisIcons.FileDiff, contentDescription = null, tint = G.accent, modifier = Modifier.size(16.dp))
                            Text(
                                "在改动总览中查看全部 ${files.size} 个文件",
                                style = SolTheme.typography.labelMedium,
                                color = G.accent,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                        .clickable(interactionSource = null, indication = null, role = Role.Button) { expanded = !expanded }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        if (expanded) "收起文件列表" else "再显示 ${partition.inlineOverflow.size} 个文件",
                        style = SolTheme.typography.labelMedium,
                        color = G.inkMuted,
                    )
                    AnimatedChevron(expanded = expanded, tint = G.inkMuted, size = 14.dp)
                }
            }
        }
    }
}

@Composable
private fun EditedFileSummaryRow(
    file: FileChangeSummary,
    cwd: String?,
    onViewFile: (FileChangeSummary) -> Unit,
) {
    val rel = stripCwdPrefix(file.path, cwd).trimStart('/')
    val slash = rel.lastIndexOf('/')
    val dir = if (slash >= 0) compactDirPrefix(rel.substring(0, slash + 1)) else ""
    val name = if (slash >= 0) rel.substring(slash + 1) else rel
    val primaryDiffKind = file.diffs.firstOrNull()?.kind ?: "update"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onViewFile(file) }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SolIcon(
            fileDiffIcon(primaryDiffKind),
            contentDescription = null,
            tint = when (primaryDiffKind) {
                "add" -> G.success
                "delete" -> G.danger
                else -> G.inkSubtle
            },
            modifier = Modifier.size(14.dp),
        )
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dir.isNotEmpty()) {
                Text(
                    text = dir,
                    style = SolTextRole.Code.style(),
                    color = G.inkSubtle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Text(
                text = name,
                style = SolTextRole.Code.style(),
                fontWeight = FontWeight.Medium,
                color = G.ink,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("+${file.added}", style = SolTextRole.Code.style(), color = G.success)
        Text("-${file.removed}", style = SolTextRole.Code.style(), color = G.danger)
    }
}

/** 极简轻量单轮操作栏（34dp 舒适触控热区 + 弹簧微缩放与轻触震感反馈：复制 / 引用 / 编辑重发 / 重新生成）。 */
@Composable
private fun TurnFooterActionBar(
    copyText: String?,
    onQuote: (() -> Unit)?,
    onEditResend: (() -> Unit)?,
    onRegenerate: (() -> Unit)?,
    onForkAt: (() -> Unit)? = null,
    emphasizeRetry: Boolean = false,
) {
    val clipboard = LocalClipboard.current
    val haptics = rememberSolbraidHaptics()
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (copyText != null) {
            val copyInteraction = remember { MutableInteractionSource() }
            val copyPressed by copyInteraction.collectIsPressedAsState()
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .widthIn(min = 34.dp)
                    .solPressScale(copyInteraction, enabled = true, pressedScale = 0.90f)
                    .clip(D.shape(9.dp))
                    .background(if (copyPressed) G.surfaceSubtle.copy(alpha = 0.72f) else androidx.compose.ui.graphics.Color.Transparent)
                    .semantics { contentDescription = if (copied) "已复制" else "复制回复" }
                    .clickable(interactionSource = copyInteraction, indication = null, role = Role.Button) {
                        haptics.confirm()
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("reply", copyText).toClipEntry())
                            copied = true
                        }
                    }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                AnimatedContent(
                    targetState = copied,
                    transitionSpec = { (fadeIn(tween(120)) togetherWith fadeOut(tween(90))).using(null) },
                    label = "turnFooterCopy",
                ) { isCopied ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        SolIcon(
                            if (isCopied) GaliaisIcons.Check else GaliaisIcons.Copy,
                            contentDescription = null,
                            tint = if (isCopied) G.success else G.inkSubtle,
                            modifier = Modifier.size(15.dp),
                        )
                        if (isCopied) {
                            Text("已复制", style = SolTheme.typography.labelSmall, color = G.success, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        if (onQuote != null) {
            TurnFooterIconButton(
                icon = GaliaisIcons.Quote,
                contentDescription = "引用到输入框",
                onClick = {
                    haptics.clockTick()
                    onQuote()
                },
            )
        }

        if (onForkAt != null) {
            TurnFooterIconButton(
                icon = GaliaisIcons.GitBranch,
                contentDescription = "从此轮新建会话",
                onClick = {
                    haptics.clockTick()
                    onForkAt()
                },
            )
        }

        if (onEditResend != null) {
            TurnFooterIconButton(
                icon = GaliaisIcons.Edit,
                contentDescription = "编辑并重发",
                onClick = {
                    haptics.clockTick()
                    onEditResend()
                },
            )
        }

        if (onRegenerate != null) {
            if (emphasizeRetry) {
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(D.shape(9.dp))
                        .background(G.accentContainer.copy(alpha = 0.78f))
                        .semantics { contentDescription = "重试本轮请求" }
                        .clickable(role = Role.Button) {
                            haptics.confirm()
                            onRegenerate()
                        }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolIcon(GaliaisIcons.Refresh, contentDescription = null, tint = G.accent, modifier = Modifier.size(14.dp))
                    Text("重试", style = SolTheme.typography.labelSmall, color = G.accent, fontWeight = FontWeight.SemiBold)
                }
            } else {
                TurnFooterIconButton(
                    icon = GaliaisIcons.Refresh,
                    contentDescription = "重新生成回复",
                    onClick = {
                        haptics.clockTick()
                        onRegenerate()
                    },
                )
            }
        }

        val pluginFooter = LocalPluginMessageFooter.current
        if (!copyText.isNullOrBlank() && pluginFooter != null) {
            pluginFooter.first.take(2).forEach { slot ->
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(D.shape(8.dp))
                        .clickable(role = Role.Button) {
                            pluginFooter.second(slot, TimelineItem.AgentMessage("turn-footer", copyText))
                        }
                        .padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolIcon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                    Text(slot.label.ifBlank { slot.id }, style = SolTheme.typography.labelSmall, color = G.accent, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun TurnFooterIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .size(34.dp)
            .solPressScale(interaction, enabled = true, pressedScale = 0.88f)
            .clip(D.shape(9.dp))
            .background(if (pressed) G.surfaceSubtle.copy(alpha = 0.72f) else androidx.compose.ui.graphics.Color.Transparent)
            .semantics { this.contentDescription = contentDescription }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(icon, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(15.dp))
    }
}

internal fun stripCwdPrefix(path: String, cwd: String?): String {
    if (cwd.isNullOrBlank()) return path
    val normCwd = cwd.trimEnd('/')
    return when {
        path == normCwd -> "."
        path.startsWith("$normCwd/") -> path.removePrefix("$normCwd/")
        else -> path
    }
}

private fun compactDirPrefix(dir: String): String {
    if (dir.length <= 28) return dir
    val parts = dir.trimEnd('/').split('/').filter { it.isNotEmpty() }
    return if (parts.size <= 2) dir else "${parts.first()}/…/${parts.last()}/"
}

private fun formatCompactDuration(ms: Long): String = when {
    ms >= 60_000L -> "${ms / 60_000L}m${(ms % 60_000L) / 1000L}s"
    ms >= 10_000L -> "${ms / 1000L}s"
    ms >= 1_000L -> "%.1fs".format(ms / 1000.0)
    else -> "${ms}ms"
}
