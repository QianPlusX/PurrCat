package com.galiais.agent.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Owned by ConversationRepository. UI subscriptions have no effect on work or authorization. */
class MaintenanceCoordinator internal constructor(private val repo: ConversationRepository) {
    private val store get() = repo.agentStore
    private val executor = MaintenanceExecutor(repo)
    private val records = MutableStateFlow<List<MaintenanceState>>(emptyList())
    val plans = records.asStateFlow()
    private val checking = MutableStateFlow(emptySet<String>())
    val running = checking.asStateFlow()
    private val lock = Mutex()
    private val revoked = mutableSetOf<String>()
    private val changed = mutableSetOf<String>()
    private var environment: String? = null
    private var watcher: Job? = null
    private var connected = false
    private val activeEnv get() = repo.orchestrationEnv
    private val settings get() = repo.settings.state.value
    private fun current(id: String) = records.value.firstOrNull { it.plan.id == id }
    private fun now() = System.currentTimeMillis()

    private fun publish(s: MaintenanceState) {
        records.value = (records.value.filterNot { it.plan.id == s.plan.id } + s).sortedBy { it.dueAt }
    }

    private fun background(block: suspend () -> Unit) = repo.scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (err: Exception) { repo.notify("维护计划 · ${err.message ?: "操作失败"}") }
    }

    internal fun initialize() {
        background { load(); schedule() }
        background {
            repo.runtime.hubEvents.collect { packet ->
                if (packet.optString("method") == "maintenance/changed") {
                    val id = packet.obj("params")?.str("id") ?: return@collect
                    background { event(id) }
                }
            }
        }
        background {
            repo.settings.state.collect {
                records.value.filter { s -> s.enabled && s.plan.repairs > 0 &&
                    ((!it.claudeAlwaysTrust && s.plan.target !in it.trustedProjects) || it.workerFingerprint() != s.plan.route) }
                    .forEach { pause(it.plan.id, "项目或角色授权已变化") }
            }
        }
    }

    private suspend fun load() = lock.withLock {
        val env = activeEnv
        if (env == environment) return@withLock
        store.recover(env)
        val loaded = store.goals(env)
        check(env == activeEnv) { "运行环境已切换" }
        records.value = loaded
        environment = env
        revoked.clear()
        changed.clear()
    }

    internal fun ready() = background {
        load()
        connected = true
        watch()
        runDue("就绪补检")
        schedule()
    }

    internal fun disconnected() {
        connected = false
        watcher?.cancel()
    }

    internal fun schedule() {
        runCatching { MaintenanceJobs.schedule(repo.runtime.app, records.value) }
            .onFailure { repo.notify("无法安排系统巡检，运行环境就绪后将补检") }
    }

    private fun watch() {
        watcher?.cancel()
        if (!connected) return
        watcher = background {
            val list = records.value.filter { it.active(now()) && it.plan.onCommit }.map { it.plan.fileParams().put("id", it.plan.id) }
            val response = repo.runtime.hubRequest("maintenance/watch", jsonOf("projects" to JSONArray(list)), 60_000)
            if (response.arr("unavailable").length() != 0) repo.notify("部分项目无法监听提交，将按计划巡检")
        }
    }

    private suspend fun event(id: String) {
        if (!connected || environment != activeEnv) return
        val s = current(id) ?: return
        if (!s.plan.onCommit || !s.active(now()) || id in revoked) return
        if (id in checking.value) { changed += id; return }
        lock.withLock {
            val latest = current(id) ?: return
            if (latest.plan.version != s.plan.version || latest.triggered) return@withLock
            val updated = latest.copy(revision = latest.revision + 1, triggered = true)
            store.put(activeEnv, updated)
            publish(updated)
        }
        runDue("提交变化")
        schedule()
    }

    suspend fun trial(draft: MaintenancePlan): CheckEvidence {
        val owner = "trial:${draft.id}"
        check(repo.executionRegistry.acquire(owner, settings.maxParallelWorkers)) { "执行槽位已满" }
        return try { executor.inspect(draft.copy(identity = "", branch = "")).second }
        finally { repo.executionRegistry.release(owner) }
    }

    suspend fun enable(draft: MaintenancePlan) {
        load()
        val env = activeEnv
        val old = current(draft.id)
        check(old == null || old.plan.version == draft.version) { "计划已更新，请重新打开" }
        check(old == null || !old.enabled) { "请先暂停原计划" }
        check(old != null || records.value.size < 64) { "最多保存 64 个计划" }
        val p = draft.copy(version = (old?.plan?.version ?: 0L) + 1, identity = "", branch = "",
            route = if (draft.repairs > 0) settings.workerFingerprint() else "")
        p.validate(now())
        if (p.repairs > 0) {
            check(p.target in settings.trustedProjects) { "请先在项目设置中确认信任" }
            check(draft.route == p.route) { "执行角色已变化，请重新确认" }
        }
        val (bound, _) = executor.inspect(p, bindOnly = true)
        lock.withLock {
            check(env == activeEnv && environment == env && current(p.id) == old) { "环境或计划已变化" }
            val next = MaintenanceState(bound, revision = (old?.revision ?: 0) + 1, nextAt = now())
            store.put(env, next)
            revoked.remove(p.id)
            publish(next)
        }
        schedule()
        watch()
        background { runDue("启用"); schedule() }
    }

    fun pause(id: String, reason: String = "已暂停") {
        val state = current(id) ?: return
        if (!state.enabled || !revoked.add(id)) return
        val env = environment ?: return
        background {
            try {
                lock.withLock {
                    val s = current(id) ?: return@withLock
                    if (env != environment || !s.enabled) return@withLock
                    val stopped = s.copy(enabled = false, revision = s.revision + 1,
                        plan = s.plan.copy(version = s.plan.version + 1), status = reason, triggered = false)
                    store.put(env, stopped)
                    publish(stopped)
                }
            } finally {
                watch()
                schedule()
                repo.superAgent.tickets.value.filter { it.repair?.goal == id && it.stage in
                    setOf(TicketStage.QUEUED, TicketStage.WORKING, TicketStage.AWAITING_ANSWER) }
                    .forEach { repo.superAgent.cancelTicket(it.id) }
            }
        }
    }

    suspend fun erase(id: String) = lock.withLock {
        val s = current(id) ?: return@withLock
        check(!s.enabled && id !in checking.value) { "等待计划停止" }
        store.erase(activeEnv, s)
        records.value = records.value - s
        revoked.remove(id)
        schedule()
    }

    fun runNow(id: String) = background { load(); checkOne(id, "手动", manual = true); schedule() }

    internal suspend fun runDue(source: String) {
        load()
        for (s in records.value) {
            if (s.enabled && !s.active(now())) pause(s.plan.id, "授权已到期")
            else if (s.due(now())) checkOne(s.plan.id, source, manual = false)
        }
    }

    private suspend fun defer(s: MaintenanceState, reason: String, retry: Long? = null) = lock.withLock {
        if (current(s.plan.id) != s || s.plan.id in revoked || environment != activeEnv) return@withLock
        val deferred = s.deferred(now(), reason)
        val next = if (retry == null) deferred else deferred.copy(retryAt = retry)
        store.put(activeEnv, next)
        publish(next)
    }

    private suspend fun checkOne(id: String, source: String, manual: Boolean) {
        val s = current(id) ?: return
        val p = s.plan
        val env = activeEnv
        val at = now()
        if (id in checking.value || id in revoked || !s.active(at) || env != environment) return
        val reason = when {
            !connected || !repo.runtime.snapshot.value.ready -> "等待运行环境就绪"
            else -> deviceBlock(repo.runtime.app, p)
        }
        if (reason != null) { defer(s, reason); return }
        val owner = "maintenance:$id"
        if (!repo.executionRegistry.acquire(owner, settings.maxParallelWorkers)) {
            defer(s, "等待执行槽位", at + 60_000)
            return
        }
        checking.value += id
        var key = ""
        var claimed = false
        try {
            if (id in revoked || environment != env || env != activeEnv) return
            val evidence = try {
                executor.inspect(p, if (manual) "" else s.baselineFor(at)).second
            } catch (cancel: CancellationException) { throw cancel }
            catch (err: PermissionChanged) { CheckEvidence("revoked", err.message.orEmpty()) }
            catch (err: Exception) {
                if (err.message?.let { it.contains("身份已变化") || it.contains("分支已变化") } == true)
                    CheckEvidence("revoked", "仓库或分支已变化，请重新授权")
                else CheckEvidence("unavailable", "检查未完成，稍后重试")
            }
            if (id in revoked || env != activeEnv || !s.active(now())) return
            // Probing committed input has no side effects. Bind the durable run to that input
            // before publishing a finding, reserving a model call or creating a worktree.
            key = s.triggerKey(evidence.input.ifEmpty { evidence.code }, at)
            claimed = store.claim(env, s, key, at, source)
            if (!claimed) {
                if (!manual) defer(s, "已合并重复触发", at + 60_000)
                else repo.notify("本分钟已检查相同内容")
                return
            }
            var next = s.finish(now(), evidence)
            val pending = repo.superAgent.tickets.value.any { it.repair?.goal == id && it.active }
            val repair = p.repairs > 0 && evidence.repairable && !pending && s.lastRepairInput != evidence.input
            val allowed = repair && p.dailyLimitMicros == null && settings.workerFingerprint() == p.route &&
                repo.hub.isInstalled(settings.worker().engineId) && p.target in settings.trustedProjects
            if (allowed) next = next.copy(lastRepairInput = evidence.input)
            else if (repair) next = next.copy(status = evidence.message + if (p.dailyLimitMicros != null)
                " · 无法保证金额上限，已暂停修复" else " · 等待实现角色或项目授权")
            lock.withLock {
                if (env != environment || current(id) != s || id in revoked) return
                store.finish(env, next, key)
                claimed = false
                publish(next)
            }
            if (!evidence.passed && (s.failures == 0 || evidence.code == "revoked" ||
                    !evidence.environmentFailure && s.findings.none { it.active && it.code == evidence.code })) {
                repo.notify("${p.title} · ${next.status}")
            }
            if (allowed && id !in revoked && env == activeEnv && next.active(now())) {
                val auth = RepairAuthorization(id, p.version, p.file, evidence.head, evidence.code, evidence.input,
                    minOf(now() + p.timeoutMinutes * 60_000L, p.expires), key)
                val ticket = repo.superAgent.dispatchTicket("修复 ${p.file}",
                    "仅修改 ${p.file}。本地检查发现${evidence.message}。禁止提交、推送、发布或修改其它文件。",
                    p.target, repair = auth)
                track(ticket.id, auth)
            }
        } finally {
            repo.executionRegistry.release(owner)
            checking.value -= id
            if (claimed) withContext(NonCancellable) { store.interrupt(env, id, key) }
            if (changed.remove(id)) background { event(id) }
        }
    }

    internal fun requireDeliveryAuthorization(ticket: WorkTicket) {
        val g = ticket.repair
        if (g == null) {
            check(ticket.ruleFile.isEmpty()) { "缺少维护授权，请重新巡检" }
            return
        }
        val s = current(g.goal)
        check(environment == activeEnv && g.goal !in revoked && s != null && s.active(now()) &&
            s.plan.version == g.version && s.plan.target == ticket.repoCwd && ticket.repoCwd in settings.trustedProjects &&
            s.plan.repairs > 0 && s.plan.route == settings.workerFingerprint() && s.lastRepairInput == g.input &&
            s.plan.file == ticket.ruleFile && ticket.ruleFile == g.file && s.plan.branch == ticket.baseBranch &&
            ticket.isolated && ticket.baseCommit == g.head) {
            "维护授权已失效，请保留变更并人工核对"
        }
    }

    internal fun requireGrant(ticket: WorkTicket) {
        val g = ticket.repair ?: return
        val s = checkNotNull(current(g.goal)) { "维护计划已撤销" }
        val p = s.plan
        val r = settings.worker()
        check(connected && environment == activeEnv && g.goal !in revoked && s.active(now()) &&
            g.version == p.version && g.deadline > now() && g.input == s.lastRepairInput &&
            p.file == g.file && p.target == ticket.repoCwd && p.target in settings.trustedProjects &&
            p.route == settings.workerFingerprint() && r.engineId == ticket.engineId && p.dailyLimitMicros == null &&
            p.repairs > 0 && deviceBlock(repo.runtime.app, p) == null) { "维护授权或运行条件已变化" }
        if (ticket.isolated) check(ticket.baseCommit == g.head && ticket.baseBranch == p.branch) { "目标版本已变化" }
    }

    internal suspend fun checkSource(ticket: WorkTicket) {
        val g = ticket.repair ?: return
        requireGrant(ticket)
        val evidence = executor.inspect(checkNotNull(current(g.goal)).plan).second
        check(evidence.head == g.head && evidence.input == g.input && evidence.code == g.problem) { "原问题已变化" }
        requireGrant(ticket)
    }

    private fun track(ticketId: String, grant: RepairAuthorization) = background {
        val c = repo.superAgent
        fun ticket() = c.tickets.value.firstOrNull { it.id == ticketId }
        lock.withLock {
            val s = current(grant.goal) ?: return@withLock
            if (!s.enabled || s.plan.version != grant.version) return@withLock
            val next = s.copy(revision = s.revision + 1, repairTicket = ticketId, status = "正在隔离修复")
            store.put(activeEnv, next)
            publish(next)
        }
        val progress = RepairProgress(grant)
        val limit = current(grant.goal)?.plan?.repairs ?: return@background
        var status = "已达到返工上限"
        for (round in 1..limit) {
            val t = kotlinx.coroutines.withTimeoutOrNull((grant.deadline - now()).coerceAtLeast(1)) {
                c.tickets.first { items -> items.none { it.id == ticketId && it.stage in
                    setOf(TicketStage.WORKING, TicketStage.AWAITING_ANSWER, TicketStage.QUEUED) } }
                c.awaitWorker(ticketId)
                ticket()
            }
            if (t == null) {
                if (ticket() != null) c.cancelTicket(ticketId)
                status = "修复超时或工单已移除"
                break
            }
            if (t.stage != TicketStage.AWAITING_REVIEW || t.previewId == null || t.filesChanged != listOf(grant.file)) {
                status = t.error ?: "无有效变更或超出授权范围"
                break
            }
            if (runCatching { requireGrant(t) }.isFailure) { status = "授权或运行条件已变化"; break }
            val verified = c.verifyTicket(ticketId, t.previewId)
            val report = ticket()?.verification
            if (verified.first) { status = "修复已通过检查，等待确认合并"; break }
            if (report == null || !progress.canContinue(report, now())) {
                status = "检查未通过，未取得进展"
                break
            }
            if (round == limit) break
            if (runCatching { requireGrant(t) }.isFailure) { status = "授权或运行条件已变化"; break }
            val revised = c.reviseTicket(ticketId, "仅修改 ${grant.file}。复验结果 · ${report.message}")
            if (!revised.first) { status = revised.second; break }
        }
        lock.withLock {
            val s = current(grant.goal) ?: return@withLock
            if (!s.enabled || s.plan.version != grant.version || grant.goal in revoked) return@withLock
            val next = s.copy(revision = s.revision + 1, status = status.take(120))
            store.put(activeEnv, next)
            publish(next)
        }
    }

    internal suspend fun history(id: String) = store.history(activeEnv, id)
    internal suspend fun journal() = store.journal(activeEnv)
    internal suspend fun acknowledge(record: OperationRecord) = repo.executionJournal.acknowledge(record)
}

internal fun SettingsState.worker() = roleRoutes[RoleRouteConfig.ROLE_WORKER] ?: RoleRouteConfig("codex")
