package com.galiais.agent.engine.mobile

import androidx.compose.runtime.Immutable

import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import org.json.JSONArray
import org.json.JSONObject

const val MOBILE_BACKEND_AUTO = "auto"
const val MOBILE_BACKEND_ROOT = "root"
const val MOBILE_BACKEND_SHIZUKU = "shizuku"
const val MOBILE_BACKEND_ACCESSIBILITY = "accessibility"
val MOBILE_BACKEND_OPTIONS = setOf(MOBILE_BACKEND_AUTO, MOBILE_BACKEND_ROOT, MOBILE_BACKEND_SHIZUKU, MOBILE_BACKEND_ACCESSIBILITY)

const val MOBILE_SAFETY_BALANCED = "balanced"
const val MOBILE_SAFETY_STRICT = "strict"
const val MOBILE_SAFETY_UNRESTRICTED = "unrestricted"
val MOBILE_SAFETY_OPTIONS = setOf(MOBILE_SAFETY_BALANCED, MOBILE_SAFETY_STRICT, MOBILE_SAFETY_UNRESTRICTED)

const val SKYDIVE_MODE_ACT = "act"
const val SKYDIVE_MODE_GUIDE = "guide"
const val SKYDIVE_MODE_HYBRID = "hybrid"
val SKYDIVE_MODE_OPTIONS = setOf(SKYDIVE_MODE_ACT, SKYDIVE_MODE_GUIDE, SKYDIVE_MODE_HYBRID)

const val SKYDIVE_BACKEND_AUTO = "auto"
const val SKYDIVE_BACKEND_GATEWAY = "gateway_llm"
const val SKYDIVE_BACKEND_OPENAI = "openai_compatible"
const val SKYDIVE_BACKEND_CUSTOM = "custom_protocol"
val SKYDIVE_BACKEND_OPTIONS = setOf(SKYDIVE_BACKEND_AUTO, SKYDIVE_BACKEND_GATEWAY, SKYDIVE_BACKEND_OPENAI, SKYDIVE_BACKEND_CUSTOM)

const val SKYDIVE_ROLE_BOTH = "planner_and_guardian"
const val SKYDIVE_ROLE_PLANNER = "planner_only"
const val SKYDIVE_ROLE_GUARDIAN = "guardian_only"
val SKYDIVE_ROLE_OPTIONS = setOf(SKYDIVE_ROLE_BOTH, SKYDIVE_ROLE_PLANNER, SKYDIVE_ROLE_GUARDIAN)

val SKYDIVE_EFFORT_OPTIONS = setOf("xlow", "low", "medium", "high", "xhigh")

/** Skydive 决策模型绑定配置：支持绑定 PurrCat 统一网关服务商、OpenAI 兼容端点或用户自定义协议接口，支持快慢双脑协同。 */
@Immutable
data class SkydiveDecisionModelConfig(
    val enabled: Boolean = false,
    val backend: String = SKYDIVE_BACKEND_AUTO,
    val role: String = SKYDIVE_ROLE_BOTH,
    val providerId: String = "",
    val customProtocolId: String = "",
    val model: String = "",
    val endpointUrl: String = "",
    val apiKey: String = "",
    val reasoningEffort: String = "medium",
    val sendScreenshot: Boolean = true,
    val confidenceThreshold: Double = 0.72,
    val useJsonSchema: Boolean = true,
    val fallbackProviderId: String = "",
    val fallbackModel: String = "",
) {
    fun validated(): SkydiveDecisionModelConfig = copy(
        backend = backend.trim().lowercase().takeIf { it in SKYDIVE_BACKEND_OPTIONS } ?: SKYDIVE_BACKEND_AUTO,
        role = role.trim().lowercase().takeIf { it in SKYDIVE_ROLE_OPTIONS } ?: SKYDIVE_ROLE_BOTH,
        providerId = providerId.trim().take(128),
        customProtocolId = customProtocolId.trim().take(128),
        model = model.trim().take(160),
        endpointUrl = endpointUrl.trim().trimEnd('/').take(512),
        apiKey = apiKey.trim().take(512),
        reasoningEffort = reasoningEffort.trim().lowercase().takeIf { it in SKYDIVE_EFFORT_OPTIONS } ?: "medium",
        confidenceThreshold = confidenceThreshold.coerceIn(0.35, 0.99),
        fallbackProviderId = fallbackProviderId.trim().take(128),
        fallbackModel = fallbackModel.trim().take(160),
    )

    fun toJson(redactSecret: Boolean = false): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("backend", backend)
        .put("role", role)
        .put("providerId", providerId)
        .put("customProtocolId", customProtocolId)
        .put("model", model)
        .put("endpointUrl", endpointUrl)
        .put("apiKey", if (redactSecret && apiKey.isNotBlank()) "***" else apiKey)
        .put("hasApiKey", apiKey.isNotBlank())
        .put("reasoningEffort", reasoningEffort)
        .put("sendScreenshot", sendScreenshot)
        .put("confidenceThreshold", confidenceThreshold)
        .put("useJsonSchema", useJsonSchema)
        .put("fallbackProviderId", fallbackProviderId)
        .put("fallbackModel", fallbackModel)

    companion object {
        fun fromJson(obj: JSONObject?): SkydiveDecisionModelConfig {
            if (obj == null) return SkydiveDecisionModelConfig()
            return SkydiveDecisionModelConfig(
                enabled = obj.optBoolean("enabled", false),
                backend = obj.optString("backend", SKYDIVE_BACKEND_AUTO),
                role = obj.optString("role", SKYDIVE_ROLE_BOTH),
                providerId = obj.optString("providerId", ""),
                customProtocolId = obj.optString("customProtocolId", ""),
                model = obj.optString("model", ""),
                endpointUrl = obj.optString("endpointUrl", ""),
                apiKey = obj.optString("apiKey", ""),
                reasoningEffort = obj.optString("reasoningEffort", "medium"),
                sendScreenshot = obj.optBoolean("sendScreenshot", true),
                confidenceThreshold = obj.optDouble("confidenceThreshold", 0.72),
                useJsonSchema = obj.optBoolean("useJsonSchema", true),
                fallbackProviderId = obj.optString("fallbackProviderId", ""),
                fallbackModel = obj.optString("fallbackModel", ""),
            ).validated()
        }
    }
}

/** 吸收 Codex Skydive 的核心视觉交互、防抢占、9 阶段 UI 树裁剪、ClickPacing 与决策模型配置（默认关闭，需手动开启）。 */
@Immutable
data class SkydiveConfig(
    val enabled: Boolean = false,
    val defaultMode: String = SKYDIVE_MODE_ACT,
    val showVirtualCursor: Boolean = true,
    val enableGuideOverlay: Boolean = true,
    val pauseOnUserTouch: Boolean = true,
    val clickPacingConfirm: Boolean = true,
    val clickPacingTimeoutMs: Int = 12_000,
    val pruneUiTree: Boolean = true,
    val detectPrivateScreens: Boolean = true,
    val maxAutonomousSteps: Int = 16,
    val decisionModel: SkydiveDecisionModelConfig = SkydiveDecisionModelConfig(),
) {
    fun validated(): SkydiveConfig = copy(
        defaultMode = defaultMode.trim().lowercase().takeIf { it in SKYDIVE_MODE_OPTIONS } ?: SKYDIVE_MODE_ACT,
        clickPacingTimeoutMs = clickPacingTimeoutMs.coerceIn(3_000, 60_000),
        maxAutonomousSteps = maxAutonomousSteps.coerceIn(1, 64),
        decisionModel = decisionModel.validated(),
    )

    fun toJson(redactSecret: Boolean = false): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("defaultMode", defaultMode)
        .put("showVirtualCursor", showVirtualCursor)
        .put("enableGuideOverlay", enableGuideOverlay)
        .put("pauseOnUserTouch", pauseOnUserTouch)
        .put("clickPacingConfirm", clickPacingConfirm)
        .put("clickPacingTimeoutMs", clickPacingTimeoutMs)
        .put("pruneUiTree", pruneUiTree)
        .put("detectPrivateScreens", detectPrivateScreens)
        .put("maxAutonomousSteps", maxAutonomousSteps)
        .put("decisionModel", decisionModel.toJson(redactSecret))

    companion object {
        fun fromJson(obj: JSONObject?): SkydiveConfig {
            if (obj == null) return SkydiveConfig()
            return SkydiveConfig(
                enabled = obj.optBoolean("enabled", false),
                defaultMode = obj.optString("defaultMode", SKYDIVE_MODE_ACT),
                showVirtualCursor = obj.optBoolean("showVirtualCursor", true),
                enableGuideOverlay = obj.optBoolean("enableGuideOverlay", true),
                pauseOnUserTouch = obj.optBoolean("pauseOnUserTouch", true),
                clickPacingConfirm = obj.optBoolean("clickPacingConfirm", true),
                clickPacingTimeoutMs = obj.optInt("clickPacingTimeoutMs", 12_000),
                pruneUiTree = obj.optBoolean("pruneUiTree", true),
                detectPrivateScreens = obj.optBoolean("detectPrivateScreens", true),
                maxAutonomousSteps = obj.optInt("maxAutonomousSteps", 16),
                decisionModel = SkydiveDecisionModelConfig.fromJson(obj.optJSONObject("decisionModel")),
            ).validated()
        }
    }
}

enum class MobileBackendKind(val id: String, val label: String) {
    ROOT("root", "Root 原生驱动"),
    SHIZUKU("shizuku", "Shizuku"),
    ACCESSIBILITY("accessibility", "无障碍服务"),
    NONE("none", "未就绪"),
}

/** Mobile-Use 全局配置：三级后端路由、分层能力域开关、严谨安全护栏、截屏压缩参数与白名单/黑名单控制。 */
@Immutable
data class MobileUseConfig(
    val enabled: Boolean = true,
    val preferredBackend: String = MOBILE_BACKEND_AUTO,
    val safetyMode: String = MOBILE_SAFETY_BALANCED,
    val showOverlayPill: Boolean = true,
    val screenshotMaxWidth: Int = 720,
    val screenshotQuality: Int = 78,
    val customSensitivePackages: List<String> = emptyList(),
    val allowHostShell: Boolean = false,
    val allowNotifications: Boolean = false,
    val allowForeground: Boolean = false,
    /** 是否由 Shizuku 写入系统安全设置自动开启内置无障碍服务，免去手动进入系统无障碍设置页。 */
    val enableAccessibilityViaShizuku: Boolean = false,
    /** 允许自动拉起应用、浏览器和 Deep Link（chroot/Shizuku 走 am start 免手动打开）。 */
    val allowAutoLaunch: Boolean = true,
    /** 允许修改硬件与系统设置（关闭后 device 仅允许只读遥测）。 */
    val allowDeviceControl: Boolean = true,
    /** 允许高危应用管理（安装/卸载/强停/清数据/冻结/授予或撤销权限）。 */
    val allowAppManagement: Boolean = false,
    /** 允许读取短信列表、搜索短信与提取短信验证码（默认关闭，用户显式开启）。 */
    val allowSmsRead: Boolean = false,
    /** 允许直接发送短信（高危外发，默认关闭，独立于短信读取开关）。 */
    val allowSmsSend: Boolean = false,
    /** 允许读取和搜索通讯录联系人（默认关闭，用户显式开启）。 */
    val allowContacts: Boolean = false,
    /** 允许读取通话记录、查看通话状态以及拨号/通话控制（默认关闭，用户显式开启）。 */
    val allowPhoneCalls: Boolean = false,
    /** 允许访问日历日程与相册/下载/音视频媒体库（默认关闭，用户显式开启）。 */
    val allowCalendarAndMedia: Boolean = false,
    /** 允许读取设备实时定位坐标与定位状态（默认关闭，用户显式开启）。 */
    val allowLocation: Boolean = false,
    /** 允许在 Root/Shizuku 模式下仅按用户已开启的域自动授予对应 Android 权限（绝不越权授权）。 */
    val allowAutoGrantPermissions: Boolean = false,
    /** 对外发与不可逆高危操作（发短信、直拨电话、卸载/清数据、删文件、写系统设置与宿主写命令）强制二次确认。 */
    val requireConfirmHighRisk: Boolean = true,
    /** 解除内置硬限制：跳过内置密码管理器/密码框、宿主危险命令、ContentProvider 敏感关键词及外发频控（用户自定义黑名单与急停仍生效）。 */
    val bypassBuiltinGuards: Boolean = false,
    /** 可选发短信/直拨电话号码白名单；非空时硬拦截白名单之外的收件人。 */
    val allowedSmsRecipients: List<String> = emptyList(),
    /** 用户自定义完全禁止访问的应用包名黑名单（与内置密码管理器/锁屏硬拒绝合并，任何模式均不可绕过）。 */
    val blockedPackages: List<String> = emptyList(),
    /** 吸收 Codex Skydive 的屏幕引导、虚拟指针、防物理输入抢占、9 阶段 UI 树裁剪与决策模型配置。 */
    val skydive: SkydiveConfig = SkydiveConfig(),
) {
    fun validated(): MobileUseConfig {
        require(preferredBackend in MOBILE_BACKEND_OPTIONS) { "请选择有效的手机操控驱动模式" }
        require(safetyMode in MOBILE_SAFETY_OPTIONS) { "请选择有效的手机操控安全策略" }
        val cleanPkgs = customSensitivePackages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it.length <= 128 && !it.any(Char::isWhitespace) }
            .distinct()
            .take(64)
        val cleanBlocked = blockedPackages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it.length <= 128 && !it.any(Char::isWhitespace) }
            .distinct()
            .take(64)
        val cleanRecipients = allowedSmsRecipients.mapIndexed { index, raw ->
            val phone = MobileUseLogic.normalizePhoneNumber(raw)
            require(MobileUseLogic.isValidDialablePhone(phone)) { "外发号码第 ${index + 1} 项无效" }
            phone
        }.distinct()
        require(cleanRecipients.size <= 64) { "外发号码最多 64 个" }
        return copy(
            screenshotMaxWidth = screenshotMaxWidth.coerceIn(360, 1440),
            screenshotQuality = screenshotQuality.coerceIn(40, 95),
            customSensitivePackages = cleanPkgs,
            blockedPackages = cleanBlocked,
            allowedSmsRecipients = cleanRecipients,
            skydive = skydive.validated(),
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("preferredBackend", preferredBackend)
        .put("safetyMode", safetyMode)
        .put("showOverlayPill", showOverlayPill)
        .put("screenshotMaxWidth", screenshotMaxWidth)
        .put("screenshotQuality", screenshotQuality)
        .put("customSensitivePackages", JSONArray(customSensitivePackages))
        .put("allowHostShell", allowHostShell)
        .put("allowNotifications", allowNotifications)
        .put("allowForeground", allowForeground)
        .put("enableAccessibilityViaShizuku", enableAccessibilityViaShizuku)
        .put("allowAutoLaunch", allowAutoLaunch)
        .put("allowDeviceControl", allowDeviceControl)
        .put("allowAppManagement", allowAppManagement)
        .put("allowSmsRead", allowSmsRead)
        .put("allowSmsSend", allowSmsSend)
        .put("allowContacts", allowContacts)
        .put("allowPhoneCalls", allowPhoneCalls)
        .put("allowCalendarAndMedia", allowCalendarAndMedia)
        .put("allowLocation", allowLocation)
        .put("allowAutoGrantPermissions", allowAutoGrantPermissions)
        .put("requireConfirmHighRisk", requireConfirmHighRisk)
        .put("bypassBuiltinGuards", bypassBuiltinGuards)
        .put("allowedSmsRecipients", JSONArray(allowedSmsRecipients))
        .put("blockedPackages", JSONArray(blockedPackages))
        .put("skydive", skydive.toJson())

    companion object {
        private fun readStringList(obj: JSONObject, key: String): List<String> = buildList {
            val arr = obj.optJSONArray(key)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }

        fun fromJson(raw: String?): MobileUseConfig {
            if (raw.isNullOrBlank()) return MobileUseConfig()
            return try {
                val obj = JSONObject(raw)
                MobileUseConfig(
                    enabled = obj.optBoolean("enabled", true),
                    preferredBackend = obj.optString("preferredBackend", MOBILE_BACKEND_AUTO).takeIf { it in MOBILE_BACKEND_OPTIONS } ?: MOBILE_BACKEND_AUTO,
                    safetyMode = obj.optString("safetyMode", MOBILE_SAFETY_BALANCED).takeIf { it in MOBILE_SAFETY_OPTIONS } ?: MOBILE_SAFETY_BALANCED,
                    showOverlayPill = obj.optBoolean("showOverlayPill", true),
                    screenshotMaxWidth = obj.optInt("screenshotMaxWidth", 720).coerceIn(360, 1440),
                    screenshotQuality = obj.optInt("screenshotQuality", 78).coerceIn(40, 95),
                    customSensitivePackages = readStringList(obj, "customSensitivePackages"),
                    allowHostShell = obj.optBoolean("allowHostShell", false),
                    allowNotifications = obj.optBoolean("allowNotifications", false),
                    allowForeground = obj.optBoolean("allowForeground", false),
                    enableAccessibilityViaShizuku = obj.optBoolean("enableAccessibilityViaShizuku", false),
                    allowAutoLaunch = obj.optBoolean("allowAutoLaunch", true),
                    allowDeviceControl = obj.optBoolean("allowDeviceControl", true),
                    allowAppManagement = obj.optBoolean("allowAppManagement", false),
                    allowSmsRead = obj.optBoolean("allowSmsRead", false),
                    allowSmsSend = obj.optBoolean("allowSmsSend", false),
                    allowContacts = obj.optBoolean("allowContacts", false),
                    allowPhoneCalls = obj.optBoolean("allowPhoneCalls", false),
                    allowCalendarAndMedia = obj.optBoolean("allowCalendarAndMedia", false),
                    allowLocation = obj.optBoolean("allowLocation", false),
                    allowAutoGrantPermissions = obj.optBoolean("allowAutoGrantPermissions", false),
                    requireConfirmHighRisk = obj.optBoolean("requireConfirmHighRisk", true),
                    bypassBuiltinGuards = obj.optBoolean("bypassBuiltinGuards", false),
                    allowedSmsRecipients = if (obj.has("allowedSmsRecipients")) {
                        val numbers = obj.getJSONArray("allowedSmsRecipients")
                        List(numbers.length()) { numbers.getString(it).trim() }
                    } else emptyList(),
                    blockedPackages = readStringList(obj, "blockedPackages"),
                    skydive = SkydiveConfig.fromJson(obj.optJSONObject("skydive")),
                )
            } catch (_: Exception) {
                MobileUseConfig()
            }
        }
    }
}

/** 界面树中的单个可交互/可读节点（Root uiautomator 与 AccessibilityService 统一输出格式）。 */
@Immutable
data class UiTreeNode(
    val index: Int,
    val text: String = "",
    val contentDesc: String = "",
    val hintText: String = "",
    val stateDescription: String = "",
    val resourceId: String = "",
    val className: String = "",
    val packageName: String = "",
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val isPassword: Boolean = false,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        if (text.isNotEmpty()) put("text", text)
        if (contentDesc.isNotEmpty()) put("contentDesc", contentDesc)
        if (hintText.isNotEmpty()) put("hintText", hintText)
        if (stateDescription.isNotEmpty()) put("stateDescription", stateDescription)
        if (resourceId.isNotEmpty()) put("resourceId", resourceId)
        if (className.isNotEmpty()) put("className", className.substringAfterLast('.'))
        if (packageName.isNotEmpty()) put("packageName", packageName)
        put("bounds", JSONArray(listOf(left, top, right, bottom)))
        put("center", JSONArray(listOf(centerX, centerY)))
        if (clickable) put("clickable", true)
        if (longClickable) put("longClickable", true)
        if (editable) put("editable", true)
        if (scrollable) put("scrollable", true)
        if (checked) put("checked", true)
        if (selected) put("selected", true)
        if (focused) put("focused", true)
        if (!enabled) put("enabled", false)
        if (isPassword) put("isPassword", true)
    }
}

@Immutable
internal data class HostShellAccess(
    val backend: MobileBackendKind,
    val uid: Int?,
    val approvalRequired: Boolean,
    val reason: String?,
) {
    val ready get() = reason == null
    val identity: String get() = when (uid) {
        0 -> if (backend == MobileBackendKind.SHIZUKU) "Shizuku · Root" else "Root"
        2000 -> "Shizuku · Shell"
        null -> backend.label
        else -> "${backend.label} · UID $uid"
    }

    fun requireReady(): HostShellAccess {
        reason?.let { error(it) }
        check(backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
            "Android 系统命令需要 Root 或 Shizuku"
        }
        return this
    }

    fun verifyCurrent(current: HostShellAccess) {
        current.requireReady()
        check(this == current) { "Android 命令权限已变化，请重新检查 mobileStatus" }
    }

    fun toJson() = JSONObject()
        .put("scope", "android")
        .put("ready", ready)
        .put("backend", backend.id)
        .put("uid", uid ?: JSONObject.NULL)
        .put("root", uid?.let { it == 0 } ?: JSONObject.NULL)
        .put("approvalRequired", approvalRequired)
        .put("reason", reason ?: JSONObject.NULL)
}

@Immutable
data class MobileAuditEntry(
    val timestampMs: Long,
    val action: String,
    val operation: String,
    val summary: String,
    val backend: String,
    val outcome: String, // "allowed" | "denied" | "failed"
    val risk: String = "normal", // "low" | "normal" | "high"
    val durationMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestampMs", timestampMs)
        .put("action", action)
        .put("operation", operation)
        .put("summary", summary)
        .put("backend", backend)
        .put("outcome", outcome)
        .put("risk", risk)
        .put("durationMs", durationMs)
}

@Immutable
data class MobileUseStatus(
    val foreground: Boolean = false,
    val displayId: Int? = null,
    val displaySupported: Boolean = false,
    val enabled: Boolean = true,
    val activeBackend: MobileBackendKind = MobileBackendKind.NONE,
    val preferredBackend: String = MOBILE_BACKEND_AUTO,
    val safetyMode: String = MOBILE_SAFETY_BALANCED,
    val runtimeMode: String = "root",
    val rootAvailable: Boolean = false,
    val shizukuInstalled: Boolean = false,
    val shizukuAlive: Boolean = false,
    val shizukuGranted: Boolean = false,
    val shizukuUid: Int = -1,
    val accessibilityConnected: Boolean = false,
    val accessibilitySettingEnabled: Boolean = false,
    val notificationListenerConnected: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val writeSettingsGranted: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val allowHostShell: Boolean = false,
    val allowNotifications: Boolean = false,
    val allowAutoLaunch: Boolean = true,
    val allowDeviceControl: Boolean = true,
    val allowAppManagement: Boolean = false,
    val allowSmsRead: Boolean = false,
    val allowSmsSend: Boolean = false,
    val allowContacts: Boolean = false,
    val allowPhoneCalls: Boolean = false,
    val allowCalendarAndMedia: Boolean = false,
    val allowLocation: Boolean = false,
    val allowAutoGrantPermissions: Boolean = false,
    val requireConfirmHighRisk: Boolean = true,
    val bypassBuiltinGuards: Boolean = false,
    val smsReadGranted: Boolean = false,
    val smsSendGranted: Boolean = false,
    val contactsGranted: Boolean = false,
    val callLogGranted: Boolean = false,
    val callPhoneGranted: Boolean = false,
    val phoneStateGranted: Boolean = false,
    val answerCallsGranted: Boolean = false,
    val calendarGranted: Boolean = false,
    val locationGranted: Boolean = false,
    val mediaGranted: Boolean = false,
    val controlDaemonConnected: Boolean = false,
    val controlDaemonSummary: String = "",
    val emergencyStopped: Boolean = false,
    val activeActionLabel: String? = null,
    val lastActionAtMs: Long = 0L,
    val actionCount: Int = 0,
    val recentAudit: List<MobileAuditEntry> = emptyList(),
) {
    val ready get() = enabled && !emergencyStopped && activeBackend != MobileBackendKind.NONE && (foreground || displaySupported)
    val hasPrivilegedChannel get() = rootAvailable || (shizukuAlive && shizukuGranted)

    // The shell belongs to the active Android driver, regardless of the Linux runtime mode.
    internal val hostShell: HostShellAccess get() {
        val uid = when (activeBackend) {
            MobileBackendKind.ROOT -> 0.takeIf { rootAvailable }
            MobileBackendKind.SHIZUKU -> shizukuUid.takeIf { shizukuAlive && shizukuGranted && it >= 0 }
            else -> null
        }
        val reason = when {
            emergencyStopped -> "手机操控已紧急停止"
            !enabled -> "手机操控已关闭"
            !allowHostShell -> "请在「设置 → 手机操控」开启「执行系统命令」"
            activeBackend == MobileBackendKind.ACCESSIBILITY -> "无障碍服务无法执行系统命令，请检查 Root 或 Shizuku 授权"
            activeBackend == MobileBackendKind.SHIZUKU && (!shizukuAlive || !shizukuGranted) -> "Shizuku 未连接或未授权"
            activeBackend == MobileBackendKind.ROOT && !rootAvailable -> "Android Root 权限未确认"
            activeBackend == MobileBackendKind.NONE -> "请在「设置 → 手机操控」检查 Root 或 Shizuku 授权"
            else -> null
        }
        return HostShellAccess(activeBackend, uid, safetyMode != MOBILE_SAFETY_UNRESTRICTED, reason)
    }

    /** 各能力域实时可用性矩阵（清晰区分 chroot Root、Shizuku 与 PRoot 原生权限支持边界）。 */
    fun capabilitiesJson(): JSONObject {
        fun cap(ready: Boolean, mode: String, toggleOn: Boolean, reason: String? = null): JSONObject = JSONObject()
            .put("ready", ready)
            .put("mode", mode)
            .put("enabled", toggleOn)
            .put("reason", reason ?: JSONObject.NULL)

        val active = enabled && !emergencyStopped
        val priv = hasPrivilegedChannel
        val autoLaunchReady = active && allowAutoLaunch && (foreground || displaySupported)
        val autoLaunchMode = when {
            rootAvailable -> "root_am_start"
            shizukuAlive && shizukuGranted -> "shizuku_am_start"
            else -> "android_intent"
        }
        val smsReadReady = active && allowSmsRead && (smsReadGranted || priv)
        val smsReadMode = when {
            smsReadGranted -> "content_resolver"
            rootAvailable -> "root_content_provider"
            shizukuAlive && shizukuGranted -> "shizuku_content_provider"
            else -> "permission_required"
        }
        val smsSendReady = active && allowSmsSend && (smsSendGranted || (priv && allowAutoGrantPermissions))
        val smsSendMode = when {
            smsSendGranted -> "sms_manager"
            priv && allowAutoGrantPermissions -> "privileged_auto_grant"
            priv -> "grant_required"
            else -> "permission_or_draft"
        }
        val contactsReady = active && allowContacts && (contactsGranted || priv)
        val contactsMode = when {
            contactsGranted -> "content_resolver"
            rootAvailable -> "root_content_provider"
            shizukuAlive && shizukuGranted -> "shizuku_content_provider"
            else -> "permission_required"
        }
        val callLogReady = active && allowPhoneCalls && (callLogGranted || priv)
        val directCallReady = active && allowPhoneCalls && (callPhoneGranted || priv)
        val calendarReady = active && allowCalendarAndMedia && (calendarGranted || priv)
        val mediaReady = active && allowCalendarAndMedia && (mediaGranted || priv)
        val locationReady = active && allowLocation && (locationGranted || priv)
        val appMgmtReady = active && allowAppManagement && (priv || foreground)
        val deviceReady = active && allowDeviceControl && (priv || foreground)
        val notifReady = active && allowNotifications && notificationListenerConnected

        return JSONObject()
            .put("uiAutomation", cap(ready, activeBackend.id, enabled, if (ready) null else "需要开启手机操控并授权驱动"))
            .put("virtualDisplay", cap(active && displaySupported, if (displaySupported) activeBackend.id else "unsupported", !foreground, if (displaySupported) null else "需要 Android 14+ 且授权 Root 或 Shizuku"))
            .put("autoLaunch", cap(autoLaunchReady, autoLaunchMode, allowAutoLaunch, when {
                !allowAutoLaunch -> "请在「设置 → 手机操控」开启「自动启动应用与浏览器」"
                !foreground && !displaySupported -> "独立副屏不可用，可在「作用屏幕」中选择主屏"
                else -> null
            }))
            .put("smsRead", cap(smsReadReady, smsReadMode, allowSmsRead, when {
                !allowSmsRead -> "请在「设置 → 手机操控」开启「读取短信」"
                !smsReadGranted && !priv -> "缺少短信读取权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("smsSend", cap(smsSendReady, smsSendMode, allowSmsSend, when {
                !allowSmsSend -> "请在「设置 → 手机操控」开启「发送短信」"
                !smsSendGranted && !(priv && allowAutoGrantPermissions) -> "缺少发送短信权限，请先授予权限或开启「自动授予已开能力权限」"
                else -> null
            }).put("confirmRequired", requireConfirmHighRisk || safetyMode != MOBILE_SAFETY_UNRESTRICTED))
            .put("contacts", cap(contactsReady, contactsMode, allowContacts, when {
                !allowContacts -> "请在「设置 → 手机操控」开启「通讯录管理」"
                !contactsGranted && !priv -> "缺少通讯录权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("phoneCallLog", cap(callLogReady, if (callLogGranted) "content_resolver" else if (priv) "privileged_content_provider" else "permission_required", allowPhoneCalls, when {
                !allowPhoneCalls -> "请在「设置 → 手机操控」开启「通话记录与拨号」"
                !callLogGranted && !priv -> "缺少通话记录权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("phoneDirectCall", cap(directCallReady, if (callPhoneGranted) "action_call" else if (priv) "privileged_am_call" else "dial_fallback", allowPhoneCalls, when {
                !allowPhoneCalls -> "请在「设置 → 手机操控」开启「通话记录与拨号」"
                !callPhoneGranted && !priv -> "未授权直接拨号，仅支持预填拨号盘"
                else -> null
            }).put("confirmRequired", requireConfirmHighRisk || safetyMode != MOBILE_SAFETY_UNRESTRICTED))
            .put("calendar", cap(calendarReady, if (calendarGranted) "content_resolver" else if (priv) "privileged_content_provider" else "permission_required", allowCalendarAndMedia, when {
                !allowCalendarAndMedia -> "请在「设置 → 手机操控」开启「日历与媒体库」"
                !calendarGranted && !priv -> "缺少日历权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("mediaLibrary", cap(mediaReady, if (mediaGranted) "media_store" else if (priv) "privileged_content_provider" else "permission_required", allowCalendarAndMedia, when {
                !allowCalendarAndMedia -> "请在「设置 → 手机操控」开启「日历与媒体库」"
                !mediaGranted && !priv -> "缺少媒体读取权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("location", cap(locationReady, if (locationGranted) "location_manager" else if (priv) "privileged_dumpsys" else "permission_required", allowLocation, when {
                !allowLocation -> "请在「设置 → 手机操控」开启「读取设备定位」"
                !locationGranted && !priv -> "缺少定位权限，请在「设置 → 手机操控」授予"
                else -> null
            }))
            .put("notifications", cap(notifReady, if (notifReady) "notification_listener" else if (notificationListenerEnabled) "rebinding" else "disabled", allowNotifications, when {
                !allowNotifications -> "请在「设置 → 手机操控」开启「读取与回复通知」"
                !notificationListenerConnected && notificationListenerEnabled -> "已授权通知使用权，等待系统重新绑定服务"
                !notificationListenerConnected -> "尚未开启系统通知使用权"
                else -> null
            }))
            .put("deviceControl", cap(deviceReady, if (priv) "privileged_full" else if (writeSettingsGranted) "native_write_settings" else "native_basic_and_panel", allowDeviceControl, if (!allowDeviceControl) "仅限只读设备遥测" else null))
            .put("appManagement", cap(appMgmtReady, if (priv) "privileged_pm_silent" else "android_system_ui", allowAppManagement, if (!allowAppManagement) "请在「设置 → 手机操控」开启「应用生命周期管理」" else null))
            .put("hostShell", hostShell.toJson())
    }

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("ready", ready)
        .put("controlMode", if (foreground) "foreground" else "background")
        .put("displayId", displayId ?: JSONObject.NULL)
        .put("hostShell", hostShell.toJson())
        .put("capabilities", capabilitiesJson())
        .put("activeBackend", activeBackend.id)
        .put("activeBackendLabel", activeBackend.label)
        .put("preferredBackend", preferredBackend)
        .put("safetyMode", safetyMode)
        .put("runtimeMode", runtimeMode)
        .put("rootAvailable", rootAvailable)
        .put("shizukuInstalled", shizukuInstalled)
        .put("shizukuAlive", shizukuAlive)
        .put("shizukuGranted", shizukuGranted)
        .put("shizukuUid", shizukuUid)
        .put("accessibilityConnected", accessibilityConnected)
        .put("accessibilitySettingEnabled", accessibilitySettingEnabled)
        .put("notificationListenerConnected", notificationListenerConnected)
        .put("notificationListenerEnabled", notificationListenerEnabled)
        .put("writeSettingsGranted", writeSettingsGranted)
        .put("overlayPermissionGranted", overlayPermissionGranted)
        .put("allowHostShell", allowHostShell)
        .put("allowNotifications", allowNotifications)
        .put("allowAutoLaunch", allowAutoLaunch)
        .put("allowDeviceControl", allowDeviceControl)
        .put("allowAppManagement", allowAppManagement)
        .put("allowSmsRead", allowSmsRead)
        .put("allowSmsSend", allowSmsSend)
        .put("allowContacts", allowContacts)
        .put("allowPhoneCalls", allowPhoneCalls)
        .put("allowCalendarAndMedia", allowCalendarAndMedia)
        .put("allowLocation", allowLocation)
        .put("allowAutoGrantPermissions", allowAutoGrantPermissions)
        .put("requireConfirmHighRisk", requireConfirmHighRisk)
        .put("bypassBuiltinGuards", bypassBuiltinGuards)
        .put("permissions", JSONObject()
            .put("readSms", smsReadGranted)
            .put("sendSms", smsSendGranted)
            .put("readContacts", contactsGranted)
            .put("readCallLog", callLogGranted)
            .put("callPhone", callPhoneGranted)
            .put("readPhoneState", phoneStateGranted)
            .put("answerPhoneCalls", answerCallsGranted)
            .put("calendar", calendarGranted)
            .put("location", locationGranted)
            .put("media", mediaGranted))
        .put("controlDaemonConnected", controlDaemonConnected)
        .put("controlDaemonSummary", controlDaemonSummary)
        .put("emergencyStopped", emergencyStopped)
        .put("activeActionLabel", activeActionLabel ?: JSONObject.NULL)
        .put("lastActionAtMs", lastActionAtMs)
        .put("actionCount", actionCount)
        .put("recentAudit", JSONArray().apply { recentAudit.take(20).forEach { put(it.toJson()) } })
}

/** 纯 JVM 可测试的 Mobile-Use 核心逻辑：双后端路由、XML 节点解析、元素匹配、敏感包拦截与按键映射。 */
object MobileUseLogic {
    private val DEFAULT_SENSITIVE_EXACT = setOf(
        "com.eg.android.alipaygphone",
        "com.unionpay",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "me.bmax.apatch",
        "com.google.android.apps.walletnfcrel",
        "com.paypal.android.p2pmobile",
    )

    private val DEFAULT_SENSITIVE_KEYWORDS = listOf(
        "bank", "wallet", "pay", "alipay", "icbc", "cmb", "ccb", "abchina", "boc",
        "packageinstaller", "permissioncontroller", "biometric", "credential", "keystore", "authenticator",
    )

    /** 硬拒绝列表（对齐 Antigravity appTiers）：密码管理器、身份验证器、锁屏/生物识别与宿主自身，任何安全模式下均不可自动注入输入/点击。 */
    private val HARD_DENY_PACKAGES = setOf(
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "io.enpass.app",
        "proton.android.pass",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.android.systemui.keyguard",
        "com.android.settings.biometrics",
    )

    fun isHardDeniedPackage(
        pkg: String,
        userBlockedPackages: List<String> = emptyList(),
        bypassBuiltinGuards: Boolean = false,
    ): Boolean {
        val clean = pkg.trim().lowercase()
        if (clean.isEmpty()) return false
        if (!bypassBuiltinGuards && HARD_DENY_PACKAGES.any { clean == it || clean.startsWith("$it.") }) return true
        return userBlockedPackages.any { blocked ->
            val b = blocked.trim().lowercase()
            b.isNotEmpty() && (clean == b || clean.startsWith("$b."))
        }
    }

    /** 规范化手机号/短号（保留首位 +、数字与 *#，去除空格、横杠与括号）。 */
    fun normalizePhoneNumber(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || s.any { it == '\n' || it == '\r' || it == '\u0000' }) return ""
        val sb = StringBuilder(s.length)
        for ((idx, ch) in s.withIndex()) {
            when {
                ch == '+' && idx == 0 -> sb.append(ch)
                ch in '0'..'9' || ch == '*' || ch == '#' -> sb.append(ch)
                ch in setOf(' ', '-', '(', ')', '.') -> Unit
                else -> return ""
            }
        }
        return sb.toString()
    }

    fun isValidDialablePhone(raw: String): Boolean {
        val norm = normalizePhoneNumber(raw)
        if (norm.isEmpty()) return false
        val digits = norm.count(Char::isDigit)
        return digits in 3..20 && norm.length <= 24
    }

    private val mainlandMobile = Regex("1[3-9][0-9]{9}")

    private fun canonicalRecipient(number: String): String {
        val phone = normalizePhoneNumber(number)
        return if (mainlandMobile.matches(phone)) "+86$phone" else phone
    }

    fun isRecipientAllowed(phone: String, whitelist: List<String>): Boolean {
        if (!isValidDialablePhone(phone)) return false
        if (whitelist.isEmpty()) return true
        if (whitelist.size > 64 || !whitelist.all(::isValidDialablePhone)) return false
        val target = canonicalRecipient(phone)
        return whitelist.any { canonicalRecipient(it) == target }
    }

    fun maskPhoneForDisplay(phone: String): String {
        val norm = normalizePhoneNumber(phone).ifEmpty { phone.trim() }
        if (norm.length <= 6) return norm
        return norm.take(3) + "****" + norm.takeLast(minOf(4, norm.length - 3))
    }

    /**
     * 解析 Android `content query` 输出行（`Row: N key1=val1, key2=val2`），
     * 按已知字段列表反向切分，避免正文中出现逗号或等号导致错位。
     */
    fun parseContentQueryRows(output: String, columns: List<String>): List<Map<String, String>> {
        if (output.isBlank() || columns.isEmpty()) return emptyList()
        val rows = ArrayList<Map<String, String>>()
        val rowStarts = Regex("""(?m)^Row:\s*\d+\s+""").findAll(output).toList()
        if (rowStarts.isEmpty()) return emptyList()
        for ((i, m) in rowStarts.withIndex()) {
            val start = m.range.last + 1
            val end = rowStarts.getOrNull(i + 1)?.range?.first ?: output.length
            val chunk = output.substring(start, end).trimEnd('\r', '\n')
            val map = LinkedHashMap<String, String>(columns.size)
            val positions = ArrayList<Pair<Int, String>>(columns.size)
            var searchFrom = 0
            for (col in columns) {
                val needle = if (positions.isEmpty()) "$col=" else ", $col="
                val idx = chunk.indexOf(needle, startIndex = searchFrom)
                if (idx >= 0) {
                    val valueStart = idx + needle.length
                    positions += (idx to col)
                    searchFrom = valueStart
                }
            }
            for ((pIdx, pair) in positions.withIndex()) {
                val (keyPos, col) = pair
                val prefixLen = if (pIdx == 0) col.length + 1 else col.length + 3 // ", col="
                val valStart = keyPos + prefixLen
                val valEnd = positions.getOrNull(pIdx + 1)?.first ?: chunk.length
                val rawVal = if (valStart <= valEnd) chunk.substring(valStart, valEnd) else ""
                map[col] = if (rawVal == "NULL") "" else rawVal
            }
            if (map.isNotEmpty()) rows += map
        }
        return rows
    }

    private val BOUNDS_RE = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
    private val NODE_TAG_RE = Regex("""<node\b([^>]+)/?>""")
    private val ATTR_RE = Regex("""([a-zA-Z0-9_:-]+)="([^"]*)"""")

    /**
     * 三级后端自动路由策略（Root > Shizuku > Accessibility）：
     * - `root` 偏好：仅在 Root 可用时使用 Root；
     * - `shizuku` 偏好：仅在 Shizuku 就绪时使用 Shizuku；
     * - `accessibility` 偏好：仅在无障碍就绪时使用无障碍；
     * - `auto`（默认）：
     *   - 免 Root PRoot 模式：优先 Shizuku（shell 级免 Root 能力）→ 无障碍服务 → Root（若设备恰巧已 Root）；
     *   - Root chroot 模式：优先常驻 Root 原生驱动 → Shizuku → 无障碍服务。
     */
    fun resolveBackend(
        preferred: String,
        runtimeMode: String,
        rootAvailable: Boolean,
        accessibilityReady: Boolean,
        shizukuReady: Boolean = false,
        needsIndependentDisplay: Boolean = false,
    ): MobileBackendKind = when (preferred) {
        MOBILE_BACKEND_ROOT -> if (rootAvailable) MobileBackendKind.ROOT else MobileBackendKind.NONE
        MOBILE_BACKEND_SHIZUKU -> if (shizukuReady) MobileBackendKind.SHIZUKU else MobileBackendKind.NONE
        MOBILE_BACKEND_ACCESSIBILITY -> if (accessibilityReady) MobileBackendKind.ACCESSIBILITY else MobileBackendKind.NONE
        else -> if (runtimeMode == RUNTIME_MODE_PROOT) {
            when {
                shizukuReady -> MobileBackendKind.SHIZUKU
                needsIndependentDisplay && rootAvailable -> MobileBackendKind.ROOT
                accessibilityReady -> MobileBackendKind.ACCESSIBILITY
                rootAvailable -> MobileBackendKind.ROOT
                else -> MobileBackendKind.NONE
            }
        } else {
            when {
                rootAvailable -> MobileBackendKind.ROOT
                shizukuReady -> MobileBackendKind.SHIZUKU
                accessibilityReady -> MobileBackendKind.ACCESSIBILITY
                else -> MobileBackendKind.NONE
            }
        }
    }

    /** WMS window identities for polling on devices without an accessibility connection. */
    internal fun windowScopeFromDump(dump: String, displayId: Int): Set<Pair<Int, String>> {
        val header = Regex("""(?m)^\s*Window #\d+ Window\{([0-9a-fA-F]{1,8})\b[^\n]*:""")
        val headers = header.findAll(dump).toList()
        val windows = mutableSetOf<Pair<Int, String>>()
        for ((index, match) in headers.withIndex()) {
            val block = dump.substring(match.range.last + 1, headers.getOrNull(index + 1)?.range?.first ?: dump.length)
            val screen = Regex("""\bmDisplayId=(\d+)""").find(block)?.groupValues?.get(1)?.toIntOrNull()
            check(screen != null) { "无法核验窗口所在屏幕" }
            if (screen != displayId) continue
            val surface = Regex("""\bmHasSurface=(true|false)\b""").find(block)?.groupValues?.get(1)
            check(surface != null) { "无法核验窗口可见范围" }
            if (surface == "false") continue
            val pkg = Regex("""\bpackage=([a-zA-Z0-9_.]+)\b""").find(block)?.groupValues?.get(1)
            check(!pkg.isNullOrEmpty()) { "无法核验窗口包名" }
            windows += match.groupValues[1].toLong(16).toInt() to pkg
        }
        check(windows.isNotEmpty()) { "无法确认屏幕上的窗口集合" }
        return windows
    }

    internal fun isUnknownPackage(pkg: String?): Boolean =
        pkg.isNullOrBlank() || pkg.trim().equals("unknown", true) || pkg.trim().equals("null", true)

    fun isSensitivePackage(pkg: String?, customPackages: List<String> = emptyList()): Boolean {
        val clean = pkg?.trim()?.lowercase().orEmpty()
        if (isUnknownPackage(clean)) return true
        if (clean in DEFAULT_SENSITIVE_EXACT) return true
        if (customPackages.any { it.trim().equals(clean, ignoreCase = true) }) return true
        // 避免误伤 Galiais 自身或普通系统启动器
        if (clean == "com.galiais.agent" || clean.contains("launcher")) return false
        return DEFAULT_SENSITIVE_KEYWORDS.any { kw -> clean.contains(kw) }
    }

    fun decodeXmlEntities(raw: String): String = raw
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    /** 解析 `uiautomator dump` 输出的 XML 为精简结构化节点列表，过滤空容器节点以节省模型上下文 Token。 */
    fun parseUiAutomatorXml(xml: String, maxNodes: Int = 160): List<UiTreeNode> {
        if (xml.isBlank()) return emptyList()
        val result = ArrayList<UiTreeNode>(minOf(maxNodes, 128))
        var idx = 0
        for (match in NODE_TAG_RE.findAll(xml)) {
            if (result.size >= maxNodes) break
            val attrText = match.groupValues[1]
            val attrs = HashMap<String, String>(16)
            for (am in ATTR_RE.findAll(attrText)) {
                attrs[am.groupValues[1]] = decodeXmlEntities(am.groupValues[2])
            }
            val boundsRaw = attrs["bounds"].orEmpty()
            val bm = BOUNDS_RE.find(boundsRaw) ?: continue
            val l = bm.groupValues[1].toIntOrNull() ?: 0
            val t = bm.groupValues[2].toIntOrNull() ?: 0
            val r = bm.groupValues[3].toIntOrNull() ?: 0
            val b = bm.groupValues[4].toIntOrNull() ?: 0
            if (r <= l || b <= t) continue
            val text = attrs["text"].orEmpty().trim()
            val desc = attrs["content-desc"].orEmpty().trim()
            val resId = attrs["resource-id"].orEmpty().trim()
            val cls = attrs["class"].orEmpty().trim()
            val pkg = attrs["package"].orEmpty().trim()
            val clickable = attrs["clickable"] == "true"
            val scrollable = attrs["scrollable"] == "true"
            val editable = cls.contains("EditText", ignoreCase = true) || attrs["editable"] == "true"
            val checked = attrs["checked"] == "true"
            val focused = attrs["focused"] == "true"
            val enabled = attrs["enabled"] != "false"
            // 跳过既无文本/描述又不可交互的纯布局壳节点
            if (text.isEmpty() && desc.isEmpty() && !clickable && !editable && !scrollable && !focused) continue
            result += UiTreeNode(
                index = idx++,
                text = text.take(160),
                contentDesc = desc.take(160),
                resourceId = resId.substringAfterLast('/'),
                className = cls,
                packageName = pkg,
                left = l,
                top = t,
                right = r,
                bottom = b,
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                checked = checked,
                focused = focused,
                enabled = enabled,
            )
        }
        return result
    }

    /** 按文本、描述、输入提示 hintText、resourceId 或类名定位匹配节点（优先精确匹配，其次子串忽略大小写）。 */
    fun findMatchingNodes(
        nodes: List<UiTreeNode>,
        text: String? = null,
        contentDesc: String? = null,
        resourceId: String? = null,
        className: String? = null,
        hintText: String? = null,
    ): List<UiTreeNode> {
        val qText = text?.trim()?.takeIf { it.isNotEmpty() }
        val qDesc = contentDesc?.trim()?.takeIf { it.isNotEmpty() }
        val qRes = resourceId?.trim()?.takeIf { it.isNotEmpty() }
        val qCls = className?.trim()?.takeIf { it.isNotEmpty() }
        val qHint = hintText?.trim()?.takeIf { it.isNotEmpty() }
        if (qText == null && qDesc == null && qRes == null && qCls == null && qHint == null) return emptyList()

        fun matches(node: UiTreeNode, exact: Boolean): Boolean {
            if (qText != null) {
                val ok = if (exact) {
                    node.text.equals(qText, ignoreCase = true) ||
                        node.contentDesc.equals(qText, ignoreCase = true) ||
                        node.hintText.equals(qText, ignoreCase = true)
                } else {
                    node.text.contains(qText, ignoreCase = true) ||
                        node.contentDesc.contains(qText, ignoreCase = true) ||
                        node.hintText.contains(qText, ignoreCase = true)
                }
                if (!ok) return false
            }
            if (qDesc != null) {
                val ok = if (exact) node.contentDesc.equals(qDesc, ignoreCase = true)
                else node.contentDesc.contains(qDesc, ignoreCase = true)
                if (!ok) return false
            }
            if (qHint != null) {
                val ok = if (exact) node.hintText.equals(qHint, ignoreCase = true)
                else node.hintText.contains(qHint, ignoreCase = true)
                if (!ok) return false
            }
            if (qRes != null) {
                val ok = if (exact) node.resourceId.equals(qRes, ignoreCase = true)
                else node.resourceId.contains(qRes, ignoreCase = true)
                if (!ok) return false
            }
            if (qCls != null) {
                val ok = node.className.contains(qCls, ignoreCase = true)
                if (!ok) return false
            }
            return true
        }

        val exactHits = nodes.filter { matches(it, exact = true) }
        return exactHits.ifEmpty { nodes.filter { matches(it, exact = false) } }
    }

    /** 根据屏幕分辨率与语义方向计算起止滑动坐标 `[x1, y1, x2, y2]`（手指滑动方向）。 */
    fun computeSwipeCoords(
        direction: String,
        screenWidth: Int,
        screenHeight: Int,
        distanceRatio: Float = 0.48f,
    ): IntArray {
        val w = screenWidth.coerceAtLeast(320)
        val h = screenHeight.coerceAtLeast(480)
        val ratio = distanceRatio.coerceIn(0.15f, 0.85f)
        val cx = w / 2
        val cy = h / 2
        val dy = (h * ratio / 2f).toInt()
        val dx = (w * ratio / 2f).toInt()
        return when (direction.trim().lowercase()) {
            "up", "scroll_down" -> intArrayOf(cx, (cy + dy).coerceAtMost(h - 40), cx, (cy - dy).coerceAtLeast(40))
            "down", "scroll_up" -> intArrayOf(cx, (cy - dy).coerceAtLeast(40), cx, (cy + dy).coerceAtMost(h - 40))
            "left", "scroll_right" -> intArrayOf((cx + dx).coerceAtMost(w - 30), cy, (cx - dx).coerceAtLeast(30), cy)
            "right", "scroll_left" -> intArrayOf((cx - dx).coerceAtLeast(30), cy, (cx + dx).coerceAtMost(w - 30), cy)
            else -> throw IllegalArgumentException("不支持的滑动方向：$direction。可选 up / down / left / right")
        }
    }

    fun normalizeKeyName(raw: String): String {
        val clean = raw.trim().lowercase().removePrefix("keycode_")
        return when (clean) {
            "back", "go_back" -> "back"
            "home" -> "home"
            "recents", "recent", "app_switch", "overview" -> "recents"
            "notifications", "notification" -> "notifications"
            "quick_settings", "quicksettings" -> "quick_settings"
            "enter", "return", "dpad_center" -> "enter"
            "del", "delete", "backspace" -> "delete"
            "tab" -> "tab"
            "esc", "escape" -> "escape"
            "space" -> "space"
            "volume_up", "vol_up" -> "volume_up"
            "volume_down", "vol_down" -> "volume_down"
            "power", "lock", "lock_screen" -> "power"
            "paste" -> "paste"
            "screenshot", "sysrq" -> "screenshot"
            else -> clean
        }
    }

    fun toAndroidKeyCode(canonicalKey: String): Int? = when (normalizeKeyName(canonicalKey)) {
        "back" -> 4
        "home" -> 3
        "recents" -> 187
        "enter" -> 66
        "delete" -> 67
        "tab" -> 61
        "escape" -> 111
        "space" -> 62
        "volume_up" -> 24
        "volume_down" -> 25
        "volume_mute" -> 164
        "power" -> 26
        "wakeup" -> 224
        "sleep" -> 223
        "paste" -> 279
        "copy" -> 278
        "cut" -> 277
        "media_play_pause" -> 85
        "media_next" -> 87
        "media_previous" -> 88
        "screenshot" -> 120
        else -> canonicalKey.toIntOrNull()?.takeIf { it in 1..400 }
    }

    private val OTP_KEYWORD_RE = Regex(
        """(?:验证码|校验码|动态码|确认码|登录码|安全码|verification\s*code|otp|passcode|security\s*code|auth\s*code)[^0-9]{0,14}\b([0-9]{4,8})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val OTP_REVERSE_RE = Regex(
        """\b([0-9]{4,8})\b[^0-9]{0,16}(?:为您的验证码|是您的验证码|验证码|verification\s*code|otp)""",
        RegexOption.IGNORE_CASE,
    )

    /** 从通知标题/正文中提取 4–8 位短信或应用验证码。 */
    fun extractOtpCode(text: String): String? {
        if (text.isBlank()) return null
        OTP_KEYWORD_RE.find(text)?.let { return it.groupValues[1] }
        OTP_REVERSE_RE.find(text)?.let { return it.groupValues[1] }
        return null
    }

    /** 筛选适合在截屏上叠加 Set-of-Mark 编号框的代表性交互/文本节点（去重重叠框）。 */
    fun filterInteractiveNodesForSoM(nodes: List<UiTreeNode>, maxLabels: Int = 45): List<UiTreeNode> {
        val out = ArrayList<UiTreeNode>(minOf(nodes.size, maxLabels))
        for (n in nodes) {
            if (out.size >= maxLabels) break
            if (n.width < 12 || n.height < 12) continue
            val meaningful = n.clickable || n.editable || n.scrollable || n.text.isNotEmpty() || n.contentDesc.isNotEmpty()
            if (!meaningful) continue
            val duplicate = out.any { prev ->
                kotlin.math.abs(prev.centerX - n.centerX) <= 10 &&
                    kotlin.math.abs(prev.centerY - n.centerY) <= 10 &&
                    kotlin.math.abs(prev.width - n.width) <= 24 &&
                    kotlin.math.abs(prev.height - n.height) <= 24
            }
            if (!duplicate) out += n
        }
        return out
    }

    /** 计算双指缩放起止坐标：返回 2 条路径 `[[x1s,y1s,x1e,y1e], [x2s,y2s,x2e,y2e]]`。 */
    fun computePinchCoords(
        cx: Int,
        cy: Int,
        startDistancePx: Int,
        endDistancePx: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): Array<IntArray> {
        val w = screenWidth.coerceAtLeast(320)
        val h = screenHeight.coerceAtLeast(480)
        val r0 = (startDistancePx / 2).coerceIn(20, minOf(w, h) / 2 - 20)
        val r1 = (endDistancePx / 2).coerceIn(20, minOf(w, h) / 2 - 20)
        val clampX = { v: Int -> v.coerceIn(16, w - 16) }
        val clampY = { v: Int -> v.coerceIn(16, h - 16) }
        return arrayOf(
            intArrayOf(clampX(cx - r0), clampY(cy - r0 / 2), clampX(cx - r1), clampY(cy - r1 / 2)),
            intArrayOf(clampX(cx + r0), clampY(cy + r0 / 2), clampX(cx + r1), clampY(cy + r1 / 2)),
        )
    }

    private val HOST_BLOCK_PATTERNS = listOf(
        Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+/(?:\s|$|\*)""") to "禁止根目录递归强删",
        Regex("""\bdd\b[^\n]*\bof=/dev/block/""") to "禁止直接写入底层块设备分区",
        Regex("""\b(?:mkfs|mke2fs|fastboot|flash_image)\b""") to "禁止格式化或刷写底层分区",
        Regex("""\breboot\s+(?:bootloader|recovery|edl)\b""") to "禁止自动重启至刷机/恢复模式",
    )

    fun hostCommand(params: JSONObject, bypassBuiltinGuards: Boolean = false): String {
        val command = (params.opt("command") as? String)?.trim().orEmpty()
        require(command.isNotEmpty()) { "mobileHost 需要 params.command，例如 {\"operation\":\"shell\",\"command\":\"id\"}" }
        checkDangerousHostCommand(command, bypassBuiltinGuards = bypassBuiltinGuards)?.let { error(it) }
        return command
    }

    /** 拦截可能导致变砖或不可逆清盘的极端破坏性宿主命令（用户开启解除内置硬限制后跳过）。 */
    fun checkDangerousHostCommand(cmd: String, bypassBuiltinGuards: Boolean = false): String? {
        val s = cmd.trim()
        if (s.isEmpty()) return "宿主命令不能为空"
        if (bypassBuiltinGuards) return null
        for ((re, reason) in HOST_BLOCK_PATTERNS) {
            if (re.containsMatchIn(s)) return "安全护栏拦截：$reason"
        }
        return null
    }

    fun parseInputMethodShown(dumpsysOutput: String): Boolean =
        MainDisplayIme.inputMethodVisible(dumpsysOutput) == true

    // Even an accessibility click on a button can open a new editor. Only reads are exempt.
    fun mayDisruptMainDisplayImeOnSecondary(action: String, operation: String = ""): Boolean =
        when (action.trim().lowercase()) {
            "screenshot", "ui_tree" -> false
            "app" -> operation.trim().lowercase() != "foreground"
            else -> true
        }

    /** A single hidden sample during an IME transition must not release pending input. */
    suspend fun waitUntilMainImeIdle(
        timeoutMs: Long = 12_000L,
        pollIntervalMs: Long = 250L,
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        isImeVisible: suspend () -> Boolean?,
        onCheckActive: () -> Unit = {},
        sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        onWaiting: () -> Unit = {},
    ): Boolean {
        val started = nowMs()
        var waiting = false
        var previouslyHidden = false
        while (true) {
            onCheckActive()
            val visible = isImeVisible()
            onCheckActive()
            val remaining = timeoutMs - (nowMs() - started)
            if (remaining < 0L) return false
            if (visible == false && (!waiting || previouslyHidden)) return true
            if (remaining == 0L) return false
            previouslyHidden = visible == false
            if (!waiting) {
                waiting = true
                onWaiting()
            }
            sleep(minOf(pollIntervalMs.coerceAtLeast(25L), remaining))
        }
    }
}


/**
 * 移动端增量无障碍 UI 树 Diff 引擎（对齐 Antigravity AxBaselineStore）：
 * 维护最近 16 个页面的 LRU 基线，满足 5 重安全降级阈值时仅返回 added/changed/removed 紧凑增量，大幅节省视觉/UI 树 Token。
 */
class MobileUiTreeDiff(
    private val maxBaselines: Int = 16,
    private val maxNodeSwingRatio: Double = 0.60,
    private val maxDiffNodes: Int = 120,
    private val maxDiffBytesRatio: Double = 0.65,
    private val ttlMs: Long = 10 * 60_000L,
) {
    @Immutable
    private data class Baseline(
        val id: String,
        val capturedAtMs: Long,
        val byKey: Map<String, UiTreeNode>,
        val fpByKey: Map<String, String>,
    )

    private val baselines = LinkedHashMap<String, Baseline>(maxBaselines + 1, 0.75f, true)

    private fun stableKey(node: UiTreeNode): String =
        "${node.resourceId}|${node.className.substringAfterLast('.')}|${node.index}"

    private fun fingerprint(node: UiTreeNode): String =
        "${node.text}|${node.contentDesc}|${node.hintText}|${node.stateDescription}|${node.left},${node.top},${node.right},${node.bottom}|${node.clickable}|${node.editable}|${node.checked}|${node.selected}|${node.focused}|${node.enabled}|${node.isPassword}"

    @Synchronized
    fun clear() {
        baselines.clear()
    }

    @Synchronized
    fun diffOrFull(
        scopeKey: String,
        nodes: List<UiTreeNode>,
        forceFull: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): JSONObject {
        val key = scopeKey.ifBlank { "default" }
        val byKey = LinkedHashMap<String, UiTreeNode>(nodes.size)
        val fpByKey = LinkedHashMap<String, String>(nodes.size)
        for (n in nodes) {
            val k = stableKey(n)
            byKey[k] = n
            fpByKey[k] = fingerprint(n)
        }
        val nextId = java.util.UUID.randomUUID().toString().take(8)
        val prev = baselines[key]

        fun saveNext() {
            baselines[key] = Baseline(nextId, nowMs, byKey, fpByKey)
            while (baselines.size > maxBaselines) {
                val eldest = baselines.keys.firstOrNull() ?: break
                baselines.remove(eldest)
            }
        }

        fun fullResult(reason: String): JSONObject {
            saveNext()
            val arr = JSONArray()
            nodes.forEach { arr.put(it.toJson()) }
            return JSONObject()
                .put("mode", "full")
                .put("baselineId", nextId)
                .put("fallbackReason", reason)
                .put("totalNodes", nodes.size)
                .put("passwordNodesRedacted", nodes.count { it.isPassword })
                .put("nodes", arr)
        }

        if (forceFull) return fullResult("forced_full")
        if (prev == null) return fullResult("no_baseline")
        if (nowMs - prev.capturedAtMs > ttlMs) return fullResult("baseline_expired")
        val maxCnt = maxOf(prev.byKey.size, nodes.size, 1)
        if (kotlin.math.abs(nodes.size - prev.byKey.size).toDouble() / maxCnt > maxNodeSwingRatio) {
            return fullResult("node_count_swing")
        }

        val added = JSONArray()
        val changed = JSONArray()
        val removed = JSONArray()
        var unchanged = 0
        for ((k, node) in byKey) {
            val prevFp = prev.fpByKey[k]
            if (prevFp == null) {
                added.put(node.toJson())
            } else if (prevFp != fpByKey[k]) {
                changed.put(node.toJson())
            } else {
                unchanged++
            }
        }
        for ((k, oldNode) in prev.byKey) {
            if (k !in byKey) {
                removed.put(JSONObject().put("index", oldNode.index).put("text", oldNode.text).put("resourceId", oldNode.resourceId))
            }
        }
        val touched = added.length() + changed.length() + removed.length()
        if (touched > maxDiffNodes) return fullResult("diff_node_limit_exceeded")

        val fullArr = JSONArray().apply { nodes.forEach { put(it.toJson()) } }
        val fullBytes = fullArr.toString().toByteArray(Charsets.UTF_8).size
        val diffObj = JSONObject()
            .put("mode", "diff")
            .put("baselineId", nextId)
            .put("previousBaselineId", prev.id)
            .put("totalNodes", nodes.size)
            .put("unchangedCount", unchanged)
            .put("passwordNodesRedacted", nodes.count { it.isPassword })
            .put("added", added)
            .put("changed", changed)
            .put("removed", removed)
        val diffBytes = diffObj.toString().toByteArray(Charsets.UTF_8).size
        if (fullBytes > 0 && diffBytes.toDouble() / fullBytes > maxDiffBytesRatio) {
            return fullResult("diff_size_ratio_exceeded")
        }
        saveNext()
        return diffObj.put("savedBytes", (fullBytes - diffBytes).coerceAtLeast(0))
    }
}
