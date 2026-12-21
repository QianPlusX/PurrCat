package com.galiais.agent.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

internal data class ExecutionRegistrySnapshot(
    val activeCount: Int,
    val owners: List<String>,
    val effectiveCap: Int?,
    val reason: String?,
)

/** One admission point for delegation, planning, work, reviews and scheduled checks. */
internal class ExecutionRegistry {
    private val owners = mutableMapOf<String, String?>()
    private val occupied = MutableStateFlow(false)
    val busy = occupied.asStateFlow()
    private val releasedFlow = MutableStateFlow(0L)
    val released = releasedFlow.asStateFlow()
    private val effectiveCapFlow = MutableStateFlow<Int?>(null)
    val effectiveCap: StateFlow<Int?> = effectiveCapFlow.asStateFlow()
    @Volatile private var effectiveCapReason: String? = null

    @Synchronized fun setEffectiveCap(cap: Int?, reason: String? = null) {
        val normalized = cap?.coerceIn(1, 3)
        effectiveCapFlow.value = normalized
        effectiveCapReason = if (normalized == null) null else reason?.trim()?.takeIf { it.isNotEmpty() }
    }

    @Synchronized fun available(max: Int): Int {
        val userMax = max.coerceIn(1, 3)
        val limit = minOf(userMax, effectiveCapFlow.value ?: userMax)
        return (limit - owners.size).coerceAtLeast(0)
    }

    @Synchronized fun activeCount(): Int = owners.size

    @Synchronized fun snapshot(): ExecutionRegistrySnapshot = ExecutionRegistrySnapshot(
        activeCount = owners.size,
        owners = owners.keys.toList(),
        effectiveCap = effectiveCapFlow.value,
        reason = effectiveCapReason,
    )

    @Synchronized fun acquire(owner: String, max: Int, write: String? = null): Boolean {
        if (owner in owners || available(max) == 0) return false
        val path = write?.let { File(it).normalize().path.trimEnd('/') + "/" }
        if (path != null && owners.values.any { it != null && (path.startsWith(it) || it.startsWith(path)) }) return false
        owners[owner] = path
        occupied.value = true
        return true
    }

    @Synchronized fun release(owner: String) {
        if (owner !in owners) return
        owners.remove(owner)
        occupied.value = owners.isNotEmpty()
        releasedFlow.value++
    }
}

internal data class UsageSettlement(val micros: Long?, val requests: Int, val estimated: Boolean)
internal fun canReserveRepair(plan: MaintenancePlan, used: Int, outstanding: Int, now: Long): Boolean =
    now < plan.expires && plan.permitsRound(used) && outstanding == 0 && plan.dailyLimitMicros == null

internal fun SettingsState.workerFingerprint(): String {
    val r = roleRoutes[RoleRouteConfig.ROLE_WORKER] ?: RoleRouteConfig("codex")
    val providerId = r.providerId ?: defaultProviderIdFor(EngineKind.of(r.engineId))
    val p = provider(providerId)
    return fingerprint(r.engineId, providerId, r.model ?: defaultModelFor(EngineKind.of(r.engineId)), r.effort, p?.enabled, p?.protocol, p?.baseUrl,
        p?.chatUrl, p?.responsesUrl, p?.anthropicUrl, p?.geminiUrl, p?.modelMap?.toSortedMap(), agentProfile(r.engineId)?.id)
}

internal data class ProjectBudget(val calls: Int? = null, val micros: Long? = null, val zone: String = java.time.ZoneId.systemDefault().id) {
    fun validate() {
        require(calls == null || calls >= 0) { "每日轮次不能为负数" }
        require(micros == null || micros >= 0) { "金额无效" }
        java.time.ZoneId.of(zone)
    }
    fun midnight(now: Long): Long {
        val z = java.time.ZoneId.of(zone)
        return java.time.Instant.ofEpochMilli(now).atZone(z).toLocalDate().atStartOfDay(z).toInstant().toEpochMilli()
    }
    fun checkNext(used: Long) {
        check(calls == null || used < calls) { "项目今日编排轮次已用完" }
        check(micros == null) { "当前执行器无法保证金额上限，已暂停模型调用" }
    }
}

internal data class ProjectSpending(val policy: ProjectBudget, val used: Int, val micros: Long, val unknown: Int)
