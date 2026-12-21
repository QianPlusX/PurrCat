package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONArray
import org.json.JSONObject

private val checklistLine = Regex("""^\s*(?:[-*+]|\d+[.)])\s+\[([ xX/])\]\s+(.+)$""")
private val codeFence = Regex("""^(`{3,}|~{3,})(.*)$""")
private val assignedTaskId = Regex("""(?:Task\s*#|id["']?\s*[:=]\s*["']?)([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
private val taskListLine = Regex("""^\s*#([A-Za-z0-9_-]+)\s+\[([^]]+)]\s+(.+)$""")
private val noTasks = Regex("No tasks(?: found)?\\.?", RegexOption.IGNORE_CASE)

fun parsePlanSteps(entries: JSONArray): List<PlanStep> = (0 until entries.length()).mapNotNull { index ->
    val entry = entries.optJSONObject(index)
    if (entry == null) return@mapNotNull (entries.opt(index) as? String)?.trim()?.takeIf(String::isNotBlank)?.let { PlanStep(it, "pending") }
    fun text(vararg names: String) = names.firstNotNullOfOrNull { entry.str(it)?.trim()?.takeIf(String::isNotBlank) }
    val label = text("step", "content", "title", "subject", "description") ?: return@mapNotNull null
    PlanStep(label, normalizePlanStepStatus(text("status", "state")), text("id", "taskId"), text("activeForm", "active_form"), text("priority"))
}

/** Checkbox states are explicit progress; prose and numbered instructions are not execution events. */
fun parsePlanChecklist(markdown: String): List<PlanStep> {
    var fence: String? = null
    return markdown.lineSequence().mapNotNull { line ->
        val trimmed = line.trimStart()
        val marker = codeFence.matchEntire(trimmed)
        if (marker != null) {
            val ticks = marker.groupValues[1]
            val opening = fence
            if (opening == null) fence = ticks
            else if (ticks.first() == opening.first() && ticks.length >= opening.length && marker.groupValues[2].isBlank()) fence = null
            return@mapNotNull null
        }
        if (fence != null) return@mapNotNull null
        val match = checklistLine.matchEntire(line) ?: return@mapNotNull null
        val status = when (match.groupValues[1]) { "x", "X" -> "completed"; "/" -> "in_progress"; else -> "pending" }
        PlanStep(match.groupValues[2].trim(), status)
    }.toList()
}

fun List<PlanStep>.advancePlanFocus(name: String, activeForm: String?, priority: String?): List<PlanStep> {
    val index = indexOfFirst { it.step == name }
    val next = mapIndexed { i, step ->
        when {
            i == index -> step.copy(status = "in_progress", activeForm = activeForm, priority = priority)
            normalizePlanStepStatus(step.status) == "in_progress" -> step.copy(status = "completed")
            else -> step
        }
    }
    return if (index >= 0) next else next + PlanStep(name, "in_progress", activeForm = activeForm, priority = priority)
}

enum class PlanStepDisplayState { PENDING, RUNNING, PAUSED, COMPLETED, FAILED, SKIPPED }

internal fun List<PlanStep>.hasEnded(): Boolean = isNotEmpty() && all {
    normalizePlanStepStatus(it.status) in setOf("completed", "failed", "skipped")
}

internal val ConversationState.hasLiveExecutionPlan: Boolean
    get() = running && plan.isNotEmpty() && !plan.hasEnded()

/** Ended progress belongs to the turn, never to the next turn's composer. */
internal fun ConversationState.finalizeExecutionPlan(previous: ConversationState, restoringHistory: Boolean = false): ConversationState {
    if (restoringHistory) {
        // History reload may contain a stale session-level plan from an earlier turn;
        // authentic turn outputs are restored per-message via ExecutionPlanStore and must not be stamped onto the latest turn.
        return if (plan.hasEnded() || (!running && plan.isNotEmpty())) {
            copy(plan = emptyList(), planExplanation = null)
        } else this
    }
    if (running && !previous.running && (plan === previous.plan || plan.hasEnded())) {
        return copy(plan = emptyList(), planExplanation = null)
    }
    if (plan === previous.plan && running == previous.running) return this
    val endedTurn = previous.running && !running
    val steps = if (endedTurn && plan.isEmpty()) previous.plan else plan
    if (steps.isEmpty() || (running && !steps.hasEnded())) return this
    val index = items.indexOfLast { it is TimelineItem.UserMessage }
    val user = items.getOrNull(index) as? TimelineItem.UserMessage ?: return copy(plan = emptyList(), planExplanation = null)
    // A history reload can contain an older provider-side task snapshot.
    if (!previous.loaded && !running && !previous.running && user.executionPlan != null) {
        return copy(plan = emptyList(), planExplanation = null)
    }
    val output = ExecutionPlanOutput(steps.toList(), if (endedTurn && plan.isEmpty()) previous.planExplanation else planExplanation)
    if (user.executionPlan == output) return copy(plan = emptyList(), planExplanation = null)
    return copy(
        items = items.toMutableList().also { it[index] = user.copy(executionPlan = output) },
        plan = emptyList(),
        planExplanation = null,
    )
}

fun PlanStep.displayState(executing: Boolean): PlanStepDisplayState = when (normalizePlanStepStatus(status)) {
    "completed" -> PlanStepDisplayState.COMPLETED
    "in_progress" -> if (executing) PlanStepDisplayState.RUNNING else PlanStepDisplayState.PAUSED
    "failed" -> PlanStepDisplayState.FAILED
    "skipped" -> PlanStepDisplayState.SKIPPED
    else -> PlanStepDisplayState.PENDING
}

/** 返回任务时间轨中唯一应显示运行转圈动画的步骤下标（同一时刻至多 1 个步骤转圈，避免多步并行时出现多个转圈）。 */
fun List<PlanStep>.primaryRunningStepIndex(executing: Boolean): Int {
    if (!executing) return -1
    return indexOfFirst { normalizePlanStepStatus(it.status) == "in_progress" }
}

/** 仅在任务轨折叠且执行中时显示头部转圈；展开时由列表内唯一活动步骤转圈，避免头部与步骤同时双转圈。 */
fun shouldShowPlanHeaderSpinner(
    steps: List<PlanStep>,
    executing: Boolean,
    archived: Boolean,
    expanded: Boolean,
): Boolean = !archived && !expanded && steps.primaryRunningStepIndex(executing) >= 0

val CLAUDE_PLAN_TOOLS = setOf("TodoWrite", "TaskCreate", "TaskUpdate", "TaskList")

/** ACP completion updates can omit both the original title and input. */
class AcpPlanToolTracker {
    private data class Call(val title: String, var input: JSONObject?, var settled: Boolean = false)
    private val calls = mutableMapOf<String, Call>()

    operator fun contains(id: String) = id in calls

    fun update(id: String, title: String, input: JSONObject?, status: String): Pair<String, JSONObject>? {
        val call = calls.getOrPut(id) { Call(title, input) }
        if (call.settled) return null
        if (input != null) call.input = input
        return when (normalizePlanStepStatus(status)) {
            "completed" -> {
                call.settled = true
                call.input?.let { call.title to it }
            }
            "failed", "skipped" -> { call.settled = true; null }
            else -> null
        }
    }
}

/** Apply successful task tool results by stable task ID, identically for live events and history. */
class ClaudePlanTracker(initial: List<PlanStep> = emptyList()) {
    var steps: List<PlanStep> = initial.toList()
        private set
    @Immutable
    private data class Pending(val name: String, val input: JSONObject)
    private val pending = mutableMapOf<String, Pending>()
    private val settled = mutableSetOf<String>()

    fun toolUse(id: String, name: String, input: JSONObject) {
        if (id.isNotBlank() && name in CLAUDE_PLAN_TOOLS && id !in settled) pending[id] = Pending(name, input)
    }

    /** Keep tool calls received while the history snapshot was loading. */
    fun inheritPending(other: ClaudePlanTracker?) {
        other?.pending?.forEach { (id, tool) -> toolUse(id, tool.name, tool.input) }
    }

    fun toolResult(id: String, output: String, failed: Boolean): Boolean {
        val tool = pending.remove(id) ?: return false
        settled += id
        if (failed) return false
        val before = steps
        val input = tool.input
        when (tool.name) {
            "TodoWrite" -> input.optJSONArray("todos")?.let { steps = parsePlanSteps(it) }
            "TaskCreate" -> {
                val subject = input.str("subject") ?: input.str("description") ?: input.str("content")
                if (!subject.isNullOrBlank()) {
                    val assigned = assignedTaskId.find(output)?.groupValues?.get(1) ?: input.str("id") ?: "tool:$id"
                    val step = PlanStep(subject, normalizePlanStepStatus(input.str("status")), assigned, input.str("activeForm"), input.str("priority"))
                    val index = steps.indexOfFirst { it.id == assigned }
                    steps = if (index < 0) steps + step else steps.mapIndexed { i, old -> if (i == index) step else old }
                }
            }
            "TaskUpdate" -> {
                val taskId = input.str("taskId") ?: input.str("id")
                val index = steps.indexOfFirst { taskId != null && it.id == taskId }
                if (index >= 0) {
                    val status = input.str("status")
                    steps = if (status.equals("deleted", true)) steps.filterIndexed { i, _ -> i != index }
                    else steps.mapIndexed { i, old ->
                        if (i != index) old else old.copy(
                            step = input.str("subject") ?: input.str("content") ?: old.step,
                            status = status?.let(::normalizePlanStepStatus) ?: old.status,
                            activeForm = input.str("activeForm") ?: old.activeForm,
                            priority = input.str("priority") ?: old.priority,
                        )
                    }
                }
            }
            "TaskList" -> {
                val structured = runCatching { JSONArray(output) }.getOrNull()
                    ?: runCatching { JSONObject(output).optJSONArray("tasks") }.getOrNull()
                if (structured != null) steps = parsePlanSteps(structured)
                else {
                    val listed = output.lineSequence().mapNotNull { line ->
                        val match = taskListLine.matchEntire(line) ?: return@mapNotNull null
                        PlanStep(match.groupValues[3], normalizePlanStepStatus(match.groupValues[2]), match.groupValues[1])
                    }.toList()
                    if (listed.isNotEmpty() || output.trim().matches(noTasks)) steps = listed
                }
            }
        }
        return steps != before
    }
}
