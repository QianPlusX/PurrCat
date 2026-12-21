package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.codexGoalArgument
import com.galiais.agent.ui.goalAction
import com.galiais.agent.ui.GoalAction
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexGoalTest {
    @Test fun persistentIsNamedAndNeverOfferedAsGenericEffort() {
        assertEquals("持续推理", com.galiais.agent.ui.effortLabel("persistent"))
        assertFalse("persistent" in REASONING_EFFORT_VALUES)
        val supported = ModelOption("test", "Test", efforts = listOf("high", "persistent"))
        supported.checkCodexEffort("persistent")
        val provider = CustomProvider("p", "Test", ProviderProtocol.OPENAI_RESPONSES, "http://localhost",
            ProviderAuthMode.NONE, listOf("mapped"), modelMap = mapOf("mapped" to "test"))
        provider.modelOption("mapped", listOf(supported)).checkCodexEffort("persistent")
        provider.copy(modelEfforts = mapOf("mapped" to listOf("persistent"))).modelOption("mapped").checkCodexEffort("persistent")
        for (option in listOf(null, supported.copy(efforts = listOf("high")), supported.copy(efforts = emptyList()),
                provider.modelOption("mapped", extraCustomEfforts = listOf("persistent")))) {
            assertThrows(IllegalArgumentException::class.java) { option.checkCodexEffort("persistent") }
            option.checkCodexEffort(null)
        }
    }

    @Test fun onlyExactControlArgumentsAreReserved() {
        for (action in listOf(GoalAction.CLEAR, GoalAction.PAUSE, GoalAction.RESUME, GoalAction.EDIT)) {
            val argument = checkNotNull(codexGoalArgument(EngineKind.CODEX, " /goal ${action.name} "))
            assertEquals(action, goalAction(argument))
            assertEquals(GoalAction.SET, goalAction("$argument now"))
        }
        assertEquals(GoalAction.SET, goalAction("pause\nthen continue"))
        assertEquals(GoalAction.EDIT, goalAction(""))
    }

    private val key = ConversationKey(EngineKind.CODEX, "t")
    private fun payload(status: String) = jsonOf("threadId" to "t", "goal" to jsonOf(
        "threadId" to "t", "objective" to "  Build  ", "status" to status,
        "tokensUsed" to 3_000_000_000L, "tokenBudget" to 4_000_000_000L,
        "timeUsedSeconds" to 70L, "createdAt" to 9, "updatedAt" to 10,
    ))

    @Test fun parsesNativeStatesAndKeepsUsage() {
        for ((wire, expected) in listOf(
            "active" to CodexGoalStatus.ACTIVE, "paused" to CodexGoalStatus.PAUSED,
            "blocked" to CodexGoalStatus.BLOCKED, "complete" to CodexGoalStatus.COMPLETE,
            "budgetLimited" to CodexGoalStatus.BUDGET_LIMITED, "usageLimited" to CodexGoalStatus.USAGE_LIMITED,
            "newStatus" to CodexGoalStatus.UNKNOWN,
        )) {
            val goal = checkNotNull(parseCodexGoal(payload(wire), key.id))
            assertEquals(expected, goal.status)
            assertEquals("Build", goal.objective)
            assertEquals(3_000_000_000L, goal.tokensUsed)
            assertEquals(4_000_000_000L, goal.tokenBudget)
            assertEquals(70L, goal.timeUsedSeconds)
        }
        assertEquals("legacy", parseCodexGoal(jsonOf("goal" to "legacy"), key.id)?.objective)
        assertNull(parseCodexGoal(jsonOf("goal" to JSONObject.NULL), key.id))
        assertNull(parseCodexGoal(payload("active"), "other"))
        assertNull(parseCodexGoal(payload("active").apply { getJSONObject("goal").put("threadId", "other") }, key.id))
        assertNull(parseCodexGoal(jsonOf("goal" to 42), key.id))
        assertNull(parseCodexGoal(jsonOf("goal" to jsonOf("objective" to JSONObject())), key.id))
    }

    @Test fun pausedAndClearedGoalsRejectLateReadsAndOlderEvents() {
        val original = CodexGoalState()
        val running = checkNotNull(parseCodexGoal(payload("active"), key.id))
        val paused = original.updated(running.copy(status = CodexGoalStatus.PAUSED))
        assertSame(paused, paused.updated(running, expectedRevision = original.revision))
        assertSame(paused, paused.updated(running.copy(updatedAt = 8)))
        val cleared = paused.updated(null)
        assertSame(cleared, cleared.updated(running, expectedRevision = paused.revision))
        assertNull(cleared.goal)
    }

    @Test fun statusOnlyRequestsPreserveObjectiveAndBudget() {
        val pause = codexGoalParams(key.id, CodexGoalStatus.PAUSED)
        assertEquals("paused", pause.getString("status"))
        assertEquals("user", pause.getString("origin"))
        assertEquals("t", pause.getString("threadId"))
        assertFalse(pause.has("tokenBudget"))
        assertFalse(pause.has("objective"))
        val resume = codexGoalParams(key.id, CodexGoalStatus.ACTIVE)
        assertFalse(resume.has("tokenBudget"))
        assertEquals("active", resume.getString("status"))
        val edited = codexGoalParams(key.id, CodexGoalStatus.ACTIVE, "  Ship  ", 99)
        assertEquals(99, edited.getInt("tokenBudget"))
        assertEquals("Ship", edited.getString("objective"))
        val unlimited = codexGoalParams(key.id, CodexGoalStatus.ACTIVE, "Ship", null)
        assertTrue(unlimited.has("tokenBudget") && unlimited.isNull("tokenBudget"))
        assertThrows(IllegalArgumentException::class.java) { codexGoalParams(key.id, CodexGoalStatus.ACTIVE, " ", null) }
        assertThrows(IllegalArgumentException::class.java) { codexGoalParams(key.id, CodexGoalStatus.ACTIVE, "Ship", 0) }
    }

    @Test fun slashMatchesOnlyAnExactCodexCommandAndPreservesLines() {
        assertEquals("", codexGoalArgument(key.engine, "/goal"))
        assertEquals("One\nTwo", codexGoalArgument(key.engine, " /GOAL  One\nTwo "))
        assertNull(codexGoalArgument(key.engine, "/goals x"))
        assertNull(codexGoalArgument(key.engine, "/goal.md"))
        assertNull(codexGoalArgument(key.engine, "say /goal"))
        assertNull(codexGoalArgument(EngineKind.CLAUDE, "/goal do this"))
    }
}
