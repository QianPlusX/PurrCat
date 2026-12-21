package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private enum class MessagePanel { ACTIONS, SELECTION }

@Composable
private fun Modifier.messageActions(show: () -> Unit): Modifier {
    val current by rememberUpdatedState(show)
    val haptics = rememberGaliaisHaptics()
    return semantics {
        onLongClick("消息操作") { current(); true }
    }.pointerInput(haptics) {
        detectTapGestures(onLongPress = { haptics.threshold(); current() })
    }
}

@Composable
private fun MessageOptions(
    panel: MessagePanel?, change: (MessagePanel?) -> Unit, action: BotAction, text: String,
    step: BotStep? = null, avatar: BotAvatar? = null, quote: (() -> Unit)? = null, pin: (() -> Unit)? = null,
    sessionTag: String = "", open: (() -> Unit)? = null,
    addBoard: (() -> Unit)? = null, promote: (() -> Unit)? = null, fork: (() -> Unit)? = null,
) {
    if (panel == null) return
    val title = step?.name ?: "我的消息"
    if (panel == MessagePanel.SELECTION) {
        ToolFullTextViewerDialog(title, text) { change(null) }
        return
    }
    val clipboard = LocalClipboard.current
    fun run(block: () -> Unit) {
        change(null)
        block()
    }
    GaliaisSheet({ change(null) }) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (avatar != null) BotPortrait(avatar, 38.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (step != null) BotRouteLabel(step.route.engineId, step.route.model)
                }
                SolIconButton(GaliaisIcons.Close, "关闭消息操作", { change(null) }, size = SolSize.Sm)
            }
            if (text.isNotBlank()) BotCaption(text.take(180), lines = 2)
            if (step != null && quote != null) {
                SolButton("引用回答", { run(quote) }, Modifier.fillMaxWidth().semantics {
                    contentDescription = "引用${step.name}的回答"
                }, leadingIcon = GaliaisIcons.Quote)
            }
            if (text.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SolButton(if (step == null) "复制消息" else "复制回答", {
                    change(null)
                    action { clipboard.setClipEntry(ClipData.newPlainText(title, text).toClipEntry()) }
                }, Modifier.weight(1f), variant = SolButtonVariant.Tonal, leadingIcon = GaliaisIcons.Copy)
                SolButton("选择文本", { change(MessagePanel.SELECTION) }, Modifier.weight(1f),
                    variant = SolButtonVariant.Tonal, leadingIcon = GaliaisIcons.FileLines)
            }
            if (pin != null || open != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pin != null) SolButton("记到房间", { run(pin) }, Modifier.weight(1f),
                    variant = SolButtonVariant.Tonal, leadingIcon = GaliaisIcons.BookOpen)
                if (open != null) SolButton("原会话", { run(open) }, Modifier.weight(1f).testTag(sessionTag),
                    variant = SolButtonVariant.Tonal, leadingIcon = GaliaisIcons.Comments)
            }
            if (addBoard != null || promote != null || fork != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (addBoard != null) CompactActionButton("记到黑板", { run(addBoard) }, icon = GaliaisIcons.ListCheck)
                    if (promote != null) CompactActionButton("转 Super Agent 工单", { run(promote) }, icon = GaliaisIcons.Sparkles)
                    if (fork != null) CompactActionButton("分叉到普通会话", { run(fork) }, icon = GaliaisIcons.GitBranch)
                }
            }
        }
    }
}

@Composable
internal fun BotQuestion(
    task: BotRound, pending: Set<ConversationKey>, modifier: Modifier, action: BotAction,
    onStop: () -> Unit, onRetry: (() -> Unit)?,
) {
    var confirm by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<MessagePanel?>(null) }
    val radius = D.radius(18.dp)
    Column(modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (task.routine != null) SolBadge("定时", leadingIcon = GaliaisIcons.Clock)
            BotCaption(botTime(task.created))
        }
        SolSurface(Modifier.align(Alignment.End).padding(start = 38.dp).widthIn(max = 560.dp)
            .testTag("bot-prompt-${task.id}").messageActions { panel = MessagePanel.ACTIONS },
            shape = RoundedCornerShape(radius, D.radius(5.dp), radius, radius),
            containerColor = G.userBubble, borderColor = G.userBubbleBorder,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalSpacing = 6.dp) {
            if (task.quote.isNotBlank()) {
                Text(task.quote, style = SolTheme.typography.bodySmall, color = G.onUserBubble,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(G.onUserBubble.copy(alpha = .25f)))
            }
            if (task.attachments.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    task.attachments.forEach { att ->
                        val icon = when (att.kind) {
                            "image" -> GaliaisIcons.Image
                            "git_diff" -> GaliaisIcons.FileDiff
                            else -> GaliaisIcons.File
                        }
                        val label = att.label.ifBlank { att.path.substringAfterLast('/') }
                        SolBadge(label.take(28), leadingIcon = icon)
                    }
                }
            }
            Text(task.prompt, style = SolTheme.typography.bodyLarge, color = G.onUserBubble)
        }
        if (task.steps.size > 1 || task.active || !task.completed && onRetry != null) {
            FlowRow(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (task.steps.size > 1) {
                    SolIcon(task.mode.symbol, null, Modifier.size(16.dp), G.inkMuted)
                    BotCaption(task.mode.label)
                }
                if (task.active) CompactActionButton("停止本轮", onStop, danger = true, icon = GaliaisIcons.Stop)
                else if (!task.completed && onRetry != null) CompactActionButton("重试未完成项", { confirm = true },
                    icon = GaliaisIcons.Refresh)
                else BotRoundStatus(task, pending)
            }
        }
    }
    MessageOptions(panel, { panel = it }, action, task.prompt)
    if (confirm && onRetry != null) GaliaisConfirmDialog("重试未完成项", "请先核对原会话，避免重复执行。已完成的回答会保留。", "重试",
        onConfirm = { confirm = false; onRetry() }, onDismiss = { confirm = false })
}

private data class LiveAnswer(val text: String = "", val status: String = "等待会话连接")

@Composable
private fun liveAnswer(app: GaliaisApplication, key: ConversationKey): LiveAnswer {
    val result by remember(app, key) {
        app.conversations.conversations.map { it[key] }.distinctUntilChanged().map { state ->
            if (state == null) return@map LiveAnswer()
            val last = state.items.lastOrNull()
            when {
                last is TimelineItem.AgentMessage && last.text.isNotBlank() -> LiveAnswer(last.text, "正在回复")
                last is TimelineItem.Plan && last.streaming -> LiveAnswer(status = "正在制定计划")
                else -> LiveAnswer(status = traceActivityLabel(state.items, state.focusText))
            }
        }.distinctUntilChanged()
    }.collectAsState(LiveAnswer())
    return result
}

@Composable
internal fun BotAnswer(
    app: GaliaisApplication, task: BotRound, position: Int, avatar: BotAvatar, pending: Boolean, modifier: Modifier, action: BotAction,
    open: (ConversationKey) -> Unit, quote: () -> Unit, pin: (() -> Unit)?,
    onSteer: (() -> Unit)? = null,
    onSkip: (() -> Unit)? = null,
    onAdoptBoard: ((BotBoardSuggestion) -> Unit)? = null,
    onAddBoard: (() -> Unit)? = null,
    onPromoteTicket: (() -> Unit)? = null,
    onForkChat: (() -> Unit)? = null,
) {
    val step = task.steps[position]
    val session = step.key
    val approval = step.phase.active && pending
    val chair = step.stepKey == task.chair?.stepKey
    val failed = step.phase == BotPhase.FAILED || step.phase == BotPhase.INTERRUPTED
    val done = step.phase == BotPhase.DONE
    val live = if (!approval && step.phase == BotPhase.RUNNING && session != null) liveAnswer(app, session) else null
    val text = if (done) step.text else live?.text.orEmpty()
    val wide = text.length > 100 || '\n' in text || "```" in text
    val canOpen = done || session != null
    var panel by remember { mutableStateOf<MessagePanel?>(null) }
    val suggestions = remember(done, step.text) { if (done) parseBotBoardSuggestions(step.text) else emptyList() }
    val tint = when {
        approval -> G.warning
        failed -> G.danger
        chair -> G.accent
        else -> null
    }
    val radius = D.radius(18.dp)
    val reduced = LocalReducedMotion.current
    val memberId = "${task.id}-${step.stepKey}"
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BotPortrait(avatar, 34.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(step.name, Modifier.weight(1f, fill = false), style = SolTheme.typography.titleSmall,
                        color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    when {
                        chair -> SolBadge("主持", tone = SolTone.Accent, leadingIcon = GaliaisIcons.Sparkles)
                        task.mode == BotMode.DEBATE && step.pass == 1 -> SolBadge("立场")
                        task.mode == BotMode.DEBATE && step.pass == 2 -> SolBadge("质询", tone = SolTone.Accent)
                        task.mode == BotMode.RELAY && task.steps.size > 1 ->
                            SolBadge("${position + 1}/${task.steps.size}", tabularNumbers = true)
                        step.phase == BotPhase.SKIPPED -> SolBadge("已跳过")
                    }
                }
                BotRouteLabel(step.route.engineId, step.route.model)
            }
            if (canOpen) SolIconButton(GaliaisIcons.MoreHoriz, "${step.name}的消息操作",
                { panel = MessagePanel.ACTIONS }, size = SolSize.Sm)
        }
        val press = if (canOpen) Modifier.messageActions { panel = MessagePanel.ACTIONS } else Modifier
        val size = if (reduced) Modifier else Modifier.animateContentSize(
            tween(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.EaseOut))
        SolSurface(Modifier.padding(start = if (wide) 0.dp else 42.dp)
            .then(if (wide) Modifier.fillMaxWidth() else Modifier)
            .testTag("bot-bubble-$memberId").then(press),
            shape = RoundedCornerShape(D.radius(5.dp), radius, radius, radius),
            containerColor = if (tint == null) G.surface else lerp(G.surface, tint, if (G.dark) .12f else .055f),
            borderColor = if (tint == null) G.border else lerp(G.border, tint, .37f),
            contentPadding = PaddingValues(horizontal = if (wide) 11.dp else 13.dp, vertical = 10.dp)) {
            Column(size, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (text.isNotEmpty()) CompositionLocalProvider(LocalMarkdownSelectionEnabled provides false) {
                    Markdown(text, sourceItemId = "bot-$memberId", streaming = live != null)
                }
                when {
                    approval && session != null -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        CompactActionButton("处理请求", { open(session) },
                            Modifier.testTag("bot-session-$memberId"), primary = true, icon = GaliaisIcons.ShieldCheck)
                        if (onSkip != null) CompactActionButton("跳过", onSkip, ghost = true, icon = GaliaisIcons.MinusCircle)
                    }
                    live != null -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TypingWaveDots(G.accent, dotSize = 3.5.dp)
                            BotCaption(live.status, lines = 3)
                        }
                        if (onSteer != null || onSkip != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (onSteer != null) CompactActionButton("引导", onSteer, icon = GaliaisIcons.Send, ghost = true)
                                if (onSkip != null) CompactActionButton("跳过", onSkip, icon = GaliaisIcons.MinusCircle, ghost = true)
                            }
                        }
                    }
                    !done -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BotHint(step.text.ifBlank { step.phase.label }, failed)
                        if (step.phase == BotPhase.QUEUED && onSkip != null) {
                            CompactActionButton("跳过", onSkip, icon = GaliaisIcons.MinusCircle, ghost = true)
                        }
                    }
                }
                if (done) {
                    step.trace?.let { BotTraceSummaryBar(it) }
                    if (suggestions.isNotEmpty() && onAdoptBoard != null) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            suggestions.forEach { s ->
                                SolChip("采纳 · ${s.kind.label} · ${s.title}", { onAdoptBoard(s) },
                                    leadingIcon = GaliaisIcons.Add)
                            }
                        }
                    }
                }
            }
        }
    }
    MessageOptions(panel, { panel = it }, action, if (done) text else "", step, avatar,
        quote = if (done) quote else null, pin = if (done) pin else null, sessionTag = "bot-session-$memberId",
        open = if (session == null) null else ({ open(session) }),
        addBoard = if (done) onAddBoard else null,
        promote = if (done) onPromoteTicket else null,
        fork = if (session != null) onForkChat else null)
}
