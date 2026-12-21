package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SuperAgentCoordinatorTest {
    private class Host : SuperAgentHost {
        override val settingsState = MutableStateFlow(SettingsState(trustedProjects = setOf("/repo"), maxParallelWorkers = 2))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override var hubAvailable = true
        val saved = linkedMapOf<String, JSONObject>()
        val calls = mutableListOf<String>()
        val created = mutableListOf<Pair<ConversationKey, CreateOptions>>()
        val efforts = mutableMapOf<ConversationKey, String>()
        val runs = linkedMapOf<ConversationKey, CompletableDeferred<String>>()
        var failedSave: CompletableDeferred<Unit>? = null
        var proofHead = "target"
        var requiredHead: String? = null
        var receivedSuite: RegressionSpec? = null
        var reportedSuite: RegressionSpec? = null
        var discarding: CompletableDeferred<Unit>? = null
        var savingIntent: CompletableDeferred<Unit>? = null
        var verifying: CompletableDeferred<Unit>? = null
        var preparation: CompletableDeferred<Unit>? = null
        var diffGate: CompletableDeferred<Unit>? = null
        var preparing = 0
        var maxPreparing = 0
        var failDelete = false
        var failEffort = false
        var failDiff = false
        var installed = true
        var revoked = false
        override fun checkGrant(ticket: WorkTicket) { check(!revoked) { "revoked" } }
        var preview = "version-a"
        var testCount = 1
        var loseResponse = false
        var failIntent = false
        override var environment = "original"
        var failReceipt = false
        var failWorking = false
        var unknown = false
        override fun isInstalled(engineId: String) = installed
        var mergeOk = true
        var cleanupPending = false
        var probeResponse: JSONObject = jsonOf(
            "isRepo" to true,
            "hasHead" to true,
            "canIsolate" to true,
            "dirty" to false,
            "dirtyCount" to 0,
            "branch" to "main",
            "repoRoot" to "/repo",
            "reason" to "",
        )
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method
            return when (method) {
                "worktree/probe" -> probeResponse
                "tickets/list" -> jsonOf("tickets" to JSONArray(saved.values.toList()))
                "tickets/save" -> {
                    val t = params.getJSONObject("ticket")
                    val id = t.getString("id")
                    if (t.optString("stage") == "blocked_failed") failedSave?.await()
                    if (failReceipt && t.optString("stage") == "merged") error("receipt unavailable")
                    if (failWorking && t.optString("stage") == "working") error("disk full")
                    if (t.optBoolean("deliveryPending")) savingIntent?.await()
                    if (failIntent && t.optBoolean("deliveryPending")) error("no space")
                    assertEquals(saved[id]?.optLong("revision") ?: 0L, params.getLong("expectedRevision"))
                    saved[id] = t
                    jsonOf("ok" to true, "revision" to t.getLong("revision"))
                }
                "tickets/delete" -> { if (failDelete) error("disk failure"); saved.remove(params.getString("ticketId")); jsonOf("ok" to true) }
                "worktree/prepare" -> {
                    preparing++; maxPreparing = maxOf(maxPreparing, preparing)
                    try {
                        preparation?.await()
                        val id = params.getString("ticketId")
                        jsonOf("isolated" to true, "repoRoot" to "/repo", "worktreePath" to "/managed/$id",
                            "targetCwd" to "/managed/$id", "branch" to "ticket-$id", "baseBranch" to "main", "baseCommit" to "base")
                    } finally { preparing-- }
                }
                "worktree/diff", "workspace/diff" -> {
                    diffGate?.await()
                    if (failDiff) error("diff unavailable")
                    jsonOf("previewId" to preview, "diff" to "@@ -1 +1 @@\n-old\n+new\n", "files" to JSONArray(listOf("file.txt")), "added" to 1, "removed" to 1)
                }
                "worktree/verify" -> {
                    verifying?.await()
                    val now = System.currentTimeMillis()
                    val file = params.getString("testFile")
                    val rule = params.optString("ruleFile")
                    requiredHead = params.str("requiredHead")
                    receivedSuite = RegressionSpec.from(params)
                    jsonOf("ok" to true, "verificationId" to "proof-$preview", "previewId" to preview,
                        "checkedAt" to now, "expiresAt" to now + 300_000,
                        "sourceCommit" to "source", "targetHead" to proofHead, "integrationTree" to "tree",
                        "testFile" to file, "squash" to params.optBoolean("squash"), "message" to "checked").apply {
                        if (rule.isNotEmpty()) put("ruleFile", rule).put("input", "fixed").put("code", "pass")
                            .put("tests", 1).put("passed", 1).put("failed", 0).put("exitCode", 0).put("toolchain", "Git")
                        reportedSuite?.let {
                            put("regression", it.toJson()).put("tests", it.tests).put("passed", it.tests)
                                .put("skipped", 0).put("toolchain", "Node")
                        }
                        if (file.isNotEmpty()) put("tests", testCount).put("passed", testCount)
                            .put("failed", 0).put("skipped", 0).put("exitCode", 0).put("toolchain", "Node")
                    }
                }
                "worktree/merge", "worktree/inspect" -> {
                    assertEquals("proof-$preview", params.getString("verificationId"))
                    if (loseResponse && method == "worktree/merge") error("disconnected")
                    if (unknown) jsonOf("ok" to false, "state" to "unknown")
                    else jsonOf("ok" to mergeOk, "state" to if (mergeOk) "delivered" else "ready",
                        "deliveredCommit" to if (mergeOk) "commit" else null,
                        "cleanupPending" to cleanupPending, "message" to if (mergeOk) "merged" else "conflict")
                }
                "worktree/discard" -> { discarding?.await(); jsonOf("ok" to true) }
                else -> error("Unexpected RPC $method")
            }
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey {
            val key = ConversationKey(engine, "child-${created.size}")
            created += key to options
            conversations.value += key to ConversationState(ConversationSummary(key, "", "", cwd, 0), loaded = true)
            return key
        }
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            val deferred = CompletableDeferred<String>()
            runs[key] = deferred
            conversations.value += key to conversations.value.getValue(key).copy(running = true)
            return try { deferred.await() } finally { conversations.value += key to conversations.value.getValue(key).copy(running = false) }
        }
        override suspend fun interrupt(key: ConversationKey) { calls += "interrupt:${key.engine.id}"; runs[key]?.completeExceptionally(IllegalStateException("interrupted")) }
        override suspend fun setEffort(key: ConversationKey, effort: String) {
            if (failEffort) error("unsupported effort")
            efforts[key] = effort
        }
        override fun title(key: ConversationKey, title: String) { }
        override fun trust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects + cwd) }
        override fun untrust(cwd: String) { settingsState.value = settingsState.value.copy(trustedProjects = settingsState.value.trustedProjects - cwd) }
        override fun notify(message: String) { }
        override fun warn(message: String, error: Exception) { }
    }
    private suspend fun scenario(test: suspend (Host, SuperAgentCoordinator) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = Host()
        val coordinator = SuperAgentCoordinator(host, scope)
        try { coordinator.loadPersisted(); test(host, coordinator) } finally { scope.cancel() }
    }
    private fun SuperAgentCoordinator.ticket(id: String) = tickets.value.single { it.id == id }

    private suspend fun SuperAgentCoordinator.accept(id: String, squash: Boolean = true): Pair<Boolean, String> {
        assertTrue(verifyTicket(id, ticket(id).previewId!!, squash).first)
        return mergeTicket(id, squash, ticket(id).verification!!.verificationId)
    }

    @Test fun allThreeEnginesCompleteUsingTheirOwnRoutingAndFreshResults() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig(engineId, "provider-$engineId", "model-$engineId", "high")))
                val t = c.dispatchTicket(engineId, "Implement fixture", "/repo")
                val child = c.ticket(t.id).childConversation!!
                assertEquals(engineId, child.engine.id)
                assertEquals("provider-$engineId", h.created.last().second.providerId)
                assertEquals("model-$engineId", h.created.last().second.model)
                assertEquals("high", h.efforts[child])
                assertFalse(h.created.last().second.allowDelegation)
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                h.runs.getValue(child).complete("$engineId completed")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertEquals("$engineId completed", c.ticket(t.id).summary)
                assertEquals(listOf("file.txt"), c.ticket(t.id).filesChanged)
                assertTrue(c.accept(t.id).first)
                assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun queueRespectsSlotsAndSerializesWorktreePreparation() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val tickets = (1..4).map { c.dispatchTicket("$it", "task", "/repo") }
            assertEquals(1, h.preparing)
            assertEquals(0, h.created.size)
            gate.complete(Unit)
            assertEquals(1, h.maxPreparing)
            assertEquals(2, h.created.size)
            assertEquals(2, c.tickets.value.count { it.stage == TicketStage.QUEUED })
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 3)
            assertEquals(3, h.created.size)
            h.runs.values.first().complete("done")
            assertEquals(4, h.created.size)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(tickets.first().id).stage)
        }
    }

    @Test fun approvalsCancelAndRetryKeepTheSameChildAndIsolation() = runBlocking {
        scenario { h, c ->
            for (engineId in listOf("codex", "claude", "antigravity")) {
                val t = c.dispatchTicket("test", "task", "/repo", engineOverride = EngineKind.of(engineId))
                val child = c.ticket(t.id).childConversation!!
                h.requests.value = listOf(PendingRequest.CommandApproval(child.engine, "approval", child, "test", "/repo", null))
                assertEquals(TicketStage.AWAITING_ANSWER, c.ticket(t.id).stage)
                h.requests.value = emptyList()
                assertEquals(TicketStage.WORKING, c.ticket(t.id).stage)
                assertTrue(c.cancelTicket(t.id).first)
                assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
                val creates = h.created.size
                c.retryTicket(t.id, "retry instruction")
                assertEquals(creates, h.created.size)
                assertEquals(child, c.ticket(t.id).childConversation)
                h.runs.getValue(child).complete("retry complete")
                assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
                assertTrue(c.discardTicket(t.id).first)
                assertEquals(TicketStage.DISCARDED, c.ticket(t.id).stage)
            }
        }
    }

    @Test fun nonIsolatedTicketsReadWorkspaceDiffAndNeverRemoveTheWorkspace() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("direct", "task", "/repo", isolatedWorktree = false)
            h.runs.values.single().complete("done")
            assertTrue("workspace/diff" in h.calls)
            assertNull(c.ticket(t.id).diffWarning)
            assertTrue(c.discardTicket(t.id).first)
            assertFalse("worktree/prepare" in h.calls)
            assertFalse("worktree/discard" in h.calls)
        }
    }

    @Test fun deletionFailureIsRetryableAndDoesNotSuppressFuturePersistence() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("test", "task", "/repo")
            h.runs.values.single().complete("done")
            h.failDelete = true
            assertFalse(c.removeTicket(t.id).first)
            assertNotNull(c.ticket(t.id).error)
            assertTrue(h.saved.containsKey(t.id))
            h.failDelete = false
            assertTrue(c.removeTicket(t.id).first)
            assertTrue(c.tickets.value.isEmpty())
            assertFalse(h.saved.containsKey(t.id))
        }
    }

    @Test fun effortFailureRetainsTheCreatedChildForRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to RoleRouteConfig("codex", effort = "invalid")))
            h.failEffort = true
            val t = c.dispatchTicket("test", "task", "/repo")
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).childConversation)
            h.failEffort = false
            c.retryTicket(t.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
        }
    }

    @Test fun restoreMarksEveryUnfinishedExecutionBlocked() {
        for (stage in listOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
            val original = WorkTicket("id", "title", "task", repoCwd = "/repo", stage = stage)
            val restored = WorkTicket.fromJson(original.toJson())
            assertEquals(TicketStage.BLOCKED_FAILED, restored.stage)
            assertNotNull(restored.error)
        }
    }

    @Test fun onlyCommittedUnstartedRepairsMayReenterTheQueue() {
        val grant = RepairAuthorization("plan", 3, "file.txt", "base", "empty", "input",
            System.currentTimeMillis() + HOUR, "run")
        val saved = WorkTicket("repair-0123456789abcdef", "repair", "task", repoCwd = "/repo",
            revision = 1, ruleFile = grant.file, repair = grant)
        fun restored(t: WorkTicket) = WorkTicket.fromJson(t.toJson()).stage
        assertEquals(TicketStage.QUEUED, restored(saved))
        for (t in listOf(saved.copy(id = "legacy"), saved.copy(revision = 2), saved.copy(cancelled = true),
            saved.copy(stage = TicketStage.WORKING), saved.copy(attemptId = "already-started"),
            saved.copy(repair = null), saved.copy(wantWorktree = false), saved.copy(ruleFile = "other"),
            saved.copy(childConversation = ConversationKey(EngineKind.CODEX, "existing")))) {
            assertEquals(TicketStage.BLOCKED_FAILED, restored(t))
        }
    }

    @Test fun repairRecoveryWaitsForAdmissionAndStartsExactlyOneAttempt() = runBlocking {
        scenario { h, c ->
            val grant = RepairAuthorization("plan", 3, "file.txt", "base", "empty", "input",
                System.currentTimeMillis() + HOUR, "run")
            val t = WorkTicket("repair-0123456789abcdef", "repair", "task", repoCwd = "/repo",
                revision = 1, ruleFile = grant.file, repair = grant, ownerEnv = h.environment)
            h.saved[t.id] = t.toJson()
            c.loadPersisted()
            assertTrue(h.runs.isEmpty())
            assertFalse(c.admitRepair(t.copy(ownerEnv = "elsewhere")))
            assertTrue(c.admitRepair(t))
            assertFalse(c.admitRepair(t))
            c.loadPersisted()
            assertEquals(1, h.runs.size)
            assertEquals(1, h.calls.count { it == "worktree/prepare" })
            assertNotNull(c.ticket(t.id).attemptId)
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            h.revoked = true
            val revoked = t.copy(id = "repair-revoked")
            h.saved[revoked.id] = revoked.toJson()
            c.loadPersisted()
            assertFalse(c.admitRepair(revoked))
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(revoked.id).stage)
            assertEquals(1, h.runs.size)
        }
    }

    @Test fun emptyTurnCannotReturnThePreviousTasksAnswer() {
        val items = listOf(TimelineItem.UserMessage("u1", "old"), TimelineItem.AgentMessage("a1", "old reply"), TimelineItem.UserMessage("u2", "new"))
        assertEquals("", latestTaskReply(items))
        assertEquals("new reply", latestTaskReply(items + TimelineItem.AgentMessage("a2", "new reply")))
    }

    @Test fun defaultOfficialAndRoutingGroupProvidersSurvivePersistenceAndDispatch() = runBlocking {
        scenario { h, c ->
            for (provider in listOf(null, "", "group:fixture")) {
                val route = RoleRouteConfig.fromJson(RoleRouteConfig("codex", providerId = provider).toJson(), "codex")
                assertEquals(provider, route.providerId)
                h.settingsState.value = h.settingsState.value.copy(roleRoutes = mapOf("worker" to route))
                val t = c.dispatchTicket("routing", "task", "/repo")
                assertEquals(provider, h.created.last().second.providerId)
                assertEquals(provider, WorkTicket.fromJson(c.ticket(t.id).toJson()).providerId)
                h.runs.values.last().complete("done")
            }
        }
    }

    @Test fun cancellingDuringPreparationRetainsOwnershipAndNeverStartsAChild() = runBlocking {
        scenario { h, c ->
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            val t = c.dispatchTicket("prepare", "task", "/repo")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            assertFalse(stopped.isCompleted)
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).isolated)
            assertEquals("/managed/${t.id}", c.ticket(t.id).worktreePath)
            assertTrue(h.created.isEmpty())
            assertTrue(c.discardTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
        }
    }

    @Test fun cancellingWhileReadingDiffCannotPublishSuccessfulCompletion() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("diff", "task", "/repo")
            val gate = CompletableDeferred<Unit>(); h.diffGate = gate
            h.runs.values.single().complete("done")
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(t.id) }
            gate.complete(Unit)
            assertTrue(stopped.await().first)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
        }
    }

    @Test fun runtimeResetBlocksRunningAndQueuedTicketsUntilExplicitRetry() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 1)
            val first = c.dispatchTicket("running", "task", "/repo")
            val queued = c.dispatchTicket("queued", "task", "/repo")
            c.resetActiveJobs()
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
            c.loadPersisted()
            assertEquals(1, h.created.size)
            c.retryTicket(first.id)
            assertEquals(1, h.created.size)
            h.runs.values.single().complete("resumed")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(first.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(queued.id).stage)
        }
    }

    @Test fun claudeTrustIsCheckedAgainAfterWorktreePreparation() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(trustedProjects = emptySet())
            val untrusted = c.dispatchTicket("untrusted", "task", "/repo", engineOverride = EngineKind.CLAUDE)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertFalse("worktree/prepare" in h.calls)
            h.trust("/repo")
            val gate = CompletableDeferred<Unit>(); h.preparation = gate
            c.retryTicket(untrusted.id)
            h.untrust("/repo")
            gate.complete(Unit)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(untrusted.id).stage)
            assertTrue(c.ticket(untrusted.id).isolated)
            assertTrue(h.created.isEmpty())
        }
    }

    @Test fun diffFailureAndMergeConflictKeepReviewRecoverableAndCleanupCanRetry() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("review", "task", "/repo")
            h.failDiff = true
            h.runs.values.single().complete("done")
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            assertNotNull(c.ticket(t.id).diffWarning)
            h.failDiff = false
            assertNull(c.refreshTicketDiff(t.id)?.diffWarning)
            h.mergeOk = false
            assertFalse(c.accept(t.id).first)
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(t.id).stage)
            h.mergeOk = true; h.cleanupPending = true
            assertTrue(c.accept(t.id).first)
            assertEquals(TicketStage.MERGED, c.ticket(t.id).stage)
            assertTrue(c.ticket(t.id).cleanupPending)
            assertTrue(c.removeTicket(t.id).first)
            assertTrue("worktree/discard" in h.calls)
            assertTrue(c.tickets.value.isEmpty())
        }
    }

    @Test fun orchestrationPlanAndReviewVerdictParsersHandleJsonAndFallbacks() {
        val fenced = """
            分析完成，建议如下：
            ```json
            {
              "summary": "拆分为后端与测试两个任务",
              "tasks": [
                {"title": "实现接口", "task": "新增登录接口并校参", "role": "worker", "dependsOn": null},
                {"title": "补齐单测", "task": "验证登录与失败分支", "role": "worker", "dependsOn": 0}
              ]
            }
            ```
        """.trimIndent()
        val (summary, tasks) = parseOrchestrationPlan(fenced, "登录功能")
        assertEquals("拆分为后端与测试两个任务", summary)
        assertEquals(2, tasks.size)
        assertNull(tasks[0].dependsOnIndex)
        assertEquals(0, tasks[1].dependsOnIndex)

        val bullets = """
            1. **数据层改造**：补充持久化字段与校验
            2. **界面联调**：接入新接口并展示状态
        """.trimIndent()
        val (_, bulletTasks) = parseOrchestrationPlan(bullets, "改造")
        assertEquals(2, bulletTasks.size)
        assertEquals("数据层改造", bulletTasks[0].title)

        val (vApprove, sApprove) = parseReviewVerdict("VERDICT: APPROVE\n- 逻辑清晰\n- 边界已覆盖")
        assertEquals(WorkTicket.REVIEW_APPROVED, vApprove)
        assertTrue(sApprove.contains("逻辑清晰"))

        val (vChanges, sChanges) = parseReviewVerdict("VERDICT: CHANGES_REQUESTED\n- 缺少空指针保护")
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, vChanges)
        assertTrue(sChanges.contains("空指针保护"))
    }

    @Test fun orchestratorPlanDependencyOrderAndAutoReviewReviseLoopWorkEndToEnd() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(
                maxParallelWorkers = 3,
                roleRoutes = mapOf(
                    RoleRouteConfig.ROLE_ORCHESTRATOR to RoleRouteConfig("codex", effort = "xhigh"),
                    RoleRouteConfig.ROLE_WORKER to RoleRouteConfig("claude", effort = "high"),
                    RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("antigravity", effort = "medium"),
                ),
            )
            c.planGoal("完成登录与单测", "/repo")
            assertTrue(c.planning.value.running)
            val plannerConv = h.created.last().first
            assertEquals("codex", plannerConv.engine.id)
            assertEquals("xhigh", h.efforts[plannerConv])
            h.runs.getValue(plannerConv).complete(
                """{"summary":"两步完成","tasks":[{"title":"实现","task":"写实现","role":"worker","dependsOn":null},{"title":"测试","task":"写单测","role":"worker","dependsOn":0}]}""",
            )
            val plan = c.planning.value.plan
            assertNotNull(plan)
            assertEquals(2, plan!!.tasks.size)

            val created = c.dispatchPlannedBatch("/repo", plan.tasks, isolatedWorktree = true, autoReview = true)
            assertEquals(2, created.size)
            val firstId = created[0].id
            val secondId = created[1].id
            assertEquals(TicketStage.WORKING, c.ticket(firstId).stage)
            // 第二个工单依赖第一个工单，必须等待第一个工单完成后才启动
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)
            assertEquals(firstId, c.ticket(secondId).dependsOnTicketId)

            val firstWorker = c.ticket(firstId).childConversation!!
            assertEquals("claude", firstWorker.engine.id)
            assertEquals("high", h.efforts[firstWorker])
            h.runs.getValue(firstWorker).complete("实现完毕")

            // 第一个工单进入待验收，自动触发 antigravity 只读审查；
            // 因第二个工单为隔离模式且依赖第一个工单，必须保持 QUEUED 直到第一个工单真正 MERGED 到主分支！
            assertEquals(TicketStage.AWAITING_REVIEW, c.ticket(firstId).stage)
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)
            assertEquals(WorkTicket.REVIEW_RUNNING, c.ticket(firstId).reviewStatus)
            val reviewerEntry = h.created.last()
            val reviewerConv = c.ticket(firstId).reviewerConversation!!
            assertEquals("antigravity", reviewerConv.engine.id)
            assertEquals("medium", h.efforts[reviewerConv])
            assertEquals("plan", reviewerEntry.second.permissionMode)

            // 审查员要求返工
            h.runs.getValue(reviewerConv).complete("VERDICT: CHANGES_REQUESTED\n- 补充超时处理")
            assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, c.ticket(firstId).reviewStatus)
            assertTrue(c.ticket(firstId).reviewSummary!!.contains("补充超时处理"))

            // 持久化往返校验（含 reviewerRouteKey）
            val restored = WorkTicket.fromJson(c.ticket(firstId).toJson())
            assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, restored.reviewStatus)
            assertEquals(reviewerConv, restored.reviewerConversation)
            assertTrue(restored.autoReview)

            // 未合并前置工单仍有排队中的下游依赖，拒绝直接删除
            val (removeBlockedOk, _) = c.removeTicket(firstId)
            assertFalse(removeBlockedOk)

            // 按审查意见在原工作区原会话发起返工
            val createsBeforeRevise = h.created.size
            val (revOk, _) = c.reviseTicket(firstId, "补充超时处理")
            assertTrue(revOk)
            assertEquals(TicketStage.WORKING, c.ticket(firstId).stage)
            assertNull(c.ticket(firstId).reviewStatus)
            assertTrue(c.ticket(firstId).pendingFollowUp?.contains("补充超时处理") == true)
            assertEquals(createsBeforeRevise, h.created.size)
            assertEquals(firstWorker, c.ticket(firstId).childConversation)

            // 返工完成后再次自动审查并通过，随后合并才释放第二个隔离工单开始执行
            h.runs.getValue(firstWorker).complete("已补充超时处理")
            assertNull(c.ticket(firstId).pendingFollowUp)
            assertEquals(WorkTicket.REVIEW_RUNNING, c.ticket(firstId).reviewStatus)
            h.runs.getValue(reviewerConv).complete("VERDICT: APPROVE\n- 已修复")
            assertEquals(WorkTicket.REVIEW_APPROVED, c.ticket(firstId).reviewStatus)
            assertEquals(TicketStage.QUEUED, c.ticket(secondId).stage)

            assertTrue(c.accept(firstId, squash = false).first)
            assertEquals(TicketStage.MERGED, c.ticket(firstId).stage)
            assertEquals(TicketStage.WORKING, c.ticket(secondId).stage)
            val (cleared, failed) = c.clearFinishedTickets()
            assertEquals(1, cleared)
            assertEquals(0, failed)
            assertFalse(c.tickets.value.any { it.id == firstId })
            h.runs.getValue(c.ticket(secondId).childConversation!!).complete("checks")
            assertTrue(c.ticket(secondId).dependsOnTicketIds.isEmpty())
            assertTrue(WorkTicket.fromJson(h.saved.getValue(secondId)).dependsOnTicketIds.isEmpty())
        }
    }

    @Test fun reviewFixesGuardPlanCwdDisabledDepsVerdictsAndReviewerSwitch() = runBlocking {
        // P1-14: DISAPPROVED / NOT APPROVED 绝不能误判为 REVIEW_APPROVED
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("""{"verdict":"DISAPPROVED","summary":"需修改"}""").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("VERDICT: NOT APPROVED\n存在严重缺陷").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("NOT APPROVED: 缺少校验").first)
        assertEquals(WorkTicket.REVIEW_CHANGES_REQUESTED, parseReviewVerdict("DISAPPROVED\n需要返工").first)
        assertEquals(WorkTicket.REVIEW_APPROVED, parseReviewVerdict("""{"verdict":"APPROVE","summary":"OK"}""").first)

        // P1-13: pendingFollowUp 持久化往返
        val ticketWithFollowUp = WorkTicket(id = "t1", title = "T", task = "orig", repoCwd = "/repo", pendingFollowUp = "修复边界")
        assertEquals("修复边界", WorkTicket.fromJson(ticketWithFollowUp.toJson()).pendingFollowUp)

        scenario { h, c ->
            // P1-10: probe 超时返回 unknown 不应误标 isolationDefinitelyUnsupported
            h.probeResponse = jsonOf("status" to "unknown", "isRepo" to false, "canIsolate" to false, "reason" to "探测超时")
            val unknownProbe = c.probeWorkspace("/repo")
            assertEquals(WorkspaceGitProbe.STATUS_UNKNOWN, unknownProbe.probeStatus)
            assertFalse(unknownProbe.isolationDefinitelyUnsupported)

            // P0-2 & P1-12: 规划器使用只读沙箱，跨目录派发方案必须被拒绝
            h.settingsState.value = h.settingsState.value.copy(
                roleRoutes = mapOf(
                    RoleRouteConfig.ROLE_ORCHESTRATOR to RoleRouteConfig("codex"),
                    RoleRouteConfig.ROLE_WORKER to RoleRouteConfig("codex"),
                    RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("codex"),
                ),
            )
            c.planGoal("测试只读规划", "/repo")
            val plannerEntry = h.created.last()
            assertEquals("read-only", plannerEntry.second.sandboxMode)
            assertEquals("plan", plannerEntry.second.collaborationMode)
            h.runs.getValue(plannerEntry.first).complete(
                """{"summary":"两步","tasks":[{"title":"前置","task":"A","role":"worker","dependsOn":null},{"title":"后置","task":"B","role":"worker","dependsOn":0}]}""",
            )
            val plan = c.planning.value.plan!!
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchPlannedBatch("/other-repo", plan.tasks)
            }
            // P1-9: 禁用前置任务时禁止静默丢弃下游依赖
            val disabledFirst = listOf(plan.tasks[0].copy(enabled = false), plan.tasks[1])
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchPlannedBatch("/repo", disabledFirst)
            }

            // P1-11: 切换审查员引擎后必须重建新引擎会话，不能复用旧引擎会话
            val t = c.dispatchTicket("rev-switch", "do work", "/repo", isolatedWorktree = false)
            h.runs.getValue(c.ticket(t.id).childConversation!!).complete("done")
            val reviewJob1 = c.launchReviewJob(t.id)!!
            val firstReviewer = c.ticket(t.id).reviewerConversation!!
            assertEquals("codex", firstReviewer.engine.id)
            assertEquals("read-only", h.created.last().second.sandboxMode)
            h.runs.getValue(firstReviewer).complete("VERDICT: COMMENT\n初审完成")
            reviewJob1.join()

            h.settingsState.value = h.settingsState.value.copy(
                roleRoutes = h.settingsState.value.roleRoutes + (RoleRouteConfig.ROLE_REVIEWER to RoleRouteConfig("antigravity")),
            )
            val reviewJob2 = c.launchReviewJob(t.id)!!
            val secondReviewer = c.ticket(t.id).reviewerConversation!!
            assertEquals("antigravity", secondReviewer.engine.id)
            assertNotEquals(firstReviewer, secondReviewer)
            assertEquals("plan", h.created.last().second.permissionMode)
            h.runs.getValue(secondReviewer).complete("VERDICT: APPROVE\n复审通过")
            reviewJob2.join()
            assertEquals(WorkTicket.REVIEW_APPROVED, c.ticket(t.id).reviewStatus)
        }
    }

    @Test fun claudeCloneRespectsTrustAndWorkspaceProbeReportsState() = runBlocking {
        scenario { h, c ->
            h.probeResponse = jsonOf(
                "isRepo" to false,
                "hasHead" to false,
                "canIsolate" to false,
                "dirty" to false,
                "dirtyCount" to 0,
                "branch" to "",
                "repoRoot" to "",
                "reason" to "非 Git 仓库，将直接在当前目录执行",
            )
            val probe = c.probeWorkspace("/tmp/plain")
            assertFalse(probe.isRepo)
            assertFalse(probe.canIsolate)
            assertTrue(probe.reason.contains("非 Git"))

            AgentCatalog.setClonedProfiles(listOf(AgentProfile(id = "cl_dev01", baseEngineId = "claude", name = "Claude Dev")))
            try {
                h.settingsState.value = h.settingsState.value.copy(trustedProjects = emptySet())
                val claudeClone = EngineKind.of("cl_dev01")
                assertTrue(claudeClone.isClaudeFamily)
                val blocked = c.dispatchTicket("clone-trust", "task", "/repo", engineOverride = claudeClone)
                assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(blocked.id).stage)
                assertFalse("worktree/prepare" in h.calls)
            } finally {
                AgentCatalog.setClonedProfiles(emptyList())
            }
        }
    }

    @Test fun agyGrantRulesParserExtractsBucketsAndGrantsV2WithoutNullLeaks() {
        val raw = JSONObject(
            """
            {
              "permissions": {
                "allow": ["Bash(git status)", "null", ""],
                "read": ["/home/agent/workspace/**"]
              },
              "grantsV2": [
                {"tool": "run_command", "pattern": "npm test"},
                "mcp:filesystem:read"
              ],
              "grantFingerprints": [
                "fp_001",
                "fp_002"
              ]
            }
            """.trimIndent(),
        )
        val rules = parseAgyGrantRules(raw)
        assertEquals(4, rules.size)
        assertEquals("allow", rules[0].bucket)
        assertEquals("Bash(git status)", rules[0].rule)
        assertEquals("run_command", rules[2].label)
        assertEquals("npm test", rules[2].detail)
        assertEquals("fp_001", rules[2].fingerprint)
        assertEquals(0, rules[2].grantV2Index)
        assertEquals("fp_002", rules[3].fingerprint)
        assertEquals(1, rules[3].grantV2Index)
    }

    @Test fun changesInvalidateVerificationAndModelApprovalCannotDeliver() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("proof", "task", "/repo")
            h.runs.values.single().complete("all tests passed")
            assertFalse(c.mergeTicket(t.id).first)
            h.testCount = 0
            assertFalse(c.verifyTicket(t.id, h.preview, testFile = "bounds.cjs").first)
            assertNull(c.ticket(t.id).verification?.verificationId)
            h.testCount = 2
            assertTrue(c.verifyTicket(t.id, h.preview, testFile = "bounds.cjs").first)
            val report = c.ticket(t.id).verification!!
            assertEquals(report, WorkTicket.fromJson(c.ticket(t.id).toJson()).verification)
            assertFalse(c.mergeTicket(t.id, false, report.verificationId).first)
            h.preview = "version-b"
            c.refreshTicketDiff(t.id)
            assertEquals(2, c.ticket(t.id).verification!!.tests)
            assertNull(c.ticket(t.id).verification!!.verificationId)
            assertFalse(c.mergeTicket(t.id, true, report.verificationId).first)
            assertFalse(c.verifyTicket(t.id, "version-a").first)
            assertFalse("worktree/merge" in h.calls)
            assertTrue(c.verifyTicket(t.id, h.preview).first)
            assertTrue(c.reviseTicket(t.id, "update").first)
            assertNull(c.ticket(t.id).verification!!.verificationId)
        }
    }

    @Test fun savedIntentRecoversLostMergeResponseWithoutSecondDelivery() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("receipt", "task", "/repo")
            h.runs.values.single().complete("finished")
            h.failIntent = true
            assertFalse(c.accept(t.id).first)
            assertFalse("worktree/merge" in h.calls)
            h.failIntent = false
            h.loseResponse = true
            h.unknown = true
            assertFalse(c.accept(t.id).first)
            assertTrue(c.ticket(t.id).deliveryPending)
            assertFalse(c.discardTicket(t.id).first)
            assertFalse(c.reviseTicket(t.id, "change").first)
            assertFalse(c.removeTicket(t.id).first)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val restored = SuperAgentCoordinator(h, scope)
                h.unknown = false
                restored.loadPersisted()
                assertEquals(TicketStage.MERGED, restored.ticket(t.id).stage)
                assertEquals("commit", restored.ticket(t.id).deliveredCommit)
                assertEquals(1, h.calls.count { it == "worktree/merge" })
            } finally { scope.cancel() }
        }
    }

    @Test fun plannerValidatesAllEdgesAndWaitsForEveryParent() = runBlocking {
        scenario { h, c ->
            val (_, plan) = parseOrchestrationPlan(
                """{"tasks":[{"task":"join","dependsOn":[1,2]},{"task":"A"},{"task":"B"}]}""", "goal")
            assertThrows(IllegalArgumentException::class.java) {
                parseOrchestrationPlan("""{"tasks":[{"task":"A","dependsOn":[1]},{"task":"B","dependsOn":[0]}]}""", "goal")
            }
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchPlannedBatch("/repo", plan.mapIndexed { i, task -> task.copy(enabled = i != 2) })
            }
            assertTrue(h.created.isEmpty())
            val (join, a, b) = c.dispatchPlannedBatch("/repo", plan)
            assertEquals(listOf(a.id, b.id), WorkTicket.fromJson(c.ticket(join.id).toJson()).dependsOnTicketIds)
            h.runs.values.toList().forEach { it.complete("done") }
            assertTrue(c.accept(a.id).first)
            assertEquals(TicketStage.QUEUED, c.ticket(join.id).stage)
            assertTrue(c.removeTicket(a.id).first)
            assertEquals(listOf(b.id), c.ticket(join.id).dependsOnTicketIds)
            assertTrue(c.accept(b.id).first)
            assertEquals(TicketStage.WORKING, c.ticket(join.id).stage)
        }
    }

    @Test fun missingAgentsAndSharedDirectoriesNeverStartExtraWriters() = runBlocking {
        scenario { h, c ->
            h.installed = false
            c.planGoal("task", "/repo")
            assertNotNull(c.planning.value.error)
            val blocked = c.dispatchTicket("missing", "task", "/repo")
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(blocked.id).stage)
            assertTrue(h.created.isEmpty())
            assertFalse("worktree/prepare" in h.calls)
            h.installed = true
            c.dispatchTicket("first", "task", "/repo", isolatedWorktree = false)
            val next = c.dispatchTicket("nested", "task", "/repo/sub", isolatedWorktree = false)
            assertEquals(TicketStage.QUEUED, c.ticket(next.id).stage)
            h.runs.values.single().complete("ok")
            assertEquals(TicketStage.WORKING, c.ticket(next.id).stage)
        }
    }

    @Test fun singleSlotIncludesReviewAndThenReleasesTheQueue() = runBlocking {
        scenario { h, c ->
            h.settingsState.value = h.settingsState.value.copy(maxParallelWorkers = 1)
            val first = c.dispatchTicket("first", "task", "/repo", autoReview = true)
            val next = c.dispatchTicket("next", "task", "/repo")
            h.runs.values.single().complete("ok")
            assertEquals(WorkTicket.REVIEW_RUNNING, c.ticket(first.id).reviewStatus)
            assertEquals(TicketStage.QUEUED, c.ticket(next.id).stage)
            h.runs.values.last().complete("APPROVE")
            assertEquals(TicketStage.WORKING, c.ticket(next.id).stage)
        }
    }

    @Test fun unsavedExecutionMustNotCreateWorktreeOrStartModel() = runBlocking {
        scenario { h, c ->
            h.failWorking = true
            val ticket = c.dispatchTicket("disk", "test", "/repo")
            assertFalse("worktree/prepare" in h.calls)
            assertTrue(h.created.isEmpty())
            assertTrue(h.runs.isEmpty())
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(ticket.id).stage)
        }
    }

    @Test fun cancelledParentStopsQueuedDescendants() = runBlocking {
        scenario { h, c ->
            val a = c.dispatchTicket("one", "one", "/repo")
            val b = c.dispatchTicket("two", "two", "/repo", dependsOnTicketId = a.id)
            val d = c.dispatchTicket("three", "three", "/repo", dependsOnTicketId = b.id)
            c.cancelTicket(a.id)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(b.id).stage)
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(d.id).stage)
            assertEquals(1, h.created.size)
        }
    }

    @Test fun lostReceiptWriteKeepsDeliveryPendingUntilInspected() = runBlocking {
        scenario { h, c ->
            val a = c.dispatchTicket("one", "one", "/repo")
            val b = c.dispatchTicket("after", "two", "/repo", dependsOnTicketId = a.id)
            h.runs.values.single().complete("ok")
            h.failReceipt = true
            assertFalse(c.accept(a.id).first)
            assertTrue(c.ticket(a.id).deliveryPending)
            assertEquals(TicketStage.QUEUED, c.ticket(b.id).stage)
            h.failReceipt = false
            assertTrue(c.inspectTicket(a.id).first)
            assertEquals(TicketStage.WORKING, c.ticket(b.id).stage)
            assertEquals(1, h.calls.count { it == "worktree/merge" })
        }
    }

    @Test fun environmentReplacementNeverImportsRunningWorkFromOldCallbacks() = runBlocking {
        scenario { h, c ->
            val pending = CompletableDeferred<Unit>()
            h.preparation = pending
            val first = c.dispatchTicket("first", "one", "/repo")
            h.environment = "replacement"
            h.saved.clear()
            c.loadPersisted()
            pending.complete(Unit)
            assertTrue(c.tickets.value.none { it.id == first.id })
            assertTrue(h.saved.isEmpty())
            assertTrue(h.runs.isEmpty())
        }
    }

    @Test fun skippedParentPropagatesAcrossAllDescendants() = runBlocking {
        scenario { h, c ->
            val a = c.dispatchTicket("parent", "task", "/repo")
            val b = c.dispatchTicket("failure", "handle failure", "/repo", dependsOnTicketId = a.id, dependencyGate = DependencyGate.FAILURE)
            val child = c.dispatchTicket("after", "task", "/repo", dependsOnTicketId = b.id)
            h.runs.values.single().complete("ok")
            assertTrue(c.ticket(b.id).cancelled)
            assertTrue(c.ticket(child.id).cancelled)
            assertEquals(1, h.created.size)
        }
    }

    @Test fun removingManuallyAcceptedParentCannotBypassRequiredTests() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("parent", "p", "/repo")
            val child = c.dispatchTicket("verified only", "c", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.VERIFIED)
            h.runs.values.single().complete("candidate")
            assertTrue(c.accept(parent.id).first)
            assertEquals(TicketStage.QUEUED, c.ticket(child.id).stage)
            assertFalse(c.removeTicket(parent.id).first)
            assertEquals(listOf(parent.id), c.ticket(child.id).dependsOnTicketIds)
            assertEquals(1, h.created.size)
        }
    }

    @Test fun parentCancellationInvalidatesAlreadyVerifiedDescendant() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("parent", "p", "/repo")
            val child = c.dispatchTicket("child", "c", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.FINISHED)
            h.runs.values.single().complete("parent")
            h.runs.values.last().complete("child")
            assertTrue(c.verifyTicket(child.id, h.preview).first)
            val proof = c.ticket(child.id).verification!!.verificationId
            assertTrue(c.cancelTicket(parent.id).first)
            assertFalse(c.mergeTicket(child.id, verificationId = proof).first)
            assertTrue(c.ticket(child.id).cancelled)
            assertNull(c.ticket(child.id).verification?.verificationId)
            assertFalse("worktree/merge" in h.calls)
        }
    }

    @Test fun lateVerificationCannotUndoAncestorCancellation() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("parent", "p", "/repo")
            val child = c.dispatchTicket("child", "c", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.FINISHED)
            h.runs.values.single().complete("parent")
            h.runs.values.last().complete("child")
            val gate = CompletableDeferred<Unit>()
            h.verifying = gate
            val pending = async(start = CoroutineStart.UNDISPATCHED) { c.verifyTicket(child.id, h.preview) }
            assertTrue(c.cancelTicket(parent.id).first)
            gate.complete(Unit)
            assertFalse(pending.await().first)
            assertTrue(c.ticket(child.id).cancelled)
            assertNull(c.ticket(child.id).verification?.verificationId)
        }
    }

    @Test fun failureBranchWaitsForCommitThenRunsWithoutAnotherSignal() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("p", "p", "/repo")
            val child = c.dispatchTicket("c", "c", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.FAILURE)
            val saved = CompletableDeferred<Unit>()
            h.failedSave = saved
            h.runs.values.single().completeExceptionally(IllegalStateException("failed"))
            assertEquals(TicketStage.QUEUED, c.ticket(child.id).stage)
            saved.complete(Unit)
            yield()
            assertEquals(TicketStage.WORKING, c.ticket(child.id).stage)
            assertEquals(2, h.created.size)
        }
    }

    @Test fun skippedConditionStopsArbitrarilyDeepBranches() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("p", "p", "/repo")
            var t = c.dispatchTicket("failure", "f", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.FAILURE)
            repeat(6) { t = c.dispatchTicket("c", "c", "/repo", dependsOnTicketId = t.id) }
            h.runs.values.single().complete("success")
            assertTrue(c.ticket(t.id).cancelled)
            assertEquals(1, h.created.size)
        }
    }

    @Test fun conditionalRootIsNotAnUnconditionalWorker() {
        assertThrows(InvalidPlan::class.java) {
            parseOrchestrationPlan("""{"tasks":[{"title":"oops","task":"should not run","dependencyGate":"FAILURE"}]}""","goal")
        }
    }

    @Test fun cancellingWhileSavingTheIntentStopsDeliveryBeforeTheRpc() = runBlocking {
        scenario { h, c ->
            val parent = c.dispatchTicket("parent", "p", "/repo")
            val child = c.dispatchTicket("child", "c", "/repo", dependsOnTicketId = parent.id,
                dependencyGate = DependencyGate.FINISHED)
            h.runs.values.single().complete("parent")
            h.runs.values.last().complete("child")
            assertTrue(c.verifyTicket(child.id, h.preview).first)
            val proof = c.ticket(child.id).verification!!.verificationId
            val gate = CompletableDeferred<Unit>()
            h.savingIntent = gate
            val merge = async(start = CoroutineStart.UNDISPATCHED) { c.mergeTicket(child.id, verificationId = proof) }
            val cancel = async(start = CoroutineStart.UNDISPATCHED) { c.cancelTicket(parent.id) }
            gate.complete(Unit)
            assertFalse(merge.await().first)
            assertTrue(cancel.await().first)
            assertFalse("worktree/merge" in h.calls)
            assertTrue(c.ticket(child.id).cancelled)
            assertFalse(c.ticket(child.id).deliveryPending)
        }
    }

    @Test fun directSubmissionRejectsEmptyOrBlankDependencies() = runBlocking {
        scenario { h, c ->
            for (gate in DependencyGate.entries.filterNot { it == DependencyGate.DEFAULT }) {
                assertThrows(IllegalArgumentException::class.java) {
                    c.dispatchTicket("oops", "c", "/repo", dependencyGate = gate)
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                c.dispatchTicket("oops", "c", "/repo", dependsOnTicketIds = listOf(" "))
            }
            assertTrue(h.created.isEmpty())
        }
    }

    @Test fun deletingAnActiveParentCannotLeaveAReviewOrphaned() = runBlocking {
        scenario { h, c ->
            val p = c.dispatchTicket("parent", "p", "/repo")
            val t = c.dispatchTicket("child", "c", "/repo", dependsOnTicketId = p.id,
                dependencyGate = DependencyGate.FINISHED)
            h.runs.values.single().complete("ok")
            h.runs.values.last().complete("ok")
            assertFalse(c.removeTicket(p.id).first)
            assertTrue(c.cancelTicket(p.id).first)
            assertFalse(c.verifyTicket(t.id, h.preview).first)
        }
    }

    @Test fun maintenanceVerificationCannotAuthorizeAnotherHead() = runBlocking {
        scenario { h, c ->
            val grant = RepairAuthorization("g", 1, "file.txt", "base", "empty", "original",
                System.currentTimeMillis() + HOUR, "run")
            val t = c.dispatchTicket("fix", "task", "/repo", repair = grant)
            h.runs.values.single().complete("done")
            assertFalse(c.verifyTicket(t.id, h.preview).first)
            assertNull(c.ticket(t.id).verification?.verificationId)
            assertEquals(grant.head, h.requiredHead)
            h.proofHead = grant.head
            assertTrue(c.verifyTicket(t.id, h.preview).first)
            assertTrue(c.mergeTicket(t.id, verificationId = c.ticket(t.id).verification!!.verificationId).first)
        }
    }

    @Test fun regressionRepairRejectsAWeakerOrSubstitutedCheck() = runBlocking {
        scenario { h, c ->
            val suite = RegressionSpec("quota.cjs", "b".repeat(40), 3, "c".repeat(64))
            val grant = RepairAuthorization("g", 1, "file.txt", "base", "regression", "original",
                System.currentTimeMillis() + HOUR, "run", suite, listOf(1))
            val t = c.dispatchTicket("fix", "task", "/repo", repair = grant)
            h.runs.values.single().complete("done")
            h.proofHead = grant.head
            assertFalse(c.verifyTicket(t.id, h.preview).first)
            assertEquals(suite, h.receivedSuite)
            h.reportedSuite = suite.copy(cases = "e".repeat(64))
            assertFalse(c.verifyTicket(t.id, h.preview).first)
            assertNull(c.ticket(t.id).verification?.verificationId)
            h.reportedSuite = suite
            assertTrue(c.verifyTicket(t.id, h.preview).first)
            val report = checkNotNull(c.ticket(t.id).verification)
            assertEquals(suite, report.regression)
            assertEquals(3, report.passed)
            assertTrue(c.mergeTicket(t.id, verificationId = report.verificationId).first)
        }
    }

    @Test fun removingAnOldWorktreeCannotDeleteItsNamesakeAfterEnvironmentChange() = runBlocking {
        scenario { h, c ->
            val t = c.dispatchTicket("old", "task", "/repo")
            h.runs.values.single().complete("done")
            val gate = CompletableDeferred<Unit>()
            h.discarding = gate
            val removal = async(start = CoroutineStart.UNDISPATCHED) { c.removeTicket(t.id) }
            h.environment = "replacement"
            h.saved[t.id] = t.copy(title = "replacement", revision = 1, stage = TicketStage.MERGED).toJson()
            c.loadPersisted()
            gate.complete(Unit)
            assertFalse(removal.await().first)
            assertEquals("replacement", c.ticket(t.id).title)
            assertEquals("replacement", h.saved.getValue(t.id).getString("title"))
            assertFalse("tickets/delete" in h.calls)
        }
    }

    @Test fun restoredConditionalRootCannotStartOnRetry() = runBlocking {
        scenario { h, c ->
            val t = WorkTicket("stale", "conditional", "task", repoCwd = "/repo", stage = TicketStage.BLOCKED_FAILED,
                dependencyGate = DependencyGate.FAILURE, revision = 2)
            h.saved[t.id] = t.toJson()
            c.loadPersisted()
            c.retryTicket(t.id)
            assertTrue(h.created.isEmpty())
            assertEquals(TicketStage.BLOCKED_FAILED, c.ticket(t.id).stage)
        }
    }
}
