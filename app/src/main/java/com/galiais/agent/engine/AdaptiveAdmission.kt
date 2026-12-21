package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

/** VM 侧通过 `galiais/pressureUpdate` 推送的宿主机背压与自适应并发快照。 */
@Immutable
data class PressureSnapshot(
    val ts: Long = 0L,
    val mode: String = "adaptive",
    val status: String = "healthy",
    val execCap: Int? = null,
    val gateCap: Int? = null,
    val gatePaused: Boolean = false,
    val gateProbing: Boolean = false,
    val memAvailMb: Double? = null,
    val eventLoopLagMs: Double? = null,
    val fdRatio: Double? = null,
    val procRatio: Double? = null,
    val execSignals: List<String> = emptyList(),
    val gateSignals: List<String> = emptyList(),
    val throttledProviders: List<String> = emptyList(),
    val reason: String? = null,
) {
    val hasHostPressure: Boolean
        get() = execSignals.size >= 2 || gateSignals.isNotEmpty() || gatePaused || status == "critical"

    fun toJson(): JSONObject = JSONObject()
        .put("ts", ts)
        .put("mode", mode)
        .put("status", status)
        .apply {
            execCap?.let { put("execCap", it) }
            gateCap?.let { put("gateCap", it) }
            put("gatePaused", gatePaused)
            put("gateProbing", gateProbing)
            memAvailMb?.let { put("memAvailMb", it) }
            eventLoopLagMs?.let { put("eventLoopLagMs", it) }
            fdRatio?.let { put("fdRatio", it) }
            procRatio?.let { put("procRatio", it) }
            put("execSignals", JSONArray(execSignals))
            put("gateSignals", JSONArray(gateSignals))
            put("throttledProviders", JSONArray(throttledProviders))
            reason?.let { put("reason", it) }
        }

    companion object {
        private fun optFiniteDouble(src: JSONObject?, key: String): Double? {
            if (src == null || !src.has(key) || src.isNull(key)) return null
            val v = src.optDouble(key, Double.NaN)
            return if (v.isNaN() || v.isInfinite()) null else v
        }

        private fun optFiniteInt(src: JSONObject?, key: String): Int? =
            optFiniteDouble(src, key)?.toInt()

        fun fromJson(obj: JSONObject?): PressureSnapshot? {
            if (obj == null) return null
            val payload = obj.obj("params") ?: obj
            val health = payload.obj("health")
            val classification = payload.obj("classification")
            val execSigs = (payload.optJSONArray("execSignals")
                ?: classification?.optJSONArray("execSignals")
                ?: health?.optJSONArray("execSignals"))?.strings().orEmpty()
            val gateSigs = (payload.optJSONArray("gateSignals")
                ?: classification?.optJSONArray("gateSignals")
                ?: health?.optJSONArray("gateSignals"))?.strings().orEmpty()
            val throttled = (payload.optJSONArray("throttledProviders")
                ?: classification?.optJSONArray("throttledProviders")
                ?: health?.optJSONArray("throttledProviders"))?.strings().orEmpty()
            val mode = payload.str("mode")?.trim()?.lowercase()?.ifEmpty { "adaptive" } ?: "adaptive"
            val status = payload.str("status") ?: health?.str("status") ?: "healthy"
            return PressureSnapshot(
                ts = payload.optLong("ts", health?.optLong("ts", 0L) ?: 0L),
                mode = mode,
                status = status,
                execCap = optFiniteInt(payload, "execCap"),
                gateCap = optFiniteInt(payload, "gateCap"),
                gatePaused = payload.optBoolean("gatePaused", false),
                gateProbing = payload.optBoolean("gateProbing", false),
                memAvailMb = optFiniteDouble(payload, "memAvailMb") ?: optFiniteDouble(health, "memAvailMb"),
                eventLoopLagMs = optFiniteDouble(payload, "eventLoopLagMs") ?: optFiniteDouble(health, "eventLoopLagMs"),
                fdRatio = optFiniteDouble(payload, "fdRatio") ?: optFiniteDouble(health, "fdRatio"),
                procRatio = optFiniteDouble(payload, "procRatio") ?: optFiniteDouble(health, "procRatio"),
                execSignals = execSigs,
                gateSignals = gateSigs,
                throttledProviders = throttled,
                reason = payload.str("reason") ?: payload.str("execAction"),
            )
        }
    }
}

/** 结合用户配置上限与 VM 宿主机背压评估得到的当前有效准入状态。 */
@Immutable
data class AdaptiveCapState(
    val userMax: Int,
    val effectiveCap: Int,
    val mode: String = "adaptive",
    val throttled: Boolean = false,
    val gatePaused: Boolean = false,
    val throttledProviders: List<String> = emptyList(),
    val reason: String? = null,
    val updatedAt: Long = 0L,
)

/** 纯 Kotlin 解析 `galiais/pressureUpdate` JSON 并计算有效并发上限。 */
object AdaptiveAdmissionEvaluator {
    const val METHOD_PRESSURE_UPDATE = "galiais/pressureUpdate"

    fun parsePressureUpdate(frame: JSONObject?): PressureSnapshot? {
        if (frame == null) return null
        if (frame.has("method")) {
            if (frame.str("method") != METHOD_PRESSURE_UPDATE) return null
            return PressureSnapshot.fromJson(frame.obj("params"))
        }
        return PressureSnapshot.fromJson(frame)
    }

    fun parsePressureUpdate(rawJson: String?): PressureSnapshot? {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            parsePressureUpdate(JSONObject(text))
        } catch (_: Exception) {
            null
        }
    }

    fun evaluate(
        userMax: Int,
        snapshot: PressureSnapshot?,
        floor: Int = 1,
        ceiling: Int = 3,
    ): AdaptiveCapState {
        val safeFloor = floor.coerceAtLeast(1)
        val safeCeiling = ceiling.coerceAtLeast(safeFloor)
        val clampedUser = userMax.coerceIn(safeFloor, safeCeiling)
        if (snapshot == null || snapshot.mode == "fixed") {
            return AdaptiveCapState(
                userMax = clampedUser,
                effectiveCap = clampedUser,
                mode = snapshot?.mode ?: "adaptive",
                throttled = false,
                gatePaused = false,
                throttledProviders = snapshot?.throttledProviders.orEmpty(),
                reason = if (snapshot?.mode == "fixed") "fixed" else null,
                updatedAt = snapshot?.ts ?: 0L,
            )
        }

        val computedCap = when {
            snapshot.execCap != null -> minOf(clampedUser, snapshot.execCap.coerceIn(safeFloor, safeCeiling))
            snapshot.execSignals.size >= 2 -> maxOf(safeFloor, (clampedUser + 1) / 2)
            else -> clampedUser
        }
        val isThrottled = computedCap < clampedUser
        val effectiveReason = when {
            isThrottled -> snapshot.reason?.takeIf { it.isNotBlank() }
                ?: snapshot.execSignals.joinToString(",").ifEmpty { "pressure" }
            else -> snapshot.reason?.takeIf { it.isNotBlank() && it != "hold" }
        }
        return AdaptiveCapState(
            userMax = clampedUser,
            effectiveCap = computedCap,
            mode = snapshot.mode,
            throttled = isThrottled,
            gatePaused = snapshot.gatePaused,
            throttledProviders = snapshot.throttledProviders,
            reason = effectiveReason,
            updatedAt = snapshot.ts,
        )
    }
}
