package com.galiais.agent.ui

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.newId
import com.galiais.agent.ui.ds.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun BotRound.hasDeliveryCard(): Boolean =
    (mode == BotMode.ARENA && steps.any { it.worktree != null }) || worktree != null

@Composable
internal fun BotRoomScreen(
    app: GaliaisApplication, snackbar: SnackbarHostState, id: String, back: () -> Unit, open: (ConversationKey) -> Unit,
    target: String? = null, openRoom: ((String) -> Unit)? = null,
) {
    val manager = app.conversations.bots
    val state by manager.state.collectAsState()
    val data = state.space
    val room = data?.rooms?.find { it.id == id }
    val action = rememberBotAction(snackbar)
    var settings by remember { mutableStateOf(false) }
    var showBoard by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<BotRoom?>(null) }
    var steerTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) } // roundId, stepKey, name
    val activeBoardCount = remember(room?.board) { room?.board?.count { !it.resolved } ?: 0 }

    SubPageScaffold(room?.title ?: "Bot 房间", back, snackbar, scrollable = false, actions = {
        if (room != null) {
            CompactActionButton(
                if (activeBoardCount > 0) "黑板 $activeBoardCount" else "黑板",
                { showBoard = true },
                Modifier.testTag("bot-room-board"),
                icon = GaliaisIcons.BookOpen,
                ghost = true,
            )
            CompactActionButton("管理", { settings = true }, icon = GaliaisIcons.Gear)
        }
    }) {
        if (room == null) {
            BotHint(state.failure ?: if (data == null) "读取房间中" else "当前环境中没有此房间")
            return@SubPageScaffold
        }
        val history = remember(data.rounds, id) { data.rounds.filter { it.room == id } }
        val index = remember(target, id, history.size) {
            if (target == null || history.none { it.id == target }) 0
            else history.asReversed().takeWhile { it.id != target }.sumOf {
                it.steps.size + 1 + (if (it.hasDeliveryCard()) 1 else 0)
            }
        }
        val list = rememberLazyListState(initialFirstVisibleItemIndex = index)
        var reply by rememberSaveable(id) { mutableStateOf("") }
        var selected by rememberSaveable(id) { mutableStateOf(emptyList<String>()) }
        var beforeQuote by rememberSaveable(id) { mutableStateOf(emptyList<String>()) }
        val requests by app.conversations.requests.collectAsState()
        val pending = remember(requests) { requests.mapNotNull { it.conversation }.toSet() }
        val busy = history.any { it.active }
        val activeKeys = remember(history) {
            history.asSequence().filter { it.active }.flatMap { it.steps }.filter { it.phase.active }.mapNotNull { it.key }.toSet()
        }
        val roomRequests = remember(requests, activeKeys) {
            if (activeKeys.isEmpty()) emptyList() else requests.filter { it.conversation in activeKeys }
        }
        val reduced = LocalReducedMotion.current
        val scope = rememberCoroutineScope()
        val fade = remember(reduced) { tween<Float>(SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reduced)) }
        fun LazyItemScope.arrival() = if (reduced) Modifier else Modifier.animateItem(
            fadeInSpec = fade, placementSpec = null, fadeOutSpec = null,
        )
        val latest = history.lastOrNull()?.id
        LaunchedEffect(latest) {
            if (history.isNotEmpty() && list.firstVisibleItemIndex == 0) list.scrollToItem(0)
        }
        if (history.isEmpty()) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BotPortraits(data, room.members, 50.dp)
                Text(room.members.joinToString(" · ") { data.profile(it).name }, style = SolTheme.typography.titleMedium,
                    color = G.ink, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BotPolicyBadge(room.effectivePolicy)
                    if (room.memberApprovals.isNotEmpty()) BotApprovalBadge(room)
                    SolBadge(room.contextStrategy.label)
                }
                BotCaption(room.cwd, lines = 2)
                if (room.notes.isNotBlank()) BotHint(room.notes.take(200))
                BotHint(if (room.members.size == 1) "发送消息后按所选策略执行" else "默认发给全体，输入 @名称 点名")
            }
        } else {
            Box(Modifier.weight(1f)) {
                LazyColumn(state = list, reverseLayout = true,
                    modifier = Modifier.fillMaxSize().testTag("bot-room-history"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Reverse layout keeps the newest answer by the composer. Compose only visible speakers.
                    for (task in history.asReversed()) {
                        if (task.mode == BotMode.ARENA && task.steps.any { it.worktree != null }) {
                            item(key = "${task.id}/arena", contentType = "arena") {
                                BotArenaComparisonCard(app, data, task, busy, action, arrival())
                            }
                        } else if (task.worktree != null) {
                            item(key = "${task.id}/worktree", contentType = "worktree") {
                                BotWorktreeCard(app, data.env, task.id, null, "本轮隔离工作树", task.worktree, busy, action, arrival())
                            }
                        }
                        items(task.steps.size, key = { i -> "${task.id}/${task.steps[task.steps.lastIndex - i].stepKey}" },
                            contentType = { "answer" }) { i ->
                            val position = task.steps.lastIndex - i
                            val step = task.steps[position]
                            BotAnswer(
                                app = app,
                                task = task,
                                position = position,
                                avatar = data.profile(step.bot).avatar,
                                pending = step.key in pending,
                                modifier = arrival(),
                                action = action,
                                open = open,
                                quote = {
                                    if (reply.isBlank()) beforeQuote = selected
                                    reply = "${step.name} · ${step.text}".take(8000)
                                    selected = listOf(step.bot)
                                },
                                pin = if (busy) null else ({
                                    edit = room.copy(notes = listOf(room.notes, "${step.name} · ${step.text}")
                                        .filter(String::isNotBlank).joinToString("\n"))
                                }),
                                onSteer = if (step.phase == BotPhase.RUNNING && step.key != null) ({
                                    steerTarget = Triple(task.id, step.stepKey, step.name)
                                }) else null,
                                onSkip = if (step.phase.active) ({
                                    action { manager.skipStep(data.env, task.id, step.stepKey) }
                                }) else null,
                                onAdoptBoard = { suggestion ->
                                    action {
                                        val head = manager.gitHead(room.cwd)
                                        manager.addBoardItem(data.env, room.id, BotBoardItem(
                                            kind = suggestion.kind,
                                            title = suggestion.title,
                                            content = suggestion.content,
                                            sourceRoundId = task.id,
                                            sourceBotId = step.bot,
                                            baseCommit = head,
                                        ))
                                        snackbar.showSnackbar("已采纳到房间黑板 · ${suggestion.title}")
                                    }
                                },
                                onAddBoard = {
                                    action {
                                        val head = manager.gitHead(room.cwd)
                                        manager.addBoardItem(data.env, room.id, BotBoardItem(
                                            kind = BotBoardKind.DECISION,
                                            title = "${step.name} 的结论",
                                            content = step.text.trim().take(600),
                                            sourceRoundId = task.id,
                                            sourceBotId = step.bot,
                                            baseCommit = head,
                                        ))
                                        snackbar.showSnackbar("已写入房间黑板")
                                    }
                                },
                                onPromoteTicket = {
                                    action {
                                        val ticket = manager.promoteToTicket(data.env, task.id, step.stepKey)
                                        snackbar.showSnackbar(if (ticket != null) "已转交 Super Agent · ${ticket.title}" else "当前环境暂不支持创建工单")
                                    }
                                },
                                onForkChat = {
                                    action {
                                        val forked = manager.forkStepToChat(data.env, task.id, step.stepKey)
                                        if (forked != null) open(forked) else snackbar.showSnackbar("当前引擎暂不支持分叉会话")
                                    }
                                },
                            )
                        }
                        item(key = task.id, contentType = "prompt") {
                            BotQuestion(task, pending, arrival(), action, onStop = { action { manager.stop(data.env, task.id) } },
                                onRetry = if (busy) null else ({ action { manager.retry(data.env, task.id) } }))
                        }
                    }
                }
                val away by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 100 } }
                if (away) ScrollToBottomFab({
                    scope.launch { if (reduced) list.scrollToItem(0) else list.animateScrollToItem(0) }
                }, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), running = busy)
            }
        }
        if (roomRequests.isNotEmpty()) {
            BotInlineRequestDock(app, roomRequests)
        }
        BotComposer(app, data, room, selected, { selected = it }, reply, {
            reply = ""
            selected = beforeQuote
        }, action, busy) {
            selected = emptyList()
            reply = ""
            if (history.isNotEmpty()) list.scrollToItem(0)
        }
        if (showBoard) BotBoardSheet(app, data, room, action) { showBoard = false }
        steerTarget?.let { (roundId, stepKey, name) ->
            BotSteerDialog(name, { steerTarget = null }) { guidance ->
                manager.steerStep(data.env, roundId, stepKey, guidance)
                steerTarget = null
            }
        }
        if (settings) {
            BotRoomManageDialog(
                data = data,
                room = room,
                history = history,
                busy = busy,
                action = action,
                onDismiss = { settings = false },
                onResetTopic = { action { manager.resetTopic(data.env, room.id); snackbar.showSnackbar("已开启新话题，后续回复从全新上下文开始") } },
                onInvite = { botId -> action { manager.inviteMember(data.env, room.id, botId) } },
                onRemove = { botId -> action { manager.removeMember(data.env, room.id, botId) } },
                onCloneRoom = if (openRoom != null) ({
                    settings = false
                    edit = BotRoom(title = "", cwd = room.cwd, members = room.members, mode = room.mode,
                        allowEdits = room.allowEdits, workspacePolicy = room.effectivePolicy)
                }) else null,
                onEdit = { settings = false; edit = room },
                onDelete = { settings = false; delete = true },
            )
        }
        edit?.let { r -> BotRoomEditor(app, data, r, { edit = null }) { next ->
            edit = null
            if (next.id != room.id) openRoom?.invoke(next.id)
        } }
        if (delete) {
            BotDeleteRoomDialog(
                onDismiss = { delete = false },
                onConfirm = { deleteSessions ->
                    action {
                        manager.deleteRoom(data.env, id, deleteSessions = deleteSessions)
                        delete = false
                        back()
                    }
                },
            )
        }
    }
}

@Composable
private fun BotInlineRequestDock(app: GaliaisApplication, requests: List<PendingRequest>) {
    var index by remember(requests.size) { mutableIntStateOf(0) }
    val safeIndex = index.coerceIn(0, (requests.size - 1).coerceAtLeast(0))
    val current = requests.getOrNull(safeIndex) ?: return
    val pos = if (requests.size > 1) "${safeIndex + 1}/${requests.size}" else null
    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("bot-inline-request-dock")) {
        RequestCard(
            request = current,
            queuePosition = pos,
            onPrevQueue = if (requests.size > 1) ({ index = if (safeIndex <= 0) requests.lastIndex else safeIndex - 1 }) else null,
            onNextQueue = if (requests.size > 1) ({ index = if (safeIndex >= requests.lastIndex) 0 else safeIndex + 1 }) else null,
            maxBodyHeight = 200.dp,
            compactMode = true,
            onDecision = { decision -> app.conversations.resolve(current, decision) },
        )
    }
}

@Composable
private fun BotRoomManageDialog(
    data: BotSpace,
    room: BotRoom,
    history: List<BotRound>,
    busy: Boolean,
    action: BotAction,
    onDismiss: () -> Unit,
    onResetTopic: () -> Unit,
    onInvite: (String) -> Unit,
    onRemove: (String) -> Unit,
    onCloneRoom: (() -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val totalMicros = remember(history) {
        history.asSequence().flatMap { it.steps.asSequence() }.mapNotNull { it.trace?.costMicros }.sum()
    }
    val inviteCandidates = remember(data.profiles, room.members, room.effectivePolicy) {
        data.profiles.filter { p ->
            p.id !in room.members && (EngineKind.of(p.route.engineId).supportsBotWorkspace(room.effectivePolicy))
        }
    }
    GaliaisAlertDialog("房间管理", onDismiss, "关闭", onDismiss, dismissText = null) {
        BotPortraits(data, room.members, 36.dp)
        Text(room.members.joinToString(" · ") { data.profile(it).name }, color = G.ink, style = SolTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BotPolicyBadge(room.effectivePolicy)
            if (room.memberApprovals.isNotEmpty()) BotApprovalBadge(room)
            SolBadge(room.contextStrategy.label)
            formatBotCost(totalMicros)?.let { SolBadge("累计 $it") }
        }
        BotHint(room.cwd)
        if (room.notes.isNotEmpty()) BotHint(room.notes)
        if (busy) BotHint("结束任务后可以调整成员、开启新话题或删除房间。")
        if (!busy && (history.isNotEmpty() || room.memberThreads.isNotEmpty())) {
            SecondaryPillButton("开启新话题", { onDismiss(); onResetTopic() })
        }
        if (!busy && room.members.size > 2) {
            SectionLabel("移除成员")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                room.members.forEach { memberId ->
                    SolChip(data.profile(memberId).name, { onRemove(memberId) }, leadingIcon = GaliaisIcons.Close)
                }
            }
        }
        if (!busy && room.members.size > 1 && inviteCandidates.isNotEmpty() && room.members.size < 8) {
            SectionLabel("邀请成员加入")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                inviteCandidates.forEach { candidate ->
                    SolChip(candidate.name, { onInvite(candidate.id) }, leadingIcon = GaliaisIcons.Add)
                }
            }
        }
        if (onCloneRoom != null) SecondaryPillButton("换成员另建房间", onCloneRoom)
        SecondaryPillButton("编辑房间与记忆", onEdit, enabled = !busy)
        SecondaryPillButton("删除房间", onDelete, enabled = !busy, danger = true)
    }
}

@Composable
private fun BotDeleteRoomDialog(onDismiss: () -> Unit, onConfirm: (Boolean) -> Unit) {
    var cleanSessions by remember { mutableStateOf(false) }
    GaliaisAlertDialog(
        "删除房间",
        onDismiss,
        "删除",
        onConfirm = { onConfirm(cleanSessions) },
        danger = true,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BotHint("将移除房间消息、黑板、记忆和定时任务。Bot 本身会保留。")
            SettingsToggleRow(
                "同时清理底层原会话",
                "关闭时原会话仍会被主列表隐藏，但保留在磁盘上。",
                cleanSessions,
                { cleanSessions = it },
            )
        }
    }
}

@Composable
private fun BotComposer(
    app: GaliaisApplication, data: BotSpace, room: BotRoom, selected: List<String>, select: (List<String>) -> Unit,
    reply: String, clearReply: () -> Unit, action: BotAction, busy: Boolean, sent: suspend () -> Unit,
) {
    val manager = app.conversations.bots
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ready by app.conversations.initialSyncDone.collectAsState()
    val allowedModes = remember(room.effectivePolicy) { allowedBotModes(room.effectivePolicy) }
    var mode by rememberSaveable(room.id, room.mode, room.effectivePolicy) {
        mutableStateOf(if (room.mode in allowedModes) room.mode else allowedModes.first())
    }
    var text by rememberSaveable(room.id) { mutableStateOf("") }
    var attachments by remember(room.id) { mutableStateOf(emptyList<BotAttachment>()) }
    var sending by remember { mutableStateOf(false) }
    var access by remember(room.id) { mutableStateOf<BotRoom?>(null) }
    var roster by remember { mutableStateOf(false) }
    var schedule by remember { mutableStateOf(false) }
    var showAttachBar by remember(room.id) { mutableStateOf(false) }
    var addFile by remember { mutableStateOf(false) }
    val recipients = selected.ifEmpty { room.members }
    val mentioned = remember(text, selected, room, data.profiles) {
        if ('@' in text && selected.isEmpty() && room.members.size > 1)
            runCatching { data.targets(room, text, selected) }.getOrNull()?.takeIf { it != room.members }
        else null
    }
    val mentionTrigger = remember(text, selected, room.members) {
        if (selected.isNotEmpty() || room.members.size < 2) null
        else Regex("""(?:^|\s)@([\p{L}\p{N}_-]*)$""").find(text)?.groupValues?.get(1)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = runCatching { loadScaledImageAttachment(context, uri) }.getOrNull()
            if (loaded == null) {
                app.conversations.notify("无法读取所选图片")
                return@launch
            }
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.filesDir, "bot_attachments").apply { mkdirs() }
                    val ext = if (loaded.mimeType.contains("png", true)) "png" else "jpg"
                    val out = File(dir, "${newId()}.$ext")
                    out.writeBytes(Base64.decode(loaded.base64, Base64.DEFAULT))
                    out.absolutePath
                }.getOrNull()
            }
            if (saved != null && attachments.size < 12) {
                attachments = attachments + BotAttachment("image", saved, "图片 ${attachments.count { it.kind == "image" } + 1}")
            }
        }
    }

    CrispCard(padding = PaddingValues(10.dp), verticalSpacing = 7.dp, background = G.surfaceElevated) {
        if (mentionTrigger != null) {
            val candidates = room.members.map { data.profile(it) }.filter {
                mentionTrigger.isEmpty() || it.name.contains(mentionTrigger, ignoreCase = true)
            }
            if (candidates.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    candidates.forEach { member ->
                        SolChip("@${member.name}", {
                            text = text.replace(Regex("""@[\p{L}\p{N}_-]*$"""), "@${member.name} ")
                        }, leadingIcon = GaliaisIcons.AtSign)
                    }
                }
            }
        }
        if (mentioned != null) BotCaption("点名 · " + mentioned.joinToString("、") { data.profile(it).name }, lines = 2)
        if (reply.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(reply, style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.weight(1f), maxLines = 2)
            CompactActionButton("取消引用", clearReply, ghost = true)
        }
        if (attachments.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                attachments.forEachIndexed { idx, att ->
                    val icon = when (att.kind) {
                        "image" -> GaliaisIcons.Image
                        "git_diff" -> GaliaisIcons.FileDiff
                        else -> GaliaisIcons.File
                    }
                    SolChip(att.label.ifBlank { att.path.substringAfterLast('/') }.take(24), {
                        attachments = attachments.filterIndexed { i, _ -> i != idx }
                    }, leadingIcon = icon, selected = true)
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val target = when {
                recipients.size == 1 -> data.profile(recipients.first()).name
                selected.isEmpty() -> "全体"
                else -> "${selected.size} 位成员"
            }
            val label = if (recipients.size > 1) "$target · ${mode.label}" else target
            SolButton(label, { roster = true },
                variant = SolButtonVariant.Tonal, size = SolSize.Sm,
                leadingIcon = if (recipients.size == 1) GaliaisIcons.AtSign else mode.symbol,
                trailingIcon = GaliaisIcons.ChevronDown)
            CompactActionButton(room.accessLabel, { access = room }, Modifier.testTag("bot-execution-policy"),
                icon = if (BotApproval.FULL_ACCESS in room.memberApprovals.values) GaliaisIcons.AlertTriangle else GaliaisIcons.ShieldCheck,
                enabled = !sending && !busy, tonal = true)
            SolIconButton(
                GaliaisIcons.Add,
                "添加参考材料",
                { showAttachBar = !showAttachBar },
                size = SolSize.Sm,
                tone = if (showAttachBar || attachments.isNotEmpty()) SolTone.Accent else SolTone.Neutral,
                enabled = !sending,
            )
            if (!room.canEdit && reply.isEmpty()) CompactActionButton("定时", { schedule = true },
                icon = GaliaisIcons.Clock, ghost = true, enabled = text.isNotBlank() && !sending)
        }
        if (showAttachBar) {
            val hasDiff = attachments.any { it.kind == "git_diff" }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactActionButton("图片", {
                    imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }, icon = GaliaisIcons.Image, ghost = true, enabled = !sending && attachments.size < 12)
                CompactActionButton("引用文件", { addFile = true },
                    icon = GaliaisIcons.File, ghost = true, enabled = !sending && attachments.size < 12)
                CompactActionButton(if (hasDiff) "移除 Git 变更" else "附带 Git 变更", {
                    attachments = if (hasDiff) attachments.filterNot { it.kind == "git_diff" }
                    else if (attachments.size < 12) attachments + BotAttachment("git_diff", room.cwd, "当前 Git 变更")
                    else attachments
                }, icon = GaliaisIcons.FileDiff, primary = hasDiff, ghost = !hasDiff, enabled = !sending)
            }
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(text, { text = it }, Modifier.weight(1f).testTag("bot-message"), enabled = !sending,
                placeholder = { Text(if (ready) "发送消息" else "请先启动环境") }, maxLines = 5)
            SolButton("发送", {
                if (!sending) {
                    sending = true
                    val currentAtts = attachments
                    action {
                        try {
                            manager.send(data.env, room.id, text, mode, selected, reply, currentAtts)
                            text = ""
                            attachments = emptyList()
                            sent()
                        } finally { sending = false }
                    }
                }
            }, enabled = ready && text.isNotBlank() && !sending, loading = sending, leadingIcon = GaliaisIcons.Send)
        }
    }
    access?.let { initial ->
        BotAccessDialog(app, data, initial, { access = null }) { access = null }
    }
    if (roster) {
        var choices by remember { mutableStateOf(selected) }
        var next by remember { mutableStateOf(if (mode in allowedModes) mode else allowedModes.first()) }
        GaliaisAlertDialog("选择发言成员", { roster = false }, "确认", {
            select(choices)
            mode = next
            roster = false
        }) {
            BotHint("不选默认全体，发言顺序按选择顺序排列")
            MemberChoices(data, room.members, choices) { choices = it }
            if (choices.isNotEmpty()) CompactActionButton("恢复全体", { choices = emptyList() }, ghost = true, icon = GaliaisIcons.Undo)
            if (allowedModes.size == 1) BotHint("直接编辑按顺序执行。")
            else if (room.members.size > 1) {
                BotModeChoices(next, { next = it }, allowedModes)
                BotOrderPreview(data, choices.ifEmpty { room.members }, next)
            }
        }
    }
    if (addFile) {
        var path by remember { mutableStateOf("") }
        BotForm("引用项目文件", "添加", { addFile = false }, {
            val clean = path.trim()
            require(clean.isNotEmpty()) { "请输入相对或绝对文件路径" }
            attachments = attachments + BotAttachment("file", clean, clean.substringAfterLast('/'))
            addFile = false
        }) {
            BotHint("路径会作为结构化参考材料提供给所有参与成员。")
            GaliaisTextField(path, { path = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("文件路径") }, placeholder = { Text("如 src/auth/token.ts") })
        }
    }
    if (schedule) {
        BotAutomationDialog(
            data = data,
            room = room,
            promptText = text,
            mode = mode,
            selected = selected,
            onDismiss = { schedule = false },
            onCreate = { trigger, minutes, repeat, hour, minute, charging, unmetered, skipUnchanged, maxMicros ->
                manager.schedule(
                    env = data.env,
                    roomId = room.id,
                    prompt = text,
                    mode = mode,
                    selected = selected,
                    minutes = minutes,
                    repeat = repeat,
                    triggerKind = trigger,
                    dailyHour = hour,
                    dailyMinute = minute,
                    charging = charging,
                    unmetered = unmetered,
                    skipIfUnchanged = skipUnchanged,
                    maxDailyMicros = maxMicros,
                )
                text = ""
                schedule = false
                select(emptyList())
            },
        )
    }
}
