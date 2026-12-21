package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.MaintenanceForm
import com.galiais.agent.ui.MaintenanceLimit
import com.galiais.agent.ui.policySummary
import java.time.LocalTime
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class MaintenancePolicyTest {
    private val start = ZonedDateTime.parse("2026-03-01T08:30:00-05:00[America/New_York]")
    private val now = start.toInstant().toEpochMilli()
    private val plan = MaintenancePlan(target = "/repo", file = "config.json", zone = start.zone.id, expires = now + 32 * DAY)
    private val state = MaintenanceState(plan, nextAt = now)
    private val pass = CheckEvidence("pass", "ok", "v1", "head")
    private val fail = CheckEvidence("invalid-json", "bad", "v2", "head")

    @Test fun projectChecksPinTheTestAndEveryReproducedCase() {
        val pin = RegressionSpec("tests/quota.cjs", "b".repeat(40))
        val suite = pin.copy(tests = 3, cases = "d".repeat(64))
        val p = plan.copy(regression = pin)
        p.validate(now)
        assertEquals(p, MaintenancePlan.parse(JSONObject(p.toJson().toString())))
        for (bad in listOf("../tests/quota.cjs", "/abs.mjs", "a/.git/check.cjs", "test.js", "same.cjs")) {
            assertThrows(IllegalArgumentException::class.java) {
                p.copy(file = "same.cjs", regression = RegressionSpec(bad)).validate(now)
            }
        }
        val head = "a".repeat(40)
        val input = "c".repeat(64)
        val grant = RepairAuthorization(p.id, p.version, p.file, head, "regression", input, now + HOUR, "run", suite, listOf(1))
        assertEquals(grant, RepairAuthorization.parse(grant.toJson()))
        assertTrue(grant.matchesRule(p))
        assertFalse(grant.matchesRule(plan))
        assertFalse(grant.copy(regression = pin).matchesRule(p))
        assertFalse(grant.matchesRule(p.copy(regression = pin.copy(blob = head))))
        val raw = jsonOf("ok" to false, "head" to head, "input" to input, "regression" to suite.toJson(),
            "code" to "regression", "tests" to 3, "passed" to 2, "failed" to 1, "skipped" to 0, "exitCode" to 1,
            "toolchain" to "Node", "failedCases" to JSONArray(listOf(1)))
        val checked = pin.checkedResult(raw, false, "")
        val evidence = CheckEvidence("regression", "failed", input, head, regression = checked, failedCases = listOf(1))
        assertTrue(evidence.repairable)
        assertFalse(evidence.copy(regression = null).repairable)
        assertFalse(evidence.copy(code = "inconclusive").repairable)
        for (key in listOf("tests","passed","failed","skipped","exitCode","regression","failedCases")) {
            val incomplete = JSONObject(raw.toString()).apply { remove(key) }
            assertThrows(Exception::class.java) { pin.checkedResult(incomplete, false, "") }
        }
        assertThrows(Exception::class.java) { pin.checkedResult(JSONObject(raw.toString()).put("passed", "2"), false, "") }
        assertThrows(Exception::class.java) { pin.checkedResult(JSONObject(raw.toString()).put("skipped", 1), false, "") }
        val report = TicketVerification("p", "receipt", "s", head, "tree", true, "", "Node", 3, 3, 0, 0, 0,
            now, now + HOUR, "ok", p.file, "result", "pass", suite)
        assertTrue(TicketVerification.fromJson(report.toJson()).matches("p", true, "", now))
        assertFalse(report.copy(regression = null).hasEvidence)
        assertFalse(report.copy(tests = 2, passed = 2).hasEvidence)
        assertFalse(report.copy(regression = pin).hasEvidence)
        assertFalse(report.copy(skipped = 1).hasEvidence)
        val progress = RepairProgress(grant.copy(failedCases = listOf(1, 2)))
        val remaining = report.copy(verificationId = null, input = "round-1", passed = 2, failed = 1,
            code = "regression", exitCode = 1, failedCases = listOf(2))
        assertFalse(progress.canContinue(remaining.copy(failedCases = listOf(3)), now))
        assertFalse(progress.canContinue(remaining.copy(regression = suite.copy(cases = input)), now))
        assertFalse(progress.canContinue(remaining.copy(input = input), now))
        assertTrue(progress.canContinue(remaining, now))
        assertFalse(progress.canContinue(remaining.copy(input = "round-2"), now))
    }

    @Test fun linkSourceIsOptionalBoundAndKeepsExactLookback() {
        val docs = plan.copy(kind = CheckKind.LINKS, file = "docs", github = "org/project", lookbackDays = 39)
        docs.validate(now)
        assertEquals(docs, MaintenancePlan.parse(docs.toJson()))
        assertEquals((now - 39 * DAY) / 1000, MaintenanceIssues.initial(docs, now).since)
        docs.copy(github = "", onCommit = true).validate(now)
        for (bad in listOf(docs.copy(github = "owner/.."), docs.copy(github = "x/y?token=test"),
            docs.copy(github = "https://example.invalid"), docs.copy(file = "../docs"), docs.copy(file = ".github"),
            docs.copy(file = "docs/releases"), docs.copy(repairs = 1), docs.copy(lookbackDays = 0),
            plan.copy(github = "org/project"))) {
            assertThrows(IllegalArgumentException::class.java) { bad.validate(now) }
        }
    }

    @Test fun issuePagesOverlapWithoutSkippingTiesOrRetainingBodies() {
        val docs = plan.copy(kind = CheckKind.LINKS, file = "docs", github = "org/project")
        val issue = jsonOf("number" to 15, "state" to "open", "title" to "docs/guide.md",
            "body" to "private text ./docs/guide.md ../docs/other.md .github/a.txt docs/manual.md",
            "updated_at" to "2026-03-01T13:30:00Z")
        val seconds = now / 1000
        val page = MaintenanceIssues.parse(docs, IssueCursor(seconds - 4), JSONArray().put(issue)
            .put(JSONObject(issue.toString()).put("pull_request", JSONObject())))
        assertEquals(IssueCursor(seconds - 1), page.next)
        assertEquals(setOf("docs/guide.md", "docs/manual.md"), page.notices.single().targets)
        assertFalse(page.toString().contains("private text"))
        val repeated = MaintenanceIssues.parse(docs, page.next, JSONArray(List(30) { issue }))
        assertEquals(IssueCursor(seconds - 1, 2), repeated.next)
        val closed = MaintenanceIssues.parse(docs, repeated.next, JSONArray().put(issue.put("state", "closed")))
        assertTrue(closed.notices.single().targets.isEmpty())
        assertEquals(1, closed.next.page)
        assertThrows(Exception::class.java) { MaintenanceIssues.parse(docs, page.next, JSONArray().put(JSONObject())) }
    }

    @Test fun githubRateLimitSurvivesReopenWithoutDelayingLocalScans() {
        val reset = now + 413_000
        assertEquals(reset, MaintenanceIssues.backoff(now, 403, "0", (reset / 1000).toString(), null))
        assertEquals(reset, MaintenanceIssues.backoff(now, 429, null, null, "413"))
        assertEquals(now + 60_000, MaintenanceIssues.backoff(now, 429, null, null, "invalid"))
        assertNull(MaintenanceIssues.backoff(now, 403, "12", null, null))
        assertNull(MaintenanceIssues.backoff(now, 200, "0", null, null))
        val reopened = MaintenanceState.parse(state.copy(githubRetryAt = reset).toJson())
        assertTrue(reopened.due(now))
        assertEquals(reset, reopened.githubRetryAt)
    }

    @Test fun brokenLinkEvidenceCannotClaimSuccessOrExportTamperedContent() {
        val p = plan.copy(kind = CheckKind.LINKS, file = "docs", identity = "project", branch = "main")
        val report = jsonOf("checks" to 1, "ignored" to 0, "issues" to JSONArray(), "verified" to false)
        val raw = jsonOf("ok" to true, "code" to "pass", "head" to "1".repeat(40), "input" to "a".repeat(64),
            "branch" to "main", "identity" to "project", "report" to report)
        assertEquals(1, LinkAudit.parse(p, raw).checks)
        assertThrows(Exception::class.java) { LinkAudit.parse(p.copy(branch = "other"), raw) }
        report.put("checks", 0)
        assertThrows(Exception::class.java) { LinkAudit.parse(p, raw) }
        report.put("checks", 1).put("issues", JSONArray().put(jsonOf("file" to "docs/a.md", "line" to 1,
            "reason" to "missing", "target" to "docs/old.md", "replacement" to "docs/new.md")))
        assertThrows(Exception::class.java) { LinkAudit.parse(p, raw) }
        raw.put("ok", false).put("code", "broken-links")
        report.put("verified", true).put("patch", "tampered").put("parent", "2".repeat(40)).put("digest", "0".repeat(64))
        assertThrows(Exception::class.java) { LinkAudit.parse(p, raw) }
    }

    @Test fun customHoursAndRepairLimitsAreNotRestrictedToPresets() {
        val custom = MaintenancePlan.parse(plan.toJson().put("interval", 25))
        custom.validate(now)
        assertEquals(now + 25 * HOUR, custom.next(now))
        assertEquals(now + 75 * HOUR, custom.nextAfter(now, now + 52 * HOUR))
        val repair = custom.copy(repairs = 8, timeoutMinutes = 137)
        repair.validate(now)
        assertTrue(canReserveRepair(repair, 7, 0, now))
        assertFalse(canReserveRepair(repair, 8, 0, now))
        assertEquals(repair, MaintenancePlan.parse(JSONObject(repair.toJson().toString())))
    }

    @Test fun customRepairAndProjectRoundsKeepTheirExactLimits() {
        plan.copy(repairs = 7).validate(now)
        plan.copy(timeoutMinutes = 131).validate(now)
        val budget = ProjectBudget(12123)
        budget.validate()
        budget.checkNext(12122)
        assertThrows(IllegalStateException::class.java) { budget.checkNext(12123) }
    }

    @Test fun minuteIntervalsRestoreAndBoundRetriesWithoutMovingTheSchedule() {
        val p = plan.copy(interval = 7, intervalUnit = MaintenanceIntervalUnit.MINUTES, validityDays = 43)
        val restored = MaintenancePlan.parse(JSONObject(p.toJson().toString()))
        assertEquals(p, restored)
        assertEquals("每 7 分钟", restored.intervalLabel)
        assertEquals(43, restored.daysForEditor(now + 2 * DAY))
        val short = state.copy(plan = restored)
        assertEquals(now + 7 * 60_000L, short.deferred(now, "offline").dueAt)
        assertEquals(now + 7 * 60_000L, short.finish(now, fail).dueAt)
        assertEquals(now + 63 * 60_000L, short.finish(now + HOUR, pass).nextAt)
        assertEquals(now + 90 * 60_000L, p.copy(interval = 90).next(now))
        assertEquals(now + 137 * 60_000L, p.copy(timeoutMinutes = 137).repairDeadline(now))
        assertEquals(p.expires, p.copy(timeoutMinutes = Int.MAX_VALUE).repairDeadline(now))
    }

    @Test fun oldHoursAndExpiryAndCustomWeeksRemainValidAcrossDst() {
        val raw = plan.toJson().apply { remove("intervalUnit"); remove("validityDays") }
        val legacy = MaintenancePlan.parse(raw)
        assertEquals(plan, legacy)
        assertEquals(31, legacy.daysForEditor(now + DAY + 1))
        assertNull(legacy.daysForEditor(legacy.expires))
        val fortnight = legacy.copy(interval = 2, intervalUnit = MaintenanceIntervalUnit.WEEKS)
        assertEquals(start.plusDays(14).toInstant().toEpochMilli(), fortnight.next(now))
        assertEquals(start.plusDays(28).toInstant().toEpochMilli(), fortnight.nextAfter(now, now + 20 * DAY))
        assertEquals(start.plusDays(9).toInstant().toEpochMilli(),
            legacy.copy(interval = 9, intervalUnit = MaintenanceIntervalUnit.DAYS).next(now))
        assertEquals(start.plusDays(7).toInstant().toEpochMilli(), legacy.copy(interval = 168).next(now))
    }

    @Test fun badDurationsCannotBecomeGrantsAndDollarValuesRoundTripExactly() {
        for (p in listOf(plan.copy(interval = 0), plan.copy(validityDays = -1), plan.copy(repairs = -1),
            plan.copy(timeoutMinutes = 0), plan.copy(kind = CheckKind.USAGE, repairs = 4, dailyLimitMicros = 0))) {
            assertThrows(IllegalArgumentException::class.java) { p.validate(now) }
        }
        for (name in listOf("interval", "repairs", "validityDays", "timeout")) {
            assertThrows(NumberFormatException::class.java) {
                MaintenancePlan.parse(plan.toJson().put(name, 4_294_967_297L))
            }
        }
        ProjectBudget(0).validate()
        assertThrows(IllegalStateException::class.java) { ProjectBudget(0).checkNext(0) }
        for (micros in listOf(0L, 1L, 1_030_001L, Long.MAX_VALUE)) {
            assertEquals(micros, micros.maintenanceDollars().maintenanceMicros())
        }
        assertEquals("0.000001", 1L.maintenanceDollars())
        assertEquals(500_000L, ".5000000".maintenanceMicros())
        for (invalid in listOf("", ".", "1.2.3", "1e999999", "-2", "0.0000001", "9223372036854.775808")) {
            assertNull(invalid, invalid.maintenanceMicros())
        }
    }

    @Test fun monthAcrossDstPreservesLocalTimeAndForcesPeriodicChecks() {
        var current = state
        var full = 0
        repeat(30) { day ->
            val at = start.plusDays(day.toLong()).toInstant().toEpochMilli()
            assertEquals(at, current.nextAt)
            assertTrue(current.due(at))
            val skip = current.baselineFor(at).isNotBlank()
            if (!skip) full++
            current = current.finish(at, pass.copy(skipped = skip))
            current = MaintenanceState.parse(JSONObject(current.toJson().toString()))
            assertFalse(current.due(at))
        }
        assertEquals(5, full)
        assertFalse(current.due(plan.expires))
    }

    @Test fun sameIssueAggregatesAndOnlyVerifiedSuccessResetsTheBaseline() {
        var current = state.finish(now, pass)
        repeat(1000) { current = current.finish(now + it * HOUR, fail) }
        assertEquals(1000, current.findings.single().count)
        assertEquals("v1", current.baseline)
        assertEquals("", current.baselineFor(now + HOUR))
        val restored = current.finish(now + 1001 * HOUR, pass)
        assertFalse(restored.findings.single().active)
        assertEquals(1, restored.finish(now + 1002 * HOUR, fail).findings.single().recurrences)
    }

    @Test fun dedupeIncludesInputAndGrantAndOfflineWindowsCoalesce() {
        assertEquals(state.triggerKey("a", now), state.triggerKey("a", now + 100))
        assertNotEquals(state.triggerKey("a", now), state.triggerKey("b", now))
        assertNotEquals(state.triggerKey("a", now), state.copy(plan = plan.copy(version = 2)).triggerKey("a", now))
        val missed = state.deferred(now, "offline").deferred(now + DAY, "offline")
        assertFalse(missed.due(now + DAY))
        val recovered = missed.finish(now + 2 * DAY, pass)
        assertEquals(2 * DAY, recovered.lastMissedMs)
        assertFalse(recovered.due(now + 2 * DAY))
        assertFalse(recovered.copy(enabled = false, triggered = true).due(now + 3 * DAY))
        assertFalse(recovered.finish(now, CheckEvidence("revoked", "stop")).enabled)
    }

    @Test fun unknownBillingHardLimitsAndExpiredAuthorizationBlockRepair() {
        val allowed = plan.copy(repairs = 2)
        assertTrue(canReserveRepair(allowed, 0, 0, now))
        assertFalse(canReserveRepair(allowed, 0, 1, now))
        assertFalse(canReserveRepair(allowed, 2, 0, now))
        assertFalse(canReserveRepair(allowed, 0, 0, plan.expires))
        assertFalse(canReserveRepair(allowed.copy(dailyLimitMicros = 2_000_000), 0, 0, now))
        assertFalse(CheckEvidence("unavailable", "network").repairable)
        assertTrue(fail.repairable)
    }

    @Test fun sharedAdmissionIsAtomicAcrossOwnersAndNestedDirectories() {
        val registry = ExecutionRegistry()
        assertTrue(registry.acquire("delegation", 3, "/repo"))
        assertFalse(registry.acquire("worker", 3, "/repo/./module"))
        assertTrue(registry.acquire("worker", 3, "/repo-copy"))
        assertFalse(registry.acquire("worker", 3))
        val attempts = (1..50).map { java.util.concurrent.FutureTask { registry.acquire("review$it", 3) } }
        attempts.map { Thread(it).apply { start() } }.forEach { it.join() }
        assertEquals(1, attempts.count { it.get() })
        registry.release("worker")
        registry.release("worker")
        assertEquals(1, registry.available(3))
    }

    @Test fun branchesRejectUnknownConditionsAndNeverPromoteManualApprovalToTestEvidence() {
        val task = WorkTicket("child", "child", "test", repoCwd = "/repo", dependsOnTicketIds = listOf("p"),
            dependencyGate = DependencyGate.FAILURE)
        val parent = WorkTicket("p", "parent", "test", repoCwd = "/repo", stage = TicketStage.AWAITING_REVIEW)
        assertTrue(task.skipBranch(mapOf("p" to parent)))
        assertFalse(task.skipBranch(mapOf("p" to parent.copy(stage = TicketStage.BLOCKED_FAILED))))
        assertTrue(task.copy(dependencyGate = DependencyGate.VERIFIED).waitsFor(parent))
        assertTrue(task.copy(dependencyGate = DependencyGate.DELIVERED).waitsFor(parent))
        assertEquals(task.dependencyGate, WorkTicket.fromJson(task.toJson()).dependencyGate)
        assertThrows(InvalidPlan::class.java) { JSONObject("""{"dependencyGate":"x"}""").dependencyGate() }
    }

    @Test fun progressRequiresANewFixableFailureOnTheAuthorizedFile() {
        val g = RepairAuthorization(plan.id, 1, plan.file, "head", "missing", "v1", now + HOUR, "run")
        val progress = RepairProgress(g)
        val report = TicketVerification("p", null, "src", "head", "tree", true, "", "git", 1,
            0, 1, 0, 1, now, now + HOUR, "invalid", plan.file, "v2", "invalid-json")
        assertFalse(report.manual)
        assertFalse(report.hasEvidence)
        assertTrue(progress.canContinue(report, now))
        assertFalse(progress.canContinue(report.copy(input = "v3"), now))
        assertFalse(progress.canContinue(report.copy(code = "empty", input = "v1"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(ruleFile = "other"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(code = "unsupported"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(skipped = 1), now))
        assertFalse(RepairProgress(g).canContinue(report, g.deadline))
        val pass = report.copy(code = "pass", failed = 0, passed = 1, exitCode = 0, verificationId = "receipt")
        assertTrue(pass.matches("p", true, "", now))
        assertFalse(pass.copy(input = null).matches("p", true, "", now))
    }

    @Test fun pluginAndPcChecksRejectDifferentOrRevokedTargets() {
        val host = PcHostInfo("a", "test", tls = true, tlsFingerprint = "pinned", hasToken = true)
        val pc = plan.copy(identity = host.maintenanceIdentity())
        assertThrows(PermissionChanged::class.java) { pc.requireIdentity(host.copy(id = "b").maintenanceIdentity()) }
        assertThrows(PermissionChanged::class.java) { pc.requireIdentity(host.copy(tlsFingerprint = "other").maintenanceIdentity()) }
        assertThrows(PermissionChanged::class.java) { host.copy(hasToken = false).maintenanceIdentity() }
        assertThrows(PermissionChanged::class.java) { host.copy(tlsInsecure = true).maintenanceIdentity() }
        val plugin = HostPluginInfo("p", "plugin", "1", "test", author = "test", enabled = true, status = "active",
            requiredCapabilities = listOf("local"), grantedCapabilities = listOf("local"))
        val snapshot = HostPluginSnapshot(plugins = listOf(plugin))
        val authorized = plan.copy(identity = snapshot.maintenanceIdentity("p"))
        assertThrows(PermissionChanged::class.java) { snapshot.copy(safeMode = true).maintenanceIdentity("p") }
        for (changed in listOf(plugin.copy(enabled = false), plugin.copy(grantedCapabilities = emptyList()), plugin.copy(version = "2"))) {
            assertThrows(PermissionChanged::class.java) {
                authorized.requireIdentity(snapshot.copy(plugins = listOf(changed)).maintenanceIdentity("p"))
            }
        }
    }

    @Test fun sharedBudgetCoversAttemptsAndRejectsUnboundedCost() {
        val budget = ProjectBudget(2)
        budget.checkNext(1)
        assertThrows(IllegalStateException::class.java) { budget.checkNext(2) }
        assertThrows(IllegalStateException::class.java) { ProjectBudget(micros = 50_000).checkNext(0) }
        assertThrows(IllegalArgumentException::class.java) { ProjectBudget(-1).validate() }
    }

    @Test fun delayedAndMissedTriggersKeepTheOriginalClock() {
        val late = state.finish(now + 3 * HOUR, pass)
        assertEquals(plan.next(now), late.nextAt)
        assertEquals(3 * HOUR, late.lastMissedMs)
        val delayed = late.deferred(now + 4 * HOUR, "offline")
        assertTrue(delayed.due(now + 5 * HOUR))
        val missed = delayed.finish(now + 6 * HOUR, CheckEvidence("unavailable", "retry"))
        assertEquals(now + 4 * HOUR, missed.missedSince)
        val success = missed.finish(now + 8 * HOUR, pass)
        assertEquals(4 * HOUR, success.lastMissedMs)
        assertEquals(plan.next(now), success.nextAt)
        assertFalse(success.due(now + 8 * HOUR))
    }

    @Test fun malformedStoredEvidenceCannotBecomeAManualPass() {
        val raw = TicketVerification("preview","receipt","src","target","tree",true,"","Git",1,1,0,0,0,
            now,now + HOUR,"pass","config.json","input","pass").toJson()
        raw.remove("ruleFile")
        val report = TicketVerification.fromJson(raw)
        assertFalse(report.matches("preview", true, "", now))
    }

    @Test fun aRetryMustNotMoveTheNextCalendarRunOrDiscardTheMissedWindow() {
        val first = state.finish(now, pass)
        val failure = first.finish(now + HOUR, fail)
        assertEquals(first.nextAt, failure.nextAt)
        assertFalse(failure.due(now + HOUR))
        assertTrue(failure.due(failure.retryAt))
        assertEquals(first.nextAt, failure.finish(failure.retryAt, pass).nextAt)
        val late = state.finish(now + 10 * DAY + 3 * HOUR, pass)
        assertEquals(start.plusDays(11).toInstant().toEpochMilli(), late.nextAt)
        val hourly = state.copy(plan = plan.copy(interval = 1)).finish(now + DAY + 1000, pass)
        assertEquals(now + DAY + HOUR, hourly.nextAt)
    }

    @Test fun failedOrMalformedReportsNeverBecomeSuccessfulTestEvidence() {
        val report = TicketVerification("p", "token", "s", "t", "tree", true, "check.cjs", "Node", 1, 1, 0, 0, 0,
            now, now + HOUR, "ok")
        for (field in listOf("exitCode", "skipped", "failed", "tests", "passed")) {
            val invalid = report.toJson().put(field, "invalid")
            val verified = runCatching { TicketVerification.fromJson(invalid) }.getOrNull()
            assertFalse(field, verified?.matches("p", true, "check.cjs", now) == true)
        }
        assertFalse(report.copy(testFile = "").matches("p", true, "", now))
        assertTrue(TicketVerification.fromJson(report.toJson()).matches("p", true, "check.cjs", now))
    }

    @Test fun failedVerificationWithoutCountersCannotDisplayNegativeTotals() {
        val raw = jsonOf("previewId" to "p", "sourceCommit" to "src", "targetHead" to "target",
            "integrationTree" to "tree", "squash" to true, "testFile" to "check.cjs", "ok" to false,
            "checkedAt" to now, "expiresAt" to now + HOUR, "message" to "未取得测试报告")
        val report = TicketVerification.fromJson(raw)
        assertFalse(report.hasEvidence)
        assertEquals(0, report.failed)
        assertEquals(0, report.skipped)
        assertNull(report.exitCode)
    }

    @Test fun restoredCancellationCannotDisplayAnApprovalFromAnOlderBuild() {
        val report = TicketVerification("p", "key", "src", "target", "tree", true, "", null,
            0, 0, 0, 0, null, now, now + HOUR, "manual")
        val legacy = WorkTicket("old", "old", "work", repoCwd = "/repo", cancelled = true, previewId = "p",
            verification = report, stage = TicketStage.AWAITING_REVIEW)
        val stopped = WorkTicket.fromJson(legacy.toJson())
        assertEquals(TicketStage.BLOCKED_FAILED, stopped.stage)
        assertNull(stopped.verification?.verificationId)
        val unresolved = WorkTicket.fromJson(legacy.copy(deliveryPending = true).toJson())
        assertEquals(TicketStage.AWAITING_REVIEW, unresolved.stage)
        assertEquals("key", unresolved.verification?.verificationId)
    }

    @Test fun optionalRepairLimitsNeverOverrideRevocationOrOutstandingCosts() {
        val configured = plan.copy(repairs = 2, timeoutMinutes = 5)
        val options = jsonOf("unlimitedRepairs" to true, "unlimitedTimeout" to true)
        val unrestricted = MaintenancePlan.parse(configured.toJson().put("options", options))
        unrestricted.validate(now)
        assertTrue(canReserveRepair(unrestricted, 900, 0, now))
        assertFalse(canReserveRepair(unrestricted, 900, 1, now))
        assertFalse(canReserveRepair(unrestricted, 1, 0, plan.expires))
        assertFalse(canReserveRepair(unrestricted.copy(dailyLimitMicros = 0L), 2, 0, now))
        assertEquals(plan.expires, unrestricted.repairDeadline(now))
        assertEquals(unrestricted, MaintenancePlan.parse(JSONObject(unrestricted.toJson().toString())))
        assertFalse(canReserveRepair(configured, 2, 0, now))
        assertEquals(now + 5 * 60_000L, configured.repairDeadline(now))
        val disabled = unrestricted.copy(repairs = 0)
        assertFalse(canReserveRepair(disabled, 0, 0, now))
        assertThrows(IllegalArgumentException::class.java) { disabled.validate(now) }
    }

    @Test fun scheduledCheckIsNotDelayedByALateFailureOrDeferral() {
        val upcoming = state.copy(nextAt = now + 2 * 60_000L)
        assertEquals(upcoming.nextAt, upcoming.finish(now, fail).dueAt)
        assertEquals(upcoming.nextAt, upcoming.deferred(now, "offline").dueAt)
    }

    @Test fun savedRetryAndReuseSettingsControlTheNextRun() {
        val options = jsonOf("retryMinutes" to 3, "retryLimit" to 2, "exponentialBackoff" to false,
            "recheckDays" to 12, "notifyRecovery" to true)
        val p = MaintenancePlan.parse(plan.toJson().put("options", options))
        val first = state.copy(plan = p).finish(now, fail)
        assertEquals(now + 180_000, first.retryAt)
        val second = MaintenanceState.parse(JSONObject(first.toJson().toString())).finish(first.retryAt, fail)
        assertEquals(now + 360_000, second.retryAt)
        val last = second.finish(second.retryAt, fail)
        assertEquals(first.nextAt, last.dueAt)
        val recovered = last.finish(now + HOUR, pass)
        assertEquals(first.nextAt, recovered.finish(now + 2 * HOUR, fail).dueAt)
        assertEquals(first.nextAt + 180_000, last.finish(first.nextAt, fail).retryAt)
        val ok = last.finish(last.nextAt, pass)
        assertEquals("v1", ok.baselineFor(ok.lastPassed + 11 * DAY))
        assertEquals("", ok.baselineFor(ok.lastPassed + 12 * DAY))
    }

    @Test fun foreverAndDisabledLimitsSurviveEditingWithoutChangingOtherPolicies() {
        val settings = SettingsState()
        val original = plan.copy(validityDays = 32, repairs = 5, timeoutMinutes = 37, dailyLimitMicros = 18)
        val draft = MaintenanceForm(original)
        val form = draft.copy(days = draft.days.copy(unlimited = true),
            rounds = draft.rounds.copy(unlimited = true), timeout = draft.timeout.copy(unlimited = true),
            limit = draft.limit.copy(unlimited = true), recheck = draft.recheck.copy(unlimited = true),
            useWindow = true, start = "2317", end = "06:13", retry = "13", retries = MaintenanceLimit("4"),
            backoff = false, notifyRecovery = true)
        val saved = form.build(settings, now)
        val loaded = MaintenancePlan.parse(JSONObject(saved.toJson().toString()))
        assertEquals(saved, loaded)
        assertTrue(loaded.noExpiry)
        assertTrue(loaded.policySummary().contains("有效期不限"))
        assertTrue(loaded.policySummary().contains("23:17 至次日 06:13"))
        assertEquals(Long.MAX_VALUE, loaded.repairDeadline(now))
        assertNull(loaded.dailyLimitMicros)
        val reopened = MaintenanceForm(loaded)
        assertTrue(reopened.days.unlimited && reopened.limit.unlimited && reopened.rounds.unlimited &&
            reopened.timeout.unlimited && reopened.recheck.unlimited && reopened.notifyRecovery)
        val limited = reopened.copy(days = draft.days, timeout = draft.timeout, rounds = draft.rounds,
            limit = draft.limit).build(settings, now)
        assertEquals(now + 32 * DAY, limited.expires)
        assertEquals(now + 37 * 60_000L, limited.repairDeadline(now))
        assertEquals(5, limited.repairs)
        assertEquals(18L, limited.dailyLimitMicros)
        assertFalse(limited.options.unlimitedRepairs)
        assertFalse(limited.options.unlimitedTimeout)
        val off = form.copy(repair = false).build(settings, now)
        assertEquals(0, off.repairs)
        assertFalse(off.options.unlimitedRepairs || off.options.unlimitedTimeout)
        assertFalse(canReserveRepair(off, 0, 0, now))
    }

    @Test fun automaticWindowCoversMidnightMissedChecksRetriesAndDst() {
        fun window(start: String, end: String) = MaintenanceWindow(LocalTime.parse(start), LocalTime.parse(end))
        val night = window("22:15", "06:45")
        val nightly = state.copy(plan = plan.copy(options = MaintenanceOptions(window = night)), triggered = true)
        val opening = start.withHour(22).withMinute(15).toInstant().toEpochMilli()
        assertEquals(opening, nightly.nextWake(now))
        assertFalse(nightly.due(opening - 1))
        assertTrue(nightly.due(opening))
        assertTrue(nightly.due(opening + 8 * HOUR))
        assertFalse(nightly.due(opening + 8 * HOUR + 30 * 60_000L))
        assertEquals(opening + DAY, nightly.copy(retryAt = opening + 10 * HOUR).nextWake(now))
        val early = ZonedDateTime.parse("2026-03-08T00:30:00-05:00[America/New_York]")
        val at = early.toInstant().toEpochMilli()
        assertEquals(early.withHour(3).withMinute(0).toInstant().toEpochMilli(),
            window("02:30", "03:15").nextAllowed(at, early.zone))
        assertEquals(early.plusDays(1).withHour(2).toInstant().toEpochMilli(),
            window("02:30", "02:45").nextAllowed(at, early.zone))
        val repeated = ZonedDateTime.parse("2026-11-01T01:15:00-05:00[America/New_York]")
        assertEquals(repeated.plusMinutes(15).toInstant().toEpochMilli(),
            window("01:30", "02:00").nextAllowed(repeated.toInstant().toEpochMilli(), repeated.zone))
        assertThrows(IllegalArgumentException::class.java) { window("09:00", "09:00") }
        assertFalse(nightly.copy(enabled = false).due(opening))
        assertFalse(nightly.copy(plan = nightly.plan.copy(expires = opening)).due(opening))
    }

    @Test fun clockRollbackCanReopenAWindowThatAlreadyClosed() {
        val before = ZonedDateTime.parse("2026-11-01T01:50:00-04:00[America/New_York]")
        val at = before.toInstant().toEpochMilli()
        val short = MaintenanceWindow(LocalTime.of(1, 15), LocalTime.of(1, 30))
        assertEquals(at + 25 * 60_000L, short.nextAllowed(at, before.zone))
        val overnight = MaintenanceWindow(LocalTime.of(22, 0), LocalTime.of(1, 30))
        assertEquals(at + 10 * 60_000L, overnight.nextAllowed(at, before.zone))
        assertEquals(before.plusDays(1).withHour(1).withMinute(15).toInstant().toEpochMilli(),
            short.nextAllowed(at + HOUR, before.zone))
    }

    @Test fun invalidLimitsOnlyBlockTheirOwnActiveFields() {
        val form = MaintenanceForm(plan.copy(validityDays = 32, repairs = 2))
        assertFalse(form.copy(retries = MaintenanceLimit("")).valid)
        assertFalse(form.copy(retry = "0").valid)
        assertFalse(form.copy(useWindow = true, end = "2500").valid)
        assertFalse(form.copy(useWindow = true, end = form.start).valid)
        for (invalid in listOf("0", "-1", "4294967297", "1.1", "")) {
            val inactive = MaintenanceLimit(invalid, true)
            assertFalse(form.copy(days = inactive.copy(unlimited = false)).valid)
            assertFalse(form.copy(recheck = inactive.copy(unlimited = false)).valid)
            val unrestricted = form.copy(days = inactive, rounds = inactive, timeout = inactive, recheck = inactive)
            assertTrue(unrestricted.valid)
            unrestricted.build(SettingsState(), now).validate(now)
        }
        assertThrows(Exception::class.java) {
            MaintenancePlan.parse(plan.toJson().put("options", jsonOf("unlimitedRepairs" to "true")))
        }
        assertThrows(Exception::class.java) {
            MaintenancePlan.parse(plan.toJson().put("options", jsonOf("retryLimit" to 4_294_967_296L)))
        }
        val legacy = MaintenancePlan.parse(plan.toJson().apply { remove("options") })
        assertEquals(MaintenanceOptions(), legacy.options)
        assertFalse(legacy.noExpiry)
    }

    @Test fun optionalLookbackAndAlertsAreLocalToTheirKinds() {
        val docs = MaintenanceForm(plan.copy(kind = CheckKind.LINKS, file = "docs", github = "org/project", validityDays = 32))
        val all = docs.copy(lookback = MaintenanceLimit("39", true)).build(SettingsState(), now)
        assertEquals(0L, MaintenanceIssues.initial(all, now).since)
        assertEquals(39, all.lookbackDays)
        val local = MaintenanceForm(all).copy(plan = all.copy(github = "")).build(SettingsState(), now)
        assertFalse(local.options.unlimitedLookback)
        val usage = MaintenanceForm(plan.copy(kind = CheckKind.USAGE, target = "usage", validityDays = 32))
        assertFalse(usage.valid)
        val summary = usage.copy(alert = MaintenanceLimit("0.001", true)).build(SettingsState(), now)
        assertTrue(summary.options.noUsageAlert)
        assertNull(summary.dailyLimitMicros)
        assertTrue(MaintenanceForm(MaintenancePlan.parse(summary.toJson())).alert.unlimited)
        assertTrue(usage.copy(alert = MaintenanceLimit("0")).build(SettingsState(), now).dailyLimitMicros == 0L)
    }

    @Test fun unlimitedReuseAndZeroRetriesNeverHideAFailedCheck() {
        val p = plan.copy(options = MaintenanceOptions(retryLimit = 0, recheckDays = null))
        val fresh = state.copy(plan = p).finish(now, pass)
        assertEquals("v1", fresh.baselineFor(now + 10 * DAY))
        assertEquals("", fresh.copy(plan = p.copy(options = p.options.copy(reuseResults = false))).baselineFor(now))
        val failed = fresh.finish(now + HOUR, fail)
        assertEquals("", failed.baselineFor(now + 2 * HOUR))
        assertEquals(0L, failed.retryAt)
        assertEquals(fresh.nextAt, failed.dueAt)
        assertEquals(15 * 60_000L, p.retryDelay(1))
        assertEquals(30 * 60_000L, p.retryDelay(2))
        assertEquals(64 * 15 * 60_000L, p.retryDelay(99))
    }

    @Test fun blindBackstopAlertsAtThresholdThrottlesRealertsAndResetsOnReadableResult() {
        var cur = state
        // 5 consecutive environment failures stay below default threshold 6
        repeat(5) { idx ->
            val (next, notify) = recordBlindOutcome(cur, isEnvironmentFailure = true, nowMillis = now + idx * 60_000L)
            assertFalse(notify)
            assertEquals(idx + 1, next.blindErrors)
            assertEquals(0L, next.blindAlertedAt)
            cur = next
        }
        // 6th consecutive environment failure triggers blind alert and stamps blindAlertedAt
        val alertAt = now + 10 * 60_000L
        val (alerted, notified) = recordBlindOutcome(cur, isEnvironmentFailure = true, nowMillis = alertAt)
        assertTrue(notified)
        assertEquals(6, alerted.blindErrors)
        assertEquals(alertAt, alerted.blindAlertedAt)

        // JSON persistence round-trip & legacy JSON backwards compatibility
        val parsed = MaintenanceState.parse(JSONObject(alerted.toJson().toString()))
        assertEquals(6, parsed.blindErrors)
        assertEquals(alertAt, parsed.blindAlertedAt)
        val legacyJson = alerted.toJson().apply { remove("blindErrors"); remove("blindAlertedAt") }
        val legacyParsed = MaintenanceState.parse(legacyJson)
        assertEquals(0, legacyParsed.blindErrors)
        assertEquals(0L, legacyParsed.blindAlertedAt)

        // 7th within 6h realert window does NOT re-alert
        val (suppressed, notify7) = recordBlindOutcome(alerted, isEnvironmentFailure = true, nowMillis = alertAt + 2 * HOUR)
        assertFalse(notify7)
        assertEquals(7, suppressed.blindErrors)
        assertEquals(alertAt, suppressed.blindAlertedAt)

        // Past 6h realert window -> re-alerts
        val realertAt = alertAt + 6 * HOUR
        val (realerted, notifyRe) = recordBlindOutcome(suppressed, isEnvironmentFailure = true, nowMillis = realertAt)
        assertTrue(notifyRe)
        assertEquals(8, realerted.blindErrors)
        assertEquals(realertAt, realerted.blindAlertedAt)

        // Clock rollback -> blind considered stale, re-alerts rather than suppressing indefinitely
        val (rolled, notifyRollback) = recordBlindOutcome(realerted, isEnvironmentFailure = true, nowMillis = realertAt - HOUR)
        assertTrue(notifyRollback)
        assertEquals(realertAt - HOUR, rolled.blindAlertedAt)

        // Any readable check (pass or non-environment finding) clears blind state
        val (recovered, notifyRec) = recordBlindOutcome(rolled, isEnvironmentFailure = false, nowMillis = realertAt + HOUR)
        assertFalse(notifyRec)
        assertEquals(0, recovered.blindErrors)
        assertEquals(0L, recovered.blindAlertedAt)
    }
}
