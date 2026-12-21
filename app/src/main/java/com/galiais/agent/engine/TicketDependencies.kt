package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class InvalidPlan(message: String) : IllegalArgumentException(message)

internal fun JSONObject.planDependencies(): List<Int> {
    val key = listOf("dependsOn", "dependsOnIndices", "dependsOnIndex").firstOrNull { !isNull(it) } ?: return emptyList()
    val raw = get(key)
    val values = if (raw is JSONArray) (0 until raw.length()).map { raw.get(it) } else listOf(raw)
    return values.map {
        val index = (it as? Number)?.toInt()
        if (index == null || index < 0 || index.toDouble() != it.toDouble()) throw InvalidPlan("前置任务编号无效，请重新规划")
        index
    }.distinct()
}

/** Validate every enabled edge before the first worker is created. */
internal fun List<PlannedSubtask>.dispatchOrder(): List<Int> {
    val waiting = indices.filter { this[it].enabled && this[it].task.isNotBlank() }.toMutableSet()
    for (i in waiting) {
        if (this[i].dependencyGate != DependencyGate.DEFAULT && this[i].dependsOnIndices.isEmpty())
            throw InvalidPlan("子任务 #${i + 1} 的执行条件缺少前置任务")
        if (!waiting.containsAll(this[i].dependsOnIndices)) throw InvalidPlan("子任务 #${i + 1} 缺少前置任务，请一并启用")
    }
    val order = mutableListOf<Int>()
    while (waiting.isNotEmpty()) {
        val next = waiting.firstOrNull { i -> this[i].dependsOnIndices.none { it in waiting } }
            ?: throw InvalidPlan("子任务存在循环依赖，请重新规划")
        waiting.remove(next)
        order += next
    }
    return order
}

enum class DependencyGate(val label: String) {
    DEFAULT("按执行方式"), DELIVERED("交付后"), VERIFIED("实测通过后"), FAILURE("失败后"), FINISHED("执行结束后")
}

internal fun JSONObject.dependencyGate(): DependencyGate {
    val key = cleanStr("dependencyGate")?.uppercase() ?: return DependencyGate.DEFAULT
    return DependencyGate.entries.firstOrNull { it.name == key } ?: throw InvalidPlan("前置条件无效")
}

private val WorkTicket.finished get() = stage in setOf(TicketStage.BLOCKED_FAILED, TicketStage.MERGED, TicketStage.AWAITING_REVIEW)
private val WorkTicket.failed get() = stage == TicketStage.BLOCKED_FAILED && !cancelled

internal fun WorkTicket.skipBranch(tickets: Map<String, WorkTicket>): Boolean {
    val parents = dependsOnTicketIds.mapNotNull(tickets::get)
    return parents.any { it.cancelled } || (dependencyGate == DependencyGate.FAILURE &&
        parents.isNotEmpty() && parents.all { it.finished } && parents.none { it.failed })
}

internal fun WorkTicket.waitsFor(other: WorkTicket): Boolean {
    if (other.cancelled || other.deliveryPending) return true
    return when (dependencyGate) {
        DependencyGate.DEFAULT -> other.stage != TicketStage.MERGED &&
            (wantWorktree || other.wantWorktree || other.stage != TicketStage.AWAITING_REVIEW)
        DependencyGate.DELIVERED -> other.stage != TicketStage.MERGED
        DependencyGate.VERIFIED -> other.verification?.let {
            it.manual || it.ruleFile != other.ruleFile || it.regression != other.repair?.regression ||
                !it.matches(other.previewId, it.squash, it.testFile) || other.stage !in
                setOf(TicketStage.AWAITING_REVIEW, TicketStage.MERGED)
        } != false
        DependencyGate.FAILURE, DependencyGate.FINISHED -> !other.finished
    }
}

internal fun WorkTicket.sharesWriteDirectory(other: WorkTicket): Boolean {
    if (wantWorktree || other.wantWorktree) return false
    val a = File(repoCwd).normalize().path.trimEnd('/') + "/"
    val b = File(other.repoCwd).normalize().path.trimEnd('/') + "/"
    return a.startsWith(b) || b.startsWith(a)
}
