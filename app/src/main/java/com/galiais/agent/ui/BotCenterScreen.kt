package com.galiais.agent.ui

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal typealias BotAction = (suspend () -> Unit) -> Unit

@Composable
internal fun rememberBotAction(snackbar: SnackbarHostState): BotAction {
    val scope = rememberCoroutineScope()
    return remember(scope, snackbar) {
        { action ->
            scope.launch {
                val notice = try {
                    action()
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: "操作未完成"
                }
                if (notice != null) snackbar.showSnackbar(notice)
            }
        }
    }
}

@Composable
internal fun BotHint(text: String, error: Boolean = false) {
    Text(text, style = SolTheme.typography.bodySmall, color = if (error) G.danger else G.inkMuted)
}

internal fun botTime(time: Long): String = UiTimeFormat.formatMonthDayTime(time)

@Composable
internal fun BotCenterScreen(
    app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit, room: (String) -> Unit,
) {
    val manager = app.conversations.bots
    val state by manager.state.collectAsState()
    val data = state.space
    val action = rememberBotAction(snackbar)
    val ready by app.conversations.initialSyncDone.collectAsState()
    SubPageScaffold("Bot 中心", onBack, snackbar, loading = data == null && state.failure == null, scrollable = false) {
        if (data == null) {
            state.failure?.let {
                BotHint(it, true)
                SecondaryPillButton("重新读取", { action { manager.connect(ready = ready && app.runtime.snapshot.value.ready) } })
            }
            return@SubPageScaffold
        }
        key(data.env) {
            val focus = LocalFocusManager.current
            var listTab by rememberSaveable { mutableIntStateOf(0) }
            var showTasks by rememberSaveable { mutableStateOf(false) }
            var draft by remember { mutableStateOf<BotProfile?>(null) }
            var access by remember(data.env) { mutableStateOf<BotRoom?>(null) }
            var newRoom by remember { mutableStateOf<BotRoom?>(null) }
            var roomSearch by rememberSaveable { mutableStateOf("") }
            var profileSearch by rememberSaveable { mutableStateOf("") }
            val settings by app.settings.state.collectAsState()
            val profiles = data.profiles
            val busy = data.rounds.count { it.active }
            val requests by app.conversations.requests.collectAsState()
            val pending = remember(requests) { requests.mapNotNull { it.conversation }.toSet() }
            val roomScroll = rememberLazyListState()
            val profileScroll = rememberLazyListState()
            val taskScroll = rememberLazyListState()
            fun createBot() { draft = BotProfile(name = "", route = settings.worker()) }
            fun createRoom() { newRoom = BotRoom(title = "", cwd = settings.defaultCwd, members = emptyList()) }
            fun selectTab(index: Int) {
                focus.clearFocus()
                showTasks = index == 2
                if (!showTasks) listTab = index
            }
            val tab = if (showTasks) 2 else listTab
            SegmentedPillBar(
                listOf(0 to "房间", 1 to "Bot", 2 to if (busy > 0) "任务 $busy" else "任务"),
                tab, onSelect = ::selectTab,
            )
            if (!ready && profiles.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SolIcon(GaliaisIcons.PowerOff, null, Modifier.size(14.dp), G.inkMuted)
                    BotHint("当前离线，启动运行环境后可对话")
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth()) {
                val showSearch = !showTasks && profiles.isNotEmpty()
                AnimatedExpandable(showSearch) {
                    val rooms = listTab == 0
                    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SolSearchField(
                            if (rooms) roomSearch else profileSearch,
                            { if (rooms) roomSearch = it else profileSearch = it },
                            if (rooms) "搜索房间或消息" else "搜索名称或职责",
                            Modifier.weight(1f), enabled = showSearch,
                        )
                        SolButton(if (rooms) "新建房间" else "新建 Bot",
                            { if (rooms) createRoom() else createBot() },
                            leadingIcon = GaliaisIcons.Add, enabled = showSearch)
                    }
                }
                KeepAliveTabHost(tab, 3, Modifier.weight(1f).fillMaxWidth()) { page ->
                    when {
                        page == 2 -> BotTasks(data, manager, action, room, pending, taskScroll)
                        profiles.isEmpty() -> BotGettingStarted(page == 0, ::createBot)
                        page == 0 -> RoomList(data, roomSearch, room, roomScroll, pending)
                        else -> BotProfiles(profiles, profileSearch, profileScroll, settings, edit = { draft = it },
                            access = { p ->
                                access = data.privateChat(p.id, settings.defaultCwd)
                                    ?: BotRoom(title = p.name, cwd = settings.defaultCwd, members = listOf(p.id))
                            }) { p ->
                            val direct = data.privateChat(p.id, settings.defaultCwd)
                            if (direct != null) room(direct.id) else {
                                val next = BotRoom(title = p.name, cwd = settings.defaultCwd, members = listOf(p.id))
                                action { manager.saveRoom(data.env, next); room(next.id) }
                            }
                        }
                    }
                }
            }
            draft?.let { bot ->
                BotEditor(app, data, bot, onClose = { draft = null }, onSaved = {
                    draft = null
                    profileSearch = ""
                    selectTab(1)
                })
            }
            access?.let { initial ->
                BotAccessDialog(app, data, initial, { access = null }) {
                    access = null
                    room(it.id)
                }
            }
            newRoom?.let { r ->
                BotRoomEditor(app, data, r, onDismiss = { newRoom = null }) { saved ->
                    newRoom = null
                    room(saved.id)
                }
            }
        }
    }
}

@Composable
private fun BotGettingStarted(rooms: Boolean, create: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            BotWelcome(
                if (rooms) "还没有房间" else "创建第一位 Bot",
                if (rooms) "先创建 Bot，再邀请成员加入房间" else "选择 Agent 并设定职责，支持单聊或多 Bot 协作",
                if (rooms) GaliaisIcons.Users else GaliaisIcons.Bot,
            ) {
                SolButton("新建 Bot", create, Modifier.testTag("bot-create"), leadingIcon = GaliaisIcons.Add)
            }
        }
    }
}

@Composable
private fun BotProfiles(
    profiles: List<BotProfile>, search: String, scroll: LazyListState, settings: SettingsState,
    edit: (BotProfile) -> Unit, access: (BotProfile) -> Unit, chat: (BotProfile) -> Unit,
) {
    val matches = remember(profiles, search) {
        profiles.filter { it.name.contains(search, true) || it.instructions.contains(search, true) }
    }
    LazyColumn(state = scroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (matches.isEmpty()) item { BotWelcome("未找到 Bot", "试试其他名称或职责", GaliaisIcons.Search) }
        items(matches, key = { it.id }) { p ->
            BotProfileCard(p, settings, edit = { edit(p) }, access = { access(p) },
                copy = { edit(BotProfile(name = "", route = p.route, instructions = p.instructions)) },
                chat = { chat(p) })
        }
    }
}

@Composable
private fun BotProfileCard(p: BotProfile, settings: SettingsState, edit: () -> Unit, access: () -> Unit, copy: () -> Unit, chat: () -> Unit) {
    CrispCard(verticalSpacing = 8.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BotPortrait(p.avatar, 44.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(p.name, style = SolTheme.typography.titleMedium, color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                BotCaption(resolveSuperAgentEngineLabel(p.route.engineId, settings))
            }
            CompactActionButton("私聊", chat, icon = GaliaisIcons.Comments, primary = true)
        }
        if (p.instructions.isNotBlank()) Text(p.instructions.take(240), color = G.ink, style = SolTheme.typography.bodyMedium,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (p.policy.outputStyle != BotOutputStyle.FREE || p.policy.contextStrategy != BotContextStrategy.PERSISTENT_THREAD) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (p.policy.outputStyle != BotOutputStyle.FREE) SolBadge(p.policy.outputStyle.label)
                if (p.policy.contextStrategy != BotContextStrategy.PERSISTENT_THREAD) SolBadge(p.policy.contextStrategy.label)
            }
        }
        Hairline()
        Row(verticalAlignment = Alignment.CenterVertically) {
            BotCaption(p.route.model ?: "默认模型", Modifier.weight(1f))
            CompactActionButton("策略", access, Modifier.testTag("bot-private-policy-${p.id}"), icon = GaliaisIcons.ShieldCheck, ghost = true)
            SolIconButton(GaliaisIcons.Copy, "复制${p.name}", copy, size = SolSize.Sm)
            SolIconButton(GaliaisIcons.Edit, "编辑${p.name}", edit, size = SolSize.Sm)
        }
    }
}

@Composable
private fun RoomList(data: BotSpace, search: String, open: (String) -> Unit, scroll: LazyListState, pending: Set<ConversationKey>) {
    val latest = remember(data.rounds) { data.rounds.associateBy { it.room } }
    val active = remember(data.rounds) { data.rounds.filter { it.active }.asReversed().associateBy { it.room } }
    val matches = remember(data.rounds, search) {
        if (search.isBlank()) emptyMap() else data.rounds.filter {
            it.prompt.contains(search, true) || it.steps.any { s -> s.text.contains(search, true) }
        }.associateBy { it.room }
    }
    val list = remember(data, search) {
        data.rooms.filter { r -> r.id in matches || r.title.contains(search, true) ||
            r.members.any { data.profile(it).name.contains(search, true) } }.sortedByDescending { latest[it.id]?.created }
    }
    LazyColumn(state = scroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (list.isEmpty()) item {
            if (search.isBlank()) BotWelcome("还没有房间", "新建房间邀请成员，或在 Bot 页发起私聊", GaliaisIcons.Comments)
            else BotWelcome("未找到房间", "试试成员名或消息中的关键词", GaliaisIcons.Search)
        }
        items(list, key = { it.id }) { r ->
            val match = matches[r.id]
            val last = match ?: latest[r.id]
            val running = active[r.id]
            val openBoard = remember(r.board) { r.board.count { !it.resolved } }
            val roomCost = remember(data.rounds, r.id) {
                data.rounds.asSequence().filter { it.room == r.id }.flatMap { it.steps.asSequence() }
                    .mapNotNull { it.trace?.costMicros }.sum()
            }
            CrispCard(onClick = { open(r.id + (match?.let { "?task=${it.id}" } ?: "")) }, verticalSpacing = 9.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.title, style = SolTheme.typography.titleMedium, color = G.ink, modifier = Modifier.weight(1f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    when {
                        running != null -> BotRoundStatus(running, pending)
                        r.memberApprovals.isNotEmpty() -> BotApprovalBadge(r)
                        r.usesWorktree -> BotPolicyBadge(BotWorkspacePolicy.ISOLATED_WORKTREE)
                        r.canEdit -> BotPolicyBadge(BotWorkspacePolicy.DIRECT_WORKSPACE)
                        r.members.size == 1 -> SolBadge("私聊", leadingIcon = GaliaisIcons.Comments)
                        else -> SolBadge(r.mode.label, tone = SolTone.Accent, leadingIcon = r.mode.symbol)
                    }
                }
                val excerpt = last?.steps?.lastOrNull { it.phase == BotPhase.DONE }
                val text = when {
                    last == null -> r.notes.ifBlank { r.cwd }
                    match == null && excerpt != null && last.completed -> "${excerpt.name} · ${excerpt.text.take(140)}"
                    else -> last.prompt
                }
                Text(text.take(160), style = SolTheme.typography.bodyMedium, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BotPortraits(data, r.members, 26.dp)
                    val names = r.members.take(3).joinToString("、") { data.profile(it).name }
                    val meta = buildList {
                        add(if (r.members.size > 3) "${r.members.size} 位成员" else names)
                        if (openBoard > 0) add("黑板 $openBoard")
                        formatBotCost(roomCost)?.let(::add)
                    }.joinToString(" · ")
                    BotCaption(meta, Modifier.weight(1f))
                    if (last != null) BotCaption(botTime(last.created))
                    SolIcon(GaliaisIcons.ChevronRight, null, Modifier.size(14.dp), G.inkMuted)
                }
            }
        }
    }
}

@Composable
private fun BotTasks(data: BotSpace, manager: BotCoordinator, action: BotAction, open: (String) -> Unit,
    pending: Set<ConversationKey>, scroll: LazyListState) {
    var remove by remember { mutableStateOf<BotRoutine?>(null) }
    val tasks = remember(data.rounds) { data.rounds.asReversed().sortedByDescending { it.active } }
    val running = tasks.count { it.active }
    val totalSpend = remember(data.rounds) {
        data.rounds.asSequence().flatMap { it.steps.asSequence() }.mapNotNull { it.trace?.costMicros }.sum()
    }
    LazyColumn(state = scroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (tasks.isEmpty() && data.routines.isEmpty()) item {
            BotWelcome("还没有任务", "在房间里发送消息或创建定时任务", GaliaisIcons.ListCheck)
        }
        formatBotCost(totalSpend)?.let { spend ->
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SolIcon(GaliaisIcons.BarChart, null, Modifier.size(14.dp), G.inkMuted)
                    BotCaption("累计模型费用 · $spend")
                }
            }
        }
        fun androidx.compose.foundation.lazy.LazyListScope.rounds(group: List<BotRound>) {
            items(group, key = { it.id }) { task ->
                val roundCost = remember(task) { task.steps.mapNotNull { it.trace?.costMicros }.sum() }
                CrispCard(onClick = { open("${task.room}?task=${task.id}") }, verticalSpacing = 10.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(data.room(task.room).title, Modifier.weight(1f), style = SolTheme.typography.titleSmall,
                            color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        BotRoundStatus(task, pending)
                    }
                    Text(task.prompt.take(150), style = SolTheme.typography.bodyMedium, color = G.ink,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    BotRoundProgress(task)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val footer = listOfNotNull(botTime(task.created), formatBotCost(roundCost)).joinToString(" · ")
                        BotCaption(footer, Modifier.weight(1f))
                        if (task.active) CompactActionButton("停止任务", { action { manager.stop(data.env, task.id) } },
                            danger = true, ghost = true, icon = GaliaisIcons.Stop)
                        else SolIcon(GaliaisIcons.ChevronRight, null, Modifier.size(16.dp), G.inkMuted)
                    }
                }
            }
        }
        if (running > 0) {
            item { SectionLabel("进行中") }
            rounds(tasks.take(running))
        }
        if (data.routines.isNotEmpty()) item { SectionLabel("定时任务") }
        items(data.routines, key = { it.id }) { task ->
            val guards = remember(task) {
                buildList {
                    if (task.charging) add("仅充电")
                    if (task.unmetered) add("仅不计费网络")
                    if (task.skipIfUnchanged) add("无新提交跳过")
                    formatBotCost(task.maxDailyMicros)?.let { add("日限 $it") }
                }
            }
            CrispCard(verticalSpacing = 8.dp) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    SolIcon(if (task.triggerKind == BotTriggerKind.GIT_COMMIT) GaliaisIcons.GitBranch else GaliaisIcons.Clock,
                        null, Modifier.size(18.dp), G.accent)
                    Text(data.room(task.room).title, Modifier.weight(1f), style = SolTheme.typography.titleSmall, color = G.ink)
                    SolBadge(formatBotRoutineBadge(task),
                        tone = if (task.due == null) SolTone.Neutral else SolTone.Accent)
                }
                Text(task.prompt.take(150), style = SolTheme.typography.bodyMedium, color = G.ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (task.notice.isNotBlank()) BotHint(task.notice, true)
                BotCaption(task.targets.joinToString("、") { data.profile(it).name } +
                    if (task.targets.size > 1) " · ${task.mode.label}" else "", lines = 2)
                if (guards.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        guards.forEach { SolBadge(it) }
                    }
                }
                task.scheduledAt?.let { BotHint("下次执行 · ${botTime(it)}") }
                if (task.enabled && task.triggerKind == BotTriggerKind.GIT_COMMIT) {
                    BotHint("等待仓库新提交自动触发")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompactActionButton(if (task.due != null) "暂停" else "启用", { action { manager.toggleRoutine(data.env, task) } },
                        icon = if (task.due != null) GaliaisIcons.Pause else GaliaisIcons.Play)
                    CompactActionButton("打开房间", { open(task.room) }, ghost = true)
                    SolIconButton(GaliaisIcons.Trash, "删除定时任务", { remove = task }, size = SolSize.Sm, tone = SolTone.Danger)
                }
            }
        }
        if (tasks.size > running) {
            item { SectionLabel("任务记录") }
            rounds(tasks.drop(running))
        }
    }
    remove?.let { task ->
        GaliaisConfirmDialog("删除定时任务", "正在执行的任务和已有回复会保留。", "删除", danger = true,
            onConfirm = { action { manager.toggleRoutine(data.env, task, delete = true); remove = null } },
            onDismiss = { remove = null })
    }
}
