package com.galiais.agent.engine

import android.content.Context
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.TimeZone

internal const val BOT_DISCUSSION_ROLE = "Bot 讨论"

internal data class BotState(val space: BotSpace? = null, val failure: String? = null)

/** All dispatch decisions run on the repository scope. Disk commits precede publication and side effects. */
internal class BotCoordinator(
    private val host: SuperAgentHost,
    private val disk: BotStore,
    private val scope: CoroutineScope,
    private val registry: ExecutionRegistry = ExecutionRegistry(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(BotState())
    val state = mutable.asStateFlow()
    private val jobs = mutableMapOf<Pair<String, String>, Job>()
    private var epoch = 0L
    private var online = false
    private var wake: Job? = null

    fun observe(sync: StateFlow<Boolean>) {
        scope.launch { registry.released.collect { pump() } }
        scope.launch {
            combine(host.snapshot, host.settingsState, sync) { snapshot, settings, ready ->
                Triple(host.environment, snapshot.ready && ready, settings.maxParallelWorkers)
            }.distinctUntilChanged().collect { (env, ready) ->
                if (env != state.value.space?.env || ready != online) connect(env, ready) else pump()
            }
        }
    }

    suspend fun connect(env: String = host.environment, ready: Boolean = host.snapshot.value.ready) {
        var syncedRoutines = emptyList<BotRoutine>()
        mutex.withLock {
            epoch++
            online = false
            wake?.cancel()
            val previous = state.value.space
            val oldJobs = jobs.values.toList()
            jobs.clear()
            oldJobs.forEach { it.cancel() }
            if (env != previous?.env) mutable.value = BotState()
            try {
                val saved = if (previous?.env == env) previous else disk.load(env)
                val restored = if (saved === previous) saved else saved.repairAvatars()
                val next = if (restored.rounds.any { it.active }) {
                    restored.copy(rounds = restored.rounds.map { if (it.active) it.stopped(true) else it })
                } else restored
                if (saved !== next) disk.save(saved, next)
                if (host.environment != env) return
                mutable.value = BotState(next)
                syncedRoutines = next.routines
                online = ready
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.value = BotState(failure = "无法读取 Bot 数据，原记录已保留")
                return
            }
        }
        host.scheduleBotWakeups(syncedRoutines)
        if (ready && syncedRoutines.any { it.enabled && it.triggerKind == BotTriggerKind.GIT_COMMIT }) {
            host.refreshBotWatches()
        }
        pump()
    }

    private fun space(env: String): BotSpace {
        check(host.environment == env) { "运行环境已切换" }
        return checkNotNull(state.value.space?.takeIf { it.env == env }) { "请重新打开 Bot 中心" }
    }

    private suspend fun change(env: String, scheduleWakeups: Boolean = true, block: BotSpace.() -> BotSpace) {
        var routinesChanged = false
        var latestRoutines = emptyList<BotRoutine>()
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val old = space(env)
            val next = old.block()
            if (next === old) return
            check(next.env == env)
            routinesChanged = next.routines != old.routines
            latestRoutines = next.routines
            // A cancelled writer must not leave a committed round absent from the in-memory queue.
            withContext(NonCancellable) {
                try {
                    disk.save(old, next)
                } catch (_: Exception) {
                    online = false
                    epoch++
                    wake?.cancel()
                    val running = old.rounds.flatMap { it.steps }.filter { it.phase == BotPhase.RUNNING }.mapNotNull { it.key }
                    jobs.values.toList().forEach { it.cancel() }
                    jobs.clear()
                    interrupt(env, running)
                    mutable.value = BotState(failure = "保存失败，Bot 已暂停。请检查存储空间和原会话")
                    error("Bot 数据未保存")
                }
                mutable.value = BotState(next)
            }
        }
        if (routinesChanged) {
            if (scheduleWakeups) host.scheduleBotWakeups(latestRoutines)
            if (online) host.refreshBotWatches()
        }
        pump()
    }

    internal fun rescheduleWakeups() {
        state.value.space?.routines?.let { host.scheduleBotWakeups(it) }
    }

    suspend fun saveProfile(env: String, profile: BotProfile, original: BotProfile? = null) = change(env) {
        check(profiles.find { it.id == profile.id } == original) { "Bot 已变化，请重新打开" }
        if (profile.route.pluginBinding != null) {
            require(host.botDriverBinding(profile.route.engineId) == profile.route.pluginBinding) { "驱动已变化，请重新选择插件" }
        }
        withProfile(profile)
    }

    suspend fun deleteProfile(env: String, id: String) = change(env) { withoutProfile(id) }

    suspend fun saveRoom(env: String, room: BotRoom, original: BotRoom? = null) = change(env) {
        check(rooms.find { it.id == room.id } == original) { "房间已变化，请重新打开" }
        withRoom(room)
    }

    suspend fun deleteRoom(env: String, id: String, deleteSessions: Boolean = false) {
        val toClean = mutableListOf<ConversationKey>()
        val toDiscard = mutableListOf<BotWorktreeState>()
        change(env) {
            val r = room(id)
            if (deleteSessions) {
                r.memberThreads.values.forEach { toClean += it.key }
                rounds.filter { it.room == id }.forEach { rd ->
                    rd.steps.mapNotNull { it.key }.forEach { toClean += it }
                }
            }
            rounds.filter { it.room == id }.forEach { rd ->
                rd.worktree?.takeIf { it.active }?.let { toDiscard += it }
                rd.steps.mapNotNull { it.worktree }.filter { it.active }.forEach { toDiscard += it }
            }
            withoutRoom(id, forgetSessions = deleteSessions)
        }
        if (online && host.snapshot.value.ready) {
            toDiscard.distinctBy { it.worktreePath }.forEach { wt ->
                runCatching { BotWorktrees.discard(host, wt) }
            }
            toClean.distinct().forEach { key ->
                runCatching { host.deleteSession(key) }
            }
        }
    }

    suspend fun gitHead(cwd: String): String? = host.gitHead(cwd)

    suspend fun inviteMember(env: String, roomId: String, botId: String) = change(env) { withInvitedMember(roomId, botId) }
    suspend fun removeMember(env: String, roomId: String, botId: String) = change(env) { withRemovedMember(roomId, botId) }
    suspend fun resetTopic(env: String, roomId: String) = change(env) { withResetTopic(roomId) }

    suspend fun addBoardItem(env: String, roomId: String, item: BotBoardItem) = change(env) {
        val r = room(roomId)
        val stamped = item.copy(
            title = item.title.trim().take(60),
            content = item.content.trim().take(600),
            updatedAt = clock(),
        )
        withRoomBoard(roomId, listOf(stamped) + r.board.filterNot { it.id == stamped.id })
    }

    suspend fun toggleBoardResolved(env: String, roomId: String, itemId: String) = change(env) {
        val r = room(roomId)
        withRoomBoard(roomId, r.board.map {
            if (it.id == itemId) it.copy(resolved = !it.resolved, updatedAt = clock()) else it
        })
    }

    suspend fun deleteBoardItem(env: String, roomId: String, itemId: String) = change(env) {
        val r = room(roomId)
        withRoomBoard(roomId, r.board.filterNot { it.id == itemId })
    }

    private fun BotSpace.buildSteps(recipients: List<String>, mode: BotMode): List<BotStep> {
        val settings = host.settingsState.value
        fun stepFor(id: String, pass: Int): BotStep {
            val p = profile(id)
            val engine = EngineKind.of(p.route.engineId)
            if (p.route.pluginBinding != null) return BotStep(id, p.name, p.route, pass = pass)
            val provider = p.route.providerId ?: settings.defaultProviderIdFor(engine).orEmpty()
            val model = p.route.model ?: settings.defaultModelFor(engine).takeIf {
                settings.defaultProviderIdFor(engine).orEmpty() == provider
            }
            return BotStep(id, p.name, p.route.copy(providerId = provider, model = model), pass = pass)
        }
        return when (mode) {
            BotMode.PANEL, BotMode.ADVERSARIAL -> (recipients.drop(1) + recipients.first()).map { stepFor(it, 1) }
            BotMode.DEBATE -> {
                if (recipients.size >= 3) {
                    val chair = recipients.first()
                    val debaters = recipients.drop(1)
                    debaters.map { stepFor(it, 1) } + debaters.map { stepFor(it, 2) } + listOf(stepFor(chair, 3))
                } else {
                    recipients.map { stepFor(it, 1) } + recipients.map { stepFor(it, 2) }
                }
            }
            else -> recipients.map { stepFor(it, 1) }
        }
    }

    private fun BotSpace.newRound(
        room: BotRoom, prompt: String, recipients: List<String>, mode: BotMode,
        quote: String = "", routine: String? = null, attachments: List<BotAttachment> = emptyList(),
    ): BotRound {
        require(prompt.isNotBlank() && prompt.length <= 32000 && quote.length <= 8000) { "正文限 32000 字，引用限 8000 字" }
        require(recipients.isNotEmpty() && recipients.distinct() == recipients && room.members.containsAll(recipients)) { "请重新选择成员" }
        require(attachments.size <= 12) { "单轮最多附带 12 项参考材料" }
        val policy = room.effectivePolicy
        val effective = when {
            recipients.size == 1 -> BotMode.PARALLEL
            policy == BotWorkspacePolicy.DIRECT_WORKSPACE -> BotMode.RELAY
            policy == BotWorkspacePolicy.ISOLATED_WORKTREE && mode == BotMode.ARENA -> {
                require(recipients.size <= 3) { "方案竞技单次最多对比 3 位成员" }
                BotMode.ARENA
            }
            policy == BotWorkspacePolicy.ISOLATED_WORKTREE -> BotMode.RELAY
            mode == BotMode.ARENA -> BotMode.PARALLEL
            else -> mode
        }
        val steps = buildSteps(recipients, effective).map { step ->
            val approval = room.approvalFor(step.bot)
            val engine = EngineKind.of(step.route.engineId)
            if (step.route.pluginBinding != null) {
                require(host.botDriverBinding(engine.id) == step.route.pluginBinding) { "驱动已变化，请重新选择插件" }
                require(routine == null && attachments.none { it.kind == "image" }) { "插件 Bot 仅支持手动发送文本" }
                step.copy(approval = approval).options(policy)
            } else require(AgentCatalog.find(engine.id) != null || AgentCatalog.isClonedProfile(engine.id)) {
                "请先在 Bot 编辑器选择插件驱动"
            }
            require(approval in engine.botApprovals(policy)) { "${step.name} 不支持当前执行策略" }
            require(routine == null || !room.canEdit && !engine.isNativePermissionBotEngine) { "此任务不能自动运行" }
            step.copy(approval = approval)
        }
        return BotRound(
            room = room.id, prompt = prompt.trim(), mode = effective, steps = steps,
            created = clock(), quote = quote, routine = routine, seq = nextRoundSeq(room.id),
            workspacePolicy = policy, attachments = attachments,
        )
    }

    suspend fun send(
        env: String, roomId: String, prompt: String, mode: BotMode,
        selected: List<String> = emptyList(), quote: String = "",
        attachments: List<BotAttachment> = emptyList(),
    ) = change(env) {
        check(online && host.snapshot.value.ready) { "请先启动运行环境" }
        val r = room(roomId)
        val task = newRound(r, prompt, targets(r, prompt, selected), mode, quote, attachments = attachments)
        copy(rounds = rounds + task)
    }

    suspend fun retry(env: String, id: String) = change(env) {
        check(online && host.snapshot.value.ready) { "请先启动运行环境" }
        val old = round(id)
        check(!old.active && !old.completed && rounds.none { it.room == old.room && it.active }) { "请先等待房间空闲" }
        val current = room(old.room)
        check(old.workspacePolicy == current.effectivePolicy && old.steps.all { it.approval == current.approvalFor(it.bot) }) {
            "执行策略已更改，请重新发送任务"
        }
        val targets = when (old.mode) {
            BotMode.PANEL, BotMode.ADVERSARIAL -> listOf(old.steps.last().bot) + old.steps.dropLast(1).map { it.bot }
            BotMode.DEBATE -> {
                val p1 = old.steps.filter { it.pass == 1 }.map { it.bot }
                val chair = old.steps.firstOrNull { it.pass == 3 }?.bot
                listOfNotNull(chair) + p1
            }
            else -> old.steps.map { it.bot }
        }
        val attempt = newRound(room(old.room), old.prompt, targets, old.mode, old.quote, attachments = old.attachments)
        check(old.steps.none { s -> s.key?.let { host.state(it)?.running } == true }) { "原会话仍在运行" }
        val oldByKey = old.steps.associateBy { it.stepKey }
        copy(rounds = rounds + attempt.copy(
            worktree = old.worktree?.takeIf { it.active },
            steps = attempt.steps.map { next ->
                val prior = oldByKey[next.stepKey]
                if (prior != null && prior.phase == BotPhase.DONE) prior else next
            },
        ))
    }

    suspend fun stop(env: String, id: String) {
        var running = emptyList<ConversationKey>()
        change(env) {
            val task = round(id)
            check(task.active) { "任务已结束" }
            running = task.steps.filter { it.phase == BotPhase.RUNNING }.mapNotNull { it.key }
            replace(task.stopped(false))
        }
        jobs.filterKeys { it.first == id }.values.toList().forEach { it.cancel() }
        interrupt(env, running)
    }

    /** 运行中向指定正在执行的 Bot 注入纠偏/补充指令。 */
    suspend fun steerStep(env: String, roundId: String, stepKey: String, guidance: String) {
        val clean = guidance.trim()
        require(clean.isNotEmpty() && clean.length <= 4000) { "引导内容限 1 至 4000 字" }
        val target = mutex.withLock {
            val task = space(env).round(roundId)
            val step = task.steps.singleOrNull { it.stepKey == stepKey } ?: error("未找到发言步骤")
            check(step.phase == BotPhase.RUNNING && step.key != null) { "仅可在该成员正在回复时发送引导" }
            val key = checkNotNull(step.key)
            check(host.matchesBotPolicy(key, step.options(task.workspacePolicy))) { "执行策略已变化，请停止后重新发送" }
            key
        }
        host.steer(target, clean)
        host.notify("已向当前发言成员发送引导")
    }

    /** 跳过某个卡住或无需等待的成员，让同轮主持汇总或后续步骤继续推进。 */
    suspend fun skipStep(env: String, roundId: String, stepKey: String) {
        var toInterrupt: ConversationKey? = null
        change(env) {
            val task = round(roundId)
            val step = task.steps.singleOrNull { it.stepKey == stepKey } ?: error("未找到发言步骤")
            check(step.phase.active) { "该步骤已结束" }
            if (step.phase == BotPhase.RUNNING) toInterrupt = step.key
            replace(task.update(step.copy(phase = BotPhase.SKIPPED, text = "已由用户跳过")))
        }
        jobs.remove(roundId to stepKey)?.cancel()
        toInterrupt?.let { interrupt(env, listOf(it)) }
    }


    private fun BotSpace.findWorktree(roundId: String, stepKey: String?): Pair<String, BotWorktreeState> {
        val task = round(roundId)
        val room = room(task.room)
        val wt = if (stepKey == null) task.worktree else task.steps.singleOrNull { it.stepKey == stepKey }?.worktree
        return room.title to checkNotNull(wt) { "当前轮次没有隔离工作树" }
    }

    private fun BotSpace.replaceWorktree(roundId: String, stepKey: String?, expected: BotWorktreeState, wt: BotWorktreeState): BotSpace {
        val current = findWorktree(roundId, stepKey).second
        check(current.active && current.worktreePath == expected.worktreePath) { "工作树状态已变化，请刷新后再试" }
        val task = round(roundId)
        val next = if (stepKey == null) task.copy(worktree = wt)
        else task.copy(steps = task.steps.map { if (it.stepKey == stepKey) it.copy(worktree = wt) else it })
        return replace(next)
    }

    suspend fun refreshWorktree(env: String, roundId: String, stepKey: String? = null) {
        val (title, wt) = mutex.withLock { space(env).findWorktree(roundId, stepKey) }
        check(wt.active) { "工作树已合并或已丢弃" }
        val updated = BotWorktrees.refreshDiff(host, wt, title)
        change(env) { replaceWorktree(roundId, stepKey, wt, updated) }
    }

    suspend fun verifyWorktree(env: String, roundId: String, stepKey: String? = null, squash: Boolean = true, testFile: String = ""): Pair<Boolean, String> {
        val (title, wt) = mutex.withLock { space(env).findWorktree(roundId, stepKey) }
        check(wt.active) { "工作树已合并或已丢弃" }
        val (updated, outcome) = BotWorktrees.verify(host, wt, title, squash, testFile, now = clock())
        change(env) { replaceWorktree(roundId, stepKey, wt, updated) }
        return outcome
    }

    suspend fun mergeWorktree(env: String, roundId: String, stepKey: String? = null, squash: Boolean = true): Pair<Boolean, String> {
        val (title, wt) = mutex.withLock { space(env).findWorktree(roundId, stepKey) }
        val (updated, outcome) = BotWorktrees.merge(host, wt, title, squash, now = clock())
        change(env) { replaceWorktree(roundId, stepKey, wt, updated) }
        if (outcome.first) host.notify("已合并 Bot 工作树变更 · $title")
        return outcome
    }

    suspend fun discardWorktree(env: String, roundId: String, stepKey: String? = null) {
        val (_, wt) = mutex.withLock { space(env).findWorktree(roundId, stepKey) }
        val updated = BotWorktrees.discard(host, wt)
        change(env) { replaceWorktree(roundId, stepKey, wt, updated) }
        host.notify("已丢弃隔离工作树")
    }

    suspend fun forkStepToChat(env: String, roundId: String, stepKey: String): ConversationKey? {
        val key = mutex.withLock {
            val task = space(env).round(roundId)
            val step = task.steps.singleOrNull { it.stepKey == stepKey } ?: error("未找到发言步骤")
            checkNotNull(step.key) { "该步骤尚未生成底层会话" }
        }
        return host.forkSession(key)
    }

    fun promoteToTicket(env: String, roundId: String, stepKey: String, customTitle: String = ""): WorkTicket? {
        val data = space(env)
        val task = data.round(roundId)
        val room = data.room(task.room)
        val step = task.steps.singleOrNull { it.stepKey == stepKey } ?: error("未找到发言步骤")
        require(step.text.isNotBlank()) { "该回复暂无可转交内容" }
        val title = customTitle.trim().ifBlank { "${room.title} · ${step.name}".take(64) }
        val boardSummary = room.board.filter { !it.resolved }.joinToString("\n") { "- [${it.kind.label}] ${it.title}：${it.content}" }
        val body = buildString {
            appendLine("来源：Bot 房间「${room.title}」(${step.name})")
            appendLine("原始任务：${task.prompt}")
            if (boardSummary.isNotBlank()) {
                appendLine()
                appendLine("房间约束与事实：")
                appendLine(boardSummary)
            }
            appendLine()
            appendLine("已讨论结论：")
            append(step.text.take(12_000))
        }
        return host.dispatchSuperAgentTicket(title, body, room.cwd, isolatedWorktree = true)
    }

    private fun interrupt(env: String, keys: List<ConversationKey>) {
        keys.forEach { key ->
            scope.launch {
                if (host.environment != env || !host.snapshot.value.ready) return@launch
                try { host.interrupt(key) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { host.notify("未能确认中断，请检查原会话") }
            }
        }
    }

    private fun BotSpace.binding(r: BotRoom, ids: List<String>): String {
        val settings = host.settingsState.value
        val constraints = r.board.filter { !it.resolved && it.kind == BotBoardKind.CONSTRAINT }.map { it.title to it.content }
        return fingerprint(r.id, r.cwd, r.effectivePolicy.name, r.notes, constraints, ids.map { id ->
            val bot = profile(id)
            val engine = EngineKind.of(bot.route.engineId)
            val provider = bot.route.providerId ?: settings.defaultProviderIdFor(engine)
            val p = settings.provider(provider)
            listOf(id, bot.route.engineId, provider.orEmpty(), bot.route.model ?: settings.defaultModelFor(engine),
                bot.route.effort, p?.baseUrl, p?.protocol, p?.enabled, settings.agentProfile(engine.id)?.baseEngineId,
                bot.instructions, bot.privateMemory.takeIf { r.members.size == 1 }).let { fields ->
                val approval = r.approvalFor(id)
                if (approval == BotApproval.DEFAULT) fields else fields + approval.name
            }
        })
    }

    suspend fun schedule(
        env: String, roomId: String, prompt: String, mode: BotMode, selected: List<String>,
        minutes: Long, repeat: Boolean,
        triggerKind: BotTriggerKind = BotTriggerKind.INTERVAL,
        dailyHour: Int = 9, dailyMinute: Int = 0,
        charging: Boolean = false, unmetered: Boolean = false,
        skipIfUnchanged: Boolean = false, maxDailyMicros: Long? = null,
    ) = change(env) {
        val r = room(roomId)
        val recipients = targets(r, prompt, selected)
        require(!r.canEdit && recipients.none { profile(it).route.pluginBinding != null || EngineKind.of(profile(it).route.engineId).isNativePermissionBotEngine }) {
            "定时任务仅支持具备计划模式的讨论成员"
        }
        newRound(r, prompt, recipients, mode)
        val task = BotRoutine(
            room = roomId, prompt = prompt.trim(), mode = mode, targets = recipients,
            minutes = if (triggerKind == BotTriggerKind.INTERVAL) minutes else minutes.coerceAtLeast(1L),
            repeat = if (triggerKind == BotTriggerKind.INTERVAL) repeat else true,
            due = null, binding = binding(r, recipients),
            triggerKind = triggerKind, dailyHour = dailyHour, dailyMinute = dailyMinute,
            timeZone = TimeZone.getDefault().id, charging = charging, unmetered = unmetered,
            skipIfUnchanged = skipIfUnchanged, maxDailyMicros = maxDailyMicros,
        )
        copy(routines = routines + task.copy(due = task.next(clock())))
    }

    suspend fun toggleRoutine(env: String, task: BotRoutine, delete: Boolean = false) = change(env) {
        check(task in routines) { "计划已变化，请重新查看" }
        if (delete) copy(routines = routines - task)
        else {
            if (task.due == null) {
                val r = room(task.room)
                require(!r.canEdit && r.members.containsAll(task.targets) &&
                    task.targets.none { profile(it).route.pluginBinding != null || EngineKind.of(profile(it).route.engineId).isNativePermissionBotEngine }) {
                    "请在只读房间中选择支持计划任务的成员"
                }
            }
            copy(routines = routines.map {
                if (it != task) it else it.copy(
                    due = if (it.due == null) it.next(clock()) else null,
                    binding = binding(room(task.room), task.targets),
                    notice = "",
                )
            })
        }
    }

    internal fun commitWatchSpecs(): List<JSONObject> {
        val data = state.value.space ?: return emptyList()
        return data.routines
            .filter { it.enabled && it.triggerKind == BotTriggerKind.GIT_COMMIT }
            .mapNotNull { r ->
                val room = data.rooms.find { it.id == r.room } ?: return@mapNotNull null
                jsonOf("id" to "bot:${r.id}", "repoCwd" to room.cwd)
            }
    }

    internal suspend fun onCommitEvent(routineId: String) {
        val env = state.value.space?.env ?: return
        if (!online || !host.snapshot.value.ready || env != host.environment) return
        val routine = state.value.space?.routines?.find { it.id == routineId } ?: return
        if (!routine.enabled || routine.triggerKind != BotTriggerKind.GIT_COMMIT) return
        val room = state.value.space?.rooms?.find { it.id == routine.room } ?: return
        val head = host.gitHead(room.cwd).orEmpty()
        if (routine.skipIfUnchanged && head.isNotBlank() && head == routine.lastCommit) return
        change(env) {
            val cur = routines.find { it.id == routineId } ?: return@change this
            if (!cur.enabled || cur.triggerKind != BotTriggerKind.GIT_COMMIT) return@change this
            val rm = room(cur.room)
            if (rm.canEdit || cur.binding != binding(rm, cur.targets)) {
                return@change copy(routines = routines.map {
                    if (it.id == cur.id) it.copy(due = null, notice = "成员配置或约束已变化，请核对后重新启用") else it
                })
            }
            val blocked = host.botDeviceBlock(cur)
            if (blocked != null) {
                return@change copy(routines = routines.map {
                    if (it.id == cur.id) it.copy(notice = "设备条件未满足：$blocked") else it
                })
            }
            val dayStart = clock() - 86_400_000L
            val spentMicros = if (cur.maxDailyMicros != null) {
                rounds.filter { it.routine == cur.id && it.created >= dayStart }
                    .flatMap { it.steps }.mapNotNull { it.trace?.costMicros }.sum()
            } else 0L
            if (cur.maxDailyMicros != null && spentMicros >= cur.maxDailyMicros) {
                return@change copy(routines = routines.map {
                    if (it.id == cur.id) it.copy(notice = "已达 24 小时费用上限，已跳过本轮") else it
                })
            }
            if (rounds.any { it.routine == cur.id && it.active }) return@change this
            val round = newRound(rm, cur.prompt, cur.targets, cur.mode, routine = cur.id)
            copy(
                rounds = rounds + round,
                routines = routines.map { if (it.id == cur.id) it.copy(lastCommit = head.ifBlank { it.lastCommit }, notice = "") else it },
            )
        }
    }

    internal suspend fun runDueFromSystem(context: Context) {
        val env = state.value.space?.env ?: return
        if (!online || !host.snapshot.value.ready || env != host.environment) return
        runDue(env, deviceCheck = { r -> botDeviceBlock(context, r.charging, r.unmetered) }, scheduleWakeups = false)
    }

    internal suspend fun runDue(env: String, deviceCheck: ((BotRoutine) -> String?)? = null, scheduleWakeups: Boolean = true) {
        val snapshot = state.value.space ?: return
        val now = clock()
        // Pre-probe git HEADs outside the mutex for skipIfUnchanged routines that are due.
        val dueHeads = mutableMapOf<String, String>()
        for (r in snapshot.routines) {
            val due = r.scheduledAt ?: continue
            if (due <= now && r.skipIfUnchanged && online && host.snapshot.value.ready) {
                val room = snapshot.rooms.find { it.id == r.room } ?: continue
                host.gitHead(room.cwd)?.let { dueHeads[r.id] = it }
            }
        }
        change(env, scheduleWakeups = scheduleWakeups) {
            val t = clock()
            val added = mutableListOf<BotRound>()
            val dayStart = t - 86_400_000L
            val activeCheck = deviceCheck ?: { r -> host.botDeviceBlock(r) }
            val updated = routines.map { r ->
                val due = r.scheduledAt
                if (!online || !host.snapshot.value.ready || due == null || due > t) r else {
                    val room = room(r.room)
                    val changed = room.canEdit || r.binding != binding(room, r.targets)
                    val blocked = activeCheck(r)
                    val head = dueHeads[r.id].orEmpty()
                    val unchanged = r.skipIfUnchanged && head.isNotBlank() && head == r.lastCommit
                    val spentMicros = if (r.maxDailyMicros != null) {
                        rounds.filter { it.routine == r.id && it.created >= dayStart }
                            .flatMap { it.steps }.mapNotNull { it.trace?.costMicros }.sum()
                    } else 0L
                    val overBudget = r.maxDailyMicros != null && spentMicros >= r.maxDailyMicros
                    when {
                        changed -> r.copy(due = null, notice = "成员配置或房间记忆已变化，请核对后重新启用")
                        blocked != null -> r.copy(notice = "设备条件未满足：$blocked")
                        overBudget -> r.copy(due = if (r.repeat) r.next(t) else null, notice = "已达 24 小时费用上限，已跳过本轮")
                        unchanged -> r.copy(due = if (r.repeat) r.next(t) else null, notice = "仓库无新提交，已跳过本轮")
                        else -> {
                            if (rounds.none { it.routine == r.id && it.active }) {
                                added += newRound(room, r.prompt, r.targets, r.mode, routine = r.id)
                            }
                            r.copy(
                                due = if (r.repeat) r.next(t) else null,
                                lastCommit = head.ifBlank { r.lastCommit },
                                notice = "",
                            )
                        }
                    }
                }
            }
            copy(rounds = rounds + added, routines = updated)
        }
    }

    private fun pump() {
        val data = state.value.space ?: return
        if (!online || !host.snapshot.value.ready || data.env != host.environment) return
        wake?.cancel()
        val generation = epoch
        wake = data.routines.mapNotNull { r ->
            val at = r.scheduledAt ?: return@mapNotNull null
            val minWait = if (r.notice.startsWith("设备条件未满足")) 60_000L else 1L
            at to minWait
        }.minByOrNull { it.first }?.let { (at, minWait) ->
            scope.launch {
                delay((at - clock()).coerceIn(minWait, 3_600_000L))
                if (epoch == generation && host.environment == data.env && at <= clock()) {
                    try { runDue(data.env) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { host.notify("定时任务未能派发，请检查 Bot 中心") }
                } else if (epoch == generation) pump()
            }
        }
        val limit = host.settingsState.value.maxParallelWorkers.coerceAtLeast(1)
        for (task in data.rounds.filter { it.active }.distinctBy { it.room }) {
            for (step in task.readySteps()) {
                if (jobs.size >= limit) return
                val token = task.id to step.stepKey
                if (token in jobs) continue
                val room = data.room(task.room)
                // Isolated worktrees have separate directories, so ARENA parallel members do not block each other on room.cwd.
                val write = when {
                    room.usesWorktree -> null
                    room.canEdit || EngineKind.of(step.route.engineId).isNativePermissionBotEngine -> room.cwd
                    else -> null
                }
                val owner = "bot:$generation:${task.id}:${step.stepKey}"
                if (!registry.acquire(owner, limit, write)) continue
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try { runStep(data.env, generation, task.id, step) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { host.notify("任务状态异常，请核对原会话") }
                }
                jobs[token] = job
                job.invokeOnCompletion {
                    jobs.remove(token, job)
                    registry.release(owner)
                    if (generation == epoch) pump()
                }
                job.start()
            }
        }
    }

    private suspend fun runStep(env: String, generation: Long, id: String, waiting: BotStep) {
        val engine = EngineKind.of(waiting.route.engineId)
        var step = waiting
        var detail = "创建失败，请核对 Agent 和模型设置"
        var eventMode: BotMode? = null
        fun report(phase: String) {
            if (generation == epoch && host.environment == env) eventMode?.let { host.botEvent(phase, engine.id, it, waiting.pass) }
        }
        fun current(): BotRound {
            if (generation != epoch || !online || env != host.environment || !host.snapshot.value.ready) throw CancellationException()
            return space(env).round(id).also {
                if (it.steps.none { s -> s.stepKey == step.stepKey && s.phase.active }) throw CancellationException()
            }
        }
        suspend fun persist(value: BotStep, extra: (BotSpace.() -> BotSpace)? = null) {
            change(env) {
                val base = replace(current().update(value))
                if (extra != null) base.extra() else base
            }
            step = value
        }
        try {
            var task = current()
            if (waiting !in task.readySteps()) return
            eventMode = task.mode
            var data = space(env)
            var room = data.room(task.room)
            val botProfile = data.profile(waiting.bot)
            fun verify() {
                current()
                val settings = host.settingsState.value
                fun verifyThat(ok: Boolean, message: String) {
                    if (!ok) { detail = message; error(message) }
                }
                if (waiting.route.pluginBinding != null) {
                    verifyThat(task.routine == null && task.attachments.none { it.kind == "image" } &&
                        host.botDriverBinding(engine.id) == waiting.route.pluginBinding &&
                        space(env).profile(waiting.bot).route.pluginBinding == waiting.route.pluginBinding,
                        "驱动已变化，请重新选择插件")
                } else verifyThat(AgentCatalog.find(engine.id) != null || AgentCatalog.isClonedProfile(engine.id),
                    "请先在 Bot 编辑器选择插件驱动")
                verifyThat(host.isInstalled(engine.id), "Agent 未安装或不可用")
                verifyThat(!AgentCatalog.isClonedProfile(engine.id) || settings.agentProfile(engine.id) != null, "分身已移除")
                verifyThat(room.cwd == settings.defaultCwd || room.cwd in settings.projects, "项目已移除")
                verifyThat(!engine.isClaudeFamily || room.cwd in settings.trustedProjects, "请先在 Claude Code 中信任该项目")
                val provider = waiting.route.providerId
                verifyThat(provider.isNullOrBlank() || settings.provider(provider)?.enabled == true, "服务商已停用或移除")
                verifyThat(task.workspacePolicy == room.effectivePolicy && waiting.approval == room.approvalFor(waiting.bot) &&
                    waiting.approval in engine.botApprovals(task.workspacePolicy), "执行策略已变化，请重新发送任务")
                verifyThat(task.routine == null || !room.canEdit && !engine.isNativePermissionBotEngine, "此任务不能自动运行")
            }
            verify()
            persist(step.copy(phase = BotPhase.STARTING))
            verify()

            // Prepare isolated Git worktree for ISOLATED_WORKTREE rooms (shared per round in RELAY, per step in ARENA).
            var effectiveCwd = room.cwd
            var activeWt: BotWorktreeState? = null
            if (room.usesWorktree) {
                if (task.mode == BotMode.ARENA) {
                    val existing = step.worktree?.takeIf { it.active }
                    val wt = existing ?: BotWorktrees.prepare(host, room.cwd, "bot-${task.id.take(8)}-${waiting.bot.take(8)}")
                    activeWt = wt
                    effectiveCwd = wt.targetCwd
                    if (engine.isClaudeFamily) host.trust(effectiveCwd)
                    persist(step.copy(worktree = wt))
                } else {
                    val existing = current().worktree?.takeIf { it.active }
                    val wt = existing ?: BotWorktrees.prepare(host, room.cwd, "bot-${task.id.take(12)}")
                    activeWt = wt
                    effectiveCwd = wt.targetCwd
                    if (engine.isClaudeFamily) host.trust(effectiveCwd)
                    if (existing == null) change(env) { replace(current().copy(worktree = wt)) }
                }
            }

            // Decide persistent thread reuse vs fresh session.
            val canReuse = waiting.route.pluginBinding == null && task.routine == null &&
                !room.usesWorktree &&
                room.contextStrategy == BotContextStrategy.PERSISTENT_THREAD &&
                botProfile.policy.contextStrategy == BotContextStrategy.PERSISTENT_THREAD &&
                waiting.pass == 1
            val options = waiting.options(task.workspacePolicy)
            val priorBinding = if (canReuse) room.memberThreads[waiting.bot] else null
            if (priorBinding != null && priorBinding.engineId == engine.id && priorBinding.workspace == task.workspacePolicy &&
                priorBinding.approval == waiting.approval && priorBinding.cwd == effectiveCwd &&
                priorBinding.providerId == waiting.route.providerId.orEmpty() && priorBinding.model == waiting.route.model &&
                host.state(priorBinding.key)?.loaded != true
            ) {
                runCatching { host.ensureLoaded(priorBinding.key) }
            }
            val reusableKey = priorBinding?.takeIf { b ->
                b.engineId == engine.id && b.workspace == task.workspacePolicy && b.approval == waiting.approval &&
                    host.matchesBotPolicy(b.key, options) &&
                    b.cwd == effectiveCwd &&
                    b.providerId == waiting.route.providerId.orEmpty() &&
                    b.model == waiting.route.model &&
                    host.state(b.key)?.let { !it.running && it.providerId.orEmpty() == waiting.route.providerId.orEmpty() } == true
            }?.key

            val reusing = reusableKey != null
            val key = reusableKey ?: host.create(engine, effectiveCwd, options)
            verify()
            check(key.engine == engine)
            if (!reusing) host.title(key, "${room.title} · ${waiting.name}")
            val beforeItemCount = host.state(key)?.items?.size ?: 0
            val startedAt = clock()
            persist(step.copy(session = key.id, phase = BotPhase.RUNNING)) {
                copy(knownSessions = knownSessions + key)
            }
            report("started")
            data = space(env)
            task = current()
            room = data.room(task.room)
            val prompt = withContext(Dispatchers.Default) {
                data.promptFor(task, step, reusingThread = reusing, sinceSeq = priorBinding?.lastSyncedSeq ?: 0)
            }
            val images = loadBotImageAttachments(task.attachments)
            verify()
            // 哨兵：此后若 verify()/guard 抛出，会把 detail 覆写成可操作的中文原因；
            // 未被覆写说明失败来自引擎、工作树或宿主状态，这类异常原文可能夹带密钥或路径，
            // 不能写进跨房间共享的 BotStep，只按引擎归类并交由 host.warn 落日志。
            detail = ""
            val role = if (room.canEdit && step.approval != BotApproval.READ_ONLY || engine.isNativePermissionBotEngine)
                "Bot 执行" else BOT_DISCUSSION_ROLE
            val reply = host.execute(key, prompt, role, effectiveCwd, images = images) {
                verify()
                if (!host.matchesBotPolicy(key, options)) {
                    detail = if (engine.isClaudeFamily && waiting.approval == BotApproval.AUTO)
                        "请使用支持自动审校的 Claude 官方模型或更换策略" else "会话权限与执行策略不符，请重新发送"
                    error(detail)
                }
                val st = checkNotNull(host.state(key))
                check(st.providerId.orEmpty() == waiting.route.providerId.orEmpty() && !st.running)
            }
            current()
            check(reply.isNotBlank())
            val finishedAt = clock()
            val usage = host.usage(key.id, startedAt, finishedAt)
            val trace = extractBotStepTrace(host.state(key), beforeItemCount, finishedAt - startedAt, usage)

            var refreshedWt = activeWt
            if (activeWt != null) {
                refreshedWt = BotWorktrees.refreshDiff(host, activeWt, "${room.title} · ${waiting.name}")
            }

            val limit = 140000 / task.steps.size.coerceAtLeast(1)
            val text = if (reply.length <= limit) reply else reply.take(limit) + "\n完整回答见原会话"
            val isFinalOrSolo = task.steps.size == 1 ||
                (task.mode !in setOf(BotMode.PARALLEL, BotMode.ARENA, BotMode.VOTE) && step.stepKey == task.steps.last().stepKey)
            val nextSyncedSeq = if (isFinalOrSolo) task.seq else (task.seq - 1).coerceAtLeast(0)
            val finalStep = step.copy(
                phase = BotPhase.DONE,
                text = text,
                worktree = if (task.mode == BotMode.ARENA) refreshedWt else step.worktree,
                trace = trace,
            )
            persist(finalStep) {
                var s = this
                if (task.mode != BotMode.ARENA && refreshedWt != null) {
                    s = s.replace(s.round(id).copy(worktree = refreshedWt))
                }
                if (canReuse) {
                    val curRoom = s.room(task.room)
                    val binding = BotThreadBinding(
                        engineId = engine.id,
                        sessionId = key.id,
                        cwd = effectiveCwd,
                        providerId = waiting.route.providerId.orEmpty(),
                        model = waiting.route.model,
                        workspace = task.workspacePolicy,
                        approval = waiting.approval,
                        lastSyncedSeq = nextSyncedSeq,
                        updatedAt = finishedAt,
                    )
                    s = s.replaceRoom(curRoom.copy(memberThreads = curRoom.memberThreads + (waiting.bot to binding)))
                }
                s
            }
            report("completed")
            if (space(env).round(id).completed) host.notify("${room.title} · 已完成")
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive && generation == epoch && online && host.environment == env &&
                state.value.space?.rounds?.any { it.id == id && it.steps.any { s -> s.stepKey == step.stepKey && s.phase.active } } == true) {
                persist(step.copy(phase = BotPhase.INTERRUPTED, text = "会话已中断，请核对结果"))
                report("failed")
            }
            throw e
        } catch (e: Exception) {
            if (generation == epoch && state.value.space?.env == env && env == host.environment) {
                // detail 由 verify()/guard 写入可操作的中文原因，优先使用。
                // 其余失败来自工作树、会话创建或引擎本身，原文可能夹带密钥、令牌或本地路径，
                // 不能写进跨房间共享的 BotStep（BotCodec.encode 也不得包含），只做白名单分类；
                // 完整异常只落 logcat，用户在原会话时间线仍能看到引擎自己写入的具体错误。
                val reason = detail.ifBlank { botExecutionFailureReason(e) }
                persist(step.copy(phase = BotPhase.FAILED, text = reason))
                report("failed")
                host.notify("${waiting.name} · $reason")
                android.util.Log.w("GALIAIS", "Bot 成员执行失败：${waiting.name} · ${step.stepKey}", e)
            }
        }
    }
}

private suspend fun loadBotImageAttachments(attachments: List<BotAttachment>): List<ImageAttachment> {
    val imageAtts = attachments.filter { it.kind == "image" && it.path.isNotBlank() }
    if (imageAtts.isEmpty()) return emptyList()
    return withContext(Dispatchers.IO) {
        val result = mutableListOf<ImageAttachment>()
        var totalBase64 = 0L
        for (att in imageAtts.take(DraftAttachmentStore.MAX_IMAGES)) {
            val file = File(att.path)
            if (!file.isFile || file.length() <= 0L || file.length() > 4 * 1024 * 1024L) continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            val encoded = Base64.getEncoder().encodeToString(bytes)
            if (totalBase64 + encoded.length > 6_000_000L) continue
            totalBase64 += encoded.length
            val mime = when {
                att.path.endsWith(".png", true) -> "image/png"
                att.path.endsWith(".webp", true) -> "image/webp"
                else -> "image/jpeg"
            }
            result += ImageAttachment(
                id = com.galiais.agent.newId(),
                name = att.label.ifBlank { file.name },
                mimeType = mime,
                base64 = encoded,
                bytes = bytes.size,
            )
        }
        result
    }
}

internal data class BotVoteTally(
    val winner: String?,
    val isTie: Boolean,
    val tiedOptions: List<String> = emptyList(),
    val counts: Map<String, Int> = emptyMap(),
    val ballots: Map<String, String> = emptyMap(),
    val invalidVoters: List<String> = emptyList(),
    val totalResponses: Int = 0,
) {
    val verdict: String
        get() = when {
            isTie -> "TIE"
            winner != null -> winner
            else -> "INVALID"
        }
}

internal enum class AdversarialSeverity(val weight: Int) {
    BLOCKER(3),
    MAJOR(2),
    MINOR(1),
}

internal data class BotAdversarialFinding(
    val reviewer: String,
    val severity: AdversarialSeverity,
    val detail: String,
)

internal data class BotAdversarialSummary(
    val verdict: String,
    val findings: List<BotAdversarialFinding> = emptyList(),
    val blockerCount: Int = 0,
    val majorCount: Int = 0,
    val minorCount: Int = 0,
    val reviewerVerdicts: Map<String, String> = emptyMap(),
)

private val VOTE_LINE_RE = Regex("""^\s*(?:[-*•]\s*)?(?:\*\*)?VOTE(?:\*\*)?\s*[:：]\s*(.+?)\s*$""", RegexOption.IGNORE_CASE)
private val ADVERSARIAL_FINDING_RE = Regex(
    """^\s*(?:[-*•]|\d+[.)])?\s*(?:\*\*)?(?:\[(BLOCKER|MAJOR|MINOR)\]|(BLOCKER|MAJOR|MINOR)\s*[:：\-—])(?:\*\*)?\s*(.+)$""",
    RegexOption.IGNORE_CASE,
)
private val ADVERSARIAL_VERDICT_RE = Regex(
    """^\s*(?:[-*•]\s*)?(?:\*\*)?(?:(?:FINAL\s+)?VERDICT\s*[:：]\s*)?(?:\*\*)?(SHIP|REVISE|REJECT)(?:\*\*)?\s*[.。!]?\s*$""",
    RegexOption.IGNORE_CASE,
)
private val NONE_FINDING_RE = Regex("""^(?:none|n/a|na|0|无|没有|暂无)[.。]?$""", RegexOption.IGNORE_CASE)

/** 确定性计票：提取每位成员最终一行 `VOTE:` 选票，统计票数、严格识别平票（TIE）与无效票。 */
internal fun tallyBotVotes(
    responses: List<Pair<String, String>>,
    options: List<String> = emptyList(),
): BotVoteTally {
    val canonicalOptions = options.map { it.trim() }.filter { it.isNotEmpty() }
    val optionLookup = canonicalOptions.associateBy { it.lowercase() }
    val counts = linkedMapOf<String, Int>()
    val ballots = linkedMapOf<String, String>()
    val invalid = mutableListOf<String>()
    val seenFreeCase = linkedMapOf<String, String>()

    for ((voter, body) in responses) {
        val rawMatch = body.lineSequence()
            .mapNotNull { line -> VOTE_LINE_RE.matchEntire(line)?.groupValues?.getOrNull(1) }
            .lastOrNull()
        val cleaned = rawMatch
            ?.trim()
            ?.trim('*', '`', '"', '\'')
            ?.trimEnd('.', '。', ';', '；')
            ?.trim()
            .orEmpty()
        if (cleaned.isEmpty()) {
            invalid += voter
            continue
        }
        val normalized: String? = if (canonicalOptions.isNotEmpty()) {
            optionLookup[cleaned.lowercase()] ?: canonicalOptions.filter { opt ->
                cleaned.startsWith(opt, ignoreCase = true) &&
                    cleaned.length > opt.length &&
                    cleaned[opt.length] in setOf(' ', ':', '：', '-', '—', '(', '（')
            }.singleOrNull()
        } else {
            seenFreeCase.getOrPut(cleaned.lowercase()) { cleaned }
        }
        if (normalized == null) {
            invalid += voter
        } else {
            ballots[voter] = normalized
            counts[normalized] = (counts[normalized] ?: 0) + 1
        }
    }

    val sortedCounts = counts.entries
        .sortedByDescending { it.value }
        .associateTo(LinkedHashMap()) { it.key to it.value }
    if (sortedCounts.isEmpty()) {
        return BotVoteTally(
            winner = null,
            isTie = false,
            counts = emptyMap(),
            ballots = ballots,
            invalidVoters = invalid,
            totalResponses = responses.size,
        )
    }
    val maxVotes = sortedCounts.values.max()
    val leaders = sortedCounts.filterValues { it == maxVotes }.keys.toList()
    return BotVoteTally(
        winner = leaders.singleOrNull(),
        isTie = leaders.size > 1,
        tiedOptions = if (leaders.size > 1) leaders else emptyList(),
        counts = sortedCounts,
        ballots = ballots,
        invalidVoters = invalid,
        totalResponses = responses.size,
    )
}

/** 严重度加权对抗评审解析：单条 BLOCKER 或 REJECT 即判 REJECT，单条 MAJOR 或 REVISE 即判 REVISE，拒绝简单多数掩盖高危缺陷。 */
internal fun parseAdversarialVerdict(responses: List<Pair<String, String>>): BotAdversarialSummary {
    if (responses.isEmpty()) {
        return BotAdversarialSummary(verdict = "REVISE")
    }
    val findings = mutableListOf<BotAdversarialFinding>()
    val reviewerVerdicts = linkedMapOf<String, String>()
    var blockers = 0
    var majors = 0
    var minors = 0

    for ((reviewer, body) in responses) {
        var lastVerdict: String? = null
        for (line in body.lineSequence()) {
            val fm = ADVERSARIAL_FINDING_RE.matchEntire(line)
            if (fm != null) {
                val rawSev = (fm.groupValues[1].ifEmpty { fm.groupValues[2] }).uppercase()
                val detail = fm.groupValues[3].trim().trim('*').trim()
                if (detail.isNotEmpty() && !NONE_FINDING_RE.matches(detail)) {
                    val sev = when (rawSev) {
                        "BLOCKER" -> { blockers++; AdversarialSeverity.BLOCKER }
                        "MAJOR" -> { majors++; AdversarialSeverity.MAJOR }
                        else -> { minors++; AdversarialSeverity.MINOR }
                    }
                    findings += BotAdversarialFinding(reviewer, sev, detail)
                }
            }
            val vm = ADVERSARIAL_VERDICT_RE.matchEntire(line)
            if (vm != null) {
                lastVerdict = vm.groupValues[1].uppercase()
            }
        }
        if (lastVerdict != null) {
            reviewerVerdicts[reviewer] = lastVerdict
        }
    }

    val finalVerdict = when {
        blockers > 0 || reviewerVerdicts.values.any { it == "REJECT" } -> "REJECT"
        majors > 0 || reviewerVerdicts.values.any { it == "REVISE" } -> "REVISE"
        else -> "SHIP"
    }
    return BotAdversarialSummary(
        verdict = finalVerdict,
        findings = findings.sortedByDescending { it.severity.weight },
        blockerCount = blockers,
        majorCount = majors,
        minorCount = minors,
        reviewerVerdicts = reviewerVerdicts,
    )
}

/**
 * 代码内硬编码的失败文案：由 verify()/guard/check 抛出，已是可操作的中文，不含密钥或本地路径，
 * 可以原样写进 BotStep。网络返回的异常文本不在此列（可能夹带上游响应体）。
 */
private val BOT_SAFE_FAILURE_REASONS = listOf(
    "项目信任已撤销",
    "运行环境已停止",
    "运行环境未就绪",
    "服务商已停用或移除",
    "服务商不可用",
    "维护服务商已变化",
    "Agent 不可用",
    "Agent 未安装或不可用",
    "会话服务商已切换，请重试",
    "会话正在提交",
    "该会话正在执行，请先停止后重试",
    "该会话已有任务正在等待完成",
    "请先选择可用的服务商",
    "请先结束当前任务再切换模型",
    "请先结束当前任务再切换服务商",
    "运行环境尚未就绪",
    "运行环境已停止",
    "运行环境已切换",
    "运行环境或 Agent 服务不可用",
    "模型已变更，请重新选择",
    "执行策略已变化，请重新发送任务",
)

/** Claude/Codex 轮次 stopReason 到用户可读原因的映射。 */
private val BOT_STOP_REASON_LABELS = mapOf(
    "max_tokens" to "模型输出达到上限被截断，请让它继续或缩小任务范围",
    "refused" to "模型拒绝了本次请求，请调整提示词或切换模型",
    "pause_turn" to "模型请求暂停，请在原会话确认后继续",
)

/**
 * 把引擎/工作树/宿主异常归类成可安全写进 BotStep 的短句。
 *
 * 只有两类文案允许原样透出：代码内硬编码的可操作中文（[botExecutionFailureReason] 白名单），
 * 以及登录失效、运行环境不可用、并发占用等固定场景。其余一律退回通用文案。
 * 原始异常只落 logcat：其中可能夹带密钥、令牌或本地路径，而 BotStep 会被编码进跨房间
 * 共享的记录并在成员间同步，不能承载这些内容。
 */
private fun botExecutionFailureReason(error: Exception): String {
    val raw = error.message?.trim().orEmpty()
    if (raw.isEmpty()) return "执行未完成，请查看原会话"
    BOT_SAFE_FAILURE_REASONS.firstOrNull { raw == it }?.let { return it }
    if (raw.startsWith("登录凭据已失效")) return "登录凭据已失效，请在设置中重新登录后重试"
    if (raw.startsWith("Claude Code 任务未完成：") || raw.startsWith("Codex 任务未完成：")) {
        val reason = raw.substringAfterLast("：").trim()
        return BOT_STOP_REASON_LABELS[reason] ?: "模型未正常结束本轮，请在原会话查看后重试"
    }
    return when {
        raw.contains("运行环境") || raw.contains("Agent 服务") || raw.contains("外部 Agent 服务") ->
            "运行环境或 Agent 服务不可用，请重新打开运行环境后重试"
        raw.contains("服务商") || raw.contains("模型已变更") || raw.contains("模型已变化") ->
            "会话服务商或模型已变化，请重新发送任务"
        raw.contains("已有任务") || raw.contains("正在提交") || raw.contains("正在执行") ->
            "该成员仍在执行其他任务，请稍后重试"
        raw.contains("已中断") || raw.contains("已取消") ->
            "该成员的任务被中断，请重新发送"
        else -> "执行未完成，请查看原会话"
    }
}
