package com.galiais.agent.engine.mobile

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 吸收 Codex Skydive `PhysicalInputMonitor` + `UserInputInterruption` + `computer.input.nack` 机制：
 * - 追踪单调递增的画面观测版本（observationRevision）与真实用户物理输入版本（userInputRevision）；
 * - 宿主注入手势/按键/输入期间屏蔽自身回声（含短静默窗），绝不误判自注入事件为用户抢占；
 * - 一旦检测到用户在 Agent 观测之后手动触屏、滚动、编辑或切窗，立刻返回结构化 NACK，
 *   阻断过期坐标批量执行并要求模型重新感知新画面后再决策。
 */
internal object SkydiveInputGuard {

    enum class Scope(val wireName: String) {
        POINTER("pointer"),
        KEYBOARD("keyboard"),
        SCROLL("scroll"),
        WINDOW("window"),
        PASSIVE("passive"),
    }

    data class FreshnessCheck(
        val fresh: Boolean,
        val nacked: Boolean,
        val reason: String,
        val expectedObservationRevision: Long,
        val currentObservationRevision: Long,
        val userInputRevision: Long,
        val lastUserEventScope: String,
        val lastUserEventAtMs: Long,
        val lastUserEventPackage: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("fresh", fresh)
            .put("nacked", nacked)
            .put("reason", reason)
            .put("expectedObservationRevision", expectedObservationRevision)
            .put("currentObservationRevision", currentObservationRevision)
            .put("userInputRevision", userInputRevision)
            .put("lastUserEventScope", lastUserEventScope)
            .put("lastUserEventAtMs", lastUserEventAtMs)
            .put("lastUserEventPackage", lastUserEventPackage)
            .put("requiresFreshPicture", nacked)
    }

    private val observationRev = AtomicLong(0L)
    private val userInputRev = AtomicLong(0L)
    private val acknowledgedUserRevAtObserve = AtomicLong(0L)
    private val activeInjectionDepth = AtomicInteger(0)
    @Volatile private var suppressEchoUntilMs: Long = 0L
    @Volatile private var lastUserEventAtMs: Long = 0L
    @Volatile private var lastUserEventScope: String = Scope.PASSIVE.wireName
    @Volatile private var lastUserEventPackage: String = ""
    @Volatile private var lastObservedPackage: String = ""
    @Volatile private var lastObservedAtMs: Long = 0L

    fun beginInjecting() {
        activeInjectionDepth.incrementAndGet()
    }

    fun endInjecting(settleEchoMs: Long = 320L, nowMs: Long = System.currentTimeMillis()) {
        val remain = activeInjectionDepth.decrementAndGet().coerceAtLeast(0)
        if (remain == 0) {
            suppressEchoUntilMs = maxOf(suppressEchoUntilMs, nowMs + settleEchoMs.coerceIn(0L, 1_500L))
        }
    }

    inline fun <T> withInjecting(settleEchoMs: Long = 320L, block: () -> T): T {
        beginInjecting()
        return try {
            block()
        } finally {
            endInjecting(settleEchoMs)
        }
    }

    /** 每次成功执行 `observe` / `screenshot` / `ui_tree` 后签发新的画面观测修订号。 */
    fun markObservation(foregroundPackage: String = "", nowMs: Long = System.currentTimeMillis()): Long {
        val rev = observationRev.incrementAndGet()
        acknowledgedUserRevAtObserve.set(userInputRev.get())
        lastObservedPackage = foregroundPackage.trim()
        lastObservedAtMs = nowMs
        return rev
    }

    /** 由无障碍事件回调上报真实用户交互（仅在非注入静默窗内计入物理抢占）。 */
    fun recordPhysicalUserEvent(
        scope: Scope,
        packageName: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (activeInjectionDepth.get() > 0 || nowMs <= suppressEchoUntilMs) return false
        val pkg = packageName.trim()
        if (pkg == "com.galiais.agent" && scope == Scope.PASSIVE) return false
        lastUserEventAtMs = nowMs
        lastUserEventScope = scope.wireName
        if (pkg.isNotEmpty()) lastUserEventPackage = pkg
        userInputRev.incrementAndGet()
        return true
    }

    /** 校验在执行下一动作前，自上次观测以来是否发生了真实用户物理抢占。 */
    fun checkFreshness(expectedObservationRevision: Long = 0L): FreshnessCheck {
        val curObs = observationRev.get()
        val curUser = userInputRev.get()
        val ackedUser = acknowledgedUserRevAtObserve.get()
        val staleObs = expectedObservationRevision > 0L && expectedObservationRevision < curObs
        val userInterrupted = curUser > ackedUser
        val nacked = userInterrupted || staleObs
        val reason = when {
            userInterrupted -> "检测到用户物理交互（${lastUserEventScope}），已暂停旧指令批次，请重新观测最新画面"
            staleObs -> "观测版本已过期（期望 #$expectedObservationRevision，当前 #$curObs）"
            else -> "fresh"
        }
        return FreshnessCheck(
            fresh = !nacked && !staleObs,
            nacked = nacked,
            reason = reason,
            expectedObservationRevision = expectedObservationRevision,
            currentObservationRevision = curObs,
            userInputRevision = curUser,
            lastUserEventScope = lastUserEventScope,
            lastUserEventAtMs = lastUserEventAtMs,
            lastUserEventPackage = lastUserEventPackage,
        )
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("observationRevision", observationRev.get())
        .put("userInputRevision", userInputRev.get())
        .put("acknowledgedUserRevision", acknowledgedUserRevAtObserve.get())
        .put("interruptedSinceLastObservation", userInputRev.get() > acknowledgedUserRevAtObserve.get())
        .put("injecting", activeInjectionDepth.get() > 0)
        .put("lastUserEventScope", lastUserEventScope)
        .put("lastUserEventAtMs", lastUserEventAtMs)
        .put("lastUserEventPackage", lastUserEventPackage)
        .put("lastObservedPackage", lastObservedPackage)
        .put("lastObservedAtMs", lastObservedAtMs)

    fun currentObservationRevision(): Long = observationRev.get()

    fun currentUserInputRevision(): Long = userInputRev.get()

    fun reset() {
        activeInjectionDepth.set(0)
        suppressEchoUntilMs = 0L
        acknowledgedUserRevAtObserve.set(userInputRev.get())
    }

    internal fun resetForTest() {
        observationRev.set(0L)
        userInputRev.set(0L)
        acknowledgedUserRevAtObserve.set(0L)
        activeInjectionDepth.set(0)
        suppressEchoUntilMs = 0L
        lastUserEventAtMs = 0L
        lastUserEventScope = Scope.PASSIVE.wireName
        lastUserEventPackage = ""
        lastObservedPackage = ""
        lastObservedAtMs = 0L
    }
}
