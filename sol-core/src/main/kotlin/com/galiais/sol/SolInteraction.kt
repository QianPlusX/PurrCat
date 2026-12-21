package com.galiais.sol

enum class SolAction { START, STOP, WAIT }

data class SolRuntime(val phase: SolPhase, val operation: SolOperation? = null) {
    val label get() = operation?.takeIf { it.phase == phase }?.label ?: phase.label
    val action get() = phase.action
    val maintenance get() = phase == SolPhase.BACKING_UP || phase == SolPhase.MAINTENANCE
    val busy get() = action == SolAction.WAIT && phase != SolPhase.CONNECTING && phase != SolPhase.UNKNOWN
    val idle get() = action == SolAction.START
}

enum class SolPlatform { ANDROID, WINDOWS, LINUX, MACOS }
enum class SolInput { TOUCH, PEN, MOUSE, KEYBOARD, ASSISTIVE }
enum class SolAccess { AVAILABLE, DENIED, UNSUPPORTED }
enum class SolFallback { NATIVE, MANUAL, IN_APP, STATIC, REVIEW, BLOCKED }

fun SolCapability.resolve(
    access: SolAccess,
    locked: Boolean = false,
    platform: SolPlatform? = null,
): SolFallback = when {
    locked && requiresUnlock -> SolFallback.BLOCKED
    access != SolAccess.AVAILABLE || platform != null && platform !in platforms -> fallback
    else -> SolFallback.NATIVE
}

enum class SolViewport { COMPACT, WIDE, EXPANDED, DESKTOP, ULTRA }

fun solViewport(width: Float, fontScale: Float = 1f): SolViewport {
    val logicalWidth = width / fontScale.coerceAtLeast(1f)
    return when {
        logicalWidth >= SolTokens.WIDTH_ULTRA -> SolViewport.ULTRA
        logicalWidth >= SolTokens.WIDTH_DESKTOP -> SolViewport.DESKTOP
        logicalWidth >= SolTokens.WIDTH_EXPANDED -> SolViewport.EXPANDED
        logicalWidth >= SolTokens.WIDTH_WIDE -> SolViewport.WIDE
        else -> SolViewport.COMPACT
    }
}

fun SolPlatform.primaryShortcut(ctrl: Boolean, meta: Boolean, alt: Boolean): Boolean =
    !alt && if (this == SolPlatform.MACOS) meta && !ctrl else ctrl && !meta

/** Navigation never synthesizes an activation. Home and End use the first and last enabled entry. */
fun solMoveIndex(current: Int, direction: Int, enabled: List<Boolean>): Int {
    if (enabled.isEmpty()) return -1
    val delta = if (direction < 0) -1 else 1
    var i = if (current in enabled.indices) current else if (delta < 0) 0 else -1
    repeat(enabled.size) {
        i = (i + delta + enabled.size) % enabled.size
        if (enabled[i]) return i
    }
    return -1
}

/** A request is valid only in the observed service lifetime and phase revision. */
class SolRequestGate {
    private var pending: Pair<Long, Long>? = null

    @Synchronized
    fun claim(revision: Long, now: Long): Boolean {
        val previous = pending
        if (previous != null && (previous.first > revision ||
                (previous.first == revision && now - previous.second < 5000))) return false
        pending = revision to now
        return true
    }

    @Synchronized
    fun failed(revision: Long) {
        if (pending?.first == revision) pending = null
    }
}

enum class SolHoldResult { TAP, HOLD_COMPLETED, CANCELLED }

fun resolveHold(elapsedMs: Long, completed: Boolean, releasedInside: Boolean, durationMs: Long) = when {
    completed || (releasedInside && elapsedMs >= durationMs) -> SolHoldResult.HOLD_COMPLETED
    releasedInside -> SolHoldResult.TAP
    else -> SolHoldResult.CANCELLED
}

enum class SolHaptic { CONFIRM, REJECT, SELECT, THRESHOLD, TICK, STREAM }

fun interface SolClipboard {
    /** Return only after a successful write. Failures must reach the caller. */
    suspend fun write(label: String, text: String)
}

data class SolWorkArea(val width: Int, val height: Int) {
    fun fit(frame: SolFrame): SolFrame {
        val w = frame.width.coerceIn(0, width.coerceAtLeast(0))
        val h = frame.height.coerceIn(0, height.coerceAtLeast(0))
        return SolFrame(frame.x.coerceIn(0, (width - w).coerceAtLeast(0)),
            frame.y.coerceIn(0, (height - h).coerceAtLeast(0)), w, h)
    }
}

data class SolFrame(val x: Int, val y: Int, val width: Int, val height: Int)
