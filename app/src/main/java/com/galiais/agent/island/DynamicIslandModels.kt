package com.galiais.agent.island

import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.ConversationKey

const val ISLAND_MODE_AUTO = "auto"
const val ISLAND_MODE_NATIVE = "native"
const val ISLAND_MODE_OVERLAY = "overlay"
val ISLAND_MODES = setOf(ISLAND_MODE_AUTO, ISLAND_MODE_NATIVE, ISLAND_MODE_OVERLAY)

/** 灵动岛用户配置（持久化至 AppSettings）。 */
@Immutable
data class DynamicIslandConfig(
    val enabled: Boolean = true,
    val mode: String = ISLAND_MODE_AUTO,
    val overlayFallback: Boolean = false,
    val showInForeground: Boolean = false,
    val showAgentProgress: Boolean = true,
    val showApprovalsAndQuestions: Boolean = true,
    val showCompletionToast: Boolean = true,
    /** 0 表示自动贴合顶部挖孔居中对齐，>0 表示手动指定距屏顶 dp 偏移。 */
    val overlayOffsetYDp: Int = 0,
    /** Android 11+ 系统悬浮气泡（Bubbles）：后台任务/审批可随时以系统气泡展开迷你工作窗。 */
    val bubblesEnabled: Boolean = false,
) {
    fun normalized(): DynamicIslandConfig = copy(
        mode = mode.takeIf { it in ISLAND_MODES } ?: ISLAND_MODE_AUTO,
        overlayOffsetYDp = overlayOffsetYDp.coerceIn(0, 96),
    )
}

enum class IslandRomFlavor(val displayName: String) {
    XIAOMI_HYPEROS("小米 HyperOS"),
    OPPO_COLOROS("OPPO / 一加 ColorOS"),
    VIVO_ORIGINOS("vivo / iQOO OriginOS"),
    MEIZU_FLYME("魅族 Flyme"),
    SAMSUNG_ONEUI("三星 One UI"),
    HONOR_MAGICOS("荣耀 MagicOS"),
    ANDROID_NATIVE("原生 Android"),
}

enum class EffectiveIslandBackend(val label: String) {
    ANDROID_16_LIVE_UPDATES("Android 16 实时更新"),
    XIAOMI_HYPER_ISLAND("小米超级岛 / 焦点通知"),
    MEIZU_FLYME_CAPSULE("Flyme 实况胶囊"),
    OVERLAY_FLOATING_ISLAND("悬浮灵动岛"),
    STANDARD_NOTIFICATION("标准通知栏"),
    DISABLED("已关闭"),
}

/** 当前设备的灵动岛 / 实况通知能力探测快照。 */
@Immutable
data class DynamicIslandCapabilities(
    val sdkInt: Int,
    val rom: IslandRomFlavor,
    val romVersion: String = "",
    val notificationsEnabled: Boolean = true,
    val supportsAndroid16LiveUpdates: Boolean = false,
    val canPostPromotedNotifications: Boolean = false,
    val supportsHyperOsFocus: Boolean = false,
    val hasHyperOsFocusPermission: Boolean = false,
    val supportsFlymeLive: Boolean = false,
    val canDrawOverlays: Boolean = false,
    val isPrivilegedSystemApp: Boolean = false,
) {
    /** 设备是否具备可用的系统原生灵动岛/实况通知通道。 */
    val hasReadyNativeIsland: Boolean
        get() = notificationsEnabled && (
            (supportsAndroid16LiveUpdates && canPostPromotedNotifications) ||
                (supportsHyperOsFocus && hasHyperOsFocusPermission) ||
                supportsFlymeLive
            )

    /** 设备系统本身是否支持原生灵动岛（即使尚未在系统设置中开启授权）。 */
    val hasNativeIslandProtocol: Boolean
        get() = supportsAndroid16LiveUpdates || supportsHyperOsFocus || supportsFlymeLive

    fun resolveBackend(config: DynamicIslandConfig): EffectiveIslandBackend {
        if (!config.enabled) return EffectiveIslandBackend.DISABLED
        if (config.mode == ISLAND_MODE_OVERLAY) {
            return if (canDrawOverlays) EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND
            else resolveNativeOrStandard()
        }
        val native = resolveReadyNativeBackend()
        if (native != null) return native
        if (config.mode == ISLAND_MODE_AUTO && config.overlayFallback && canDrawOverlays) {
            return EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND
        }
        return if (notificationsEnabled) EffectiveIslandBackend.STANDARD_NOTIFICATION else EffectiveIslandBackend.DISABLED
    }

    fun shouldShowOverlay(config: DynamicIslandConfig, appInForeground: Boolean, isPreview: Boolean): Boolean {
        if (!config.enabled || !canDrawOverlays) return false
        val overlaySelected = config.mode == ISLAND_MODE_OVERLAY ||
            (config.mode == ISLAND_MODE_AUTO && config.overlayFallback && !hasReadyNativeIsland)
        if (!overlaySelected) return false
        if (appInForeground && !config.showInForeground && !isPreview) return false
        return true
    }

    fun shouldPostNativeNotification(config: DynamicIslandConfig): Boolean {
        if (!config.enabled || !notificationsEnabled) return false
        if (config.mode == ISLAND_MODE_OVERLAY && canDrawOverlays) return false
        return true
    }

    private fun resolveReadyNativeBackend(): EffectiveIslandBackend? {
        if (!notificationsEnabled) return null
        return when {
            rom == IslandRomFlavor.XIAOMI_HYPEROS && supportsHyperOsFocus && hasHyperOsFocusPermission ->
                EffectiveIslandBackend.XIAOMI_HYPER_ISLAND
            supportsAndroid16LiveUpdates && canPostPromotedNotifications ->
                EffectiveIslandBackend.ANDROID_16_LIVE_UPDATES
            rom == IslandRomFlavor.MEIZU_FLYME && supportsFlymeLive ->
                EffectiveIslandBackend.MEIZU_FLYME_CAPSULE
            else -> null
        }
    }

    private fun resolveNativeOrStandard(): EffectiveIslandBackend =
        resolveReadyNativeBackend() ?: if (notificationsEnabled) EffectiveIslandBackend.STANDARD_NOTIFICATION else EffectiveIslandBackend.DISABLED

    fun diagnosticSummary(config: DynamicIslandConfig): String = when (val backend = resolveBackend(config)) {
        EffectiveIslandBackend.ANDROID_16_LIVE_UPDATES ->
            "${rom.displayName} 已启用实时更新，可在状态栏和锁屏查看进度。"
        EffectiveIslandBackend.XIAOMI_HYPER_ISLAND ->
            "${rom.displayName} 实况通知已就绪，可显示实时进度。"
        EffectiveIslandBackend.MEIZU_FLYME_CAPSULE ->
            "Flyme 实况胶囊已就绪，状态栏将自动展示实时状态。"
        EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND ->
            if (config.mode == ISLAND_MODE_OVERLAY) "已启用悬浮灵动岛，切换到后台时自动显示。"
            else "系统原生灵动岛暂不可用或未授权，已自动降级为悬浮灵动岛。"
        EffectiveIslandBackend.STANDARD_NOTIFICATION -> when {
            !notificationsEnabled -> "系统通知权限未开启，请先授予通知权限。"
            supportsAndroid16LiveUpdates && !canPostPromotedNotifications ->
                "设备支持 Android 16 实时更新，请在系统通知设置中开启「允许实时更新」以启用原生胶囊。"
            rom == IslandRomFlavor.XIAOMI_HYPEROS && !hasHyperOsFocusPermission ->
                "检测到小米 ${romVersion.ifBlank { "HyperOS" }}，当前尚未获得系统焦点通知白名单，可开启下方「悬浮灵动岛降级」获得完整胶囊体验。"
            rom in setOf(IslandRomFlavor.OPPO_COLOROS, IslandRomFlavor.VIVO_ORIGINOS, IslandRomFlavor.HONOR_MAGICOS) && !supportsAndroid16LiveUpdates ->
                "${rom.displayName} 的系统实况需要 Android 16 或更高版本。当前可使用悬浮灵动岛。"
            else -> "当前以标准高优通知呈现；开启「悬浮灵动岛降级」即可在顶部体验胶囊与展开交互。"
        }
        EffectiveIslandBackend.DISABLED ->
            if (!config.enabled) "灵动岛已关闭。" else "系统通知与悬浮窗权限均未开启。"
    }
}

enum class IslandPhase {
    IDLE,
    THINKING,
    TOOL_RUNNING,
    RESPONDING,
    APPROVAL,
    QUESTION,
    COMPLETED,
    FAILED,
}

@Immutable
data class IslandApprovalAction(
    val engineId: String,
    val requestId: String,
    val allowOnceSupported: Boolean,
    val surfaceId: String,
)

@Immutable
data class DynamicIslandState(
    val phase: IslandPhase = IslandPhase.IDLE,
    val conversationKey: ConversationKey? = null,
    val engineLabel: String = "",
    val conversationTitle: String = "",
    val chipText: String = "",
    val title: String = "",
    val subtitle: String = "",
    val startedAtMs: Long = 0L,
    val progressPercent: Int? = null,
    val stepSummary: String? = null,
    val activeTaskCount: Int = 0,
    val pendingRequestCount: Int = 0,
    val approvalAction: IslandApprovalAction? = null,
    val updatedAtMs: Long = 0L,
    val isPreview: Boolean = false,
) {
    val isActive: Boolean get() = phase != IslandPhase.IDLE
    val isOngoing: Boolean
        get() = phase in setOf(
            IslandPhase.THINKING,
            IslandPhase.TOOL_RUNNING,
            IslandPhase.RESPONDING,
            IslandPhase.APPROVAL,
            IslandPhase.QUESTION,
        )
    val isUrgent: Boolean
        get() = phase == IslandPhase.APPROVAL || phase == IslandPhase.QUESTION || phase == IslandPhase.FAILED
}

internal fun DynamicIslandState.matchesTask(current: DynamicIslandState): Boolean =
    !isPreview && !current.isPreview && conversationKey != null && conversationKey == current.conversationKey &&
        phase == current.phase && current.isOngoing && if (approvalAction != null) {
            approvalAction == current.approvalAction
        } else {
            current.approvalAction == null && startedAtMs == current.startedAtMs
        }
