package com.galiais.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.galiais.agent.ui.ds.SolChip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolChoiceGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BotForm(
    title: String, confirm: String, dismiss: () -> Unit, submit: suspend () -> Unit,
    fields: @Composable ColumnScope.() -> Unit,
) {
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    GaliaisAlertDialog(title, { if (!saving) dismiss() }, confirm, onConfirm = {
        if (!saving) {
            saving = true
            scope.launch {
                try { submit() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { failure = e.message ?: "保存失败" }
                finally { saving = false }
            }
        }
    }, confirmEnabled = !saving) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            fields()
            failure?.let { BotHint(it, true) }
        }
    }
}

@Composable
internal fun BotEditor(app: GaliaisApplication, data: BotSpace, draft: BotProfile, onClose: () -> Unit, onSaved: () -> Unit) {
    val manager = app.conversations.bots
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val plugins by app.extensions.hostPlugins.collectAsState()
    val options = remember(statuses, settings.agentProfiles) {
        AgentCatalog.all().map { m ->
            m.id to if (app.conversations.hub.isInstalled(m.id)) m.name else "${m.name} · 未就绪"
        }
    }
    val original = remember(draft) { data.profiles.find { it.id == draft.id } }
    val avatars = remember(draft) { BotAvatarPool(data.profiles) }
    val initial = remember(draft) {
        when {
            draft.avatar.valid -> draft
            avatars.available -> draft.copy(avatar = avatars.draw())
            else -> null
        }
    }
    if (initial == null) {
        GaliaisAlertDialog("没有可用的头像", onClose, "关闭", onConfirm = onClose, dismissText = null) {
            BotHint("请先移除不再使用的 Bot")
        }
        return
    }
    var bot by remember(draft) { mutableStateOf(initial) }
    var remove by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(original != null && (bot.projectMemories.isNotEmpty() || bot.policy != BotProfilePolicy())) }
    val activeCwd = settings.defaultCwd
    BotForm(if (original == null) "新建 Bot" else "编辑 Bot", "保存", onClose, {
        if (bot.route.pluginBinding != null) require(plugins.botDrivers.any {
            it.id == bot.route.engineId && it.botBinding == bot.route.pluginBinding
        }) { "驱动已变化，请重新选择插件" }
        manager.saveProfile(data.env, bot.copy(name = bot.name.trim()), original)
        onSaved()
    }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BotPortrait(bot.avatar, 50.dp, Modifier.testTag("bot-avatar"))
            Column(Modifier.weight(1f)) {
                Text(bot.name.ifBlank { "未命名 Bot" }, style = SolTheme.typography.titleSmall, color = G.ink)
                BotRouteLabel(bot.route.engineId, bot.route.model)
            }
            CompactActionButton("换头像", { bot = bot.copy(avatar = avatars.draw()) },
                icon = GaliaisIcons.Refresh, ghost = true, enabled = avatars.available)
        }
        if (original == null) {
            SectionLabel("工程角色模板")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BotTemplates.all.forEach { tpl ->
                    SolChip(tpl.name, {
                        val route = settings.roleRoutes[tpl.defaultRole] ?: settings.worker()
                        bot = bot.copy(
                            name = if (bot.name.isBlank() || BotTemplates.all.any { it.name == bot.name }) tpl.name else bot.name,
                            instructions = tpl.instructions,
                            route = route,
                            policy = bot.policy.copy(outputStyle = tpl.outputStyle),
                        )
                    }, leadingIcon = GaliaisIcons.Sparkles, selected = bot.instructions == tpl.instructions)
                }
            }
            if (settings.agentProfiles.isNotEmpty()) {
                SectionLabel("从分身导入")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    settings.agentProfiles.forEach { clone ->
                        SolChip(clone.name, {
                            val imported = BotTemplates.fromClone(clone, settings)
                            bot = bot.copy(name = imported.name, route = imported.route, instructions = imported.instructions)
                        }, leadingIcon = GaliaisIcons.Bot, selected = bot.route.engineId == clone.id)
                    }
                }
            }
        }
        GaliaisTextField(bot.name, { bot = bot.copy(name = it) }, Modifier.fillMaxWidth().testTag("bot-name"),
            singleLine = true, label = { Text("名称") }, placeholder = { Text("如 研究员") })
        GaliaisTextField(bot.instructions, { bot = bot.copy(instructions = it) }, Modifier.fillMaxWidth(),
            label = { Text("职责与长期指令") }, minLines = 2, maxLines = 6)
        GaliaisTextField(bot.privateMemory, { bot = bot.copy(privateMemory = it) }, Modifier.fillMaxWidth(),
            label = { Text("私聊记忆") }, maxLines = 5)
        BotHint("职责用于所有房间，私聊记忆只在单独对话中使用。")
        CompactActionButton(
            if (showAdvanced) "收起策略与项目记忆" else "回复策略与项目记忆",
            { showAdvanced = !showAdvanced },
            icon = if (showAdvanced) GaliaisIcons.ChevronDown else GaliaisIcons.ChevronRight,
            ghost = true,
        )
        if (showAdvanced) {
            SectionLabel("输出结构")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BotOutputStyle.entries.forEach { style ->
                    SolChip(style.label, { bot = bot.copy(policy = bot.policy.copy(outputStyle = style)) },
                        selected = bot.policy.outputStyle == style, role = Role.RadioButton)
                }
            }
            if (bot.route.pluginBinding == null) {
                SectionLabel("会话上下文")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BotContextStrategy.entries.forEach { strategy ->
                        SolChip(strategy.label, { bot = bot.copy(policy = bot.policy.copy(contextStrategy = strategy)) },
                            selected = bot.policy.contextStrategy == strategy, role = Role.RadioButton)
                    }
                }
                BotHint(if (bot.policy.contextStrategy == BotContextStrategy.PERSISTENT_THREAD)
                    "持久上下文在同一房间内复用底层会话，减少重复开销。"
                else "独立上下文每轮开启全新盲评会话，适合严格防偏见评审。")
            }
            if (activeCwd.isNotBlank()) {
                val curProjMem = bot.projectMemories[activeCwd].orEmpty()
                GaliaisTextField(curProjMem, { value ->
                    val next = if (value.isBlank()) bot.projectMemories - activeCwd else bot.projectMemories + (activeCwd to value)
                    bot = bot.copy(projectMemories = next)
                }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 4,
                    label = { Text("当前项目记忆") }, placeholder = { Text("仅在 $activeCwd 房间中注入") })
            }
        }
        if (plugins.botDrivers.isNotEmpty() || bot.route.pluginBinding != null) {
            BotDriverSelector(app, plugins, bot.route) { bot = bot.copy(route = it) }
        }
        if (bot.route.pluginBinding == null) RoleRouteConfigCard(app, "bot-${draft.id}", "模型配置", "仅应用到这位 Bot", settings,
            runtime.ready && app.conversations.hub.isInstalled(bot.route.engineId), options, draft = bot.route,
            onDraft = { bot = bot.copy(route = it) })
        if (original != null) {
            val used = data.rooms.any { bot.id in it.members }
            if (used) BotHint("删除前请先移除这位 Bot 所在的房间。")
            SecondaryPillButton("删除 Bot", { remove = true }, danger = true, enabled = !used)
        }
    }
    if (remove) BotForm("删除 Bot", "删除", { remove = false }, {
        manager.deleteProfile(data.env, bot.id)
        onClose()
    }) { BotHint("将移除这位 Bot 的职责、配置和私聊记忆。") }
}

@Composable
internal fun BotDriverSelector(
    app: GaliaisApplication,
    plugins: HostPluginSnapshot,
    route: RoleRouteConfig,
    loadModels: suspend (HostAgentDriver) -> List<Pair<String, String>> = app.extensions::botDriverModels,
    onSelect: (RoleRouteConfig) -> Unit,
) {
    val active = plugins.botDrivers.singleOrNull { it.id == route.engineId && it.botBinding == route.pluginBinding }
    SectionLabel("运行方式")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SolChip("内置 Agent", { if (route.pluginBinding != null) onSelect(app.settings.state.value.worker()) },
            selected = route.pluginBinding == null, role = Role.RadioButton)
        plugins.botDrivers.forEach { driver ->
            SolChip(driver.name, {
                onSelect(RoleRouteConfig(driver.id, providerId = "", pluginBinding = driver.botBinding))
            }, leadingIcon = GaliaisIcons.Bot, selected = active == driver, role = Role.RadioButton)
        }
    }
    if (route.pluginBinding == null) return
    if (active == null) {
        BotHint("驱动已变化或不可用，请重新选择。", true)
        return
    }
    val owner = plugins.plugins.firstOrNull { it.id == active.pluginId }
    if (owner != null) BotHint(owner.name + " · " + active.pluginId + " · " + owner.version)
    else BotHint(active.name + " · " + active.pluginId)
    BotHint("此插件会收到本轮文本和相关记忆。每轮使用独立会话，仅支持手动只读讨论。")
    var choices by remember(active) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var failed by remember(active) { mutableStateOf(false) }
    var retry by remember(active) { mutableIntStateOf(0) }
    LaunchedEffect(active, retry) {
        failed = false
        try { choices = loadModels(active) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    when {
        failed -> CompactActionButton("重试加载模型", { retry++ }, icon = GaliaisIcons.Refresh, ghost = true)
        choices == null -> BotHint("正在读取插件模型")
        !choices.isNullOrEmpty() -> {
            SectionLabel("插件模型")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SolChip("默认", { onSelect(route.copy(model = null)) }, selected = route.model == null, role = Role.RadioButton)
                choices.orEmpty().forEach { (id, label) ->
                    SolChip(label, { onSelect(route.copy(model = id)) }, selected = route.model == id, role = Role.RadioButton)
                }
            }
        }
    }
}

@Composable
internal fun MemberChoices(data: BotSpace, candidates: List<String>, selected: List<String>, onSelect: (List<String>) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        candidates.forEach { id ->
            val name = data.profile(id).name
            val index = selected.indexOf(id)
            SolChip(if (index < 0) name else "${index + 1} · $name",
                { onSelect(if (index < 0) selected + id else selected - id) },
                leadingIcon = if (index < 0) GaliaisIcons.Bot else GaliaisIcons.Check,
                selected = index >= 0, role = Role.Checkbox)
        }
    }
}

internal fun allowedBotModes(policy: BotWorkspacePolicy): List<BotMode> = when (policy) {
    BotWorkspacePolicy.READ_ONLY -> listOf(
        BotMode.PARALLEL,
        BotMode.RELAY,
        BotMode.PANEL,
        BotMode.DEBATE,
        BotMode.VOTE,
        BotMode.ADVERSARIAL,
    )
    BotWorkspacePolicy.ISOLATED_WORKTREE -> listOf(BotMode.RELAY, BotMode.ARENA)
    BotWorkspacePolicy.DIRECT_WORKSPACE -> listOf(BotMode.RELAY)
}

@Composable
internal fun BotOrderPreview(data: BotSpace, members: List<String>, mode: BotMode) {
    if (members.size < 2 || mode == BotMode.PARALLEL || mode == BotMode.VOTE) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BotPortraits(data, members, 26.dp)
        val label = when (mode) {
            BotMode.PANEL -> "主持 · ${data.profile(members.first()).name}"
            BotMode.DEBATE -> if (members.size >= 3) "主持 · ${data.profile(members.first()).name} · 2 轮质询" else "2 轮交叉质询"
            BotMode.ARENA -> "各自独立工作树并行实现（限 3 位）"
            BotMode.ADVERSARIAL -> "裁决 · ${data.profile(members.first()).name} · 红蓝对抗"
            else -> members.joinToString(" → ") { data.profile(it).name }
        }
        BotCaption(label, Modifier.weight(1f), lines = 2)
    }
}

@Composable
internal fun BotModeChoices(
    mode: BotMode,
    change: (BotMode) -> Unit,
    allowed: List<BotMode> = allowedBotModes(BotWorkspacePolicy.READ_ONLY),
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (choice in allowed) SolChip(choice.label, { change(choice) },
            leadingIcon = choice.symbol, selected = choice == mode, role = Role.RadioButton)
    }
    BotHint(when (mode) {
        BotMode.PARALLEL -> "各自回答，同轮互不可见。"
        BotMode.RELAY -> "按编号依次发言，每位都能看到前面的回答。"
        BotMode.PANEL -> "第一位担任主持人，等其他成员回答后汇总结论。"
        BotMode.DEBATE -> "先盲答立论再互相质询纠错，3 人及以上由首位主持裁决。"
        BotMode.ARENA -> "每位成员在独立 Git 工作树实现方案，对比 Diff 后择优合并。"
        BotMode.VOTE -> "成员盲投 VOTE: 选项，自动确定性计票裁定多数结果。"
        BotMode.ADVERSARIAL -> "挑刺与辩护对抗评审，按缺陷严重度给出 SHIP/REVISE/REJECT。"
    })
}

@Composable
internal fun BotRoomEditor(
    app: GaliaisApplication, data: BotSpace, draft: BotRoom, onDismiss: () -> Unit, onSaved: (BotRoom) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val original = remember(draft) { data.rooms.find { it.id == draft.id } }
    var room by remember(draft) { mutableStateOf(draft) }
    val policy = room.effectivePolicy
    val allowedModes = remember(policy) { allowedBotModes(policy) }
    BotForm(if (original == null) "新建房间" else "房间设置", room.accessConfirm(original), onDismiss, {
        val name = room.title.trim().ifEmpty { room.members.joinToString("、") { data.profile(it).name }.take(80) }
        val finalMode = if (room.mode in allowedModes) room.mode else allowedModes.first()
        val next = room.copy(
            title = name,
            mode = finalMode,
            workspacePolicy = policy,
            allowEdits = policy != BotWorkspacePolicy.READ_ONLY,
        )
        onSaved(app.saveBotRoom(data, next, original))
    }) {
        GaliaisTextField(room.title, { room = room.copy(title = it) }, Modifier.fillMaxWidth().testTag("bot-room-name"),
            label = { Text("房间名") }, placeholder = { Text("留空使用成员名") }, singleLine = true)
        if (original == null) {
            if (room.members.isNotEmpty()) BotHint("新房间从空白记录开始，旧房间不受影响。")
            SectionLabel("按发言顺序选择成员")
            MemberChoices(data, data.profiles.map { it.id }, room.members) { ids ->
                val next = room.copy(members = ids, memberApprovals = room.memberApprovals.filterKeys { it in ids })
                room = if (ids.all { EngineKind.of(data.profile(it).route.engineId).supportsBotWorkspace(policy) })
                    next else next.withWorkspace(BotWorkspacePolicy.READ_ONLY)
            }
            SectionLabel("项目")
            val projects = (settings.projects + settings.defaultCwd).distinct()
            SolChoiceGrid(projects.map { it to it }, isSelected = { it == room.cwd }, compact = true) {
                if (it != room.cwd) room = room.copy(cwd = it, memberApprovals = emptyMap())
            }
        } else {
            BotHint(room.members.joinToString(" · ") { data.profile(it).name } + "\n" + room.cwd)
        }
        BotAccessChoices(data, settings, room, original) { room = it }
        if (room.members.size > 1 && allowedModes.size > 1) {
            BotModeChoices(if (room.mode in allowedModes) room.mode else allowedModes.first(), { room = room.copy(mode = it) }, allowedModes)
            BotOrderPreview(data, room.members, if (room.mode in allowedModes) room.mode else allowedModes.first())
        }
        SectionLabel("上下文策略")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BotContextStrategy.entries.forEach { strategy ->
                SolChip(strategy.label, { room = room.copy(contextStrategy = strategy) },
                    selected = room.contextStrategy == strategy, role = Role.RadioButton)
            }
        }
        GaliaisTextField(room.notes, { room = room.copy(notes = it) }, Modifier.fillMaxWidth(),
            label = { Text("房间记忆") }, minLines = 2, maxLines = 6)
        BotHint("房间记忆、房间黑板和近期消息会提供给本房间内被点名的成员。")
    }
}
