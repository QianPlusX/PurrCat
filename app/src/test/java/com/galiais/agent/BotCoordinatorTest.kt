package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BotCoordinatorTest {
    private class Fixture(parent: CoroutineScope) : SuperAgentHost, BotStore {
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob())
        var now = 1_000L
        override var environment = "linux/main"
        override val settingsState = MutableStateFlow(SettingsState(defaultCwd = "/repo", projects = listOf("/repo"),
            trustedProjects = setOf("/repo"), maxParallelWorkers = 2))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override val hubAvailable = true
        var pluginBinding: String? = null
        val pluginEvents = mutableListOf<String>()
        override fun botDriverBinding(engineId: String) = pluginBinding.takeIf { engineId == "demo.count" }
        override fun botEvent(phase: String, engineId: String, mode: BotMode, pass: Int) {
            pluginEvents += listOf(phase, engineId, mode.name, pass).joinToString("/")
        }
        var installed = true
        override fun isInstalled(engineId: String) = installed
        val bots = listOf("甲", "乙", "丙").mapIndexed { i, name ->
            BotProfile(name = name, route = RoleRouteConfig(if (i == 1) "claude" else "codex", "", "model-$i", "high"),
                instructions = "职责-$name", privateMemory = "私密-$name", avatar = BotAvatar(i))
        }
        val group = BotRoom(title = "讨论", members = bots.map { it.id }, cwd = "/repo", notes = "共享资料")
        val direct = BotRoom(title = "专属", members = listOf(bots.first().id), cwd = "/repo")
        val disk = mutableMapOf(environment to BotSpace(environment, bots, listOf(group, direct)))
        val registry = ExecutionRegistry()
        val manager = BotCoordinator(this, this, scope, registry) { now }
        val data get() = checkNotNull(manager.state.value.space)
        val calls = mutableListOf<String>()
        val active = mutableListOf<CompletableDeferred<String>>()
        private val callKeys = mutableListOf<ConversationKey>()

        // Prompt preparation runs concurrently. Match replies to the current session, including reused threads.
        fun callForStep(index: Int): Int {
            val key = requireNotNull(data.rounds.last().steps[index].key)
            return callKeys.lastIndexOf(key).also { check(it >= 0) { "Missing call for $key" } }
        }

        val created = mutableListOf<CreateOptions>()
        val createdCwds = mutableListOf<String>()
        val interrupted = mutableListOf<String>()
        val steered = mutableListOf<Pair<ConversationKey, String>>()
        val deletedSessions = mutableListOf<ConversationKey>()
        val trusted = mutableListOf<String>()
        val untrusted = mutableListOf<String>()
        val dispatchedTickets = mutableListOf<Triple<String, String, String>>()
        var gitHeadValue: String? = null
        var usageResult: UsageSettlement? = null
        var deviceBlockReason: String? = null
        var hubHandler: ((String, JSONObject) -> JSONObject)? = null
        var overridePermission: String? = null
        var fail = false
        var createGate: CompletableDeferred<Unit>? = null
        var saveGate: CompletableDeferred<Unit>? = null
        var writes = 0
        override suspend fun load(env: String) = disk[env] ?: BotSpace(env)
        override suspend fun save(before: BotSpace, after: BotSpace) {
            writes++
            saveGate?.await()
            check(!fail)
            assertEquals(before, load(before.env))
            disk[before.env] = after
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey {
            assertTrue(load(environment).rounds.any { it.steps.any { s -> s.phase == BotPhase.STARTING } })
            created += options
            createdCwds += cwd
            val k = ConversationKey(engine, created.size.toString())
            createGate?.await()
            conversations.value += k to ConversationState(ConversationSummary(k, "", "", cwd, 0), loaded = true,
                codexSandboxMode = options.sandboxMode,
                approvalPolicy = options.permissionMode, approvalsReviewer = options.approvalsReviewer,
                collaborationMode = options.collaborationMode, permissionMode = overridePermission ?: options.permissionMode ?: "default",
                providerId = options.providerId?.ifBlank { null })
            return k
        }
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            assertTrue(load(environment).rounds.any { it.steps.any { s -> s.key == key && s.phase == BotPhase.RUNNING } })
            callKeys += key
            calls += prompt
            val response = CompletableDeferred<String>()
            active += response
            return response.await()
        }
        override suspend fun interrupt(key: ConversationKey) { interrupted += key.id }
        override suspend fun steer(key: ConversationKey, prompt: String) { steered += key to prompt }
        override suspend fun deleteSession(key: ConversationKey) { deletedSessions += key }
        override suspend fun forkSession(key: ConversationKey): ConversationKey = ConversationKey(key.engine, "fork-${key.id}")
        override suspend fun usage(sessionId: String, since: Long, until: Long): UsageSettlement? = usageResult
        override suspend fun gitHead(cwd: String): String? = gitHeadValue
        override fun botDeviceBlock(routine: BotRoutine): String? = deviceBlockReason
        override fun dispatchSuperAgentTicket(title: String, task: String, repoCwd: String, isolatedWorktree: Boolean): WorkTicket {
            dispatchedTickets += Triple(title, task, repoCwd)
            return WorkTicket(id = "t-${dispatchedTickets.size}", title = title, task = task, repoCwd = repoCwd)
        }
        override fun title(key: ConversationKey, title: String) = Unit
        override fun notify(message: String) = Unit
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject =
            hubHandler?.invoke(method, params) ?: error("Unexpected RPC: $method")
        override suspend fun setEffort(key: ConversationKey, effort: String) = error("Unexpected effort change")
        override fun trust(cwd: String) {
            trusted += cwd
            settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects + cwd)
        }
        override fun untrust(cwd: String) {
            untrusted += cwd
            settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects - cwd)
        }
        override fun warn(message: String, error: Exception) = throw error
        suspend fun send(text: String = "请分析", mode: BotMode = BotMode.PARALLEL, room: BotRoom = group) =
            manager.send(environment, room.id, text, mode)
        suspend fun waitFor(condition: () -> Boolean) = withTimeout(4000) { while (!condition()) delay(2) }
        suspend fun waitCalls(n: Int) = waitFor { calls.size >= n }
        suspend fun idle() = waitFor { data.rounds.none { it.active } }
    }

    private fun runScenario(block: suspend Fixture.() -> Unit) = runBlocking {
        val f = Fixture(this)
        try {
            f.manager.connect()
            f.block()
        } finally { f.scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun pluginBotRequiresCurrentBindingAndReadOnlyText() = runScenario {
        val binding = "demo.counter:" + "a".repeat(64)
        val profile = bots.first().copy(route = RoleRouteConfig("demo.count", "", "stats", pluginBinding = binding))
        assertTrue(runCatching { manager.saveProfile(environment, profile, bots.first()) }.isFailure)
        pluginBinding = binding
        manager.saveProfile(environment, profile, bots.first())
        assertEquals(profile, BotCodec.profile(JSONObject(BotCodec.encode(profile))))
        assertTrue(runCatching {
            manager.schedule(environment, direct.id, "提醒", BotMode.PARALLEL, emptyList(), 15, true)
        }.isFailure)
        assertTrue(runCatching {
            manager.send(environment, direct.id, "图", BotMode.PARALLEL, attachments = listOf(BotAttachment("image", "/img")))
        }.isFailure)
        manager.send(environment, direct.id, "字数", BotMode.PARALLEL)
        waitCalls(1)
        with(created.single()) {
            assertTrue(botSession && inheritConfiguration)
            assertEquals("read-only", sandboxMode)
            assertEquals("plan", permissionMode)
            assertFalse(allowDelegation)
            assertEquals("", providerId)
            assertEquals(binding, botBinding)
        }
        active.single().complete("42")
        idle()
        assertEquals(listOf("started/demo.count/PARALLEL/1", "completed/demo.count/PARALLEL/1"), pluginEvents)
        assertTrue(data.room(direct.id).memberThreads.isEmpty())
        pluginBinding = "demo.counter:" + "b".repeat(64)
        assertTrue(runCatching { manager.send(environment, direct.id, "变更后", BotMode.PARALLEL) }.isFailure)
        assertEquals(1, calls.size)
    }

    @Test fun revokedPluginDuringSessionCreationNeverReceivesPrompt() = runScenario {
        pluginBinding = "demo.counter:" + "c".repeat(64)
        val profile = bots.first().copy(route = RoleRouteConfig("demo.count", "", pluginBinding = pluginBinding))
        manager.saveProfile(environment, profile, bots.first())
        createGate = CompletableDeferred()
        manager.send(environment, direct.id, "不要转发", BotMode.PARALLEL)
        waitFor { created.size == 1 }
        pluginBinding = null
        createGate!!.complete(Unit)
        idle()
        assertTrue(calls.isEmpty())
        assertEquals(BotPhase.FAILED, data.rounds.last().steps.single().phase)
        assertEquals(listOf("failed/demo.count/PARALLEL/1"), pluginEvents)
    }

    @Test fun avatarPoolBalancesSmallGroupsAndUsesEveryCombinationOnce() {
        val pool = BotAvatarPool(random = kotlin.random.Random(12345))
        val first = List(6) { pool.draw() }
        for (trait in listOf(BotAvatar::background, BotAvatar::coat, BotAvatar::markings,
            BotAvatar::accessory, BotAvatar::expression)) assertEquals(6, first.map(trait).distinct().size)
        val seen = BooleanArray(BotAvatar.COUNT)
        fun record(avatar: BotAvatar) {
            val index = avatar.background + BotAvatar.BACKGROUNDS * (avatar.coat + BotAvatar.COATS *
                (avatar.markings + BotAvatar.MARKINGS * (avatar.accessory + BotAvatar.ACCESSORIES *
                    (avatar.expression + BotAvatar.EXPRESSIONS * (avatar.outline + BotAvatar.OUTLINES * avatar.collar)))))
            check(index == avatar.code && !seen[index])
            seen[index] = true
        }
        first.forEach(::record)
        repeat(BotAvatar.COUNT - first.size) { record(pool.draw()) }
        assertTrue(seen.all { it })
        assertFalse(pool.available)
        assertThrows(IllegalStateException::class.java) { pool.draw() }
    }

    @Test fun missingAndDuplicateAvatarsAreRepairedOnceWithoutChangingProfiles() = runScenario {
        val old = JSONObject(BotCodec.encode(bots.first())).apply { remove("avatar") }
        val legacy = BotCodec.profile(old)
        assertFalse(legacy.avatar.valid)
        val migrated = listOf(legacy, bots[1], bots[2].copy(avatar = bots[1].avatar),
            legacy.copy(id = "bad", name = "丁", avatar = BotAvatar(BotAvatar.COUNT)))
        environment = "legacy"
        val prior = BotSpace(environment, migrated, listOf(group))
        disk[environment] = prior
        manager.connect()
        assertEquals(1, writes)
        assertEquals(bots[1], data.profiles[1])
        assertEquals(prior.rooms, data.rooms)
        val repaired = data.profiles
        assertEquals(migrated.size, repaired.map { it.avatar }.distinct().size)
        for ((before, after) in migrated.zip(repaired)) {
            assertTrue(after.avatar.valid)
            assertEquals(before, after.copy(avatar = before.avatar))
            assertEquals(after, BotCodec.profile(JSONObject(BotCodec.encode(after))))
        }
        environment = "linux/main"
        manager.connect()
        environment = "legacy"
        manager.connect()
        assertEquals(1, writes)
        assertEquals(repaired, data.profiles)
        assertEquals(data, disk[environment])
    }

    @Test fun competingAvatarDraftsKeepDistinctFacesAfterRenameAndRemoval() = runScenario {
        val template = bots.first().copy(avatar = BotAvatar(4567))
        val drafts = listOf("Aa", "BB").map { template.copy(id = it, name = it) }
        coroutineScope { drafts.forEach { launch { manager.saveProfile(environment, it) } } }
        val first = data.profile("Aa")
        val second = data.profile("BB")
        assertNotEquals(first.avatar, second.avatar)
        assertEquals(data.profiles.size, data.profiles.map { it.avatar }.distinct().size)
        manager.deleteProfile(environment, first.id)
        val renamed = second.copy(name = "丁", route = bots[1].route)
        manager.saveProfile(environment, renamed, second)
        assertEquals(renamed, data.profile(second.id))
        assertEquals(renamed, disk.getValue(environment).profile(second.id))
        assertEquals(bots, data.profiles.take(3))
    }

    @Test fun changingOnlyTheAvatarKeepsSchedulesAndRunningTurnsIntact() = runScenario {
        manager.schedule(environment, direct.id, "提醒", BotMode.PARALLEL, emptyList(), 15, true)
        val plans = data.routines
        send(room = direct)
        waitCalls(1)
        val previous = bots.first()
        val changed = previous.copy(avatar = BotAvatar(42))
        val rounds = data.rounds
        manager.saveProfile(environment, changed, previous)
        assertEquals(changed, data.profiles.first())
        assertEquals(plans, data.routines)
        assertEquals(rounds, data.rounds)
        assertTrue(runCatching { manager.saveProfile(environment, changed.copy(instructions = "不同职责"), changed) }.isFailure)
        active.single().complete("收到")
        idle()
        assertTrue(data.rounds.single().completed)
        assertTrue(runCatching { manager.saveProfile(environment, changed.copy(name = "新名"), changed) }.isFailure)
    }

    @Test fun mentionsKeepOrderRejectUnresolvedAndIgnoreEmail() = runScenario {
        assertEquals(group.members, data.targets(group, "a@b.com", emptyList()))
        assertEquals(listOf(bots[1].id), data.targets(group, "请@乙 处理", emptyList()))
        assertEquals(group.members, data.targets(group, "@everyone", emptyList()))
        assertEquals(listOf(bots[1].id, bots[0].id), data.targets(group, "@乙 @甲，@乙", emptyList()))
        assertThrows(IllegalStateException::class.java) { data.targets(group, "@不在场", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { data.targets(group, "@乙", listOf(bots.first().id)) }
        assertThrows(IllegalArgumentException::class.java) { data.withProfile(bots[1].copy(name = "甲")) }
        assertThrows(IllegalStateException::class.java) { data.withoutProfile(bots.first().id) }
    }

    @Test fun relayPersistsBeforeDispatchAndNeverRunsGeneratedMentions() = runScenario {
        saveGate = CompletableDeferred()
        val send = scope.launch { send("@乙 @甲 审查", BotMode.RELAY) }
        waitFor { writes > 0 }
        assertTrue(created.isEmpty())
        saveGate!!.complete(Unit)
        send.join()
        waitCalls(1)
        assertTrue(calls.first().contains("职责-乙"))
        assertTrue(bots.none { calls.first().contains(it.privateMemory) })
        assertTrue(calls.first().contains("共享资料"))
        assertEquals("plan", created.first().permissionMode)
        assertFalse(created.first().allowDelegation)
        active[0].complete("证据-乙 @丙 @everyone")
        waitCalls(2)
        assertTrue(calls[1].contains("证据-乙"))
        assertEquals("read-only", created[1].sandboxMode)
        assertEquals("model-0", created[1].model)
        assertEquals("high", created[1].effort)
        active[1].complete("完成")
        idle()
        assertEquals(2, calls.size)
        assertTrue(data.rounds.single().completed)
        assertEquals(data, disk[environment])
    }

    @Test fun panelWaitsForEveryPeerAndKeepsRepliesIndependent() = runScenario {
        send(mode = BotMode.PANEL)
        waitCalls(2)
        active[1].complete("丙的证据")
        waitFor { data.rounds.single().steps.count { it.phase == BotPhase.DONE } == 1 }
        assertEquals(2, calls.size)
        active[0].complete("乙的证据")
        waitCalls(3)
        assertTrue(calls.last().contains("你是主持人"))
        assertTrue(calls.last().contains("职责-甲"))
        assertTrue(calls.last().contains("丙的证据") && calls.last().contains("乙的证据"))
        active.last().complete("汇总")
        idle()
        assertTrue(data.rounds.single().completed)
    }

    @Test fun concurrencyLimitAndRoomQueueSeparateCurrentRoundFromPriorAnswers() = runScenario {
        send()
        send("@甲 继续")
        waitCalls(2)
        assertEquals(2, created.size)
        active[0].complete("首个结果")
        waitCalls(3)
        assertFalse(calls.last().contains("首个结果"))
        active[1].complete("其他结果")
        active[2].complete("第三份")
        waitCalls(4)
        assertTrue(calls.last().contains("首个结果"))
        assertTrue(calls.last().contains("第三份"))
        active[3].complete("结束")
        idle()
    }

    @Test fun directMemoryAndHistoryNeverCrossIntoGroups() = runScenario {
        send("私人问题", room = direct)
        waitCalls(1)
        assertTrue(calls[0].contains("私密-甲"))
        active[0].complete("私人回答")
        idle()
        send("@甲 新问题")
        waitCalls(2)
        assertTrue(bots.none { calls[1].contains(it.privateMemory) })
        assertFalse(calls[1].contains("私人问题") || calls[1].contains("私人回答"))
        assertThrows(IllegalStateException::class.java) { data.withRoom(direct.copy(members = group.members)) }
        active[1].complete("群回答")
        idle()
    }

    @Test fun failureBlocksDependentTurnsAndRetryReusesOnlyCompletedWork() = runScenario {
        send(mode = BotMode.RELAY)
        waitCalls(1)
        active[0].complete("已通过")
        waitCalls(2)
        active[1].completeExceptionally(IllegalStateException("secret-token"))
        idle()
        val task = data.rounds.single()
        assertEquals(listOf(BotPhase.DONE, BotPhase.FAILED, BotPhase.STOPPED), task.steps.map { it.phase })
        assertFalse(BotCodec.encode(task).contains("secret-token"))
        manager.retry(environment, task.id)
        waitCalls(3)
        assertTrue(calls.last().contains("职责-乙") && calls.last().contains("已通过"))
        active.last().complete("修复")
        waitCalls(4)
        active.last().complete("复核")
        idle()
        assertTrue(data.rounds.last().completed)
        assertEquals(4, calls.size)
    }

    @Test fun stoppingInterruptsOnlyLiveMembersAndCancelsQueue() = runScenario {
        send()
        waitCalls(2)
        manager.stop(environment, data.rounds.first().id)
        waitFor { interrupted.size == 2 }
        active.forEach { it.complete("晚到回复") }
        assertTrue(data.rounds.single().steps.all { it.phase == BotPhase.STOPPED })
        assertEquals(2, created.size)
        assertTrue(data.rounds.single().steps.none { it.text.contains("晚到") })
    }

    @Test fun cancelledCreationAndRevokedInstallationNeverSend() = runScenario {
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.isNotEmpty() }
        installed = false
        createGate!!.complete(Unit)
        idle()
        assertTrue(calls.isEmpty())
        assertTrue(data.rounds.single().steps.first().text.contains("未安装"))
        installed = true
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.size == 2 }
        manager.stop(environment, data.rounds.last().id)
        createGate!!.complete(Unit)
        idle()
        assertTrue(calls.isEmpty())
    }

    @Test fun offlineRecoveryDoesNotReplayAndSwitchRejectsOldCallbacks() = runScenario {
        send(mode = BotMode.RELAY)
        waitCalls(1)
        val old = environment
        environment = "other"
        manager.connect()
        active.first().complete("不能跨环境写入")
        assertTrue(data.rounds.isEmpty())
        assertTrue(runCatching { manager.send(old, group.id, "过期", BotMode.RELAY) }.isFailure)
        environment = old
        manager.connect()
        assertEquals(BotPhase.INTERRUPTED, data.rounds.single().steps.first().phase)
        assertFalse(data.rounds.single().active)
        assertEquals(1, calls.size)
    }

    @Test fun schedulesCoalesceMissedIntervalsAndPauseIndependentlyOfActiveTurns() = runScenario {
        manager.schedule(environment, group.id, "@甲 报告", BotMode.PARALLEL, emptyList(), 17, true)
        now += 5 * 17 * 60_000L
        manager.runDue(environment)
        waitCalls(1)
        assertEquals(now + 17 * 60_000L, data.routines.single().due)
        now += 17 * 60_000L
        manager.runDue(environment)
        assertEquals(1, data.rounds.size)
        manager.toggleRoutine(environment, data.routines.single())
        assertTrue(data.rounds.single().active)
        active.first().complete("报告")
        idle()
        now += 17 * 60_000L
        manager.runDue(environment)
        assertEquals(1, calls.size)
        manager.toggleRoutine(environment, data.routines.single(), delete = true)
        assertTrue(data.routines.isEmpty())
        assertTrue(data.rounds.single().completed)
    }

    @Test fun oneShotIsConsumedOnceAndSerializedWithExactRouteAndSession() = runScenario {
        manager.schedule(environment, direct.id, "一次", BotMode.PARALLEL, emptyList(), 2, false)
        now += 120_000
        manager.runDue(environment)
        waitCalls(1)
        active.single().complete("回复")
        idle()
        manager.runDue(environment)
        assertNull(data.routines.single().due)
        fun parsed(value: Any) = JSONObject(BotCodec.encode(value))
        val task = data.rounds.single()
        assertEquals(task, BotCodec.round(parsed(task)))
        assertEquals(direct, BotCodec.room(parsed(direct)))
        assertEquals(bots.first(), BotCodec.profile(parsed(bots.first())))
        assertEquals(data.routines.first(), BotCodec.routine(parsed(data.routines.first())))
    }

    @Test fun privateChatCanChangeWorkspaceWithoutLosingHistoryOrReusingSandbox() = runScenario {
        send("先讨论", room = direct)
        waitCalls(1)
        active[0].complete("方案")
        idle()
        val before = data.room(direct.id)
        val edited = before.copy(allowEdits = true, workspacePolicy = BotWorkspacePolicy.DIRECT_WORKSPACE)
        manager.saveRoom(environment, edited, before)
        assertTrue(data.room(direct.id).memberThreads.isEmpty())
        send("按方案执行", room = direct)
        waitCalls(2)
        assertEquals(2, created.size)
        assertEquals("workspace-write", created.last().sandboxMode)
        assertTrue(calls.last().contains("方案"))
        assertEquals("方案", data.rounds.first().steps.single().text)
        active[1].complete("完成")
        idle()
    }

    @Test fun fullAccessPersistsAcrossTurnsAndRevocationStartsARestrictedSession() = runScenario {
        val id = direct.members.single()
        val full = direct.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE)
            .withApproval(listOf(id), BotApproval.FULL_ACCESS)
        manager.saveRoom(environment, full, direct)
        repeat(2) { n ->
            send("执行$n", room = full)
            waitCalls(n + 1)
            assertEquals("never", created.single().permissionMode)
            assertEquals("danger-full-access", created.single().sandboxMode)
            assertEquals("default", created.single().collaborationMode)
            assertFalse(created.single().allowDelegation)
            assertEquals(BotApproval.FULL_ACCESS, data.rounds.last().steps.single().approval)
            active[n].complete("完成$n")
            idle()
        }
        val saved = checkNotNull(data.privateChat(id, "/repo"))
        assertNull(data.privateChat(id, "/another"))
        assertEquals(saved, BotCodec.room(JSONObject(BotCodec.encode(saved))))
        val last = data.rounds.last()
        assertEquals(last, BotCodec.round(JSONObject(BotCodec.encode(last))))
        assertEquals(BotApproval.FULL_ACCESS, saved.memberThreads.getValue(id).approval)
        manager.saveRoom(environment, saved.withWorkspace(BotWorkspacePolicy.READ_ONLY), saved)
        assertTrue(data.room(direct.id).memberApprovals.isEmpty())
        send("只读复核", room = direct)
        waitCalls(3)
        assertEquals(2, created.size)
        assertEquals("untrusted", created.last().permissionMode)
        assertEquals("read-only", created.last().sandboxMode)
        assertEquals("plan", created.last().collaborationMode)
        assertTrue(calls.last().contains("完成1"))
        active.last().complete("复核完毕")
        idle()
    }

    @Test fun reviewersStayReadOnlyBesideAFullAccessWorker() = runScenario {
        val mixed = group.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE)
            .withApproval(group.members, BotApproval.READ_ONLY)
            .withApproval(listOf(bots.first().id), BotApproval.FULL_ACCESS)
        manager.saveRoom(environment, mixed, group)
        send("实施并评审", room = mixed)
        repeat(3) { i ->
            waitCalls(i + 1)
            assertEquals(if (i == 0) "danger-full-access" else "read-only", created[i].sandboxMode)
            assertEquals(listOf("never", "plan", "untrusted")[i], created[i].permissionMode)
            assertEquals(i != 0, calls[i].contains("不修改文件"))
            active[i].complete("完成")
        }
        idle()
        assertEquals(BotMode.RELAY, data.rounds.single().mode)
    }

    @Test fun mixedRoomDispatchesIndependentNativeModesAndRevokesRemovedMembers() = runScenario {
        val agy = bots.last().copy(route = RoleRouteConfig("antigravity", "", "model-agy"))
        manager.saveProfile(environment, agy, bots.last())
        val room = group.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE)
            .withApproval(listOf(bots.first().id), BotApproval.GUARDIAN)
            .withApproval(listOf(bots[1].id), BotApproval.ACCEPT_EDITS)
            .withApproval(listOf(agy.id), BotApproval.FULL_ACCESS)
        manager.saveRoom(environment, room, group)
        send(room = room)
        listOf("on-request", "acceptEdits", "bypass").forEachIndexed { i, mode ->
            waitCalls(i + 1)
            assertEquals(i + 1, created.size)
            assertEquals(mode, created[i].permissionMode)
            assertEquals(if (i == 0) "guardian_subagent" else "user", created[i].approvalsReviewer)
            active[i].complete("已完成")
        }
        idle()
        manager.removeMember(environment, room.id, agy.id)
        manager.inviteMember(environment, room.id, agy.id)
        val updated = data.room(room.id)
        assertEquals(BotApproval.DEFAULT, updated.approvalFor(agy.id))
        assertFalse(agy.id in updated.memberThreads)
        assertEquals(BotApproval.GUARDIAN, updated.approvalFor(bots.first().id))
        assertEquals(BotApproval.ACCEPT_EDITS, updated.approvalFor(bots[1].id))
    }

    @Test fun codexRestrictedNoPromptSandboxIsPreservedByConversationOptions() {
        val key = ConversationKey(EngineKind.CODEX, "restricted")
        val blank = ConversationState(ConversationSummary(key, "", "", "/repo", 0))
        for (mode in listOf("read-only", "workspace-write", "danger-full-access")) {
            val input = JSONObject().put("version", 2).put("approvalPolicy", "never").put("codexSandboxMode", mode)
            val state = ConversationOptions.fromJson(input, key.engine).applyTo(blank)
            val restored = ConversationOptions.from(state).toJson()
            assertEquals("never", restored.getString("approvalPolicy"))
            assertEquals(mode, restored.optString("codexSandboxMode"))
        }
        assertTrue(runCatching {
            ConversationOptions.fromJson(JSONObject().put("version", 2).put("codexSandboxMode", "typo"), key.engine)
        }.isFailure)
    }

    @Test fun nativeModesDoNotConfuseNoPromptWithFullAccess() {
        val direct = BotWorkspacePolicy.DIRECT_WORKSPACE
        val read = BotWorkspacePolicy.READ_ONLY
        fun policy(agent: String, approval: BotApproval, workspace: BotWorkspacePolicy = direct) =
            BotStep("id", "成员", RoleRouteConfig(agent), approval = approval).options(workspace)
        val restricted = policy("codex", BotApproval.DONT_ASK)
        assertEquals("never", restricted.permissionMode)
        assertEquals("workspace-write", restricted.sandboxMode)
        assertEquals("read-only", policy("codex", BotApproval.DONT_ASK, read).sandboxMode)
        assertEquals("auto_review", policy("codex", BotApproval.AUTO).approvalsReviewer)
        assertEquals("user", policy("codex", BotApproval.ON_REQUEST).approvalsReviewer)
        assertEquals("bypassPermissions", policy("claude", BotApproval.FULL_ACCESS).permissionMode)
        assertEquals("dontAsk", policy("claude", BotApproval.DONT_ASK).permissionMode)
        assertEquals("accept-edits", policy("antigravity", BotApproval.ACCEPT_EDITS).permissionMode)
        assertFalse(BotApproval.AUTO in EngineKind.of("antigravity").botApprovals(direct))
        assertEquals("accept-edits", policy("antigravity", BotApproval.AUTO).permissionMode)
        assertEquals("auto", policy("claude", BotApproval.AUTO).permissionMode)
        for (agent in listOf("claude", "antigravity")) {
            assertEquals("default", policy(agent, BotApproval.DEFAULT).permissionMode)
            assertEquals("plan", policy(agent, BotApproval.DEFAULT, read).permissionMode)
            assertTrue(runCatching { policy(agent, BotApproval.GUARDIAN) }.isFailure)
        }
        for (agent in listOf("codex", "claude", "antigravity", "pi")) {
            assertTrue(runCatching { policy(agent, BotApproval.FULL_ACCESS, read) }.isFailure)
        }
        assertTrue(runCatching { policy("pi", BotApproval.FULL_ACCESS) }.isFailure)
        assertTrue(runCatching { policy("antigravity", BotApproval.DEFAULT, BotWorkspacePolicy.ISOLATED_WORKTREE) }.isFailure)
        assertEquals("default", policy("pi", BotApproval.DEFAULT, read).permissionMode)
        for ((agent, native) in listOf("opencode2" to "build", "omp" to "default")) {
            val unrestricted = policy(agent, BotApproval.FULL_ACCESS)
            assertEquals(native, unrestricted.permissionMode)
            assertTrue(unrestricted.bypassPermissions)
            assertFalse(policy(agent, BotApproval.READ_ONLY).bypassPermissions)
            assertEquals("plan", policy(agent, BotApproval.DEFAULT, read).permissionMode)
            assertTrue(runCatching { policy(agent, BotApproval.AUTO) }.isFailure)
        }
    }

    @Test fun policyChangePausesTriggersAndCannotElevateAnExistingRetry() = runScenario {
        manager.schedule(environment, direct.id, "例行检查", BotMode.PARALLEL, emptyList(), 15, true)
        manager.schedule(environment, direct.id, "提交检查", BotMode.PARALLEL, emptyList(), 15, true,
            triggerKind = BotTriggerKind.GIT_COMMIT)
        send(room = direct)
        waitCalls(1)
        val task = data.rounds.single()
        val full = direct.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE)
            .withApproval(direct.members, BotApproval.FULL_ACCESS)
        assertTrue(runCatching { manager.saveRoom(environment, full, direct) }.isFailure)
        manager.stop(environment, task.id)
        idle()
        manager.saveRoom(environment, full, direct)
        assertEquals(2, data.routines.size)
        for (plan in data.routines) {
            assertFalse(plan.enabled)
            assertTrue(runCatching { manager.toggleRoutine(environment, plan) }.isFailure)
            manager.onCommitEvent(plan.id)
        }
        assertTrue(runCatching { manager.retry(environment, task.id) }.isFailure)
        assertEquals(1, data.rounds.size)
        assertEquals(1, created.size)
    }

    @Test fun staleEngineStateOrLostSandboxPreventsThreadReuse() = runScenario {
        repeat(3) { n ->
            send("复核$n", room = direct)
            waitCalls(n + 1)
            assertEquals(n + 1, created.size)
            active[n].complete("完成")
            idle()
            val key = checkNotNull(data.rounds.last().steps.single().key)
            if (n == 0) conversations.value += key to checkNotNull(state(key)).copy(approvalPolicy = "never")
            if (n == 1) conversations.value += key to checkNotNull(state(key)).copy(codexSandboxMode = null)
        }
    }

    @Test fun unsupportedClaudeAutoNeverDispatchesAsDefault() = runScenario {
        val p = bots[1]
        val room = BotRoom(title = p.name, cwd = direct.cwd, members = listOf(p.id))
            .withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE).withApproval(listOf(p.id), BotApproval.AUTO)
        manager.saveRoom(environment, room)
        overridePermission = "default"
        send(room = room)
        idle()
        val step = data.rounds.single().steps.single()
        assertEquals(BotPhase.FAILED, step.phase)
        assertTrue(step.text.contains("自动审校"))
        assertTrue(calls.isEmpty())
    }

    @Test fun profileChangePreservesModelChoiceButNeverTransfersAccessBetweenEngines() = runScenario {
        val full = direct.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE)
            .withApproval(direct.members, BotApproval.FULL_ACCESS)
        manager.saveRoom(environment, full, direct)
        val old = bots.first()
        val changed = old.copy(route = old.route.copy(model = "different"))
        manager.saveProfile(environment, changed, old)
        assertEquals(BotApproval.FULL_ACCESS, data.room(full.id).approvalFor(old.id))
        manager.saveProfile(environment, changed.copy(route = RoleRouteConfig("claude")), changed)
        assertEquals(BotApproval.DEFAULT, data.room(full.id).approvalFor(old.id))
    }

    @Test fun legacyAndUnknownAccessRecordsCannotGrantFullAccess() = runScenario {
        val id = direct.members.single()
        val json = JSONObject(BotCodec.encode(direct)).put("edit", true)
        json.remove("policy")
        json.remove("approvals")
        val legacy = BotCodec.room(json)
        assertTrue(legacy.canEdit)
        assertEquals(BotApproval.DEFAULT, legacy.approvalFor(id))
        json.put("policy", "unknown").put("approvals", JSONObject().put(id, "FULL_ACCESS"))
        assertFalse(BotCodec.room(json).canEdit)
        assertEquals(BotApproval.DEFAULT, BotCodec.room(json).approvalFor(id))
        json.put("policy", "READ_ONLY")
        assertFalse(BotCodec.room(json).canEdit)
        json.put("policy", "DIRECT_WORKSPACE").put("approvals", JSONObject().put(id, "unrecognized"))
        assertEquals(BotApproval.DEFAULT, BotCodec.room(json).approvalFor(id))
    }

    @Test fun editRoomsForceSequentialApprovalAndRejectBackgroundExecution() = runScenario {
        val edit = group.copy(id = "new", allowEdits = true)
        manager.saveRoom(environment, edit)
        assertTrue(runCatching { manager.schedule(environment, edit.id, "任务", BotMode.RELAY, emptyList(), 1, true) }.isFailure)
        send(room = edit)
        waitCalls(1)
        assertEquals(BotMode.RELAY, data.rounds.single().mode)
        assertEquals("workspace-write", created.single().sandboxMode)
        assertEquals("user", created.single().approvalsReviewer)
        assertEquals("untrusted", created.single().permissionMode)
        manager.stop(environment, data.rounds.single().id)
    }

    @Test fun sharedAdmissionWaitsForOtherWorkersAndReleasesOnStop() = runScenario {
        val sync = MutableStateFlow(true)
        manager.observe(sync)
        assertTrue(registry.acquire("review", 2))
        assertTrue(registry.acquire("worker", 2, "/repo"))
        send(mode = BotMode.RELAY)
        yield()
        assertTrue(created.isEmpty())
        registry.release("review")
        waitCalls(1)
        manager.stop(environment, data.rounds.single().id)
        waitFor { registry.available(2) == 1 }
        registry.release("worker")
        assertEquals(2, registry.available(2))
    }

    @Test fun changingProviderOrNotesSuspendsSchedulesUntilReviewed() = runScenario {
        manager.schedule(environment, group.id, "检查", BotMode.RELAY, emptyList(), 1, true)
        manager.saveRoom(environment, group.copy(notes = "变更"), group)
        now += 60_000
        manager.runDue(environment)
        assertNull(data.routines.single().due)
        assertTrue(data.routines.single().notice.isNotBlank())
        assertTrue(created.isEmpty())
        manager.toggleRoutine(environment, data.routines.single())
        now += 60_000
        manager.runDue(environment)
        waitCalls(1)
        assertTrue(calls.single().contains("变更"))
        manager.stop(environment, data.rounds.single().id)
    }

    @Test fun missingProviderCloneAndUntrustedProjectDoNotFallBackToGlobalDefaults() = runScenario {
        manager.saveProfile(environment, bots.first().copy(route = RoleRouteConfig("codex", "missing")), bots.first())
        manager.saveProfile(environment, bots.last().copy(route = RoleRouteConfig("cx_gone")), bots.last())
        settingsState.value = settingsState.value.copy(trustedProjects = emptySet())
        send()
        idle()
        assertTrue(created.isEmpty())
        val errors = data.rounds.single().steps.map { it.text }
        assertTrue(errors[0].contains("服务商"))
        assertTrue(errors[1].contains("信任"))
        assertTrue(errors[2].contains("分身"))
    }

    @Test fun savingTheSessionMustFinishBeforeTheModelStarts() = runScenario {
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.isNotEmpty() }
        fail = true
        createGate!!.complete(Unit)
        waitFor { manager.state.value.failure != null }
        assertTrue(calls.isEmpty())
        assertEquals(BotPhase.STARTING, disk.getValue(environment).rounds.single().steps.first().phase)
        fail = false
        manager.connect()
        assertTrue(data.rounds.none { it.active })
    }

    @Test fun deletionAndRecreationCannotAttachPrivateContextToANewRoster() = runScenario {
        send(room = direct)
        waitCalls(1)
        active.single().complete("私聊证据")
        idle()
        manager.schedule(environment, direct.id, "例行", BotMode.RELAY, emptyList(), 5, true)
        manager.deleteRoom(environment, direct.id)
        val replacement = BotRoom(title = direct.title, cwd = direct.cwd, members = bots.map { it.id })
        manager.saveRoom(environment, replacement)
        send("@甲 查看", room = replacement)
        waitCalls(2)
        assertFalse(calls.last().contains("私聊证据"))
        assertTrue(data.routines.isEmpty())
        active.last().complete("完成")
        idle()
    }

    @Test fun diskFailurePreventsExecutionAndRetainsOriginalData() = runScenario {
        val before = data
        fail = true
        assertTrue(runCatching { send() }.isFailure)
        assertEquals(before, disk[environment])
        assertTrue(created.isEmpty())
        assertNotNull(manager.state.value.failure)
    }

    @Test fun persistentThreadReusesSessionUntilResetTopicOrBlindPolicy() = runScenario {
        send("第一问", room = direct)
        waitCalls(1)
        assertEquals(1, created.size)
        active[0].complete("第一答")
        idle()

        send("追问", room = direct)
        waitCalls(2)
        assertEquals(1, created.size)
        assertTrue(calls[1].contains("保留此前的会话上下文"))
        assertFalse(calls[1].contains("第一答"))
        active[1].complete("第二答")
        idle()

        manager.resetTopic(environment, direct.id)
        send("新话题", room = direct)
        waitCalls(3)
        assertEquals(2, created.size)
        assertFalse(calls[2].contains("第一问") || calls[2].contains("第二答"))
        active[2].complete("全新回答")
        idle()

        val blindRoom = BotRoom(title = "盲评", members = listOf(bots.first().id), cwd = "/repo",
            contextStrategy = BotContextStrategy.FRESH_BLIND)
        manager.saveRoom(environment, blindRoom)
        send("盲评一", room = blindRoom)
        waitCalls(4)
        active[3].complete("盲答一")
        idle()
        send("盲评二", room = blindRoom)
        waitCalls(5)
        assertEquals(4, created.size)
        active[4].complete("盲答二")
        idle()
    }

    @Test fun debateRunsBlindPositionsThenCrossExaminationThenChairAndStopsOnFailure() = runScenario {
        send("设计存储方案", mode = BotMode.DEBATE)
        waitCalls(2)
        assertEquals(5, data.rounds.single().steps.size)
        assertFalse(calls[0].contains("乙立场") || calls[1].contains("乙立场"))
        active[callForStep(0)].complete("乙立场")
        active[callForStep(1)].complete("丙立场")
        waitCalls(4)
        assertTrue(calls[callForStep(2)].contains("丙立场"))
        assertTrue(calls[callForStep(3)].contains("乙立场"))
        active[callForStep(2)].complete("乙质询")
        active[callForStep(3)].complete("丙质询")
        waitCalls(5)
        assertTrue(calls[4].contains("你是主持人"))
        assertTrue(calls[4].contains("乙质询") && calls[4].contains("丙质询"))
        active[4].complete("最终裁决")
        idle()
        assertTrue(data.rounds.single().completed)

        send("失败门控", mode = BotMode.DEBATE)
        waitCalls(7)
        active[callForStep(0)].completeExceptionally(IllegalStateException("boom"))
        active[callForStep(1)].complete("丙完成")
        idle()
        val second = data.rounds.last()
        assertEquals(BotPhase.FAILED, second.steps[0].phase)
        // 未归类的异常原文可能夹带密钥或本地路径，不得写进跨房间共享的 BotStep。
        assertFalse(BotCodec.encode(second).contains("boom"))
        assertEquals("执行未完成，请查看原会话", second.steps[0].text)
        assertEquals(BotPhase.DONE, second.steps[1].phase)
        assertTrue(second.steps.drop(2).all { it.phase == BotPhase.STOPPED })
    }

    @Test fun loginFailureIsReportedAsActionableChineseReason() = runScenario {
        send("登录失效", mode = BotMode.PARALLEL, room = direct)
        waitCalls(1)
        active.single().completeExceptionally(IllegalStateException("登录凭据已失效（HTTP 401）"))
        idle()
        val step = data.rounds.last().steps.single()
        assertEquals(BotPhase.FAILED, step.phase)
        assertEquals("登录凭据已失效，请在设置中重新登录后重试", step.text)
    }

    @Test fun runtimeStoppedFailurePointsAtRuntimeInsteadOfGenericText() = runScenario {
        send("运行环境停止", mode = BotMode.PARALLEL, room = direct)
        waitCalls(1)
        active.single().completeExceptionally(IllegalStateException("运行环境已停止"))
        idle()
        val step = data.rounds.last().steps.single()
        assertEquals(BotPhase.FAILED, step.phase)
        // 「运行环境已停止」是代码内硬编码文案，可安全透出。
        assertEquals("运行环境已停止", step.text)
    }

    @Test fun failedStepKeepsGenericReasonWhenEngineErrorHasNoMessage() = runScenario {
        send("无消息失败", mode = BotMode.PARALLEL, room = direct)
        waitCalls(1)
        active.single().completeExceptionally(RuntimeException())
        idle()
        val step = data.rounds.last().steps.single()
        assertEquals(BotPhase.FAILED, step.phase)
        assertEquals("执行未完成，请查看原会话", step.text)
    }

    @Test fun steerTargetsRunningStepAndSkipUnlocksPanelChair() = runScenario {
        send("排查内存", mode = BotMode.PANEL)
        waitCalls(2)
        val roundId = data.rounds.single().id
        val firstStep = data.rounds.single().steps[0]
        val secondStep = data.rounds.single().steps[1]
        manager.steerStep(environment, roundId, firstStep.stepKey, "先看缓存回收")
        assertEquals(1, steered.size)
        assertEquals("先看缓存回收", steered.single().second)

        manager.skipStep(environment, roundId, secondStep.stepKey)
        waitFor { secondStep.session in interrupted }
        active[callForStep(0)].complete("乙的排查结论")
        waitCalls(3)
        assertTrue(calls[2].contains("你是主持人"))
        assertTrue(calls[2].contains("乙的排查结论"))
        active[2].complete("主持汇总完成")
        idle()
        val done = data.rounds.single()
        assertEquals(BotPhase.SKIPPED, done.steps[1].phase)
        assertTrue(done.completed)
    }

    @Test fun dynamicMemberInviteIsolatesPriorHistoryAndRemoveDropsBinding() = runScenario {
        val pair = BotRoom(title = "双人", members = listOf(bots[0].id, bots[1].id), cwd = "/repo")
        manager.saveRoom(environment, pair)
        send("历史机密", mode = BotMode.PARALLEL, room = pair)
        waitCalls(2)
        active[0].complete("甲机密")
        active[1].complete("乙机密")
        idle()

        manager.inviteMember(environment, pair.id, bots[2].id)
        val invitedRoom = data.room(pair.id)
        assertTrue(bots[2].id in invitedRoom.members)
        send("@丙 新任务", mode = BotMode.PARALLEL, room = invitedRoom)
        waitCalls(3)
        assertFalse(calls[2].contains("历史机密") || calls[2].contains("甲机密"))
        active[2].complete("丙回答")
        idle()

        manager.removeMember(environment, pair.id, bots[2].id)
        assertFalse(bots[2].id in data.room(pair.id).members)
        assertFalse(bots[2].id in data.room(pair.id).memberThreads)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.removeMember(environment, direct.id, bots[0].id) }
        }
    }

    @Test fun boardUpdatesWhileBusyInjectActiveItemsParseSuggestionsAndGuardRoutines() = runScenario {
        manager.schedule(environment, group.id, "巡检", BotMode.PARALLEL, emptyList(), 10, true)
        send("先运行", room = group)
        waitCalls(2)
        val item = BotBoardItem(kind = BotBoardKind.CONSTRAINT, title = "禁改接口", content = "保持对外协议兼容")
        manager.addBoardItem(environment, group.id, item)
        assertEquals(1, data.room(group.id).board.size)

        active[callForStep(0)].complete("结论\n[黑板建议: 决策] 采用新缓存：降低延迟 40%\n[黑板建议: 待办] 补充单测：覆盖边界")
        active[callForStep(1)].complete("同意")
        waitCalls(3)
        active[2].complete("确认")
        idle()

        val suggestions = parseBotBoardSuggestions(data.rounds.single().steps[0].text)
        assertEquals(2, suggestions.size)
        assertEquals(BotBoardKind.DECISION, suggestions[0].kind)
        assertEquals("采用新缓存", suggestions[0].title)

        now += 10 * 60_000L
        manager.runDue(environment)
        assertNull(data.routines.single().due)
        assertTrue(data.routines.single().notice.isNotBlank())

        send("@甲 后续", room = group)
        waitCalls(4)
        assertTrue(calls.last().contains("禁改接口"))
        active[3].complete("收到")
        idle()

        manager.toggleBoardResolved(environment, group.id, item.id)
        send("@甲 再问", room = group)
        waitCalls(5)
        assertFalse(calls.last().contains("禁改接口"))
        active[4].complete("完成")
        idle()

        manager.deleteBoardItem(environment, group.id, item.id)
        assertTrue(data.room(group.id).board.isEmpty())
    }

    @Test fun isolatedWorktreeArenaPreparesVerifiesMergesDiscardsAndEnforcesCap() = runScenario {
        var prepIndex = 0
        hubHandler = { method, params ->
            when (method) {
                "worktree/prepare" -> {
                    prepIndex++
                    val slot = params.getString("ticketId")
                    jsonOf(
                        "isolated" to true,
                        "repoRoot" to "/repo",
                        "worktreePath" to "/wt/$slot",
                        "targetCwd" to "/wt/$slot",
                        "branch" to "bot/$slot",
                        "baseBranch" to "main",
                        "baseCommit" to "abc1234",
                    )
                }
                "worktree/diff" -> jsonOf(
                    "previewId" to "prev-${params.getString("branch")}",
                    "diff" to "+val ok = true\n",
                    "files" to org.json.JSONArray(listOf("Main.kt")),
                    "added" to 1,
                    "removed" to 0,
                )
                "worktree/verify" -> jsonOf(
                    "ok" to true,
                    "verificationId" to "ver-1",
                    "previewId" to params.getString("previewId"),
                    "sourceCommit" to "src111",
                    "targetHead" to "abc1234",
                    "integrationTree" to "tree222",
                    "squash" to params.getBoolean("squash"),
                    "testFile" to params.getString("testFile"),
                    "ruleFile" to "",
                    "checkedAt" to now,
                    "expiresAt" to (now + 600_000L),
                    "message" to "校验通过",
                )
                "worktree/merge" -> jsonOf("ok" to true, "deliveredCommit" to "deadbeef", "message" to "合并成功")
                "worktree/discard" -> jsonOf("ok" to true, "message" to "已丢弃")
                else -> error("Unexpected RPC: $method")
            }
        }
        val arenaRoom = BotRoom(
            title = "竞技场", cwd = "/repo", members = listOf(bots[0].id, bots[1].id),
            mode = BotMode.ARENA, allowEdits = true, workspacePolicy = BotWorkspacePolicy.ISOLATED_WORKTREE,
        )
        manager.saveRoom(environment, arenaRoom)
        send("优化解析器", mode = BotMode.ARENA, room = arenaRoom)
        waitCalls(2)
        assertEquals(2, prepIndex)
        assertTrue(createdCwds.all { it.startsWith("/wt/") })
        assertTrue(trusted.any { it.startsWith("/wt/") })

        active[0].complete("方案 A")
        active[1].complete("方案 B")
        idle()

        val task = data.rounds.single()
        val winner = task.steps[0]
        val loser = task.steps[1]
        assertNotNull(winner.worktree?.previewId)
        assertEquals(1, winner.worktree?.addedLines)

        assertTrue(runCatching { manager.mergeWorktree(environment, task.id, winner.stepKey) }.isFailure)
        val (verifiedOk, _) = manager.verifyWorktree(environment, task.id, winner.stepKey, squash = true)
        assertTrue(verifiedOk)
        val (mergedOk, _) = manager.mergeWorktree(environment, task.id, winner.stepKey, squash = true)
        assertTrue(mergedOk)
        assertEquals("deadbeef", data.round(task.id).steps[0].worktree?.deliveredCommit)

        manager.discardWorktree(environment, task.id, loser.stepKey)
        assertTrue(data.round(task.id).steps[1].worktree?.discarded == true)
        assertTrue(untrusted.any { it == loser.worktree?.targetCwd })

        val fourth = BotProfile(name = "丁", route = RoleRouteConfig("codex"), avatar = BotAvatar(10))
        manager.saveProfile(environment, fourth)
        val tooMany = BotRoom(
            title = "四人", cwd = "/repo", members = bots.map { it.id } + fourth.id,
            mode = BotMode.ARENA, allowEdits = true, workspacePolicy = BotWorkspacePolicy.ISOLATED_WORKTREE,
        )
        manager.saveRoom(environment, tooMany)
        assertTrue(runCatching { send("超限", mode = BotMode.ARENA, room = tooMany) }.isFailure)
    }

    @Test fun routinesSupportDailyTimeGitCommitSkipUnchangedDeviceBlockAndBudgetCap() = runScenario {
        gitHeadValue = "commit-1"
        manager.schedule(
            environment, direct.id, "提交审查", BotMode.PARALLEL, emptyList(), 10, true,
            triggerKind = BotTriggerKind.GIT_COMMIT, skipIfUnchanged = true,
        )
        val commitRoutine = data.routines.single()
        assertEquals(1, manager.commitWatchSpecs().size)
        assertEquals("bot:${commitRoutine.id}", manager.commitWatchSpecs().single().getString("id"))

        manager.onCommitEvent(commitRoutine.id)
        waitCalls(1)
        active[0].complete("审查 1")
        idle()

        // Same HEAD with skipIfUnchanged -> skipped
        manager.onCommitEvent(commitRoutine.id)
        assertEquals(1, calls.size)

        // New HEAD -> triggers
        gitHeadValue = "commit-2"
        manager.onCommitEvent(commitRoutine.id)
        waitCalls(2)
        active[1].complete("审查 2")
        idle()

        // DAILY_TIME + deviceCheck deferral + daily budget cap
        usageResult = UsageSettlement(micros = 500_000L, requests = 1, estimated = false)
        manager.schedule(
            environment, group.id, "每日巡检", BotMode.PARALLEL, listOf(bots[0].id), 60, true,
            triggerKind = BotTriggerKind.DAILY_TIME, dailyHour = 9, dailyMinute = 0,
            charging = true, maxDailyMicros = 400_000L,
        )
        val daily = data.routines.last()
        deviceBlockReason = "等待充电"
        now = checkNotNull(daily.due)
        manager.runDue(environment)
        assertEquals(2, calls.size)
        assertTrue(data.routines.last().notice.contains("等待充电"))

        // Unblock device -> daily routine executes once and spends 500_000 micros (> 400_000 cap)
        deviceBlockReason = null
        manager.runDue(environment)
        waitCalls(3)
        active[2].complete("巡检完成")
        idle()
        assertEquals(500_000L, data.rounds.last().steps.single().trace?.costMicros)

        // Verify DAILY_TIME advanced due to next day (+24h)
        assertTrue(checkNotNull(data.routines.last().due) > now)

        // Interval routine with 24h budget cap executes once (500k micros) and skips the second run
        manager.schedule(
            environment, group.id, "高频巡检", BotMode.PARALLEL, listOf(bots[0].id), 10, true,
            maxDailyMicros = 400_000L,
        )
        now += 10 * 60_000L
        manager.runDue(environment)
        waitCalls(4)
        active[3].complete("首次高频")
        idle()
        now += 10 * 60_000L
        manager.runDue(environment)
        assertEquals(4, calls.size)
        assertTrue(data.routines.last().notice.contains("费用上限"))
    }

    @Test fun sessionHygieneForkPromoteTicketAndCodecV2RoundTrip() = runScenario {
        usageResult = UsageSettlement(micros = 12_345L, requests = 2, estimated = true)
        manager.addBoardItem(environment, direct.id, BotBoardItem(kind = BotBoardKind.FACT, title = "架构事实", content = "单库事务"))
        manager.send(
            environment, direct.id, "检查改动", BotMode.PARALLEL,
            attachments = listOf(BotAttachment("file", "src/App.kt", "App.kt")),
        )
        waitCalls(1)
        val round = data.rounds.single()
        val key = checkNotNull(round.steps.single().key)
        conversations.value = conversations.value + (key to conversations.value.getValue(key).copy(
            items = listOf(
                TimelineItem.CommandRun("c1", "npm test", "/repo", "", 0, ItemStatus.COMPLETED),
                TimelineItem.FileEdit("e1", listOf(FileDiff("src/App.kt", "modified", "+a\n+b\n-c")), ItemStatus.COMPLETED),
            ),
        ))
        now += 2500L
        active[0].complete("建议拆分为工单")
        idle()

        val doneRound = data.rounds.single()
        val trace = checkNotNull(doneRound.steps.single().trace)
        assertEquals(1, trace.commandsRun)
        assertEquals(1, trace.filesEdited)
        assertEquals(2, trace.addedLines)
        assertEquals(1, trace.removedLines)
        assertEquals(2500L, trace.durationMs)
        assertEquals(12_345L, trace.costMicros)

        val forked = manager.forkStepToChat(environment, doneRound.id, doneRound.steps.single().stepKey)
        assertEquals("fork-${key.id}", forked?.id)

        val ticket = manager.promoteToTicket(environment, doneRound.id, doneRound.steps.single().stepKey)
        assertNotNull(ticket)
        assertTrue(dispatchedTickets.single().second.contains("架构事实"))
        assertTrue(dispatchedTickets.single().second.contains("建议拆分为工单"))

        // Codec v2 full round-trip check
        assertEquals(doneRound, BotCodec.round(JSONObject(BotCodec.encode(doneRound))))
        val roomAfter = data.room(direct.id)
        assertEquals(roomAfter, BotCodec.room(JSONObject(BotCodec.encode(roomAfter))))

        // deleteRoom(deleteSessions = false) keeps key tracked so main inbox still hides it
        manager.deleteRoom(environment, direct.id, deleteSessions = false)
        assertTrue(key in data.allTrackedBotSessions())
        assertTrue(deletedSessions.isEmpty())

        // deleteRoom(deleteSessions = true) cleans underlying sessions and forgets tracking
        send("@甲 临时", room = group)
        waitCalls(2)
        val groupKey = checkNotNull(data.rounds.last().steps.single().key)
        active[1].complete("好")
        idle()
        manager.deleteRoom(environment, group.id, deleteSessions = true)
        assertTrue(groupKey in deletedSessions)
        assertFalse(groupKey in data.allTrackedBotSessions())
    }

    @Test fun resetTopicAndInvitePreserveFirstPostMarkerRoundInLaterHistory() = runScenario {
        val pair = BotRoom(title = "双人隔离", members = listOf(bots[0].id, bots[1].id), cwd = "/repo",
            contextStrategy = BotContextStrategy.FRESH_BLIND)
        manager.saveRoom(environment, pair)
        send("旧话题一", room = pair)
        waitCalls(2)
        active[0].complete("旧答甲")
        active[1].complete("旧答乙")
        idle()

        manager.resetTopic(environment, pair.id)
        send("@甲 新话题首问", room = pair)
        waitCalls(3)
        assertFalse(calls[2].contains("旧话题一"))
        active[2].complete("新话题首答")
        idle()

        send("@甲 新话题追问", room = pair)
        waitCalls(4)
        assertTrue(calls[3].contains("新话题首问") && calls[3].contains("新话题首答"))
        assertFalse(calls[3].contains("旧话题一"))
        active[3].complete("新话题次答")
        idle()

        manager.inviteMember(environment, pair.id, bots[2].id)
        val withThird = data.room(pair.id)
        send("@丙 入群首问", room = withThird)
        waitCalls(5)
        assertFalse(calls[4].contains("新话题首问"))
        active[4].complete("丙首答")
        idle()

        send("@丙 入群追问", room = withThird)
        waitCalls(6)
        assertTrue(calls[5].contains("入群首问") && calls[5].contains("丙首答"))
        assertFalse(calls[5].contains("新话题首问"))
        active[5].complete("丙次答")
        idle()
    }

    @Test fun commitRoutineEnforcesDeviceBlockAndDailyBudgetCap() = runScenario {
        gitHeadValue = "c1"
        usageResult = UsageSettlement(micros = 300_000L, requests = 1, estimated = false)
        manager.schedule(
            environment, direct.id, "提交检查", BotMode.PARALLEL, emptyList(), 10, true,
            triggerKind = BotTriggerKind.GIT_COMMIT, charging = true, maxDailyMicros = 250_000L,
        )
        val routineId = data.routines.single().id
        deviceBlockReason = "未充电"
        manager.onCommitEvent(routineId)
        assertTrue(calls.isEmpty())
        assertTrue(data.routines.single().notice.contains("未充电"))

        deviceBlockReason = null
        manager.onCommitEvent(routineId)
        waitCalls(1)
        active[0].complete("首轮通过")
        idle()

        gitHeadValue = "c2"
        manager.onCommitEvent(routineId)
        assertEquals(1, calls.size)
        assertTrue(data.routines.single().notice.contains("费用上限"))
    }

    @Test fun voteModeRunsIndependentVotersAndTalliesWinnerTieAndInvalidBallots() = runScenario {
        send("选型：SQLite 还是 JSONL？", mode = BotMode.VOTE)
        waitCalls(2)
        // VOTE runs blindly in parallel (capped by maxParallelWorkers=2)
        assertTrue(calls[0].contains("VOTE:"))
        active[0].complete("倾向 SQLite\nVOTE: SQLite")
        waitCalls(3)
        assertFalse(calls[2].contains("倾向 SQLite"))
        active[1].complete("JSONL 更简单\nVOTE: JSONL")
        active[2].complete("经过复核\nVOTE: SQLite")
        idle()
        val round = data.rounds.single()
        assertTrue(round.completed)
        assertNull(round.chair)

        val tally = tallyBotVotes(round.steps.map { it.name to it.text }, options = listOf("SQLite", "JSONL"))
        assertEquals("SQLite", tally.winner)
        assertFalse(tally.isTie)
        assertEquals("SQLite", tally.verdict)
        assertEquals(mapOf("SQLite" to 2, "JSONL" to 1), tally.counts)
        assertTrue(tally.invalidVoters.isEmpty())

        // TIE, final-line precedence, and invalid ballots
        val tie = tallyBotVotes(
            listOf(
                "甲" to "最初 VOTE: A\n最终修改\nVOTE: B",
                "乙" to "**VOTE:** a",
                "丙" to "弃权，没有投票行",
                "丁" to "VOTE: C",
            ),
            options = listOf("A", "B"),
        )
        assertNull(tie.winner)
        assertTrue(tie.isTie)
        assertEquals("TIE", tie.verdict)
        assertEquals(listOf("B", "A"), tie.tiedOptions)
        assertEquals(listOf("丙", "丁"), tie.invalidVoters)
    }

    @Test fun adversarialAndPanelChairUseBrandBlindLabelsAndSeverityWeightedVerdicts() = runScenario {
        send("审查鉴权重构", mode = BotMode.ADVERSARIAL)
        waitCalls(2)
        assertTrue(calls[0].contains("对抗评审模式"))
        active[callForStep(0)].complete("BLOCKER: token 校验绕过\nVERDICT: REJECT")
        active[callForStep(1)].complete("MINOR: 变量命名略长\nVERDICT: SHIP")
        waitCalls(3)
        val chairPrompt = calls.last()
        assertTrue(chairPrompt.contains("你是主持人"))
        assertTrue(chairPrompt.contains("Response 1"))
        assertTrue(chairPrompt.contains("Response 2"))
        // Brand-blind JSON: peer labels must not leak real Bot names "乙" / "丙"
        val jsonLine = chairPrompt.lineSequence().first { it.trimStart().startsWith("{") }
        val currentReplies = JSONObject(jsonLine).getJSONArray("currentReplies")
        assertEquals(2, currentReplies.length())
        assertEquals("Response 1", currentReplies.getJSONObject(0).getString("bot"))
        assertEquals("Response 2", currentReplies.getJSONObject(1).getString("bot"))
        active.last().complete("综合裁决：REJECT")
        idle()
        val round = data.rounds.single()
        assertTrue(round.completed)
        // UI steps retain real Bot names
        assertEquals(listOf("乙", "丙", "甲"), round.steps.map { it.name })

        // Severity-weighted verdict: 1 BLOCKER beats 3 SHIPs
        val rejected = parseAdversarialVerdict(
            listOf(
                "R1" to "- [BLOCKER] SQL injection in query builder\nVERDICT: REJECT",
                "R2" to "BLOCKER: none\nVERDICT: SHIP",
                "R3" to "MINOR: typo in comment\nVERDICT: SHIP",
                "R4" to "Looks great\nVERDICT: SHIP",
            ),
        )
        assertEquals("REJECT", rejected.verdict)
        assertEquals(1, rejected.blockerCount)
        assertEquals(0, rejected.majorCount)
        assertEquals(1, rejected.minorCount)
        assertEquals(AdversarialSeverity.BLOCKER, rejected.findings.first().severity)

        // 1 MAJOR beats 2 SHIPs -> REVISE
        val revised = parseAdversarialVerdict(
            listOf(
                "R1" to "MAJOR: missing null check on retry\nVERDICT: REVISE",
                "R2" to "VERDICT: SHIP",
                "R3" to "MINOR: format spacing\nVERDICT: SHIP",
            ),
        )
        assertEquals("REVISE", revised.verdict)
        assertEquals(1, revised.majorCount)

        // Minor-only + SHIP -> SHIP
        val shipped = parseAdversarialVerdict(
            listOf(
                "R1" to "MINOR: extract helper\nVERDICT: SHIP",
                "R2" to "VERDICT: SHIP",
            ),
        )
        assertEquals("SHIP", shipped.verdict)
        assertEquals(1, shipped.minorCount)
    }
}
