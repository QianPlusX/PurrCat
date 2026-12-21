package com.galiais.agent.acceptance

import android.app.job.JobScheduler
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import kotlinx.coroutines.*
import org.junit.Rule
import org.junit.Test

/** Real Android UI, coordinator, hub, Node and Git. No provider, login or Agent required. */
class SuperAgentDeliveryTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun pinnedTestsDetectBrokenConfigurationAndRefuseReplacement() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRuntime") == "true")
        val runtime = app.runtime
        val files = WorkspaceFiles(runtime, app.envSsh)
        val root = "$DEFAULT_WORKSPACE/checks-" + System.nanoTime()
        val manager = app.conversations.maintenance
        val draft = MaintenancePlan(target = root, file = "config.json", charging = false,
            regression = RegressionSpec("contract.test.cjs"))
        fun state() = manager.plans.value.firstOrNull { it.plan.id == draft.id }
        suspend fun git(vararg args: String): String {
            val result = files.exec(listOf("git", *args), root)
            check(result.exitCode == 0) { result.stderr }
            return result.stdout.trim()
        }
        IsolatedTestDisplay().use {
            withTimeout(180_000) {
                while (!runtime.snapshot.value.bound) delay(100)
                withContext(Dispatchers.Main) {
                    runtime.switchMode(RUNTIME_MODE_PROOT)
                    if (runtime.snapshot.value.idle) runtime.start()
                }
                while (!runtime.snapshot.value.ready || !app.conversations.initialSyncDone.value) {
                    check(runtime.snapshot.value.state != "error") { runtime.snapshot.value.message }
                    delay(150)
                }
            }
            files.createDirectory(root)
            try {
                git("init", "-b", "main")
                git("config", "user.name", "Acceptance")
                git("config", "user.email", "acceptance@example.invalid")
                val checker = checkNotNull(draft.regression).file
                files.write("$root/config.json", """{"quota":{"floor":5,"limit":2},"workers":8}""")
                files.write("$root/$checker", """
                    const test=require('node:test'), assert=require('node:assert/strict'), cfg=require('./config.json');
                    test('floor',()=>assert.ok(cfg.quota.limit>=cfg.quota.floor));
                    test('capacity',()=>assert.ok(cfg.quota.limit<=cfg.workers));
                    test('isolation',()=>assert.equal(require('fs').existsSync('unrelated'),false));
                """.trimIndent())
                files.write("$root/unrelated", "not part of this check")
                git("add", ".")
                git("commit", "-m", "broken fixture")
                val pinned = withContext(Dispatchers.Main) {
                    check(runCatching { manager.preview(draft) }.isFailure)
                    app.settings.trust(root)
                    check(runCatching { manager.enable(draft) }.isFailure)
                    manager.preview(draft)
                }
                check(pinned.regression?.blob == git("rev-parse", "HEAD:$checker"))
                files.write("$root/$checker", "throw Error('dirty checkout')")
                withContext(Dispatchers.Main) {
                    val red = manager.trial(pinned)
                    check(red.repairable && red.regression?.tests == 3 && state() == null) { red.message }
                    manager.enable(pinned)
                }
                withTimeout(30_000) {
                    while (state()?.lastAt == 0L || draft.id in manager.running.value) {
                        check(state()?.missedSince == 0L) { state()?.status.orEmpty() }
                        delay(100)
                    }
                }
                check(state()?.failures == 1 && state()?.repairTicket.isNullOrEmpty())
                git("restore", checker)
                files.write("$root/config.json", """{"quota":{"floor":5,"limit":5},"workers":8}""")
                git("add", "config.json")
                git("commit", "-m", "fix fixture")
                withContext(Dispatchers.Main) { manager.runNow(draft.id) }
                withTimeout(30_000) { while (state()?.lastPassed == 0L || draft.id in manager.running.value) delay(100) }
                check(state()?.lastHead == git("rev-parse", "HEAD"))
                files.write("$root/$checker", "require('node:test')('substitute',()=>{})")
                git("add", checker)
                git("commit", "-m", "replace test")
                withContext(Dispatchers.Main) { manager.runNow(draft.id) }
                withTimeout(30_000) { while (state()?.enabled == true) delay(100) }
                check(state()?.status?.contains("重新授权") == true)
                check(git("status", "--porcelain").isEmpty())
            } finally {
                withContext(Dispatchers.Main) { manager.pause(draft.id); app.settings.untrust(root) }
                withTimeout(15_000) { while (state()?.enabled == true || draft.id in manager.running.value) delay(100) }
                withContext(Dispatchers.Main) { manager.erase(draft.id) }
                files.exec(listOf("rm", "-rf", "--", root), DEFAULT_WORKSPACE)
            }
        }
    }

    @Test fun linkPlanExportsOneVerifiedPatchWithoutChangingTheCheckout() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRuntime") == "true")
        val runtime = app.runtime
        val files = WorkspaceFiles(runtime, app.envSsh)
        val root = "$DEFAULT_WORKSPACE/links-" + System.nanoTime()
        val manager = app.conversations.maintenance
        val plan = MaintenancePlan(target = root, kind = CheckKind.LINKS, file = "docs", charging = false)
        fun state() = manager.plans.value.firstOrNull { it.plan.id == plan.id }
        suspend fun git(vararg args: String): String {
            val result = files.exec(listOf("git", *args), root)
            check(result.exitCode == 0) { result.stderr }
            return result.stdout.trim()
        }
        IsolatedTestDisplay().use { display ->
            withTimeout(180_000) {
                while (!runtime.snapshot.value.bound) delay(100)
                withContext(Dispatchers.Main) {
                    runtime.switchMode(RUNTIME_MODE_PROOT)
                    if (runtime.snapshot.value.idle) runtime.start()
                }
                while (!runtime.snapshot.value.ready || !app.conversations.initialSyncDone.value) {
                    check(runtime.snapshot.value.state != "error") { runtime.snapshot.value.message }
                    delay(150)
                }
            }
            files.createDirectory(root)
            try {
                git("init", "-b", "main")
                git("config", "user.name", "Acceptance")
                git("config", "user.email", "acceptance@example.invalid")
                files.createDirectory("$root/docs")
                files.write("$root/docs/old.md", "# Intro\n")
                files.write("$root/docs/a.md", "[one](old.md)\n")
                files.write("$root/docs/b.md", "[two](old.md#intro)\n")
                git("add", ".")
                git("commit", "-m", "baseline")
                git("mv", "docs/old.md", "docs/guide.md")
                git("commit", "-m", "move")
                withContext(Dispatchers.Main) {
                    check(manager.trial(plan).links?.failures?.size == 2)
                    check(state() == null)
                    manager.enable(plan)
                }
                withTimeout(30_000) {
                    while ((state()?.lastAt ?: 0) == 0L || plan.id in manager.running.value) {
                        check(state()?.missedSince == 0L) { "文档巡检被延后 · " + state()?.status }
                        delay(100)
                    }
                }
                val saved = checkNotNull(state())
                check(saved.lastPassed == 0L && saved.failures == 1) { saved.status }
                val digest = withContext(Dispatchers.Main) {
                    manager.noteLink(saved, "offline-12", "docs/old.md")
                    val data = checkNotNull(manager.links(saved))
                    check(data.audit.targets == setOf("docs/old.md") && data.notices.size == 1)
                    checkNotNull(data.audit.digest)
                }
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT, dark = true, reducedMotion = true) {
                            InWindowModalHost { MaintenanceBoard(app, root, {}, {}) }
                        }
                    }
                }
                fun await(label: String) = compose.waitUntil(10_000) {
                    compose.onAllNodesWithText(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                await("链接与反馈")
                compose.onNodeWithText("链接与反馈").performSemanticsAction(SemanticsActions.OnClick)
                await("导出补丁包")
                compose.onNodeWithText("复制回复草稿").assertExists()
                val bytes = withContext(Dispatchers.Main) { manager.linkPackage(saved, digest) }
                val entries = mutableMapOf<String, String>()
                java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entries[entry.name] = String(zip.readBytes())
                    }
                }
                check(entries.getValue("drafts.txt").contains("offline-12"))
                check(entries.getValue("evidence.json").contains(digest))
                check(entries.getValue("fix.patch").contains("guide.md#intro"))
                check(git("status", "--porcelain").isEmpty())
                git("commit", "--allow-empty", "-m", "changed base")
                withContext(Dispatchers.Main) { check(runCatching { manager.linkPackage(saved, digest) }.isFailure) }
            } finally {
                inst.runOnMainSync { display.activity.setContent {}; manager.pause(plan.id) }
                withTimeout(15_000) { while (state()?.enabled == true || plan.id in manager.running.value) delay(100) }
                withContext(Dispatchers.Main) { manager.erase(plan.id) }
                files.exec(listOf("rm", "-rf", "--", root), DEFAULT_WORKSPACE)
            }
        }
    }

    @Test fun verifiedIntegrationAndStaleConfirmation() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRuntime") == "true")
        val runtime = app.runtime
        val files = WorkspaceFiles(runtime, app.envSsh)
        val id = "proof-" + System.nanoTime()
        val root = "$DEFAULT_WORKSPACE/$id"
        val downstream = "after-$id"
        val coordinator = app.superAgent
        fun ticket() = coordinator.tickets.value.single { it.id == id }
        suspend fun git(vararg args: String): String {
            val result = files.exec(listOf("git", *args), root)
            check(result.exitCode == 0) { result.stderr }
            return result.stdout.trim()
        }
        // setContent returns before the first Compose root is attached on some devices.
        fun awaitLabel(label: String, timeoutMs: Long = 30_000) {
            compose.waitUntil(timeoutMs) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        }
        fun click(label: String) {
            awaitLabel(label)
            compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
        }
        suspend fun idle() = withTimeout(60_000) {
            while (id in coordinator.busyTickets.value) delay(100)
        }
        IsolatedTestDisplay().use { display ->
            try {
                withTimeout(180_000) {
                    while (!runtime.snapshot.value.bound) delay(100)
                    withContext(Dispatchers.Main) {
                        runtime.switchMode(RUNTIME_MODE_PROOT)
                        if (runtime.snapshot.value.idle) runtime.start()
                    }
                    while (!runtime.snapshot.value.ready || !app.conversations.initialSyncDone.value) {
                        check(runtime.snapshot.value.state != "error") { runtime.snapshot.value.message }
                        delay(150)
                    }
                }
                files.createDirectory(root)
                try {
                    git("init", "-b", "main")
                    git("config", "user.name", "Acceptance")
                    git("config", "user.email", "acceptance@example.invalid")
                    files.write("$root/result", "initial")
                    files.write("$root/verify.cjs", """
                        require('node:test')('result', () =>
                          require('node:assert').equal(require('node:fs').readFileSync('result', 'utf8'), 'verified'));
                    """.trimIndent())
                    git("add", ".")
                    git("commit", "-m", "baseline")
                    val repo = app.conversations
                    val maintenance = repo.maintenance
                    val simulatedKey = ConversationKey(EngineKind.CODEX, "fixture-$id")
                    val project = repo.executionJournal.resources(root).getString("project")
                    repo.agentStore.setLimit(repo.orchestrationEnv, project, ProjectBudget(1))
                    var sent = 0
                    suspend fun send() = repo.executionJournal.execute(simulatedKey, "工单", root, guard = {}) { sent++; "ok" }
                    check(send() == "ok")
                    check(runCatching { send() }.isFailure && sent == 1)
                    val amount = repo.agentStore.spending(repo.orchestrationEnv, project)
                    check(amount.used == 1 && amount.unknown == 1)
                    repo.agentStore.setLimit(repo.orchestrationEnv, project, ProjectBudget())
                    if (InstrumentationRegistry.getArguments().getString("systemSchedule") == "true") {
                        scheduledRecovery(app, root, git("rev-parse", "HEAD"))
                    }
                    val plan = MaintenancePlan(target = root, file = "result", charging = false, onCommit = true)
                    withContext(Dispatchers.Main) {
                        val evidence = maintenance.trial(plan)
                        check(evidence.passed && evidence.head == git("rev-parse", "HEAD"))
                        check(maintenance.plans.value.none { it.plan.id == plan.id })
                        maintenance.enable(plan)
                    }
                    suspend fun awaitPlan(test: (MaintenanceState) -> Boolean) = withTimeout(30_000) {
                        while (maintenance.plans.value.none { it.plan.id == plan.id && test(it) }) delay(100)
                    }
                    try {
                        awaitPlan { it.lastPassed > 0 || it.missedSince > 0 }
                        check(app.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.any {
                            it.service.className.endsWith("MaintenanceJobService") && it.isPersisted
                        })
                        inst.runOnMainSync {
                            display.activity.setContent {
                                GaliaisTheme(ThemeConfig.DEFAULT, dark = false, reducedMotion = true) {
                                    MaintenanceBoard(app, root, {}, {})
                                }
                            }
                        }
                        click("维护报告")
                        awaitLabel("复制报告", 15_000)
                        click("关闭")
                        // Exercise native ref notifications without changing the commit graph used by the delivery assertions.
                        val first = maintenance.plans.value.first { it.plan.id == plan.id }
                        val sha = git("rev-parse", "HEAD")
                        git("branch", "event", sha)
                        git("switch", "event")
                        awaitPlan { it.triggered || !it.enabled || it.revision > first.revision }
                        git("switch", "main")
                        git("branch", "-d", "event")
                    } finally {
                        withContext(Dispatchers.Main) { maintenance.pause(plan.id) }
                        awaitPlan { !it.enabled }
                        withTimeout(10_000) { while (plan.id in maintenance.running.value) delay(50) }
                        withContext(Dispatchers.Main) { maintenance.erase(plan.id) }
                    }
                    check(maintenance.plans.value.none { it.plan.id == plan.id })
                    val params = jsonOf("repoCwd" to root, "ticketId" to id)
                    val wt = runtime.hubRequest("worktree/prepare", params)
                    val dir = wt.getString("worktreePath")
                    val record = WorkTicket(id, "验证交付", "fixture", repoCwd = root, repoRoot = wt.getString("repoRoot"),
                        worktreePath = dir, targetCwd = dir, branch = wt.getString("branch"), isolated = true,
                        baseBranch = "main", baseCommit = wt.getString("baseCommit"), stage = TicketStage.AWAITING_REVIEW,
                        revision = 1)
                    files.write("$dir/result", "verified")
                    runtime.hubRequest("tickets/save", jsonOf("ticket" to record.toJson()))
                    val dependent = WorkTicket(downstream, "等待实测", "fixture", repoCwd = root, revision = 1,
                        dependsOnTicketIds = listOf(id), dependencyGate = DependencyGate.VERIFIED,
                        stage = TicketStage.BLOCKED_FAILED)
                    repo.agentStore.saveTicket(repo.orchestrationEnv, dependent.toJson(), 0)
                    withContext(Dispatchers.Main) {
                        app.settings.trust(root)
                        coordinator.loadPersisted()
                        coordinator.refreshTicketDiff(id)
                    }
                    suspend fun verify() = withContext(Dispatchers.Main) {
                        val preview = checkNotNull(ticket().previewId) { ticket().diffWarning.orEmpty() }
                        val result = coordinator.verifyTicket(id, preview, testFile = "verify.cjs")
                        check(result.first) { result.second + " " + ticket().verification }
                        check(ticket().verification!!.passed == 1)
                    }
                    inst.runOnMainSync {
                        display.activity.setContent {
                            GaliaisTheme(ThemeConfig.DEFAULT, dark = false, reducedMotion = true) {
                                TicketDeliveryHost(app, id) {}
                            }
                        }
                    }
                    click("生成集成版本")
                    compose.waitUntil(30_000) { ticket().verification != null || ticket().error != null }
                    idle()
                    check(ticket().verification?.verificationId != null) { ticket().error ?: "未收到人工验收凭据" }
                    awaitLabel("人工验收并合并", 10_000)
                    compose.onNodeWithText("下游工单要求实测通过，人工验收后仍会等待。").assertExists()
                    compose.onNodeWithText("人工验收并合并").assertExists()
                    check(ticket().verification?.manual == true && dependent.waitsFor(ticket()))
                    compose.onNode(hasSetTextAction()).performTextReplacement("verify.cjs")
                    verify()
                    awaitLabel("确认合并", 30_000)
                    compose.onNodeWithText("所选测试通过").assertExists()
                    check(!dependent.waitsFor(ticket()))
                    files.write("$dir/result", "late edit")
                    click("确认合并")
                    compose.waitUntil(30_000) { ticket().verification?.verificationId == null }
                    idle()
                    check(ticket().stage == TicketStage.AWAITING_REVIEW)
                    check(git("show", "HEAD:result") == "initial")
                    check(files.exec(listOf("cat", "result"), dir).stdout == "late edit")
                    files.write("$dir/result", "verified")
                    withContext(Dispatchers.Main) { coordinator.refreshTicketDiff(id) }
                    click("运行所选测试")
                    click("确认合并")
                    compose.waitUntil(30_000) { ticket().stage == TicketStage.MERGED }
                    idle()
                    check(ticket().deliveredCommit == git("rev-parse", "HEAD"))
                    check(git("show", "HEAD:result") == "verified")
                    check(git("rev-list", "--count", "HEAD") == "2")
                } finally {
                    withContext(Dispatchers.Main) {
                        app.settings.untrust(root)
                        if (coordinator.tickets.value.any { it.id == downstream }) coordinator.removeTicket(downstream)
                        if (coordinator.tickets.value.any { it.id == id }) coordinator.removeTicket(id)
                    }
                    files.remove(root)
                }
            } finally {
                withContext(Dispatchers.Main) { if (runtime.snapshot.value.bound) runtime.stop() }
                withTimeoutOrNull(10_000) { while (!runtime.snapshot.value.idle && runtime.snapshot.value.bound) delay(100) }
            }
        }
        Unit
    }

    // Require an actual JobService callback. Never force a job or override battery state.
    private suspend fun scheduledRecovery(app: GaliaisApplication, root: String, head: String) {
        val repo = app.conversations
        val manager = repo.maintenance
        val plan = MaintenancePlan(target = root, file = "result", charging = true)
        check(deviceBlock(app, plan) == null) { "需要充电且满足巡检条件" }
        val scheduler = app.getSystemService(JobScheduler::class.java)
        fun state() = manager.plans.value.singleOrNull { it.plan.id == plan.id }
        fun wakeups() = scheduler.allPendingJobs.filter { it.service.className == MaintenanceJobService::class.java.name }
        val owners = (1..app.settings.state.value.maxParallelWorkers).map { "fixture-${plan.id}-$it" }
        try {
            try {
                owners.forEach { check(repo.executionRegistry.acquire(it, owners.size)) }
                withContext(Dispatchers.Main) { manager.enable(plan) }
                withTimeout(15_000) {
                    while (state()?.missedSince == null || state()?.missedSince == 0L) delay(100)
                }
                val deferred = checkNotNull(state())
                check(deferred.status == "等待执行槽位" && deferred.lastPassed == 0L)
                check(wakeups().any { it.isPersisted && it.isRequireCharging && it.extras.getLong("due") == deferred.retryAt })
                check(manager.history(plan.id).isEmpty())
            } finally {
                owners.forEach { repo.executionRegistry.release(it) }
            }
            withTimeout(180_000) {
                while ((state()?.lastPassed ?: 0L) == 0L) delay(200)
            }
            val completed = checkNotNull(state())
            check(completed.lastHead == head && completed.missedSince == 0L && completed.lastMissedMs >= 60_000)
            val run = manager.history(plan.id).single()
            check(run.source == "系统调度" && run.head == head)
            withTimeout(10_000) {
                while (wakeups().none { it.extras.getLong("due") == completed.nextAt }) delay(100)
            }
            println("SYSTEM_JOB_VERIFIED delayMs=${completed.lastMissedMs}")
        } finally {
            withContext(Dispatchers.Main) { manager.pause(plan.id) }
            withTimeout(15_000) {
                while (state()?.enabled == true || plan.id in manager.running.value) delay(100)
            }
            withContext(Dispatchers.Main) { manager.erase(plan.id) }
        }
        check(state() == null && wakeups().none { it.isRequireCharging })
    }
}
