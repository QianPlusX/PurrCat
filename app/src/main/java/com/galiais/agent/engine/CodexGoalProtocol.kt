package com.galiais.agent.engine

import org.json.JSONObject

enum class CodexGoalStatus(val wire: String) {
    ACTIVE("active"), PAUSED("paused"), BLOCKED("blocked"), USAGE_LIMITED("usageLimited"),
    BUDGET_LIMITED("budgetLimited"), COMPLETE("complete"), UNKNOWN("");
}

data class CodexGoal(
    val objective: String,
    val status: CodexGoalStatus,
    val tokenBudget: Long?,
    val tokensUsed: Long,
    val timeUsedSeconds: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

/** A clear is also a revision. A read started before it cannot resurrect the goal. */
data class CodexGoalState(
    val goal: CodexGoal? = null,
    val revision: Long = 0,
    val readError: String? = null,
    val saving: Boolean = false,
    val detached: Boolean = false,
) {
    val needsResume: Boolean get() = detached && goal?.status == CodexGoalStatus.ACTIVE

    internal fun updated(next: CodexGoal?, expectedRevision: Long = revision): CodexGoalState {
        if (revision != expectedRevision) return this
        if (next != null && goal != null && next.updatedAt > 0 && next.updatedAt < goal.updatedAt) return this
        return copy(goal = next, revision = revision + 1, readError = null)
    }
}

internal fun parseCodexGoalText(obj: JSONObject?): String? {
    if (obj == null) return null
    val nested = obj.obj("goal")
    val raw = if (nested != null) nested.opt("objective") ?: nested.opt("text")
        else obj.opt("objective") ?: obj.opt("goal")
    return (raw as? String)?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun parseCodexGoal(obj: JSONObject, threadId: String): CodexGoal? {
    val data = obj.obj("goal") ?: obj
    if (obj.str("threadId")?.let { it != threadId } == true ||
        data.str("threadId")?.let { it != threadId } == true) return null
    val objective = parseCodexGoalText(obj) ?: return null
    val status = CodexGoalStatus.entries.firstOrNull { it.wire == data.str("status") } ?: CodexGoalStatus.UNKNOWN
    return CodexGoal(
        objective, status, data.optLong("tokenBudget", 0).takeIf { it > 0 },
        data.optLong("tokensUsed", 0).coerceAtLeast(0), data.optLong("timeUsedSeconds", 0).coerceAtLeast(0),
        data.optLong("createdAt", 0), data.optLong("updatedAt", 0),
    )
}

internal fun codexGoalParams(
    threadId: String, status: CodexGoalStatus, objective: String? = null, tokenBudget: Long? = null,
): JSONObject {
    require(status == CodexGoalStatus.ACTIVE || status == CodexGoalStatus.PAUSED)
    val params = jsonOf("threadId" to threadId, "origin" to "user", "status" to status.wire)
    if (objective != null) {
        require(objective.isNotBlank()) { "请输入目标" }
        require(tokenBudget == null || tokenBudget > 0) { "预算须为正整数" }
        params.put("objective", objective.trim())
        // Omission preserves the existing budget. Explicit null removes it.
        params.put("tokenBudget", tokenBudget ?: JSONObject.NULL)
    }
    return params
}
