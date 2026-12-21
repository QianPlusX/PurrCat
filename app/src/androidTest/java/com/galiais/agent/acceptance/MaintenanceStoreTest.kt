package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.*
import com.galiais.agent.newId
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaintenanceStoreTest {
    @Test fun oldSchemasUpgradeWithoutDroppingOperationReceipts() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        for (version in 1..2) android.database.sqlite.SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE operations(env TEXT,id TEXT,status TEXT,started INTEGER)")
            db.execSQL("INSERT INTO operations VALUES('old','test','unknown',1)")
            if (version == 2) db.execSQL("ALTER TABLE operations ADD COLUMN project TEXT")
            SuperAgentStore(app).use { it.onUpgrade(db, version, 3) }
            db.rawQuery("SELECT status,project FROM operations WHERE id='test'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("unknown", it.getString(0))
            }
            for (table in listOf("issue_cursor", "link_audit", "link_inbox")) {
                db.rawQuery("SELECT * FROM $table", null).use { assertEquals(0, it.count) }
            }
        }
    }

    @Test fun linkInboxAndCursorCommitTogetherAndDoNotMixProjects() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val now = System.currentTimeMillis()
        val p = MaintenancePlan(target = "/repo", kind = CheckKind.LINKS, file = "docs", github = "org/repo",
            identity = "project", branch = "main")
        val state = MaintenanceState(p, nextAt = now)
        val raw = jsonOf("ok" to false, "code" to "broken-links", "head" to "1".repeat(40),
            "input" to "a".repeat(64), "branch" to "main", "identity" to "project",
            "report" to jsonOf("checks" to 2, "ignored" to 0, "verified" to false,
                "issues" to JSONArray().put(jsonOf("file" to "docs/a.md", "line" to 1,
                    "target" to "docs/old.md", "reason" to "missing"))))
        val audit = LinkAudit.parse(p, raw)
        val notice = LinkNotice("github", "11", 10, setOf("docs/old.md"))
        val page = IssuePage(IssueCursor(1), IssueCursor(9), listOf(notice, notice), false)
        val next = state.finish(now, CheckEvidence("broken-links", "check", audit.input, audit.head))
        SuperAgentStore(app).use { store ->
            store.put(env, state)
            assertTrue(store.claim(env, state, "key", now, "test"))
            val conflict = page.copy(notices = listOf(notice, notice.copy(targets = emptySet())))
            assertTrue(runCatching { store.finish(env, next, "key", links = audit, page = conflict) }.isFailure)
            assertNull(store.issueCursor(env, p))
            assertNull(store.links(env, p))
            store.finish(env, next, "key", links = audit, page = page)
            repeat(2) { store.noteLink(env, next, "11", "docs/old.md") }
        }
        SuperAgentStore(app).use { store ->
            assertEquals(page.next, store.issueCursor(env, p))
            assertNull(store.links("elsewhere", p))
            val result = checkNotNull(store.links(env, p))
            assertEquals(listOf("github", "local"), result.notices.map { it.source })
            val current = next.finish(now, CheckEvidence("broken-links", "check", audit.input, audit.head))
            assertTrue(store.claim(env, next, "second", now, "test"))
            val closing = notice.copy(revision = 11, targets = emptySet())
            store.finish(env, current, "second", links = audit,
                page = IssuePage(page.next, IssueCursor(10), listOf(closing, notice), false))
            assertEquals("local", store.links(env, p)!!.notices.single().source)
            val stopped = current.copy(enabled = false, revision = current.revision + 1)
            store.put(env, stopped)
            assertTrue(runCatching { store.noteLink(env, current, "12", "docs/old.md") }.isFailure)
            store.erase(env, stopped)
            assertNull(store.links(env, p))
            assertNull(store.issueCursor(env, p))
        }
    }

    @Test fun committedRepairSurvivesRestartAndMissingIntentRollsBack() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val now = System.currentTimeMillis()
        val p = MaintenancePlan(target = "/repo", file = "config.json", repairs = 1)
        val state = MaintenanceState(p, nextAt = now)
        val evidence = CheckEvidence("invalid-json", "格式无效", "input", "head")
        val key = state.triggerKey(evidence.input, now)
        val grant = RepairAuthorization(p.id, p.version, p.file, evidence.head, evidence.code, evidence.input,
            p.repairDeadline(now), key)
        val t = WorkTicket("repair-0123456789abcdef", "repair", "task", repoCwd = p.target,
            revision = 1, ruleFile = grant.file, repair = grant, ownerEnv = env)
        val next = state.finish(now, evidence).copy(repairTicket = t.id, lastRepairInput = evidence.input)
        SuperAgentStore(app).use { store ->
            store.put(env, state)
            assertTrue(store.claim(env, state, key, now, "test"))
            assertTrue(runCatching { store.finish(env, next, key) }.isFailure)
            assertTrue(runCatching { store.finish(env, next, key, t.copy(ownerEnv = "other")) }.isFailure)
            assertEquals(state, store.goals(env).single())
            assertEquals(0, store.listTickets(env, JSONObject()).arr("tickets").length())
            store.finish(env, next, key, t)
            assertTrue(runCatching { store.finish(env, next, key, t) }.isFailure)
        }
        SuperAgentStore(app).use { store ->
            store.recover(env)
            assertEquals(next, store.goals(env).single())
            val saved = store.listTickets(env, JSONObject()).arr("tickets").objects().single()
            assertEquals(t, WorkTicket.fromJson(saved).copy(ownerEnv = env))
            assertFalse(store.claim(env, next, key, now, "duplicate"))
        }
    }

    @Test fun customPlanReopensAndSchedulesTheExactMinuteAndRoundLimit() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val now = System.currentTimeMillis()
        val plan = MaintenancePlan(target = "/repo", file = "config.json", interval = 37,
            intervalUnit = MaintenanceIntervalUnit.MINUTES, validityDays = 43, expires = now + 43 * DAY,
            repairs = 8, timeoutMinutes = 137)
        val state = MaintenanceState(plan, nextAt = plan.next(now), lastRepairInput = "input")
        SuperAgentStore(app).use { store ->
            store.put(env, state)
            store.setLimit(env, "project", ProjectBudget(12123))
        }
        SuperAgentStore(app).use { store ->
            val saved = store.goals(env).single()
            assertEquals(state, saved)
            assertEquals(12123, store.spending(env, "project").policy.calls)
            val scheduler = app.getSystemService(android.app.job.JobScheduler::class.java)
            val existing = (app.applicationContext as com.galiais.agent.GaliaisApplication).conversations.maintenance.plans.value
            try {
                MaintenanceJobs.schedule(app, listOf(saved))
                val job = scheduler.allPendingJobs.single { it.service.className == MaintenanceJobService::class.java.name }
                assertEquals(now + 37 * 60_000L, job.extras.getLong("due"))
                assertTrue(job.isPersisted)
                val grant = RepairAuthorization(plan.id, plan.version, plan.file, "head", "missing", "input",
                    saved.plan.repairDeadline(now), "run")
                assertEquals(now + 137 * 60_000L, grant.deadline)
                suspend fun reserve(id: String) = store.reserve(env, id, "工单", ConversationKey(EngineKind.CODEX, id),
                    "scope", grant, now, "project")
                repeat(8) {
                    val id = "round-$it"
                    reserve(id)
                    store.settle(env, id, "done", UsageSettlement(1, 1, true))
                }
                assertEquals(8, store.spending(env, "project").used)
                assertTrue(runCatching { reserve("ninth") }.exceptionOrNull()?.message?.contains("修复额度不足") == true)
            } finally {
                MaintenanceJobs.schedule(app, existing)
            }
        }
    }

    @Test fun unlimitedPlanStillHonorsSharedBudgetAndRevocation() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val now = System.currentTimeMillis()
        val p = MaintenancePlan(target = "/repo", file = "config.json", expires = Long.MAX_VALUE, repairs = 1,
            options = MaintenanceOptions(unlimitedRepairs = true, unlimitedTimeout = true, retryMinutes = 9,
                retryLimit = 5, recheckDays = null, notifyRecovery = true))
        val initial = MaintenanceState(p, nextAt = now, lastRepairInput = "input")
        SuperAgentStore(app).use { store ->
            store.put(env, initial)
            store.setLimit(env, "project", ProjectBudget(3))
        }
        SuperAgentStore(app).use { store ->
            val state = store.goals(env).single()
            assertEquals(initial, state)
            val grant = RepairAuthorization(p.id, p.version, p.file, "head", "missing", "input", p.repairDeadline(now), "run")
            assertEquals(Long.MAX_VALUE, grant.deadline)
            suspend fun reserve(id: String) = store.reserve(env, id, "工单", ConversationKey(EngineKind.CODEX, id),
                "scope", grant, now, "project")
            repeat(3) {
                val id = "round-$it"
                reserve(id)
                store.settle(env, id, "done", UsageSettlement(1, 1, true))
            }
            assertTrue(runCatching { reserve("fourth") }.exceptionOrNull()?.message?.contains("轮次已用完") == true)
            store.setLimit(env, "project", ProjectBudget())
            reserve("allowed")
            store.settle(env, "allowed", "done", UsageSettlement(1, 1, true))
            store.put(env, state.copy(enabled = false, revision = 2))
            assertTrue(runCatching { reserve("revoked") }.isFailure)
        }
    }

    @Test fun concurrentClaimsRecoveryAndBudgetAreAtomic() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val time = System.currentTimeMillis()
        val p = MaintenancePlan(target = "/repo", file = "test.json", repairs = 1)
        val s = MaintenanceState(p, nextAt = time, lastRepairInput = "input")
        val key = s.triggerKey("input", time)
        val ticket = WorkTicket("test", "fixture", "task", repoCwd = "/repo", revision = 1)
        val legacy = jsonOf("tickets" to JSONArray(listOf(ticket.toJson(), JSONObject())))
        val first = SuperAgentStore(app)
        try {
            assertEquals(1, first.listTickets(env, legacy).getInt("invalid"))
            assertEquals(1, first.listTickets(env, legacy).arr("tickets").length())
            assertEquals(0, first.listTickets("other", JSONObject()).arr("tickets").length())
            first.saveTicket(env, ticket.copy(revision = 2, stage = TicketStage.MERGED).toJson(), 1)
            assertTrue(runCatching { first.saveTicket(env, ticket.copy(revision = 3).toJson(), 2) }.isFailure)
            assertTrue(runCatching { first.deleteTicket(env, ticket.id, 1) }.isFailure)
            first.deleteTicket(env, ticket.id, 2)
            assertEquals(0, first.listTickets(env, legacy).arr("tickets").length())
            first.put(env, s)
            assertFalse(runCatching { first.put(env, s) }.isSuccess)
            val claims = (1..20).map { async { first.claim(env, s, key, time, "test") } }.awaitAll()
            assertEquals(1, claims.count { it })
            val g = RepairAuthorization(p.id, p.version, p.file, "head", "missing", "input", time + HOUR, key)
            val jobs = (1..10).map { i -> async {
                runCatching { first.reserve(env, "op$i", "工单", ConversationKey(EngineKind.CODEX, "child$i"), "dir$i", g, time) }.isSuccess
            } }.awaitAll()
            assertEquals(1, jobs.count { it })
        } finally { first.close() }

        val restored = SuperAgentStore(app)
        try {
            restored.recover(env)
            assertEquals(s, restored.goals(env).single())
            assertFalse(restored.claim(env, s, key, time, "重复"))
            val operation = restored.journal(env).single()
            assertEquals("unknown", operation.status)
            assertEquals("上次巡检中断", restored.history(env, p.id).single().message)
            restored.settle(env, operation.id, "acknowledged", UsageSettlement(100, 1, true))
            val g = RepairAuthorization(p.id, p.version, p.file, "head", "missing", "input", time + HOUR, key)
            assertTrue(runCatching { restored.reserve(env, "another", "工单", ConversationKey(EngineKind.CODEX, "new"), "new", g, time) }.isFailure)
            val stopped = s.copy(enabled = false, revision = 2)
            restored.put(env, stopped)
            assertFalse(restored.claim(env, s, "revoked", time, "test"))
            restored.erase(env, stopped)
            assertTrue(restored.goals(env).isEmpty())
            restored.setLimit(env, "project", ProjectBudget(calls = 2))
            val attempts = (1..12).map { i -> async {
                runCatching { restored.reserve(env, "shared$i", if (i % 2 == 0) "审查" else "委派",
                    ConversationKey(EngineKind.CODEX, "s$i"), "dir$i", null, time, "project") }.isSuccess
            } }.awaitAll()
            assertEquals(2, attempts.count { it })
            assertEquals(2, restored.spending(env, "project").used)
            assertEquals(2, restored.spending(env, "project").unknown)
            restored.setLimit(env, "project", ProjectBudget(micros = 2_000_000))
            assertTrue(runCatching { restored.reserve(env, "hard", "规划", ConversationKey(EngineKind.CODEX, "plan"),
                "plan", null, time, "project") }.isFailure)
        } finally { restored.close() }
    }
}
