package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanProgressTest {
    @Test fun generatedTitlesAreHiddenWithoutDroppingRealPlanNotes() {
        for (title in listOf(null, "", "执行步骤", " Antigravity 执行步骤 ", "Claude Code 执行步骤", "Pi 执行步骤")) {
            assertNull(com.galiais.agent.ui.visiblePlanExplanation(title))
        }
        for (note in listOf("请先核对执行步骤", "Antigravity 执行步骤有变", "优先修复旧会话")) {
            assertEquals(note, com.galiais.agent.ui.visiblePlanExplanation(note))
        }
    }

    @Test fun providerSnapshotsKeepOrderAndNormalizeAllDisplayedStates() {
        for (label in listOf("step", "content", "title")) {
            val entries = JSONArray().put(JSONObject().put(label, "Inspect").put("status", "finished"))
                .put(JSONObject().put(label, "Implement").put("status", "inProgress"))
                .put(JSONObject().put(label, "Test").put("status", "pending"))
            val steps = parsePlanSteps(entries)
            assertEquals(listOf("Inspect", "Implement", "Test"), steps.map { it.step })
            assertEquals(listOf(PlanStepDisplayState.COMPLETED, PlanStepDisplayState.RUNNING, PlanStepDisplayState.PENDING), steps.map { it.displayState(true) })
            assertEquals(PlanStepDisplayState.PAUSED, steps[1].displayState(false))
            assertEquals(1, steps.computeStats().completed)
        }
        assertEquals("in_progress", normalizePlanStepStatus("IN-PROGRESS"))
        assertEquals("in_progress", normalizePlanStepStatus("in progress"))
        assertEquals(emptyList<PlanStep>(), parsePlanSteps(JSONArray()))
    }

    @Test fun taskFileProgressUsesOnlyExplicitCheckboxesOutsideExamples() {
        val steps = parsePlanChecklist("""
            # Work
            - [x] Inspect
            - [/] Implement
              - [ ] Test
            ````markdown
            ```
            - [x] Example only
            ```
            ````
            1. Ordinary prose is not an execution update
        """.trimIndent())
        assertEquals(listOf("completed", "in_progress", "pending"), steps.map { it.status })
        assertEquals("Test", steps.last().step)
    }

    @Test fun phaseChangesAdvanceExistingStepsWithoutMutatingPreviousSnapshots() {
        val before = listOf(PlanStep("Inspect", "running", "a"), PlanStep("Implement", "pending", "b"))
        val after = before.advancePlanFocus("Implement", "Editing", null)
        assertEquals(listOf("completed", "in_progress"), after.map { it.status })
        assertEquals("b", after.last().id)
        assertEquals("running", before.first().status)
        assertEquals(2, after.size)
    }

    @Test fun claudeUsesConfirmedTaskIdsAndIgnoresFailedOrReplayedTools() {
        val tracker = ClaudePlanTracker()
        tracker.toolUse("create", "TaskCreate", JSONObject().put("subject", "Inspect"))
        assertTrue(tracker.steps.isEmpty())
        assertTrue(tracker.toolResult("create", "Task #42 created successfully: Inspect", false))
        assertEquals("42", tracker.steps.single().id)
        tracker.toolUse("create", "TaskCreate", JSONObject().put("subject", "Inspect"))
        assertFalse(tracker.toolResult("create", "Task #42 created successfully", false))
        tracker.toolUse("running", "TaskUpdate", JSONObject().put("taskId", "42").put("status", "in_progress"))
        tracker.toolResult("running", "Updated task #42", false)
        tracker.toolUse("failed", "TaskUpdate", JSONObject().put("taskId", "42").put("status", "completed"))
        tracker.toolResult("failed", "Permission denied", true)
        assertEquals("in_progress", tracker.steps.single().status)
        tracker.toolUse("complete", "TaskUpdate", JSONObject().put("taskId", "42").put("status", "completed"))
        tracker.toolResult("complete", "Updated task #42", false)
        assertEquals(PlanStepDisplayState.COMPLETED, tracker.steps.single().displayState(true))
    }

    @Test fun claudeDeletedTaskCannotUpdateAnotherTaskByListPosition() {
        val tracker = ClaudePlanTracker(listOf(PlanStep("A", "pending", "1"), PlanStep("B", "pending", "2")))
        tracker.toolUse("delete", "TaskUpdate", JSONObject().put("taskId", "1").put("status", "deleted"))
        tracker.toolResult("delete", "Deleted", false)
        tracker.toolUse("stale", "TaskUpdate", JSONObject().put("taskId", "1").put("status", "completed"))
        tracker.toolResult("stale", "Updated", false)
        assertEquals(PlanStep("B", "pending", "2"), tracker.steps.single())
    }

    @Test fun claudeEmptyTodosAndTaskListRestoreAreAuthoritative() {
        val tracker = ClaudePlanTracker(listOf(PlanStep("Old", "in_progress")))
        tracker.toolUse("clear", "TodoWrite", JSONObject().put("todos", JSONArray()))
        assertTrue(tracker.toolResult("clear", "Updated", false))
        assertTrue(tracker.steps.isEmpty())
        tracker.toolUse("list", "TaskList", JSONObject())
        tracker.toolResult("list", "#8 [completed] Inspect\n#12 [in_progress] Implement", false)
        assertEquals(listOf("8", "12"), tracker.steps.map { it.id })
        assertEquals(listOf("completed", "in_progress"), tracker.steps.map { it.status })
    }

    @Test fun historyLoadKeepsLiveCallsAndDoesNotReplaySettledCalls() {
        val live = ClaudePlanTracker()
        live.toolUse("update", "TaskUpdate", JSONObject().put("taskId", "8").put("status", "completed"))
        val history = ClaudePlanTracker(listOf(PlanStep("Inspect", "in_progress", "8")))
        history.inheritPending(live)
        assertTrue(history.toolResult("update", "Updated", false))
        assertEquals("completed", history.steps.single().status)
        history.inheritPending(live)
        assertFalse(history.toolResult("update", "Updated", false))
    }

    @Test fun acpPlanToolsWaitForSuccessAndRememberMissingCompletionFields() {
        val tracker = AcpPlanToolTracker()
        val input = JSONObject().put("steps", JSONArray())
        assertNull(tracker.update("clear", "Run update_steps", input, "in_progress"))
        assertTrue("clear" in tracker)
        val result = tracker.update("clear", "", null, "completed")
        assertEquals("Run update_steps", result?.first)
        assertSame(input, result?.second)
        assertNull(tracker.update("clear", "", input, "completed"))
        assertNull(tracker.update("failure", "task_boundary", input, "in_progress"))
        assertNull(tracker.update("failure", "", null, "failed"))
        assertNull(tracker.update("failure", "", input, "completed"))
    }

    @Test fun primaryRunningStepIndexAllowsAtMostOneSpinnerAcrossConcurrentSteps() {
        val steps = listOf(
            PlanStep("Step 1", "completed"),
            PlanStep("Step 2", "in_progress"),
            PlanStep("Step 3", "in_progress"),
            PlanStep("Step 4", "pending"),
        )
        assertEquals(1, steps.primaryRunningStepIndex(executing = true))
        assertEquals(-1, steps.primaryRunningStepIndex(executing = false))
        assertEquals(-1, listOf(PlanStep("Done", "completed")).primaryRunningStepIndex(executing = true))
    }

    @Test fun planHeaderSpinnerOnlyShowsWhenCollapsedAndActivelyRunning() {
        val active = listOf(PlanStep("A", "completed"), PlanStep("B", "in_progress"))
        assertTrue(shouldShowPlanHeaderSpinner(active, executing = true, archived = false, expanded = false))
        assertFalse(shouldShowPlanHeaderSpinner(active, executing = true, archived = false, expanded = true))
        assertFalse(shouldShowPlanHeaderSpinner(active, executing = false, archived = false, expanded = false))
        assertFalse(shouldShowPlanHeaderSpinner(active, executing = true, archived = true, expanded = false))
        assertFalse(shouldShowPlanHeaderSpinner(listOf(PlanStep("A", "completed")), executing = true, archived = false, expanded = false))
    }
}
