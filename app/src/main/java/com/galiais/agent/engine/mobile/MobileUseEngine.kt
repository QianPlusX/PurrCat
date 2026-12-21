package com.galiais.agent.engine.mobile

import com.galiais.agent.engine.galiaisPreferences
import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.bridge.PanelProtocol
import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.FileProvider
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.fs.UnifiedFileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import com.galiais.agent.engine.fs.RootFsDaemon
import com.galiais.agent.engine.fs.RootFsDaemon.CommandHandle
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun focusedPackageOnDisplay(dump: String, id: Int): String {
    var selected = false
    var focusedAppFallback = ""
    val pkgRegex = Regex("""\bu\d+ ([A-Za-z0-9_.]+)/""")
    for (line in dump.lineSequence()) {
        if (line.trimStart().startsWith("Display: mDisplayId=")) {
            if (selected) break
            selected = line.trimStart().substringAfter("mDisplayId=").takeWhile(Char::isDigit) == id.toString()
        }
        if (!selected) continue
        if (line.contains("mCurrentFocus=")) {
            val current = pkgRegex.find(line)?.groupValues?.get(1).orEmpty()
            if (current.isNotEmpty()) return current
        } else if (focusedAppFallback.isEmpty() && line.contains("mFocusedApp=")) {
            focusedAppFallback = pkgRegex.find(line)?.groupValues?.get(1).orEmpty()
        }
    }
    return focusedAppFallback
}

internal fun persistMobileShot(root: File, cache: File, jpeg: ByteArray): Pair<String?, File> {
    val guestDir = "/home/agent/.galiais/mobile-shots"
    fun save(directory: File): File {
        directory.mkdirs()
        val out = File.createTempFile("shot-", ".jpg", directory)
        try {
            out.writeBytes(jpeg)
            out.setReadable(false, false)
            out.setReadable(true, true)
            check(out.canRead()) { "无法读取已保存的截图" }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        directory.listFiles { f -> f != out && f.isFile && f.name.endsWith(".jpg") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(29)
            ?.forEach { it.delete() }
        return out
    }
    return try {
        val out = save(File(root, guestDir.removePrefix("/")))
        "$guestDir/${out.name}" to out
    } catch (_: Exception) {
        null to save(File(cache, "mobile-shots"))
    }
}

internal class MobileDriverStop {
    val operation = Mutex()
    private val pending = MutableStateFlow(false)
    val stopping = pending.asStateFlow()

    fun interrupt(handle: CommandHandle?) {
        pending.value = true
        handle?.interrupt()
    }

    suspend fun awaitExit(onStopped: () -> Unit) {
        operation.withLock {
            try { onStopped() } finally { pending.value = false }
        }
    }
}

internal suspend fun rotateRecordings(directory: File, newest: File, remove: suspend (List<File>) -> Unit = { files ->
    files.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
}) {
    val previous = checkNotNull(directory.listFiles { file ->
        file != newest && file.name.startsWith("rec-") && file.extension == "mp4" &&
            java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }) { "无法读取录屏目录" }
    val expired = previous.sortedByDescending { it.lastModified() }.drop(9)
    if (expired.isNotEmpty()) remove(expired)
}

internal suspend fun <T> withRecordingCleanup(cleanup: suspend () -> Unit, record: suspend () -> T): T =
    try { record() } finally { withContext(NonCancellable) { cleanup() } }

const val PANEL_INSTALL_APPROVAL_ACTION = "更新独立会话界面"
const val SELF_BUILD_INSTALL_APPROVAL_ACTION = "安装自编译 APK"

private const val MAX_BASELINE_PROFILE_BYTES = 16L * 1024 * 1024

/** Stage STORED profile entries for submission with the APK's install session. */
internal fun buildBaselineDexMetadata(apkFile: File, outputDmFile: File): Boolean {
    val tmp = File(outputDmFile.parentFile, "${outputDmFile.name}.tmp")
    try {
        ZipFile(apkFile).use { zip ->
            val profile = zip.getEntry("assets/dexopt/baseline.prof") ?: return false
            val metadata = zip.getEntry("assets/dexopt/baseline.profm")
            if (profile.size !in 1L..MAX_BASELINE_PROFILE_BYTES ||
                (metadata != null && metadata.size !in 0L..MAX_BASELINE_PROFILE_BYTES)) return false

            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            ZipOutputStream(FileOutputStream(tmp)).use { out ->
                fun copyEntry(source: ZipEntry, name: String) {
                    out.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = source.size
                        compressedSize = source.size
                        crc = source.crc
                        time = 0L
                    })
                    zip.getInputStream(source).use { input ->
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            check(copied <= source.size)
                            out.write(buffer, 0, count)
                        }
                    }
                    out.closeEntry() // Verifies actual size and CRC.
                }
                copyEntry(profile, "primary.prof")
                if (metadata != null && metadata.size > 0) copyEntry(metadata, "primary.profm")
            }
        }
        return tmp.renameTo(outputDmFile)
    } catch (_: Exception) {
        return false
    } finally {
        tmp.delete()
    }
}

private val ART_PROFILE_V010_P = byteArrayOf(0x70, 0x72, 0x6f, 0x00, 0x30, 0x31, 0x30, 0x00) // pro\0010\0 (API 28..30)
private val ART_PROFILE_V015_S = byteArrayOf(0x70, 0x72, 0x6f, 0x00, 0x30, 0x31, 0x35, 0x00) // pro\0015\0 (API 31+)

/**
 * 校验 APK 内置 baseline.prof 的 ART Profile 版本是否可直接作为 base.dm 提交给系统安装会话：
 * Android 12+ (API 31+) 的 artd/profman 仅接受 015\0；AGP 默认产出的 010\0 需由应用内 ProfileInstaller 转码，
 * 若直接作为 base.dm 提交会导致 pm install-commit 报格式错误并回退执行整包二次重装。
 */
internal fun isBaselineProfileCompatibleWithSdk(profileHeader: ByteArray, sdkInt: Int): Boolean {
    if (profileHeader.size < 8) return false
    val header8 = profileHeader.copyOf(8)
    return when {
        sdkInt >= 31 -> header8.contentEquals(ART_PROFILE_V015_S)
        sdkInt in 28..30 -> header8.contentEquals(ART_PROFILE_V010_P)
        else -> false
    }
}

internal fun hasCompatibleBaselineProfile(apkFile: File, sdkInt: Int): Boolean = runCatching {
    ZipFile(apkFile).use { zip ->
        val profile = zip.getEntry("assets/dexopt/baseline.prof") ?: return false
        if (profile.size !in 8L..MAX_BASELINE_PROFILE_BYTES) return false
        val header = ByteArray(8)
        zip.getInputStream(profile).use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count <= 0) return false
                offset += count
            }
        }
        isBaselineProfileCompatibleWithSdk(header, sdkInt)
    }
}.getOrDefault(false)

internal enum class SensitiveReadDecision {
    ALLOW,
    REQUIRE_CONFIRMATION,
    DENY_HARD_PACKAGE,
    DENY_UNKNOWN_FOREGROUND,
}

/**
 * 主屏与副屏共用的 Mobile-Use 安全策略（纯 JVM 可测）：
 * 1) 硬拒绝凭据/锁屏应用及用户自定义黑名单，校验先于任何安全模式（包括 unrestricted）与普通确认；
 * 2) 分层能力域开关（自动启动、设备设置、应用管理、短信读/发、通讯录、通话、通知、宿主命令）均由用户独立控制；
 * 3) 外发与不可逆高危操作（发短信、直拨电话、卸载/清数据、删文件、切飞行模式与写系统命令）受二次确认与频控保护；
 * 4) 敏感读取在未知前台时按保守原则拒绝（无界面驱动时需显式确认），绝不按非敏感静默放行；
 * 5) 多窗口 UI 树及轮询帧按包名过滤硬拒绝与未授权敏感窗口；
 * 6) 文件删除及外发通信审批框展示规范化后的真实目标与完整内容摘要。
 */
internal object MobileUseSecurityPolicy {
    fun assertNotHardDenied(
        vararg packages: String?,
        context: String = "自动化操控",
        userBlockedPackages: List<String> = emptyList(),
        bypassBuiltinGuards: Boolean = false,
    ) {
        for (pkg in packages) {
            val clean = pkg?.trim().orEmpty()
            if (clean.isNotEmpty() && MobileUseLogic.isHardDeniedPackage(clean, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) {
                throw SecurityException("禁止${context}受硬拒绝保护的应用 $clean")
            }
        }
    }

    fun evaluateSensitiveRead(
        foregroundPackage: String?,
        safetyMode: String,
        customSensitivePackages: List<String> = emptyList(),
        hasUiDriver: Boolean = true,
        userBlockedPackages: List<String> = emptyList(),
        bypassBuiltinGuards: Boolean = false,
    ): SensitiveReadDecision {
        val clean = foregroundPackage?.trim().orEmpty()
        if (MobileUseLogic.isUnknownPackage(clean)) {
            if (bypassBuiltinGuards) return SensitiveReadDecision.ALLOW
            return if (hasUiDriver) SensitiveReadDecision.DENY_UNKNOWN_FOREGROUND
            else SensitiveReadDecision.REQUIRE_CONFIRMATION
        }
        if (MobileUseLogic.isHardDeniedPackage(clean, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) {
            return SensitiveReadDecision.DENY_HARD_PACKAGE
        }
        if (safetyMode == MOBILE_SAFETY_UNRESTRICTED || bypassBuiltinGuards) {
            return SensitiveReadDecision.ALLOW
        }
        if (safetyMode == MOBILE_SAFETY_STRICT || MobileUseLogic.isSensitivePackage(clean, customSensitivePackages)) {
            return SensitiveReadDecision.REQUIRE_CONFIRMATION
        }
        return SensitiveReadDecision.ALLOW
    }

    fun isUiWindowPackageAuthorized(
        packageName: String?,
        safetyMode: String,
        customSensitivePackages: List<String> = emptyList(),
        authorizedPackages: Set<String> = emptySet(),
        userBlockedPackages: List<String> = emptyList(),
        bypassBuiltinGuards: Boolean = false,
    ): Boolean {
        val clean = packageName?.trim().orEmpty()
        if (MobileUseLogic.isUnknownPackage(clean)) return bypassBuiltinGuards
        if (MobileUseLogic.isHardDeniedPackage(clean, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) return false
        if (bypassBuiltinGuards) return true
        if (authorizedPackages.any { it.trim().equals(clean, ignoreCase = true) }) return true
        if (safetyMode == MOBILE_SAFETY_STRICT) return false
        if (MobileUseLogic.isSensitivePackage(clean, customSensitivePackages)) return false
        return true
    }

    fun requireSameWindows(expected: Set<Pair<Int, String>>, actual: Set<Pair<Int, String>>) {
        check(actual.isNotEmpty() && actual == expected) { "可见窗口范围已变化，请重新授权" }
    }

    /** 检查对应能力域开关是否已由用户在「设置 → 手机操控」中显式开启。返回 null 表示放行，否则返回拒因。 */
    fun checkDomainAllowed(cfg: MobileUseConfig, action: String, operation: String): String? {
        val act = action.trim().lowercase()
        val op = operation.trim().lowercase()
        return when (act) {
            "sms" -> when (op) {
                "status" -> null
                "send", "delete" -> if (!cfg.allowSmsSend) "请在「设置 → 手机操控」中开启「发送短信」" else null
                "draft" -> if (!cfg.allowAutoLaunch) "请在「设置 → 手机操控」中开启「自动启动应用与浏览器」" else null
                else -> if (!cfg.allowSmsRead) "请在「设置 → 手机操控」中开启「读取短信」" else null
            }
            "contacts" -> when (op) {
                "status" -> null
                else -> if (!cfg.allowContacts) "请在「设置 → 手机操控」中开启「通讯录管理」" else null
            }
            "phone" -> when (op) {
                "status" -> null
                else -> if (!cfg.allowPhoneCalls) "请在「设置 → 手机操控」中开启「通话记录与拨号」" else null
            }
            "data" -> when (op) {
                "status" -> null
                "calendar_list", "calendar_events", "calendar_add", "calendar_delete", "alarms", "media_list", "media_search", "downloads" ->
                    if (!cfg.allowCalendarAndMedia) "请在「设置 → 手机操控」中开启「日历与媒体库」" else null
                "content_query", "content_insert", "content_update", "content_delete" ->
                    if (!cfg.allowHostShell) "通用 ContentProvider 访问需在「设置 → 手机操控」中开启「执行系统命令」" else null
                else -> if (!cfg.allowCalendarAndMedia) "请在「设置 → 手机操控」中开启「日历与媒体库」" else null
            }
            "notification" -> when (op) {
                "status", "post" -> null
                else -> if (!cfg.allowNotifications) "请在「设置 → 手机操控」中开启「读取与回复通知」" else null
            }
            "intent" -> if (!cfg.allowAutoLaunch) {
                "请在「设置 → 手机操控」中开启「自动启动应用与浏览器」"
            } else null
            "app" -> when (op) {
                "launch" -> if (!cfg.allowAutoLaunch) "请在「设置 → 手机操控」中开启「自动启动应用与浏览器」" else null
                "install", "uninstall", "extract_apk", "stop", "clear_data", "clear_cache", "freeze", "unfreeze", "grant", "revoke", "appops", "battery_whitelist", "standby_bucket" ->
                    if (!cfg.allowAppManagement) "请在「设置 → 手机操控」中开启「应用生命周期管理」" else null
                else -> null
            }
            "device" -> when (op) {
                "", "telemetry", "info", "network_info", "battery_stats", "sensors_thermal", "wifi_list", "bluetooth_devices" -> null
                "get_location" -> if (!cfg.allowLocation) "请在「设置 → 手机操控」中开启「读取设备定位」" else null
                else -> if (!cfg.allowDeviceControl) "请在「设置 → 手机操控」中开启「设备与系统设置」" else null
            }
            else -> null
        }
    }

    /** 判断某动作是否属于外发或不可逆高危操作（需走高危二次确认流程）。 */
    fun isHighRiskAction(action: String, operation: String, isMutating: Boolean): Boolean {
        val act = action.trim().lowercase()
        val op = operation.trim().lowercase()
        return (act == "host" && isMutating) ||
            (act == "files" && op == "delete") ||
            (act == "app" && op in setOf("install", "uninstall", "clear_data", "freeze", "grant", "revoke", "appops", "battery_whitelist", "standby_bucket")) ||
            (act == "sms" && op in setOf("send", "delete")) ||
            (act == "contacts" && op in setOf("add", "delete")) ||
            (act == "phone" && op in setOf("call", "answer", "end_call")) ||
            (act == "data" && op in setOf("calendar_add", "calendar_delete", "content_insert", "content_update", "content_delete")) ||
            (act == "device" && op in setOf("airplane", "wm_size", "wm_density", "location", "wifi_connect", "hotspot", "ime")) ||
            (act == "intent" && op in setOf("broadcast", "start_service"))
    }

    /** 决定是否必须弹出人工确认框：高危操作在开启 requireConfirmHighRisk 时即使处于自由模式也会强制确认。 */
    fun requiresHighRiskConfirmation(cfg: MobileUseConfig, action: String, operation: String, isMutating: Boolean): Boolean {
        if (!isHighRiskAction(action, operation, isMutating)) return false
        val act = action.trim().lowercase()
        // 外发通信（发短信/直拨电话/接听挂断）与破坏性应用/文件/通讯录/数据写入操作优先遵守 requireConfirmHighRisk
        if (cfg.requireConfirmHighRisk && act in setOf("sms", "phone", "files", "app", "data", "contacts", "device", "intent")) return true
        return cfg.safetyMode != MOBILE_SAFETY_UNRESTRICTED
    }

    /** 校验批量自动化步骤（禁止嵌套 batch、限制最大步数、校验动作名）。 */
    fun validateBatchSteps(steps: JSONArray?, maxSteps: Int = 15): List<Pair<String, JSONObject>> {
        require(steps != null && steps.length() > 0) { "batch 需要非空的 steps 数组" }
        require(steps.length() <= maxSteps) { "单次 batch 最多执行 $maxSteps 步操作" }
        val out = ArrayList<Pair<String, JSONObject>>(steps.length())
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: throw IllegalArgumentException("batch 第 ${i + 1} 步必须是 JSON 对象")
            val act = step.optString("action").trim().lowercase()
            require(act.isNotEmpty() && act != "batch") { "batch 第 ${i + 1} 步 action 非法或禁止嵌套 batch：$act" }
            val stepParams = step.optJSONObject("params")?.let { JSONObject(it.toString()) } ?: JSONObject()
            out += act to stepParams
        }
        return out
    }

    /** 校验短信发送 / 直接拨号号码格式及用户白名单。返回规范化后的号码。 */
    fun validateOutboundRecipient(cfg: MobileUseConfig, rawPhone: String, context: String): String {
        val norm = MobileUseLogic.normalizePhoneNumber(rawPhone)
        require(MobileUseLogic.isValidDialablePhone(norm)) { "$context 需要有效的电话号码：$rawPhone" }
        if (!MobileUseLogic.isRecipientAllowed(norm, cfg.allowedSmsRecipients)) {
            throw SecurityException("号码 $norm 不在用户允许的短信/通话白名单中，已阻止$context")
        }
        return norm
    }

    fun smsBody(params: JSONObject): String = params.optString("body").also {
        require(it.isNotBlank() && it.length <= 1000) { "短信正文不能为空且不能超过 1000 字" }
    }

    fun formatFilesApprovalDetails(resolved: MobileUseExtraOps.ResolvedHostFileOp): String = buildString {
        append("操作：").append(resolved.operation)
        if (resolved.recursive) append("，将递归删除目录及其全部内容")
        append("\n目标路径：").append(resolved.normalizedPath)
        if (resolved.canonicalPath != resolved.normalizedPath) {
            append("\n真实路径：").append(resolved.canonicalPath)
        }
    }

    fun formatHighRiskApprovalDetails(action: String, operation: String, params: JSONObject): String {
        val act = action.trim().lowercase()
        val op = operation.trim().lowercase()
        return when {
            act == "sms" && op == "send" -> buildString {
                append("发送短信\n")
                append("收件人：").append(params.optString("phone").trim())
                val sim = params.optInt("simSlot", -1)
                append("\nSIM 卡：").append(if (sim >= 0) "卡 ${sim + 1}" else "系统默认")
                val body = smsBody(params)
                append("\n正文共 ${body.length} 字\n").append(body)
            }
            act == "phone" && op == "call" -> buildString {
                append("直接拨打电话\n")
                append("号码：").append(params.optString("phone").trim())
            }
            act == "phone" && op in setOf("answer", "end_call") ->
                if (op == "answer") "接听来电" else "挂断当前通话"
            act == "contacts" && op == "add" -> buildString {
                append("新建联系人\n姓名：").append(params.optString("name").trim())
                append("\n电话：").append(params.optString("phone").trim())
            }
            act == "contacts" && op == "delete" ->
                "删除联系人\nID：${params.optString("contactId").trim()}"
            act == "data" && op == "calendar_delete" ->
                "删除日历日程\n事件 ID：${params.optString("eventId").trim()}"
            act == "device" && op == "wifi_connect" ->
                "连接 Wi-Fi\n网络：${params.optString("ssid").trim()}（${params.optString("security", "wpa2")}）"
            act == "device" && op == "hotspot" ->
                if (params.optBoolean("enabled", true)) "开启个人热点" else "关闭个人热点"
            act == "device" && op == "ime" ->
                "切换系统输入法\n目标：${params.optString("imeId").trim()}"
            else -> JSONObject(params.toString()).apply { remove("confirmSensitive") }.toString(2)
        }
    }
}

/** 内存滑动窗口频控器：防止异常循环自动狂发短信或反复拨号。 */
internal class MobileOutboundRateLimiter(
    private val maxPerWindow: Int = 3,
    private val windowMs: Long = 60_000L,
) {
    private val stamps = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun checkAndRecord(bucket: String, nowMs: Long = System.currentTimeMillis(), label: String = bucket) {
        val q = stamps.getOrPut(bucket) { ArrayDeque() }
        while (q.isNotEmpty() && nowMs - q.first() > windowMs) {
            q.removeFirst()
        }
        if (q.size >= maxPerWindow) {
            throw SecurityException("安全频控拦截：$label 在 ${windowMs / 1000} 秒内已达上限（$maxPerWindow 次），请稍后再试")
        }
        q.addLast(nowMs)
    }
}

internal class MobileOperationGuard(private val cfg: MobileUseConfig, private val verify: () -> Unit) {
    fun checkActive() = verify()

    fun requireMainScreen() {
        verify()
        check(cfg.allowForeground || cfg.bypassBuiltinGuards) { "此操作需要打开主屏界面，独立副屏下已阻止" }
        check(cfg.allowAutoLaunch) { "请先开启自动启动应用与浏览器" }
    }
}

internal class MobileBatchGuard {
    private val generation = AtomicInteger()
    private val jobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
    fun get() = generation.get()

    fun checkCurrent(expected: Int) {
        if (expected != get()) throw CancellationException("手机操控已停止，请重新发起任务")
    }

    fun stop() {
        generation.incrementAndGet()
        jobs.forEach { it.cancel(CancellationException("批量任务已停止")) }
    }

    suspend fun <T> run(expected: Int, block: suspend () -> T) = kotlinx.coroutines.coroutineScope {
        val job = checkNotNull(currentCoroutineContext()[Job])
        jobs.add(job)
        try {
            checkCurrent(expected)
            block().also { checkCurrent(expected) }
        } finally {
            jobs.remove(job)
        }
    }
}

/**
 * PurrCat 双模式 Mobile-Use 手机操控引擎（chroot/Root 与 PRoot/无障碍统一接口）：
 * - chroot / Root 模式：复用常驻 `RootFsDaemon`（零重复 fork su），直接驱动 screencap / uiautomator / input / am / dumpsys；
 * - PRoot / 免 Root 模式：复用内置 `GaliaisAccessibilityService`（Android 11+ 无障碍截屏 + 毫秒级 UI 树 + 手势注入 + 原生中文输入）；
 * - 两个模式通过同一套 Agent Hub 反向 RPC 暴露给全部 Agent（Codex / Claude Code / Antigravity / ACP）。
 */
class MobileUseEngine(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val fileManager: UnifiedFileRepository,
    private val agentBusyFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val onNotify: (String) -> Unit = {},
) {
    private val driverStop = MobileDriverStop()
    private val opMutex = driverStop.operation
    private val selfBuildScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selfBuildApkHost = SelfBuildApkHost(
        app = app,
        runtime = runtime,
        settings = settings,
        fileManager = fileManager,
        agentBusyFlow = agentBusyFlow,
        scope = selfBuildScope,
        runtimeModeProvider = { runtimeMode },
        activeLinuxRootDirProvider = { activeLinuxRootDir() },
        wrapAndroidHostCommand = { cmd -> androidHostCommand(cmd) },
        requestApproval = { approval, timeoutMs -> opMutex.withLock { requestUserConfirmation(approval, timeoutMs = timeoutMs) } },
        onNotify = onNotify,
    )
    val pendingSelfBuildInstall: StateFlow<PendingSelfBuildInstall?> = selfBuildApkHost.pendingInstall
    val selfBuildHostStatusFlow: StateFlow<JSONObject?> = selfBuildApkHost.hostStatusFlow
    val selfBuildHostStatusErrorFlow: StateFlow<String?> = selfBuildApkHost.hostStatusErrorFlow
    val selfBuildHostStatusLoadingFlow: StateFlow<Boolean> = selfBuildApkHost.hostStatusLoadingFlow
    suspend fun refreshSelfBuildHostStatus(silent: Boolean = false): JSONObject? = selfBuildApkHost.refreshHostStatus(silent)
    fun observePostUpdateHealth(txId: String?, renderedFrame: Boolean, interactive: Boolean, verifyRuntime: Boolean, runtimeInstalled: Boolean) =
        selfBuildApkHost.observePostUpdateHealth(txId, renderedFrame, interactive, verifyRuntime, runtimeInstalled)
    fun triggerPendingSelfBuildInstallNow(id: String? = null): Boolean = selfBuildApkHost.triggerPendingInstallNow(id)
    fun cancelPendingSelfBuildInstall(reason: String? = null, id: String? = null): Boolean = selfBuildApkHost.cancelPendingInstall(reason, id)
    val stopping = driverStop.stopping
    @Volatile private var activeRoot: CommandHandle? = null
    private val emergencyStoppedFlag = AtomicBoolean(false)
    private val actionCounter = AtomicInteger(0)
    private val stopGeneration = MobileBatchGuard()
    @Volatile private var activeJob: Job? = null
    @Volatile private var operationGeneration = 0
    private var guardedForeground: String? = null
    @Volatile private var authorizedReadPackages: Set<String> = emptySet()
    @Volatile private var enforceHardDenyOnCurrentOp: Boolean = false
    @Volatile private var privateDisplay: MobileDisplaySession? = null
    private var displayPackage: String? = null
    @Volatile private var operationForeground = false
    data class Approval(val id: String, val action: String, val packageName: String, val details: String, val returnToApp: Boolean = true)
    private val approvalFlow = MutableStateFlow<Approval?>(null)
    val pendingApproval: StateFlow<Approval?> = approvalFlow.asStateFlow()
    @Volatile private var approvalDecision: CompletableDeferred<Boolean>? = null
    @Volatile private var activeActionLabel: String? = null
    @Volatile private var lastActionAtMs: Long = 0L

    private val guardUi = MobileUseGuardUi(app) { triggerEmergencyStop() }
    internal val shizuku = ShizukuBridge(app)
    private val controlDaemon = MobileControlDaemon()
    private val outboundRateLimiter = MobileOutboundRateLimiter()
    private val auditEntries = ArrayDeque<MobileAuditEntry>()
    @Volatile private var lastUiNodes: List<UiTreeNode> = emptyList()
    private val uiTreeDiff = MobileUiTreeDiff()
    @Volatile private var cachedDaemonRootOk: Boolean = false
    /** 已尝试自动开启无障碍的 Shizuku UID，避免每次刷新状态重复写系统设置。 */
    private val autoAccessibilityUid = AtomicInteger(Int.MIN_VALUE)
    private val autoAccessibilityFailures = AtomicInteger(0)

    private fun recordAudit(
        action: String,
        operation: String,
        summary: String,
        backend: String,
        outcome: String,
        risk: String = "normal",
        durationMs: Long = 0L,
    ) {
        synchronized(auditEntries) {
            auditEntries.addFirst(
                MobileAuditEntry(
                    timestampMs = System.currentTimeMillis(),
                    action = action,
                    operation = operation,
                    summary = summary.take(180),
                    backend = backend,
                    outcome = outcome,
                    risk = risk,
                    durationMs = durationMs.coerceAtLeast(0L),
                ),
            )
            while (auditEntries.size > 100) auditEntries.removeLast()
        }
    }

    fun clearAudit() {
        synchronized(auditEntries) { auditEntries.clear() }
        refreshStatus()
    }

    private fun recentAuditSnapshot(): List<MobileAuditEntry> = synchronized(auditEntries) {
        auditEntries.toList()
    }

    private val config: MobileUseConfig get() = settings.state.value.mobileUse
    private val runtimeMode: String get() = settings.state.value.effectiveRuntimeMode

    private val statusFlow = MutableStateFlow(computeStatus())
    val status: StateFlow<MobileUseStatus> = statusFlow.asStateFlow()

    private val recordingsSwept = AtomicBoolean(false)
    init {
        scheduleRecordingSweep(status.value)
        selfBuildScope.launch {
            runtime.rootAvailable.collect { probed ->
                if (probed != null) refreshStatus()
            }
        }
        selfBuildScope.launch {
            shizuku.status.collect { refreshStatus() }
        }
        selfBuildScope.launch {
            GaliaisAccessibilityService.connected.collect { refreshStatus() }
        }
        selfBuildScope.launch {
            GaliaisNotificationListenerService.connected.collect { refreshStatus() }
        }
    }

    /** 应用冷启动时触发：若用户已在系统设置授权通知监听但覆盖安装后未绑定，立即后台请求系统重连并刷新状态。 */
    fun onAppStarted() {
        selfBuildScope.launch {
            if (config.enabled && !emergencyStoppedFlag.get()) {
                GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = false)
                refreshStatus()
            }
        }
    }

    /** 应用回到前台时刷新全部特权驱动/服务状态，并对已启用但解绑的通知监听服务执行节流自愈重连。 */
    fun onAppResumed() {
        selfBuildScope.launch {
            GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = false)
            refreshStatus()
        }
    }

    /** 主动探测/预热常驻 Binder 控制引擎（供设置页一键修复与检查使用）。 */
    suspend fun warmControlDaemon(): Boolean = withContext(Dispatchers.IO) {
        val cfg = config
        if (!cfg.enabled || emergencyStoppedFlag.get()) return@withContext false
        ensurePrivilegedChannelProbed(cfg, waitForShizukuOnColdStart = true)
        val st = refreshStatus()
        val backend = when {
            st.rootAvailable -> MobileBackendKind.ROOT
            st.shizukuAlive && st.shizukuGranted -> MobileBackendKind.SHIZUKU
            else -> return@withContext false
        }
        runCatching {
            withActiveDriver(stopGeneration.get()) {
                ensureControlDaemon(backend)
            }
        }.getOrDefault(false).also { refreshStatus() }
    }

    private fun scheduleRecordingSweep(status: MobileUseStatus) {
        val backend = when {
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuGranted && status.shizukuAlive -> MobileBackendKind.SHIZUKU
            else -> return
        }
        if (recordingsSwept.compareAndSet(false, true)) selfBuildScope.launch {
            val cleaned = runCatching {
                opMutex.withLock {
                    privilegedExec(backend,
                        "find /data/local/tmp -maxdepth 1 -type f -name 'galiais-rec-*.mp4' -mmin +60 -exec rm -f {} \\;",
                        timeoutSec = 10)?.exitCode == 0
                }
            }.getOrDefault(false)
            if (!cleaned) recordingsSwept.set(false)
        }
    }

    fun requestShizukuPermission(): Boolean = shizuku.requestPermission().also { refreshStatus() }

    private suspend fun ensureControlDaemon(backend: MobileBackendKind): Boolean {
        if (backend != MobileBackendKind.ROOT && backend != MobileBackendKind.SHIZUKU) return false
        ensureOperationActive()
        return controlDaemon.ensureConnected(backend, app.applicationInfo.sourceDir) { command ->
            ensureOperationActive()
            check(privilegedExec(backend, command, timeoutSec = 10)?.exitCode == 0) { "启动常驻 Binder 控制服务失败" }
        }.also { ensureOperationActive() }
    }

    private fun currentDisplayId(): Int = if (operationForeground) 0 else checkNotNull(privateDisplay) { "独立副屏已关闭" }.id

    fun refreshStatus(): MobileUseStatus {
        if (!config.enabled || config.allowForeground || emergencyStoppedFlag.get()) closeDisplay()
        if (!config.enabled || emergencyStoppedFlag.get()) controlDaemon.close()
        if (!config.enabled || !config.showOverlayPill) guardUi.hideButton()
        if (!config.enabled) {
            stopGeneration.stop()
            activeJob?.cancel(CancellationException("手机操控已关闭"))
        }
        val snap = computeStatus()
        statusFlow.value = snap
        scheduleRecordingSweep(snap)
        scheduleAccessibilityAutoEnable(snap)
        return snap
    }

    /**
     * 用户打开「通过 Shizuku 开启无障碍」后，Shizuku 就绪时自动写入系统设置开启内置无障碍服务。
     * 同一个 Shizuku UID 只自动尝试一次，失败最多重试 3 次，避免刷新状态时反复写系统设置。
     */
    private fun scheduleAccessibilityAutoEnable(snap: MobileUseStatus) {
        if (!config.enableAccessibilityViaShizuku) return
        if (!snap.shizukuAlive || !snap.shizukuGranted) return
        if (snap.accessibilityConnected || snap.accessibilitySettingEnabled) return
        val uid = snap.shizukuUid
        while (true) {
            val previous = autoAccessibilityUid.get()
            if (previous == uid) return
            if (autoAccessibilityUid.compareAndSet(previous, uid)) break
        }
        selfBuildScope.launch {
            runCatching { applyAccessibilityViaShizuku(enable = true) }
                .onSuccess { onNotify("已通过 Shizuku 开启无障碍服务") }
                .onFailure {
                    if (autoAccessibilityFailures.incrementAndGet() < MAX_AUTO_ACCESSIBILITY_ATTEMPTS) {
                        autoAccessibilityUid.set(Int.MIN_VALUE)
                    }
                }
        }
    }

    /**
     * 通过 Shizuku 写入系统安全设置，开启或停用内置无障碍服务。
     *
     * - 开启：把内置无障碍组件并入 `enabled_accessibility_services` 并打开 `accessibility_enabled`；
     * - 停用：移除该组件；列表变空时同时关闭总开关，仍有其他服务时保留用户已启用的服务。
     */
    suspend fun applyAccessibilityViaShizuku(enable: Boolean): String {
        val st = shizuku.refreshStatus()
        check(st.ready) { "Shizuku 未就绪，请先启动 Shizuku 并在「设置 → 手机操控」中授权" }
        val component = ComponentName(app, GaliaisAccessibilityService::class.java).flattenToString()
        val current = AccessibilityShizukuController.parseEnabledServices(
            shizuku.exec(AccessibilityShizukuController.readScript(), 10).stdout,
        )
        val alreadyEnabled = current.any { AccessibilityShizukuController.serviceKey(it) == AccessibilityShizukuController.serviceKey(component) }
        if (!enable && !alreadyEnabled) {
            return "无障碍服务当前未启用，无需关闭"
        }
        val script = if (enable) {
            AccessibilityShizukuController.buildEnableScript(component, current)
        } else {
            AccessibilityShizukuController.buildDisableScript(component, current)
        }
        val res = shizuku.exec(script, 20)
        check(res.exitCode == 0) { "Shizuku 写入系统设置失败：${res.stdout.trim().ifBlank { "退出码 ${res.exitCode}" }}" }
        val after = AccessibilityShizukuController.parseEnabledServices(
            shizuku.exec(AccessibilityShizukuController.readScript(), 10).stdout,
        )
        val nowEnabled = after.any { AccessibilityShizukuController.serviceKey(it) == AccessibilityShizukuController.serviceKey(component) }
        if (enable) {
            check(nowEnabled) { "Shizuku 已写入系统设置，但系统未启用无障碍服务" }
            autoAccessibilityFailures.set(0)
            return "已通过 Shizuku 开启无障碍服务"
        }
        check(!nowEnabled) { "Shizuku 已写入系统设置，但无障碍服务仍在启用列表中" }
        autoAccessibilityFailures.set(0)
        return "已通过 Shizuku 关闭无障碍服务"
    }

    private fun isRootEffectivelyAvailable(): Boolean {
        val probed = runtime.rootAvailable.value
        if (probed == true) return true
        return cachedDaemonRootOk && (probed == null || (runtime.snapshot.value.ready && runtime.snapshot.value.mode == com.galiais.agent.engine.RUNTIME_MODE_ROOT))
    }

    /** 冷启动首帧按需完成 Root / Shizuku 探测，消除首次 host/status 轮询因尚未探测完成而误报未授权。 */
    private suspend fun ensurePrivilegedChannelProbed(
        cfg: MobileUseConfig,
        waitForShizukuOnColdStart: Boolean = false,
    ) {
        val allowRootProbe = cfg.preferredBackend !in setOf(MOBILE_BACKEND_ACCESSIBILITY, MOBILE_BACKEND_SHIZUKU)
        if (allowRootProbe && !isRootEffectivelyAvailable()) {
            val probed = runtime.rootAvailable.value
            val rootModeRunning = runtime.snapshot.value.ready && runtime.snapshot.value.mode == com.galiais.agent.engine.RUNTIME_MODE_ROOT
            if (probed == null || rootModeRunning) {
                val probeOk = runCatching {
                    runtime.awaitRootProbe(force = probed == false && rootModeRunning)
                }.getOrDefault(false)
                if (probeOk) {
                    cachedDaemonRootOk = true
                    refreshStatus()
                } else {
                    val daemonOk = runCatching {
                        val res = fileManager.rootDaemon.exec("id -u", timeoutMs = 5_000L)
                        res.exitCode == 0 && res.stdout.trim() == "0"
                    }.getOrDefault(false)
                    if (daemonOk) {
                        cachedDaemonRootOk = true
                        runtime.markRootConfirmedFromDaemon()
                        refreshStatus()
                    }
                }
            }
        }
        if (waitForShizukuOnColdStart && !isRootEffectivelyAvailable() &&
            cfg.preferredBackend != MOBILE_BACKEND_ROOT &&
            shizuku.isShizukuAppInstalled() && !shizuku.refreshStatus().binderAlive
        ) {
            val deadline = System.currentTimeMillis() + 600L
            while (System.currentTimeMillis() < deadline) {
                if (shizuku.refreshStatus().binderAlive) {
                    refreshStatus()
                    break
                }
                delay(50L)
            }
        }
    }

    private fun computeStatus(): MobileUseStatus {
        val cfg = config
        val mode = runtimeMode
        val rootOk = isRootEffectivelyAvailable()
        val shizukuSt = shizuku.refreshStatus()
        val a11yConn = GaliaisAccessibilityService.instance != null
        val a11yEnabled = GaliaisAccessibilityService.isEnabledInSystemSettings(app)
        val notifConn = GaliaisNotificationListenerService.instance != null
        val notifEnabled = GaliaisNotificationListenerService.isEnabledInSystemSettings(app)
        val writeSettingsOk = Settings.System.canWrite(app)
        val overlayOk = Settings.canDrawOverlays(app)
        val smsReadOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.READ_SMS)
        val smsSendOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.SEND_SMS)
        val contactsOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.READ_CONTACTS)
        val callLogOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.READ_CALL_LOG)
        val callPhoneOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.CALL_PHONE)
        val phoneStateOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.READ_PHONE_STATE)
        val answerCallsOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.ANSWER_PHONE_CALLS)
        val calendarOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.READ_CALENDAR)
        val locationOk = MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) ||
            MobileUsePhoneDataOps.hasPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION)
        val mediaOk = MobileUsePhoneDataOps.hasMediaReadPermission(app)
        val backend = MobileUseLogic.resolveBackend(
            preferred = cfg.preferredBackend,
            runtimeMode = mode,
            rootAvailable = rootOk,
            accessibilityReady = a11yConn,
            shizukuReady = shizukuSt.ready,
            needsIndependentDisplay = !cfg.allowForeground,
        )
        return MobileUseStatus(
            enabled = cfg.enabled,
            foreground = cfg.allowForeground,
            displayId = privateDisplay?.id,
            displaySupported = MobileDisplaySession.supported(backend),
            activeBackend = backend,
            preferredBackend = cfg.preferredBackend,
            safetyMode = cfg.safetyMode,
            runtimeMode = mode,
            rootAvailable = rootOk,
            shizukuInstalled = shizukuSt.installed,
            shizukuAlive = shizukuSt.binderAlive,
            shizukuGranted = shizukuSt.permissionGranted,
            shizukuUid = shizukuSt.uid,
            accessibilityConnected = a11yConn,
            accessibilitySettingEnabled = a11yEnabled,
            notificationListenerConnected = notifConn,
            notificationListenerEnabled = notifEnabled,
            writeSettingsGranted = writeSettingsOk,
            overlayPermissionGranted = overlayOk,
            allowHostShell = cfg.allowHostShell,
            allowNotifications = cfg.allowNotifications,
            allowAutoLaunch = cfg.allowAutoLaunch,
            allowDeviceControl = cfg.allowDeviceControl,
            allowAppManagement = cfg.allowAppManagement,
            allowSmsRead = cfg.allowSmsRead,
            allowSmsSend = cfg.allowSmsSend,
            allowContacts = cfg.allowContacts,
            allowPhoneCalls = cfg.allowPhoneCalls,
            allowCalendarAndMedia = cfg.allowCalendarAndMedia,
            allowLocation = cfg.allowLocation,
            allowAutoGrantPermissions = cfg.allowAutoGrantPermissions,
            requireConfirmHighRisk = cfg.requireConfirmHighRisk,
            bypassBuiltinGuards = cfg.bypassBuiltinGuards,
            smsReadGranted = smsReadOk,
            smsSendGranted = smsSendOk,
            contactsGranted = contactsOk,
            callLogGranted = callLogOk,
            callPhoneGranted = callPhoneOk,
            phoneStateGranted = phoneStateOk,
            answerCallsGranted = answerCallsOk,
            calendarGranted = calendarOk,
            locationGranted = locationOk,
            mediaGranted = mediaOk,
            controlDaemonConnected = controlDaemon.snapshot().connected,
            controlDaemonSummary = controlDaemon.snapshot().let { d ->
                if (!d.connected) ""
                else buildString {
                    append(if (d.uid == 0) "Root" else "Shizuku")
                    if (d.inputReady) append(" · 输入")
                    if (d.screenshotReady) append(" · 截屏")
                    if (d.clipboardReady) append(" · 剪贴板")
                }
            },
            emergencyStopped = emergencyStoppedFlag.get(),
            activeActionLabel = activeActionLabel,
            lastActionAtMs = lastActionAtMs,
            actionCount = actionCounter.get(),
            recentAudit = recentAuditSnapshot(),
        )
    }

    /**
     * Root/Shizuku 最小权限按需一键同步与服务自愈：
     * - 仅授予用户在「设置 → 手机操控」中已开启的能力域所需权限（绝不越权授予已关闭的敏感域）；
     * - 合并批处理执行 `pm grant` 与 `cmd appops`（含 Android 13+ `ACCESS_RESTRICTED_SETTINGS` 解封与后台保活豁免）；
     * - 自动重绑已开启但处于离线僵尸态的通知监听服务与无障碍服务。
     */
    suspend fun bootstrapEnabledDomainPermissions(includeSystemServices: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        val cfg = config
        ensurePrivilegedChannelProbed(cfg, waitForShizukuOnColdStart = true)
        val st = refreshStatus()
        val backend = when {
            st.rootAvailable -> MobileBackendKind.ROOT
            st.shizukuAlive && st.shizukuGranted -> MobileBackendKind.SHIZUKU
            else -> throw IllegalStateException("一键自动授权需要已授权的 Root 或 Shizuku；PRoot 无 Shizuku 时请使用下方原生权限申请按钮")
        }
        val pkg = app.packageName
        val qPkg = shQuote(pkg)
        val granted = JSONArray()
        val skipped = JSONArray()
        val permsToGrant = LinkedHashSet<String>()
        if (cfg.allowSmsRead) permsToGrant += Manifest.permission.READ_SMS else skipped.put("sms_read")
        if (cfg.allowSmsSend) permsToGrant += Manifest.permission.SEND_SMS else skipped.put("sms_send")
        if (cfg.allowContacts) {
            permsToGrant += Manifest.permission.READ_CONTACTS
            permsToGrant += Manifest.permission.WRITE_CONTACTS
        } else skipped.put("contacts")
        if (cfg.allowPhoneCalls) {
            permsToGrant += Manifest.permission.READ_CALL_LOG
            permsToGrant += Manifest.permission.CALL_PHONE
            permsToGrant += Manifest.permission.READ_PHONE_STATE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) permsToGrant += Manifest.permission.ANSWER_PHONE_CALLS
        } else skipped.put("phone_calls")
        if (cfg.allowCalendarAndMedia) {
            permsToGrant += Manifest.permission.READ_CALENDAR
            permsToGrant += Manifest.permission.WRITE_CALENDAR
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permsToGrant += Manifest.permission.READ_MEDIA_IMAGES
                permsToGrant += Manifest.permission.READ_MEDIA_VIDEO
                permsToGrant += Manifest.permission.READ_MEDIA_AUDIO
            } else {
                permsToGrant += Manifest.permission.READ_EXTERNAL_STORAGE
            }
        } else skipped.put("calendar_and_media")
        if (cfg.allowLocation) {
            permsToGrant += Manifest.permission.ACCESS_COARSE_LOCATION
            permsToGrant += Manifest.permission.ACCESS_FINE_LOCATION
        } else skipped.put("location")
        if (includeSystemServices) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permsToGrant += Manifest.permission.POST_NOTIFICATIONS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                permsToGrant += Manifest.permission.BLUETOOTH_CONNECT
            }
        }

        // 单次特权脚本批量授予全部运行时权限与 AppOps，大幅降低延迟并解封 Android 13+ 受限设置
        val batchLines = ArrayList<String>()
        for (perm in permsToGrant) {
            batchLines += "pm grant $qPkg ${shQuote(perm)} >/dev/null 2>&1 && echo OK:$perm || true"
        }
        if (includeSystemServices) {
            batchLines += "cmd appops set $qPkg ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg WRITE_SETTINGS allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg READ_CLIPBOARD_IN_BACKGROUND allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true"
            batchLines += "cmd appops set $qPkg WAKE_LOCK allow >/dev/null 2>&1 || true"
            batchLines += "dumpsys deviceidle whitelist +$qPkg >/dev/null 2>&1 || true"
        }
        if (batchLines.isNotEmpty()) {
            val res = privilegedExec(backend, batchLines.joinToString("\n"), timeoutSec = 20)
            res?.stdout?.lineSequence()?.forEach { line ->
                if (line.startsWith("OK:")) granted.put(line.removePrefix("OK:").trim())
            }
        }
        if (includeSystemServices) {
            granted.put("appops:RESTRICTED_SETTINGS,WRITE_SETTINGS,OVERLAY,CLIPBOARD,STORAGE,BACKGROUND")
            if (cfg.allowNotifications) {
                val notifComp = ComponentName(app, GaliaisNotificationListenerService::class.java).flattenToString()
                val qNotif = shQuote(notifComp)
                privilegedExec(backend, "cmd notification allow_listener $qNotif", timeoutSec = 10)
                GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                val deadline = System.currentTimeMillis() + 1_500L
                while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < deadline) {
                    delay(100)
                }
                if (GaliaisNotificationListenerService.instance == null) {
                    privilegedExec(
                        backend,
                        "cmd notification disallow_listener $qNotif 2>/dev/null || true; sleep 0.2; cmd notification allow_listener $qNotif",
                        timeoutSec = 10,
                    )
                    GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                    val retryDeadline = System.currentTimeMillis() + 1_200L
                    while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < retryDeadline) {
                        delay(100)
                    }
                }
                granted.put("notification_listener")
            }
            if (!GaliaisAccessibilityService.connected.value) {
                val a11yComp = ComponentName(app, GaliaisAccessibilityService::class.java).flattenToString()
                val a11yShort = ComponentName(app, GaliaisAccessibilityService::class.java).flattenToShortString()
                val cur = privilegedExec(backend, "settings get secure enabled_accessibility_services", timeoutSec = 8)?.stdout?.trim().orEmpty()
                val cleaned = if (cur == "null") "" else cur
                val parts = cleaned.split(':').filter { it.isNotBlank() }.toMutableList()
                val alreadyListed = parts.any { it.equals(a11yComp, ignoreCase = true) || it.equals(a11yShort, ignoreCase = true) }
                if (alreadyListed) {
                    // 已列入系统设置但未连接（常见于覆盖安装后僵死）：先移出再写回触发 AccessibilityManagerService 重绑
                    val without = parts.filterNot { it.equals(a11yComp, ignoreCase = true) || it.equals(a11yShort, ignoreCase = true) }
                    val withoutVal = without.joinToString(":")
                    val restoredVal = (without + a11yComp).joinToString(":")
                    privilegedExec(
                        backend,
                        "settings put secure enabled_accessibility_services ${shQuote(withoutVal)}; sleep 0.25; " +
                            "settings put secure enabled_accessibility_services ${shQuote(restoredVal)}; " +
                            "settings put secure accessibility_enabled 1",
                        timeoutSec = 10,
                    )
                } else {
                    parts += a11yComp
                    privilegedExec(
                        backend,
                        "settings put secure enabled_accessibility_services ${shQuote(parts.joinToString(":"))}; " +
                            "settings put secure accessibility_enabled 1",
                        timeoutSec = 10,
                    )
                }
                granted.put("accessibility_service")
            }
            // 顺手预热常驻 Binder 控制引擎，确保后续界面/剪贴板操作毫秒级响应
            if (cfg.enabled && !emergencyStoppedFlag.get()) {
                runCatching { warmControlDaemon() }
            }
        }
        recordAudit("system", "bootstrap_permissions", "同步已开启能力权限（${granted.length()} 项）", backend.id, "allowed", "normal")
        refreshStatus()
        JSONObject()
            .put("ok", true)
            .put("backend", backend.id)
            .put("granted", granted)
            .put("skippedDisabledDomains", skipped)
            .put("notificationListenerConnected", GaliaisNotificationListenerService.instance != null)
            .put("accessibilityConnected", GaliaisAccessibilityService.instance != null)
            .put("controlDaemonConnected", controlDaemon.snapshot().connected)
    }

    @Synchronized fun triggerEmergencyStop() {
        if (!emergencyStoppedFlag.compareAndSet(false, true)) return
        stopGeneration.stop()
        driverStop.interrupt(activeRoot)
        controlDaemon.close()
        shizuku.cancelCurrent()
        activeJob?.cancel(CancellationException("用户已紧急停止手机操控"))
        approvalDecision?.complete(false)
        SkydiveDrawingOverlay.releaseAll()
        refreshStatus()
        selfBuildScope.launch {
            driverStop.awaitExit {
                guardUi.showStoppedNotice()
                refreshStatus()
            }
        }
    }

    @Synchronized fun resumeFromEmergencyStop() {
        if (stopping.value) return
        emergencyStoppedFlag.set(false)
        guardUi.hideAll()
        refreshStatus()
    }

    fun resolveApproval(id: String, allow: Boolean) {
        if (approvalFlow.value?.id == id) approvalDecision?.complete(allow)
    }

    private suspend fun requestUserConfirmation(request: Approval, timeoutMs: Long = 120_000L) {
        val decision = CompletableDeferred<Boolean>()
        approvalDecision = decision
        approvalFlow.value = request
        guardUi.showActive("等待操作确认，请打开 $APP_NAME", showPill = config.showOverlayPill, mode = MobileStopMode.APPROVAL)
        try {
            val allowed = withTimeoutOrNull(timeoutMs) { decision.await() }
            check(allowed == true) { if (allowed == null) "操作确认已超时" else "用户拒绝了本次操作" }
        } finally {
            approvalFlow.value = null
            approvalDecision = null
            decision.cancel()
            if (!emergencyStoppedFlag.get()) guardUi.hideAll()
        }
    }

    private fun ensureOperationActive() {
        activeJob?.ensureActive()
        check(activeJob == null || config.allowForeground == operationForeground) { "操作屏幕已切换，请重新发起操作" }
        if (!config.enabled || emergencyStoppedFlag.get() || operationGeneration != stopGeneration.get()) {
            throw CancellationException("手机操控已停止")
        }
    }

    private suspend fun ensureMutationAllowed(backend: MobileBackendKind, checkInput: Boolean = true) {
        ensureOperationActive()
        val expected = guardedForeground
        // Root and Shizuku call this before each command, including each step of clear/type/submit.
        // Verify the target in the same window snapshot that releases the waiting command.
        if (expected != null || !operationForeground || enforceHardDenyOnCurrentOp) {
            val actualPkg = if (checkInput && !operationForeground && expected != null) {
                awaitMainDisplayImeIdle(backend, inspectDisplay = requireNotNull(privateDisplay).id).orEmpty()
            } else detectForegroundPackage(backend)
            MobileUseSecurityPolicy.assertNotHardDenied(
                actualPkg,
                context = if (operationForeground) "主屏自动化操控" else "独立副屏自动化操控",
                userBlockedPackages = config.blockedPackages,
                bypassBuiltinGuards = config.bypassBuiltinGuards,
            )
            if (expected != null && actualPkg != expected) {
                throw IllegalStateException("前台应用已变化，请重新读取界面后操作")
            }
        }
        ensureOperationActive()
    }

    private suspend fun <T> withActiveDriver(generation: Int, run: suspend () -> T): T = withContext(CommandHandle()) {
        opMutex.withLock {
            stopGeneration.checkCurrent(generation)
            check(!emergencyStoppedFlag.get()) { "AI 手机操控已被用户紧急停止" }
            operationGeneration = generation
            operationForeground = config.allowForeground
            activeRoot = currentCoroutineContext()[CommandHandle]
            activeJob = currentCoroutineContext()[Job]
            try {
                ensureOperationActive()
                run()
            } finally {
                activeRoot = null
                activeJob = null
            }
        }
    }

    /** 统一执行入口：供 Agent Hub 反向 RPC 与设置页现场烟测复用。 */
    suspend fun execute(action: String, params: JSONObject = JSONObject()): JSONObject {
        val generation = stopGeneration.get()
        return executeWithGeneration(action, JSONObject(params.toString()), generation)
    }

    private suspend fun executeWithGeneration(action: String, params: JSONObject, generation: Int): JSONObject = withContext(Dispatchers.IO) {
        val act = action.trim().lowercase()
        if (act in setOf("app", "clipboard", "host", "files", "notification", "sms", "contacts", "phone", "data")) {
            val defaultOperation = when (act) {
                "app", "files", "notification", "sms", "contacts" -> "list"
                "phone" -> "state"
                "data" -> "status"
                "host" -> "shell"
                else -> "read"
            }
            params.put("operation", params.optString("operation", defaultOperation).trim().lowercase())
        }
        if (act == "status") {
            val cfg = config
            if (cfg.enabled && !emergencyStoppedFlag.get()) {
                ensurePrivilegedChannelProbed(cfg, waitForShizukuOnColdStart = false)
            }
            val st = refreshStatus()
            val (sw, sh) = currentScreenSize()
            return@withContext st.toJson().apply {
                put("ok", true)
                put("screenWidth", sw)
                put("screenHeight", sh)
            }
        }
        stopGeneration.checkCurrent(generation)
        val cfg = config
        if (!cfg.enabled) {
            throw IllegalStateException("手机操控已关闭，请在「设置 → 手机操控」中开启")
        }
        if (emergencyStoppedFlag.get()) {
            throw IllegalStateException("手机操控已紧急停止，请在「设置 → 手机操控」中恢复")
        }

        if (act == "batch") return@withContext stopGeneration.run(generation) { doBatch(params, generation) }
        if (act == "skydive") return@withContext stopGeneration.run(generation) { SkydiveMobileOps.execute(app, cfg, params) }

        // 剪贴板、设备遥测/硬件、Intent、通知、文件与部分应用操作可由 Android 原生 API 零依赖执行
        val opLower = params.optString("operation", "").trim().lowercase()
        MobileUseSecurityPolicy.checkDomainAllowed(cfg, act, opLower)?.let { denyReason ->
            recordAudit(act, opLower, denyReason, "policy", "denied", "normal")
            refreshStatus()
            throw IllegalStateException(denyReason)
        }
        val isMutating = act in setOf("tap", "swipe", "type", "key", "intent") ||
            (act == "app" && opLower !in setOf("", "list", "foreground", "info", "permissions", "running", "default_apps", "components", "usage_stats", "memory")) ||
            (act == "clipboard" && opLower in setOf("write", "clear")) || (act == "files" && opLower in setOf("pull", "push", "delete", "mkdir")) ||
            (act == "device" && opLower !in setOf("", "telemetry", "info", "network_info", "battery_stats", "sensors_thermal", "wifi_list", "bluetooth_devices", "get_location")) ||
            (act == "notification" && opLower in setOf("reply", "action", "dismiss", "auto_grant", "post")) || (act == "sms" && opLower in setOf("send", "delete", "draft", "mark_read")) ||
            (act == "contacts" && opLower in setOf("add", "delete")) || (act == "phone" && opLower in setOf("dial", "call", "answer", "end_call")) ||
            (act == "data" && opLower in setOf("calendar_add", "calendar_delete", "content_insert", "content_update", "content_delete")) ||
            (act == "host" && (opLower in setOf("shell", "settings_put", "setprop") || (opLower == "logcat" && params.optBoolean("clear"))))

        val isHighRiskConfirm = MobileUseSecurityPolicy.isHighRiskAction(act, opLower, isMutating)
        val isSensitiveRead = act in setOf("screenshot", "ui_tree", "observe") ||
            (act == "clipboard" && opLower == "read") ||
            (act == "notification" && opLower in setOf("", "list", "otp", "wait"))
        val requireUiBackend = act in setOf("screenshot", "ui_tree", "observe", "tap", "swipe", "type", "key")
        val isNonScreenDomain = act in setOf("host", "contacts", "data", "clipboard", "files", "notification") ||
            (act == "sms" && opLower != "draft") ||
            (act == "phone" && opLower in setOf("status", "state", "sim_info", "call_log", "call", "answer", "end_call")) ||
            (act == "intent" && opLower in setOf("broadcast", "start_service")) ||
            (act == "device" && opLower in setOf("", "telemetry", "info", "network_info", "battery_stats", "sensors_thermal", "wifi_list", "wifi_connect", "hotspot", "bluetooth_devices", "ime", "tts", "get_location", "volume", "ringer_mode", "torch", "vibrate", "media", "brightness", "auto_rotate", "rotation", "screen_timeout", "wifi", "data", "bluetooth", "nfc", "airplane", "dark_mode", "dnd", "wake", "sleep", "dismiss_keyguard", "location", "power_save", "stay_awake", "wm_size", "wm_density")) ||
            (act == "app" && opLower in setOf("list", "info", "extract_apk", "permissions", "running", "default_apps", "components", "usage_stats", "memory", "clear_cache", "battery_whitelist", "standby_bucket", "stop", "clear_data", "freeze", "unfreeze", "grant", "revoke", "appops", "install", "uninstall"))

        return@withContext withActiveDriver(generation) {
            guardedForeground = null
            authorizedReadPackages = emptySet()
            enforceHardDenyOnCurrentOp = requireUiBackend || act in setOf("app", "clipboard", "intent", "notification")
            var showedGuard = false
            var resolvedBackend = MobileBackendKind.NONE
            val opStartMs = System.currentTimeMillis()
            try {
                ensureOperationActive()
                val liveConfig = config
                MobileUseSecurityPolicy.checkDomainAllowed(liveConfig, act, opLower)?.let { denyReason ->
                    throw IllegalStateException(denyReason)
                }
                check(!operationForeground || !params.has("displayId")) { "副屏请求不能用于当前屏幕" }
                if (act == "host") {
                    ensurePrivilegedChannelProbed(liveConfig, waitForShizukuOnColdStart = true)
                }
                val hostAccess = if (act == "host") computeStatus().hostShell.requireReady() else null
                val backend = hostAccess?.backend ?: resolveActiveBackend(liveConfig, requireUiBackend = requireUiBackend)
                resolvedBackend = backend
                if (!operationForeground) {
                    if (act == "app" && opLower == "close_display") {
                        check(params.optInt("displayId", -1) == privateDisplay?.id) { "副屏已关闭或更换" }
                        awaitMainDisplayImeIdle(backend, showGuard = false)
                        closeDisplay()
                        recordAudit(act, opLower, "关闭独立副屏", backend.id, "allowed", "low")
                        return@withActiveDriver JSONObject().put("ok", true)
                    }
                    if (requireUiBackend ||
                        (act == "app" && opLower in setOf("launch", "foreground")) ||
                        (act == "intent" && opLower in setOf("open_url", "deep_link", "browser"))
                    ) {
                        activeActionLabel = actionDisplayLabel(act, params)
                        actionCounter.incrementAndGet()
                        refreshStatus()
                        showedGuard = isMutating || act == "screenshot"
                        val displayRes = executeOnDisplay(backend, liveConfig, act, params, showedGuard)
                        recordAudit(act, opLower, actionDisplayLabel(act, params), backend.id, "allowed", "normal")
                        return@withActiveDriver displayRes
                    }
                    check(isNonScreenDomain || liveConfig.bypassBuiltinGuards) {
                        "此操作需要主屏。请在「手机操控 → 作用屏幕」中选择主屏。"
                    }
                }
                if (act == "app") {
                    val explicitAppPkg = if (opLower == "launch") {
                        resolveLaunchPackage(params).also { params.put("packageName", it) }
                    } else {
                        params.optString("packageName").trim()
                    }
                    if (isMutating) {
                        MobileUseSecurityPolicy.assertNotHardDenied(
                            explicitAppPkg,
                            context = "主屏应用操控",
                            userBlockedPackages = liveConfig.blockedPackages,
                            bypassBuiltinGuards = liveConfig.bypassBuiltinGuards,
                        )
                    }
                }
                if (act == "intent") {
                    val explicitIntentPkg = params.optString("packageName").trim()
                    val compPkg = params.optString("component").trim().substringBefore('/', "")
                    val urlPkgs = params.optString("url").trim().takeIf { it.isNotEmpty() && opLower in setOf("open_url", "deep_link", "browser") }?.let { raw ->
                        runCatching { app.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(raw)), 0).mapNotNull { it.activityInfo?.packageName } }.getOrDefault(emptyList())
                    }.orEmpty()
                    MobileUseSecurityPolicy.assertNotHardDenied(
                        *(listOf(explicitIntentPkg, compPkg) + urlPkgs).toTypedArray(),
                        context = "跨应用直达",
                        userBlockedPackages = liveConfig.blockedPackages,
                        bypassBuiltinGuards = liveConfig.bypassBuiltinGuards,
                    )
                }
                val resolvedFilesOp = if (act == "files") {
                    MobileUseExtraOps.resolveHostPathForOperation(
                        operation = opLower.ifEmpty { "list" },
                        rawHostPath = params.opt("hostPath")?.let { path ->
                            require(path is String) { "hostPath 必须为路径字符串" }
                            path
                        }.orEmpty(),
                        isRoot = backend == MobileBackendKind.ROOT,
                    )
                } else null
                if (act == "host" && opLower == "shell") {
                    MobileUseLogic.hostCommand(params, bypassBuiltinGuards = liveConfig.bypassBuiltinGuards)
                }
                val guard = MobileOperationGuard(liveConfig) {
                    ensureOperationActive()
                    check(config == liveConfig) { "手机操控设置已变更，请重新发起操作" }
                }
                if (act == "sms" && opLower == "send") {
                    params.put("phone", MobileUseSecurityPolicy.validateOutboundRecipient(liveConfig, params.optString("phone"), "发送短信"))
                    MobileUseSecurityPolicy.smsBody(params)
                    if (params.has("simSlot")) {
                        val slot = params.optString("simSlot").toIntOrNull()
                        require(slot != null && slot in -1 until Int.MAX_VALUE) { "SIM 卡槽无效" }
                        params.put("simSlot", slot)
                    }
                }
                val needConfirmHighRisk = if (act == "host") {
                    isHighRiskConfirm && hostAccess?.approvalRequired == true
                } else {
                    MobileUseSecurityPolicy.requiresHighRiskConfirmation(liveConfig, act, opLower, isMutating)
                }
                if (needConfirmHighRisk) {
                    val targetPkg = params.optString("packageName").trim().ifEmpty { app.packageName }
                    val confirmDetails = if (act == "files" && resolvedFilesOp != null) {
                        MobileUseSecurityPolicy.formatFilesApprovalDetails(resolvedFilesOp)
                    } else {
                        MobileUseSecurityPolicy.formatHighRiskApprovalDetails(act, opLower, params)
                    }
                    requestUserConfirmation(
                        Approval(
                            id = UUID.randomUUID().toString(),
                            action = if (hostAccess != null) "Android 系统命令 · ${hostAccess.identity}" else actionDisplayLabel(act, params),
                            packageName = targetPkg,
                            details = confirmDetails,
                            returnToApp = false,
                        ),
                    )
                } else if (isMutating && act !in setOf("host", "files", "sms", "contacts", "phone", "data") &&
                    !(act == "device" && opLower in setOf("volume", "ringer_mode", "torch", "vibrate", "media")) &&
                    !(act == "notification" && opLower == "post") &&
                    operationForeground
                ) {
                    checkSensitiveGuard(liveConfig, backend, act, params)
                } else if (isSensitiveRead && operationForeground) {
                    val fgPkg = runCatching { detectForegroundPackage(backend) }.getOrDefault("").trim()
                        .takeUnless(MobileUseLogic::isUnknownPackage).orEmpty()
                    val hasUiDriver = backend != MobileBackendKind.NONE
                    when (
                        MobileUseSecurityPolicy.evaluateSensitiveRead(
                            foregroundPackage = fgPkg,
                            safetyMode = liveConfig.safetyMode,
                            customSensitivePackages = liveConfig.customSensitivePackages,
                            hasUiDriver = hasUiDriver,
                            userBlockedPackages = liveConfig.blockedPackages,
                            bypassBuiltinGuards = liveConfig.bypassBuiltinGuards,
                        )
                    ) {
                        SensitiveReadDecision.DENY_HARD_PACKAGE ->
                            MobileUseSecurityPolicy.assertNotHardDenied(
                                fgPkg,
                                context = "敏感读取",
                                userBlockedPackages = liveConfig.blockedPackages,
                                bypassBuiltinGuards = liveConfig.bypassBuiltinGuards,
                            )
                        SensitiveReadDecision.DENY_UNKNOWN_FOREGROUND ->
                            throw SecurityException("无法确认前台应用，已阻止${actionDisplayLabel(act, params)}。请解锁屏幕或检查权限")
                        SensitiveReadDecision.REQUIRE_CONFIRMATION -> {
                            val targetDisplayPkg = fgPkg.ifBlank { "未知前台应用" }
                            val detailMsg = if (fgPkg.isBlank()) {
                                "未连接界面驱动，无法确认前台应用。允许${actionDisplayLabel(act, params)}吗？"
                            } else {
                                "前台应用 $fgPkg 受保护，允许读取屏幕、界面树、剪贴板或通知吗？"
                            }
                            requestUserConfirmation(
                                Approval(
                                    id = UUID.randomUUID().toString(),
                                    action = actionDisplayLabel(act, params),
                                    packageName = targetDisplayPkg,
                                    details = detailMsg,
                                    returnToApp = fgPkg.isNotBlank(),
                                ),
                            )
                            if (fgPkg.isNotBlank()) {
                                val returned = withTimeoutOrNull(30_000) {
                                    while (detectForegroundPackage(backend) != fgPkg) {
                                        ensureOperationActive()
                                        delay(200)
                                    }
                                    true
                                }
                                check(returned == true) { "未返回目标应用 $fgPkg，本次读取授权已失效" }
                                authorizedReadPackages = setOf(fgPkg)
                            }
                        }
                        SensitiveReadDecision.ALLOW -> {
                            if (fgPkg.isNotBlank()) authorizedReadPackages = setOf(fgPkg)
                        }
                    }
                }
                guard.checkActive()
                val label = actionDisplayLabel(act, params)
                activeActionLabel = label
                lastActionAtMs = System.currentTimeMillis()
                actionCounter.incrementAndGet()
                refreshStatus()
                val isScreenGuardAction = requireUiBackend || act == "intent" || (act == "app" && opLower == "launch")
                var delayedGuardJob: Job? = null
                if (isScreenGuardAction && (isMutating || act == "screenshot")) {
                    showedGuard = true
                    guardUi.showActive(label, showPill = liveConfig.showOverlayPill)
                } else if (isMutating) {
                    // 无界面后台系统命令/数据写入不闪现悬浮窗，仅在耗时超过 1.5s 时展示通知栏急停入口
                    delayedGuardJob = selfBuildScope.launch {
                        delay(1_500L)
                        if (!emergencyStoppedFlag.get()) {
                            showedGuard = true
                            guardUi.showActive(label, showPill = false)
                        }
                    }
                }
                suspend fun verifyReadForeground() {
                    if (isSensitiveRead && operationForeground) {
                        val current = detectForegroundPackage(backend)
                        val stillUnknown = MobileUseLogic.isUnknownPackage(current) && authorizedReadPackages.isEmpty()
                        check(stillUnknown || current in authorizedReadPackages) { "前台应用已变化，读取授权失效" }
                    }
                }
                verifyReadForeground()
                SkydiveMobileOps.guardFreshnessBeforeMutation(liveConfig, act, params)?.let { return@withActiveDriver it }
                val out = try {
                    when (act) {
                    "screenshot" -> doScreenshot(backend, liveConfig, params)
                    "ui_tree" -> doUiTree(backend, liveConfig, params)
                    "observe" -> doObserve(backend, liveConfig, params)
                    "tap" -> SkydiveMobileOps.runInjectedGesture(app, liveConfig, act, params) { doTap(backend, params) }
                    "swipe" -> SkydiveMobileOps.runInjectedGesture(app, liveConfig, act, params) { doSwipe(backend, params) }
                    "type" -> SkydiveMobileOps.runInjectedGesture(app, liveConfig, act, params) { doType(backend, params) }
                    "key" -> SkydiveMobileOps.runInjectedGesture(app, liveConfig, act, params) { doKey(backend, params) }
                    "app" -> doApp(backend, params)
                    "clipboard" -> {
                        if (isMutating && operationForeground) ensureMutationAllowed(backend)
                        doClipboard(backend, params)
                    }
                    "device" -> MobileUseDeviceOps.execute(app, backend, params, guard) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = isMutating, verifyScreenTarget = isMutating && operationForeground)
                    }
                    "intent" -> MobileUseIntentOps.execute(app, backend, activeLinuxRootDir(), params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = true, verifyScreenTarget = operationForeground)
                    }
                    "notification" -> MobileUseExtraOps.executeNotification(app, liveConfig, backend, params) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "files" -> MobileUseExtraOps.executeFiles(app, backend, activeLinuxRootDir(), params, resolvedHostOp = resolvedFilesOp) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "sms" -> MobileUsePhoneDataOps.executeSms(app, liveConfig, backend, params, outboundRateLimiter, guard) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "contacts" -> MobileUsePhoneDataOps.executeContacts(app, liveConfig, backend, params, guard) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "phone" -> MobileUsePhoneDataOps.executePhone(app, liveConfig, backend, params, outboundRateLimiter, guard) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "data" -> MobileUsePhoneDataOps.executeData(app, liveConfig, backend, params, guard) { cmd, timeoutSec ->
                        privilegedExec(backend, cmd, timeoutSec, mutating = false, verifyScreenTarget = false)
                    }
                    "host" -> {
                        val approved = checkNotNull(hostAccess)
                        MobileUseExtraOps.executeHost(approved, params, bypassBuiltinGuards = liveConfig.bypassBuiltinGuards) { cmd, timeoutSec ->
                            ensureOperationActive()
                            approved.verifyCurrent(computeStatus().hostShell)
                            privilegedExec(backend, cmd, timeoutSec, mutating = isMutating, verifyScreenTarget = false)
                        }
                    }
                    else -> throw IllegalArgumentException("不支持的 Mobile-Use 动作：$act")
                    }.also { verifyReadForeground() }
                } finally {
                    delayedGuardJob?.cancel()
                }
                recordAudit(act, opLower, label, backend.id, "allowed", if (isHighRiskConfirm) "high" else if (isMutating) "normal" else "low", System.currentTimeMillis() - opStartMs)
                out
            } catch (e: Throwable) {
                val outcome = if (e is SecurityException || e.message?.contains("拒绝") == true) "denied" else "failed"
                recordAudit(act, opLower, e.message?.take(120) ?: e.javaClass.simpleName, resolvedBackend.id, outcome, if (isHighRiskConfirm) "high" else "normal", System.currentTimeMillis() - opStartMs)
                throw e
            } finally {
                guardedForeground = null
                authorizedReadPackages = emptySet()
                enforceHardDenyOnCurrentOp = false
                activeActionLabel = null
                lastActionAtMs = System.currentTimeMillis()
                if (showedGuard && !emergencyStoppedFlag.get()) guardUi.hideAll(finishTouch = true)
                refreshStatus()
            }
        }
    }

    private suspend fun resolveActiveBackend(cfg: MobileUseConfig, requireUiBackend: Boolean): MobileBackendKind {
        ensurePrivilegedChannelProbed(cfg, waitForShizukuOnColdStart = false)
        val rootOk = isRootEffectivelyAvailable()
        val shizukuOk = shizuku.refreshStatus().ready
        val a11yOk = GaliaisAccessibilityService.instance != null
        val backend = MobileUseLogic.resolveBackend(cfg.preferredBackend, runtimeMode, rootOk, a11yOk, shizukuOk, !cfg.allowForeground)
        if (requireUiBackend && backend == MobileBackendKind.NONE) {
            val hint = when {
                cfg.preferredBackend == MOBILE_BACKEND_ROOT -> "当前强制使用 Root 驱动，但设备未获取 Root 权限"
                cfg.preferredBackend == MOBILE_BACKEND_SHIZUKU -> "当前强制使用 Shizuku 驱动，请先启动 Shizuku 并在「设置 → 手机操控」完成授权"
                cfg.preferredBackend == MOBILE_BACKEND_ACCESSIBILITY -> "当前强制使用无障碍服务，请前往系统无障碍设置开启「$APP_NAME 手机操控」"
                runtimeMode == RUNTIME_MODE_PROOT -> "请在「设置 → 手机操控」检查驱动授权。副屏需要 Root 或 Shizuku。"
                else -> "请在「设置 → 手机操控」中授权 Root、Shizuku 或无障碍服务"
            }
            throw IllegalStateException(hint)
        }
        return backend
    }

    private fun actionDisplayLabel(act: String, params: JSONObject): String = when (act) {
        "screenshot" -> if (params.optInt("recordSec", 0) > 0) "录屏" else if (params.optBoolean("annotate", false)) "标注截屏" else "截屏"
        "ui_tree" -> if (params.optString("waitFor").isNotBlank()) "等待元素" else "读取界面"
        "observe" -> "感知当前界面"
        "batch" -> "批量执行手机步骤"
        "tap" -> when {
            params.optBoolean("doubleTap", false) -> "双击屏幕"
            params.optBoolean("longPress", false) -> "长按屏幕"
            else -> "点击屏幕"
        }
        "swipe" -> when {
            params.has("pinch") || params.has("scale") -> "双指缩放"
            params.optBoolean("drag", false) -> "拖拽屏幕"
            params.optString("scrollUntilText").isNotBlank() -> "滚动查找"
            else -> "滑动屏幕"
        }
        "type" -> "输入文本"
        "key" -> "按键 ${params.optString("key")}"
        "app" -> "应用 ${params.optString("operation", "list")}"
        "clipboard" -> if (params.optString("operation") == "write") "写剪贴板" else "读剪贴板"
        "device" -> "设备 ${params.optString("operation", "telemetry")}"
        "intent" -> "直达 ${params.optString("operation", "open_url")}"
        "notification" -> "通知 ${params.optString("operation", "list")}"
        "files" -> "手机文件 ${params.optString("operation", "list")}"
        "sms" -> "短信 ${params.optString("operation", "list")}"
        "contacts" -> "通讯录 ${params.optString("operation", "list")}"
        "phone" -> "电话 ${params.optString("operation", "state")}"
        "data" -> "手机数据 ${params.optString("operation", "status")}"
        "host" -> "Android 系统命令"
        else -> act
    }

    private suspend fun checkSensitiveGuard(cfg: MobileUseConfig, backend: MobileBackendKind, act: String, params: JSONObject) {
        val fgPkg = detectForegroundPackage(backend)
        MobileUseSecurityPolicy.assertNotHardDenied(
            fgPkg,
            context = "主屏自动化操控",
            userBlockedPackages = cfg.blockedPackages,
            bypassBuiltinGuards = cfg.bypassBuiltinGuards,
        )
        if (cfg.safetyMode == MOBILE_SAFETY_UNRESTRICTED || cfg.bypassBuiltinGuards) return
        // 主动启动应用/直达 URL/打开设置时允许当前屏幕位于锁屏桌面或未聚焦状态，但仍检查目标包名
        val isSelfLaunch = (act == "app" && params.optString("operation") == "launch") || act == "intent"
        if (!isSelfLaunch) {
            check(fgPkg.isNotBlank()) { "无法确认前台应用，请检查手机操控权限后重试" }
            guardedForeground = fgPkg
        } else if (fgPkg.isNotBlank()) {
            guardedForeground = fgPkg
        }
        val targetPkg = if (act == "app" && params.optString("operation") == "launch") {
            resolveLaunchPackage(params).also { params.put("packageName", it) }
        } else if (act == "app" || act == "intent") params.optString("packageName").trim() else ""
        MobileUseSecurityPolicy.assertNotHardDenied(
            targetPkg,
            context = "主屏应用操控",
            userBlockedPackages = cfg.blockedPackages,
            bypassBuiltinGuards = cfg.bypassBuiltinGuards,
        )
        val blockedPkg = listOf(fgPkg, targetPkg).firstOrNull {
            MobileUseLogic.isSensitivePackage(it, cfg.customSensitivePackages)
        }
        if (blockedPkg != null || cfg.safetyMode == MOBILE_SAFETY_STRICT) {
            val request = Approval(UUID.randomUUID().toString(), actionDisplayLabel(act, params), blockedPkg ?: fgPkg,
                JSONObject(params.toString()).apply { remove("confirmSensitive") }.toString(2))
            requestUserConfirmation(request)
            // 审批会切换到本应用；只在原应用重新成为前台后执行本次操作。
            val returned = withTimeoutOrNull(30_000) {
                while (detectForegroundPackage(backend) != fgPkg) {
                    ensureOperationActive()
                    delay(200)
                }
                true
            }
            check(returned == true) { "未返回目标应用，本次授权已失效" }
        }
        ensureMutationAllowed(backend)
    }

    @Synchronized private fun closeDisplay() {
        val session = privateDisplay ?: return
        privateDisplay = null
        session.close()
        displayPackage = null
        lastUiNodes = emptyList()
    }

    private suspend fun executeOnDisplay(
        backend: MobileBackendKind, cfg: MobileUseConfig, act: String, params: JSONObject, showGuard: Boolean,
    ): JSONObject {
        check(MobileDisplaySession.supported(backend)) {
            "独立副屏需要 Android 14 及以上和已授权的 Root 或 Shizuku"
        }
        val operation = params.optString("operation").trim().lowercase()
        val isUrlLaunch = act == "intent" && operation in setOf("open_url", "deep_link", "browser")
        val launch = (act == "app" && operation == "launch") || isUrlLaunch
        if (!launch) check(privateDisplay != null && params.optInt("displayId", -1) == privateDisplay?.id) {
            "请使用启动目标应用时返回的 displayId，副屏关闭后需重新启动应用"
        }
        val launchUrl = params.optString("url").trim()
        val pkg = when {
            isUrlLaunch -> {
                require(launchUrl.isNotEmpty() && "://" in launchUrl) { "请提供有效的 URL，如 https://example.com" }
                val explicit = params.optString("packageName").trim()
                explicit.ifEmpty { MobileUseIntentOps.resolveBrowserPackage(app) }.ifEmpty {
                    error("未检测到可用的浏览器应用，请指定 packageName")
                }
            }
            launch -> resolveLaunchPackage(params)
            else -> displayPackage ?: error("请先在副屏启动目标应用")
        }
        MobileUseSecurityPolicy.assertNotHardDenied(
            pkg,
            context = "独立副屏操控",
            userBlockedPackages = cfg.blockedPackages,
            bypassBuiltinGuards = cfg.bypassBuiltinGuards,
        )
        if (!cfg.bypassBuiltinGuards && cfg.safetyMode != MOBILE_SAFETY_UNRESTRICTED && (cfg.safetyMode == MOBILE_SAFETY_STRICT || MobileUseLogic.isSensitivePackage(pkg, cfg.customSensitivePackages))) {
            if (!launch) MobileUseSecurityPolicy.assertNotHardDenied(
                detectForegroundPackage(backend),
                context = "独立副屏操控",
                userBlockedPackages = cfg.blockedPackages,
                bypassBuiltinGuards = cfg.bypassBuiltinGuards,
            )
            // The approval dialog itself can take focus, even for a read-only request.
            awaitMainDisplayImeIdle(backend, showGuard = false)
            requestUserConfirmation(Approval(UUID.randomUUID().toString(), actionDisplayLabel(act, params), pkg, "操作独立副屏中的 $pkg", returnToApp = false))
        }
        ensureOperationActive()
        // Approval owns the guard until its finally block runs.
        if (showGuard) guardUi.showActive("副屏 · $activeActionLabel", config.showOverlayPill, MobileStopMode.SECONDARY)
        if (launch) {
            awaitMainDisplayImeIdle(backend)
            val component = if (!isUrlLaunch && launchUrl.isEmpty()) {
                app.packageManager.getLaunchIntentForPackage(pkg)?.component ?: error("目标应用缺少启动入口")
            } else null
            val mainFg = detectForegroundPackage(backend, DisplayTarget.MAIN_DISPLAY)
            if (mainFg == pkg) {
                error("目标应用正在主屏前台使用中，请切离该应用、改用主屏或选择其他应用")
            }
            if (displayPackage != null && displayPackage != pkg) closeDisplay()
            val create = privateDisplay == null
            if (create) {
                // 副屏在 Shizuku UserService（shell 域）里创建，经 binder 调用：
                // 原先 app 建 LocalServerSocket + shell 里的 app_process 去连，被 SELinux
                // connectto（shell → untrusted_app）拒绝，副屏服务永远起不来。
                val session = MobileDisplaySession.start(shizuku)
                privateDisplay = session
            }
            var launching = false
            try {
                // Creating the host can take seconds. Do not reuse the pre-creation sample.
                awaitMainDisplayImeIdle(backend)
                val id = requireNotNull(privateDisplay).id
                launching = true
                val startCmd = if (launchUrl.isNotEmpty()) {
                    "am start -W --display $id --activity-multiple-task -f 0x18000000 -a android.intent.action.VIEW -d ${shQuote(launchUrl)} -p ${shQuote(pkg)}"
                } else {
                    "am start -W --display $id --activity-multiple-task -f 0x18000000 -n ${shQuote(requireNotNull(component).flattenToString())}"
                }
                val start = privilegedExec(backend, startCmd)
                check(start?.exitCode == 0 && !start.stdout.contains("Error:")) { "副屏启动失败：${start?.stdout?.take(240).orEmpty()}" }
                check(withTimeoutOrNull(5000) {
                    while (detectForegroundPackage(backend) != pkg) { ensureOperationActive(); delay(120) }
                    true
                } == true) { "系统未将目标窗口放在副屏。请改用主屏或先关闭该应用的主屏任务" }
                displayPackage = pkg
                lastUiNodes = emptyList()
                return JSONObject().put("ok", true).put("displayId", id).put("packageName", pkg).apply {
                    if (launchUrl.isNotEmpty()) put("url", launchUrl)
                }
            } catch (e: Throwable) {
                if (create || launching) closeDisplay()
                throw e
            }
        }
        val display = privateDisplay ?: error("副屏已关闭，请重新启动目标应用")
        guardedForeground = pkg
        ensureMutationAllowed(backend, checkInput = MobileUseLogic.mayDisruptMainDisplayImeOnSecondary(act, operation))
        authorizedReadPackages = setOf(pkg)
        val input = "input -d ${display.id}"
        val result = when (act) {
            "app" -> JSONObject().put("ok", true).put("packageName", pkg)
            "screenshot" -> {
                require(!params.optBoolean("wakeScreen") && params.optInt("recordSec") <= 0) { "副屏不支持唤醒主屏或主屏录制" }
                doScreenshot(backend, cfg, params)
            }
            "ui_tree" -> doUiTree(backend, cfg, params)
            "observe" -> doObserve(backend, cfg, params)
            "tap" -> doTap(backend, params)
            "swipe" -> doSwipe(backend, params)
            "type" -> {
                focusTypeTargetIfSpecified(backend, params)
                val text = params.getString("text")
                val clearFirst = params.optBoolean("clearFirst")
                val submit = params.optBoolean("submit")
                val svc = GaliaisAccessibilityService.instance
                if (svc != null) {
                    check(svc.performTextInput(
                        text, clearFirst, submit,
                        ::ensureOperationActive, display.id, pkg,
                        bypassBuiltinGuards = cfg.bypassBuiltinGuards,
                        userBlockedPackages = cfg.blockedPackages,
                    )) { "副屏没有可编辑的输入框" }
                } else {
                    val isAscii = text.isNotEmpty() && text.all { it.code in 32..126 } && !text.contains("%s")
                    ensureMutationAllowed(backend)
                    val daemonTyped = if (ensureControlDaemon(backend)) {
                        if (!isAscii) controlDaemon.typeUnicode(display.id, text, clearFirst, submit, allowPasswordInput = cfg.bypassBuiltinGuards)
                        else controlDaemon.textAscii(display.id, text, clearFirst, submit) ||
                            controlDaemon.typeUnicode(display.id, text, clearFirst, submit, allowPasswordInput = cfg.bypassBuiltinGuards)
                    } else false
                    if (!daemonTyped) {
                        require(isAscii) { "副屏输入此文本需要开启 $APP_NAME 无障碍服务或常驻 Binder 控制引擎" }
                        val commands = buildList {
                            if (clearFirst) { add("$input keycombination 113 29"); add("$input keyevent 67") }
                            add("$input text ${shQuote(text.replace(" ", "%s"))}")
                            if (submit) add("$input keyevent 66")
                        }
                        for (cmd in commands) check(privilegedExec(backend, cmd, mutating = true)?.exitCode == 0) { "副屏输入失败" }
                    }
                }
                JSONObject().put("ok", true).put("length", text.length)
            }
            "key" -> {
                val key = MobileUseLogic.normalizeKeyName(params.getString("key"))
                require(key in setOf("back", "enter", "delete", "tab", "escape")) { "该按键作用于整台设备，副屏无法执行" }
                val code = MobileUseLogic.toAndroidKeyCode(key) ?: error("副屏不支持此按键")
                ensureMutationAllowed(backend)
                val daemonKey = ensureControlDaemon(backend) && controlDaemon.key(display.id, code)
                if (!daemonKey) {
                    check(privilegedExec(backend, "$input keyevent $code", mutating = true)?.exitCode == 0) { "副屏按键失败" }
                }
                JSONObject().put("ok", true)
            }
            else -> error("副屏不支持此操作")
        }
        return result.put("displayId", display.id)
    }

    private suspend fun awaitMainDisplayImeIdle(
        backend: MobileBackendKind,
        showGuard: Boolean = true,
        inspectDisplay: Int? = null,
    ): String? {
        val probe = if (inspectDisplay == null) MainDisplayIme.PROBE else MainDisplayIme.PROBE_WITH_FOCUS
        var snapshot: String? = null
        var waiting = false
        var visible: Boolean? = null
        val idle = MobileUseLogic.waitUntilMainImeIdle(
            isImeVisible = {
                visible = MainDisplayIme.read(
                    accessibilityVisible = { GaliaisAccessibilityService.instance?.isMainDisplayImeVisible() == true },
                    snapshot = {
                        snapshot = privilegedExec(backend, probe, timeoutSec = 3)?.takeIf { it.exitCode == 0 }?.stdout
                        snapshot
                    },
                )
                visible
            },
            onCheckActive = ::ensureOperationActive,
            onWaiting = {
                if (showGuard) {
                    waiting = true
                    guardUi.showActive("副屏 · 等待主屏键盘收起", config.showOverlayPill, MobileStopMode.SECONDARY)
                }
            },
        )
        check(idle) {
            if (visible == null) "无法确认主屏键盘状态，副屏操作已暂停" else "主屏正在输入，副屏操作已暂停"
        }
        if (waiting) guardUi.showActive("副屏 · ${activeActionLabel.orEmpty()}", config.showOverlayPill, MobileStopMode.SECONDARY)
        return inspectDisplay?.let { focusedPackageOnDisplay(snapshot.orEmpty(), it) }
    }

    private fun inputCommand(): String = if (operationForeground) "input" else "input -d ${requireNotNull(privateDisplay).id}"

    private fun currentScreenSize(): Pair<Int, Int> {
        if (privateDisplay != null && !operationForeground) return 720 to 1280
        val wm = app.getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        }
        val dm: DisplayMetrics = app.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
    }

    private fun activeLinuxRootDir(): File =
        File(app.filesDir, if (runtimeMode == RUNTIME_MODE_PROOT) "linux-proot" else "linux")

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    /**
     * `RootFsDaemon` 使用 `env -i` 隔离环境，而 Android 的 `uiautomator`/`input`/`am`/`monkey`/`cmd`
     * 底层依赖 `app_process`，必须带上宿主进程的 `ANDROID_*` 与 `*CLASSPATH` 系统变量。
     */
    private suspend fun rootAndroidExec(
        command: String,
        timeoutSec: Int = 25,
        mutating: Boolean = false,
        verifyScreenTarget: Boolean = mutating,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput {
        currentCoroutineContext().ensureActive()
        if (verifyScreenTarget) ensureMutationAllowed(MobileBackendKind.ROOT)
        val operationJob = currentCoroutineContext()[Job]
        val handle = currentCoroutineContext()[CommandHandle]
        return fileManager.rootDaemon.exec(
            script = androidHostCommand(command),
            retryOnDisconnect = !mutating,
            timeoutMs = (timeoutSec.coerceAtLeast(1) * 1000L),
            beforeExecute = {
                operationJob?.ensureActive()
                if (handle != null || mutating) ensureOperationActive()
            },
            handle = handle,
        )
    }

    private fun androidHostCommand(command: String): String {
        val envKeys = listOf(
            "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
            "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
            "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS",
        )
        val exports = buildString {
            for (k in envKeys) {
                val v = System.getenv(k)
                if (!v.isNullOrEmpty()) append("export ").append(k).append('=').append(shQuote(v)).append("; ")
            }
        }
        return "( $exports$command )"
    }

    private suspend fun privilegedExec(
        backend: MobileBackendKind,
        command: String,
        timeoutSec: Int = 25,
        mutating: Boolean = false,
        verifyScreenTarget: Boolean = mutating,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput? = when (backend) {
        MobileBackendKind.ROOT -> rootAndroidExec(
            command,
            timeoutSec = timeoutSec,
            mutating = mutating,
            verifyScreenTarget = verifyScreenTarget,
        )
        MobileBackendKind.SHIZUKU -> {
            currentCoroutineContext().ensureActive()
            if (verifyScreenTarget) ensureMutationAllowed(backend)
            shizuku.exec(command, timeoutSec, retryOnDisconnect = !mutating)
        }
        else -> {
            if (isRootEffectivelyAvailable()) rootAndroidExec(
                command,
                timeoutSec = timeoutSec,
                mutating = mutating,
                verifyScreenTarget = verifyScreenTarget,
            ) else if (shizuku.refreshStatus().ready) shizuku.exec(command, timeoutSec, retryOnDisconnect = !mutating)
            else null
        }
    }

    /** 调试工具箱专用特权命令入口（优先复用 Root / Shizuku 通道；变更命令强制校验高权限开关与急停状态）。 */
    internal suspend fun runDebugPrivilegedCommand(
        command: String,
        timeoutSec: Int = 12,
        mutating: Boolean = false,
    ): com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput? = withContext(Dispatchers.IO) {
        ensurePrivilegedChannelProbed(config, waitForShizukuOnColdStart = false)
        val status = refreshStatus()
        if (mutating) {
            check(!status.emergencyStopped) { "手机操控处于急停状态，已禁止写入操作" }
            check(settings.state.value.mobileUse.enabled) { "请先在「设置 → 手机操控」中启用高权限后再执行变更操作" }
        }
        val backend = when {
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuAlive && status.shizukuGranted -> MobileBackendKind.SHIZUKU
            else -> MobileBackendKind.NONE
        }
        if (backend == MobileBackendKind.NONE) return@withContext null
        if (mutating) withActiveDriver(stopGeneration.get()) {
            privilegedExec(backend, command, timeoutSec, mutating = true)
        } else privilegedExec(backend, command, timeoutSec)
    }

    /** 调试工具箱专用 UI 层级树抓拍入口（只读，兼容无障碍 / Shizuku / Root）。 */
    internal enum class DisplayTarget {
        MAIN_DISPLAY, OPERATION;
        fun usesPrivateDisplay(foreground: Boolean) = this == OPERATION && !foreground
    }

    internal suspend fun dumpUiTreeForDebug(maxNodes: Int = 140, displayTarget: DisplayTarget): Pair<String, List<UiTreeNode>> = withContext(Dispatchers.IO) {
        val status = refreshStatus()
        val backend = when {
            status.accessibilityConnected -> MobileBackendKind.ACCESSIBILITY
            status.rootAvailable -> MobileBackendKind.ROOT
            status.shizukuAlive && status.shizukuGranted -> MobileBackendKind.SHIZUKU
            runtime.rootAvailable.value == null && runCatching {
                fileManager.rootDaemon.exec("id -u").let { it.exitCode == 0 && it.stdout.trim() == "0" }
            }.getOrDefault(false) -> MobileBackendKind.ROOT.also { cachedDaemonRootOk = true }
            else -> throw IllegalStateException("请先授权无障碍服务、Shizuku 或 Root 后再抓取界面层级树")
        }
        dumpNodesRaw(backend, maxNodes, allWindows = false, displayTarget = displayTarget)
    }

    private suspend fun detectForegroundPackage(backend: MobileBackendKind, displayTarget: DisplayTarget = DisplayTarget.OPERATION): String {
        val privateTarget = displayTarget.usesPrivateDisplay(operationForeground)
        if (privateTarget || backend in setOf(MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU)) {
            val id = if (privateTarget) privateDisplay?.id ?: return "" else 0
            val dump = privilegedExec(backend, "dumpsys window displays") ?: return ""
            return focusedPackageOnDisplay(dump.stdout, id)
        }
        return GaliaisAccessibilityService.instance?.currentForegroundPackage().orEmpty()
    }

    private suspend fun cleanupRecording(backend: MobileBackendKind, tmp: String) {
        val command = "rm -f -- ${shQuote(tmp)}"
        val result = if (backend == MobileBackendKind.ROOT) fileManager.rootDaemon.exec(command)
            else shizuku.exec(command, 10)
        check(result.exitCode == 0) { "清理录屏临时文件失败" }
    }

    private suspend fun doScreenshot(backend: MobileBackendKind, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (params.optBoolean("wakeScreen", false) && hasPriv) {
            privilegedExec(backend, "input keyevent 224", timeoutSec = 8)
            delay(350)
        }
        val recordSec = params.optInt("recordSec", 0)
        if (recordSec > 0) {
            if (!hasPriv) throw IllegalStateException("短录屏功能需要 Root 或 Shizuku 驱动")
            val sec = recordSec.coerceIn(1, 30)
            val tmpMp4 = "/data/local/tmp/galiais-rec-${UUID.randomUUID()}.mp4"
            return withRecordingCleanup({ cleanupRecording(backend, tmpMp4) }) {
                val res = privilegedExec(backend, "screenrecord --time-limit $sec --size 720x1280 ${shQuote(tmpMp4)}", timeoutSec = sec + 15)
                check(res?.exitCode == 0) { "录屏失败：${res?.stdout}" }
                val root = activeLinuxRootDir().canonicalFile
                val dir = File(root, "home/agent/.galiais/mobile-shots")
                val out = File(dir, "rec-${UUID.randomUUID()}.mp4")
                val enter = com.galiais.agent.engine.fs.RootFsDaemon.enterGuestDirectory(dir, root, create = true)
                try {
                    val read = "cat -- ${shQuote(tmpMp4)}"
                    if (backend == MobileBackendKind.SHIZUKU) {
                        check(dir.canonicalFile == dir && (dir.isDirectory || dir.mkdirs())) { "无法安全打开录屏目录" }
                        check(out.createNewFile()) { "无法创建录屏文件" }
                        check(shizuku.execToFile(read, out, timeoutSec = 20, maxBytes = 128L * 1024 * 1024) == 0) { "导出录屏失败" }
                    } else {
                        val cp = privilegedExec(backend, "umask 022\n" + enter + "set -C; $read > ${shQuote(out.name)}", timeoutSec = 20)
                        check(cp?.exitCode == 0) { "导出录屏失败：${cp?.stdout}" }
                    }
                    check(out.length() > 0) { "录屏文件为空" }
                    if (backend == MobileBackendKind.ROOT) {
                        rotateRecordings(dir, out) { expired ->
                            for (batch in expired.chunked(64)) {
                                val names = batch.joinToString(" ") { shQuote("./" + it.name) }
                                check(privilegedExec(backend, enter + "rm -f -- $names")?.exitCode == 0) { "录屏轮转失败" }
                            }
                        }
                    } else rotateRecordings(dir, out)
                } catch (error: Throwable) {
                    if (!out.delete() && backend == MobileBackendKind.ROOT) {
                        withContext(NonCancellable) { fileManager.rootDaemon.exec(enter + "rm -f -- ${shQuote(out.name)}") }
                    }
                    throw error
                }
                JSONObject().put("ok", true).put("backend", backend.id).put("recordedSeconds", sec)
                    .put("guestPath", "/home/agent/.galiais/mobile-shots/${out.name}")
                    .put("bytes", out.length()).put("mimeType", "video/mp4")
            }
        }

        val maxWidth = params.optInt("maxWidth", cfg.screenshotMaxWidth).coerceIn(360, 1440)
        val quality = params.optInt("quality", cfg.screenshotQuality).coerceIn(40, 95)
        val includeImage = params.optBoolean("includeImage", true)
        val annotate = params.optBoolean("annotate", false)
        val cropArr = params.optJSONArray("crop")?.let { arr ->
            if (arr.length() >= 4) intArrayOf(arr.optInt(0), arr.optInt(1), arr.optInt(2), arr.optInt(3)) else null
        }

        var daemonFastShot: DaemonScreenshotResult? = null
        val (decodedBitmap, origW, origH) = SkydiveMobileOps.withOverlayHidden {
            if (!operationForeground) {
                val bmp = requireNotNull(privateDisplay).screenshot(); Triple(bmp, bmp.width, bmp.height)
            } else when (backend) {
                MobileBackendKind.ACCESSIBILITY -> {
                    val bmp = (GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")).captureScreenshotBitmap()
                    Triple(bmp, bmp.width, bmp.height)
                }
                MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                    val direct = if (ensureControlDaemon(backend)) controlDaemon.screenshot(maxWidth = maxWidth, quality = quality, crop = cropArr) else null
                    if (direct != null) { daemonFastShot = direct; Triple(direct.bitmap, direct.screenWidth, direct.screenHeight) }
                    else captureScreenshotBitmapViaPriv(backend, targetMaxWidth = if (cropArr == null) maxWidth else 0)
                }
                MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
            }
        }
        var currentBitmap: Bitmap = decodedBitmap

        val outW: Int
        val outH: Int
        val jpegBytes: ByteArray
        var somNodes: List<UiTreeNode> = emptyList()
        try {
            if (daemonFastShot != null && !annotate) {
                outW = daemonFastShot.width
                outH = daemonFastShot.height
                jpegBytes = daemonFastShot.jpegBytes
            } else {
                if (annotate && cropArr == null) {
                    val (_, nodes) = runCatching {
                        dumpNodesRaw(backend, 140, windowFilter = { pkg ->
                            MobileUseSecurityPolicy.isUiWindowPackageAuthorized(pkg, cfg.safetyMode, cfg.customSensitivePackages, authorizedReadPackages, cfg.blockedPackages)
                        })
                    }.getOrDefault("" to emptyList())
                    lastUiNodes = nodes
                    somNodes = MobileUseLogic.filterInteractiveNodesForSoM(nodes, maxLabels = 45)
                }

                if (cropArr != null && daemonFastShot == null) {
                    val cropped = MobileUseAnnotator.cropBitmap(currentBitmap, cropArr)
                    if (cropped !== currentBitmap) currentBitmap.recycle()
                    currentBitmap = cropped
                }

                if (currentBitmap.width > maxWidth) {
                    val targetH = ((currentBitmap.height.toFloat() * maxWidth) / currentBitmap.width).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(currentBitmap, maxWidth, targetH, true)
                    if (scaled !== currentBitmap) currentBitmap.recycle()
                    currentBitmap = scaled
                }

                if (annotate && somNodes.isNotEmpty()) {
                    val annotated = MobileUseAnnotator.drawSetOfMark(currentBitmap, somNodes, origW, origH)
                    if (annotated !== currentBitmap) currentBitmap.recycle()
                    currentBitmap = annotated
                }

                outW = currentBitmap.width
                outH = currentBitmap.height
                val baos = ByteArrayOutputStream()
                currentBitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                jpegBytes = baos.toByteArray()
            }
        } finally {
            if (!currentBitmap.isRecycled) currentBitmap.recycle()
        }

        val (guestPath, hostFile) = persistMobileShot(activeLinuxRootDir(), app.cacheDir, jpegBytes)
        return JSONObject().apply {
            put("ok", true)
            put("backend", backend.id)
            put("guestPath", guestPath ?: JSONObject.NULL)
            put("storageLocation", if (guestPath == null) "app_cache" else "rootfs")
            put("hostPath", hostFile.absolutePath)
            put("screenWidth", origW)
            put("screenHeight", origH)
            put("width", outW)
            put("height", outH)
            put("bytes", jpegBytes.size)
            put("mimeType", "image/jpeg")
            if (annotate) {
                put("annotated", true)
                val marks = JSONArray()
                somNodes.forEach { n ->
                    marks.put(
                        JSONObject()
                            .put("index", n.index)
                            .put("label", n.text.ifEmpty { n.contentDesc.ifEmpty { n.resourceId.ifEmpty { n.className.substringAfterLast('.') } } })
                            .put("center", JSONArray(listOf(n.centerX, n.centerY))),
                    )
                }
                put("marks", marks)
            }
            if (includeImage) {
                put("_mcpImageBase64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                put("_mcpMimeType", "image/jpeg")
            }
        }
    }

    private suspend fun captureScreenshotBitmapViaPriv(backend: MobileBackendKind, targetMaxWidth: Int = 0): Triple<Bitmap, Int, Int> =
        withPrivateScreenshotFile(app.cacheDir) { readFile ->
            if (backend == MobileBackendKind.SHIZUKU) {
                // 通过 AIDL ParcelFileDescriptor 管道直接流式接收 screencap PNG，彻底消除 Binder 1MB 事务上限与 OOM 风险
                val exitCode = shizuku.execToFile("screencap -p", readFile, timeoutSec = 20)
                if (exitCode != 0) {
                    throw IllegalStateException("Shizuku 截屏失败 · 退出码 $exitCode")
                }
            } else {
                // Redirect into the app-owned inode instead of creating a root-owned mode-600 file.
                val res = privilegedExec(backend, "screencap -p > ${shQuote(readFile.absolutePath)}", timeoutSec = 20)
                if (res == null || res.exitCode != 0) {
                    throw IllegalStateException("${backend.label} 截屏失败：${res?.stdout?.ifBlank { "screencap exit=${res.exitCode}" }}")
                }
            }
            check(readFile.length() > 0L) { "截图命令未生成图像数据" }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                readFile.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
            } catch (error: java.io.IOException) {
                throw IllegalStateException("无法读取截图临时文件", error)
            }
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            check(origW > 0 && origH > 0) { "截图输出不是有效的图像数据" }
            var sampleSize = 1
            if (targetMaxWidth > 0 && origW > targetMaxWidth) {
                while (origW / (sampleSize * 2) >= targetMaxWidth) {
                    sampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = try {
                readFile.inputStream().use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            } catch (error: java.io.IOException) {
                throw IllegalStateException("无法读取截图临时文件", error)
            } ?: throw IllegalStateException("截图输出不是有效的图像数据")
            Triple(bitmap, origW, origH)
        }

    private suspend fun dumpNodesRaw(
        backend: MobileBackendKind,
        maxNodes: Int,
        allWindows: Boolean = false,
        windowFilter: ((String) -> Boolean)? = null,
        expectedWindows: Set<Pair<Int, String>>? = null,
        displayTarget: DisplayTarget = DisplayTarget.OPERATION,
    ): Pair<String, List<UiTreeNode>> {
        if (displayTarget.usesPrivateDisplay(operationForeground)) {
            val dispId = requireNotNull(privateDisplay).id
            val service = GaliaisAccessibilityService.instance
            if (service != null) {
                val dump = service.dumpUiTree(
                    maxNodes, displayId = dispId, targetPackage = displayPackage,
                    windowPackageFilter = windowFilter, expectedWindows = expectedWindows,
                    bypassBuiltinGuards = config.bypassBuiltinGuards, userBlockedPackages = config.blockedPackages,
                )
                return dump.packageName to dump.nodes
            }
            if (expectedWindows == null && (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) && ensureControlDaemon(backend)) {
                controlDaemon.uiTree(maxNodes, allWindows = true, displayId = dispId)?.let { (dPkg, dNodes) ->
                    val target = displayPackage.orEmpty()
                    val scoped = dNodes.filter { n ->
                        (target.isEmpty() || n.packageName == target) && (windowFilter == null || windowFilter(n.packageName))
                    }
                    if (scoped.isNotEmpty()) return (dPkg.ifEmpty { target }) to scoped
                }
            }
            error("读取副屏控件需要开启 $APP_NAME 无障碍服务")
        }
        if (expectedWindows != null || allWindows) {
            val service = GaliaisAccessibilityService.instance ?: error("读取多窗口界面树需要开启 $APP_NAME 无障碍服务")
            val dump = service.dumpUiTree(
                maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows,
                bypassBuiltinGuards = config.bypassBuiltinGuards, userBlockedPackages = config.blockedPackages,
            )
            return dump.packageName to dump.nodes
        }
        return when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                val dump = svc.dumpUiTree(
                    maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows,
                    bypassBuiltinGuards = config.bypassBuiltinGuards, userBlockedPackages = config.blockedPackages,
                )
                dump.packageName to dump.nodes
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                // 1) 优先常驻 Binder 非破坏性 UiAutomation 毫秒级内存读树（零 uiautomator 子进程、零磁盘 XML）
                if (ensureControlDaemon(backend)) {
                    controlDaemon.uiTree(maxNodes, allWindows = false, displayId = 0)?.let { (dPkg, dNodes) ->
                        val pkg = dPkg.ifEmpty { dNodes.firstOrNull { it.packageName.isNotEmpty() }?.packageName ?: detectForegroundPackage(backend, displayTarget) }
                        val filtered = if (windowFilter == null) dNodes else dNodes.filter { windowFilter(it.packageName) }
                        if (filtered.isNotEmpty()) return pkg to filtered
                    }
                }
                // 2) 回退 uiautomator dump 与无障碍
                val tmpXml = "/data/local/tmp/galiais-ui-${System.currentTimeMillis()}.xml"
                val qXml = shQuote(tmpXml)
                val res = privilegedExec(
                    backend,
                    "rm -f $qXml; uiautomator dump $qXml >/dev/null 2>&1 && cat $qXml; __rc=\$?; rm -f $qXml; (exit \$__rc)",
                    timeoutSec = 20,
                )
                if (res == null || res.exitCode != 0 || !res.stdout.contains("<hierarchy")) {
                    // 若系统上同时开了无障碍导致 uiautomator dump 冲突，自动回退无障碍毫秒级读树
                    val a11y = GaliaisAccessibilityService.instance
                    if (a11y != null) {
                        val dump = a11y.dumpUiTree(
                            maxNodes, allWindows = allWindows, windowPackageFilter = windowFilter, expectedWindows = expectedWindows,
                            bypassBuiltinGuards = config.bypassBuiltinGuards, userBlockedPackages = config.blockedPackages,
                        )
                        return dump.packageName to dump.nodes
                    }
                    throw IllegalStateException("${backend.label} 读取 UI 树失败：${res?.stdout?.take(240)?.ifBlank { "uiautomator dump 失败" }}")
                }
                val nodes = MobileUseLogic.parseUiAutomatorXml(res.stdout, maxNodes)
                val pkg = nodes.firstOrNull { it.packageName.isNotEmpty() }?.packageName ?: detectForegroundPackage(backend, displayTarget)
                pkg to (if (windowFilter == null) nodes else nodes.filter { windowFilter(it.packageName) })
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
    }

    private suspend fun doUiTree(backend: MobileBackendKind, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val maxNodes = params.optInt("maxNodes", 140).coerceIn(10, 240)
        val allWindows = params.optBoolean("allWindows", false)
        val query = params.optString("query").trim().takeIf { it.isNotEmpty() }
        val waitFor = params.optString("waitFor").trim().takeIf { it.isNotEmpty() }
        val waitGone = params.optString("waitGone").trim().takeIf { it.isNotEmpty() }
        val timeoutMs = params.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)

        val expected = authorizedReadPackages.singleOrNull()
        if (expected == null && !cfg.bypassBuiltinGuards) error("缺少本次读取的前台应用授权")
        val displayId = if (operationForeground) 0 else requireNotNull(privateDisplay).id
        val polling = waitFor != null || waitGone != null
        val service = GaliaisAccessibilityService.instance
        if (allWindows) requireNotNull(service) { "多窗口读取需要无障碍服务" }
        suspend fun windowScope(): Set<Pair<Int, String>> {
            if (service != null) return service.windowScope(displayId)
            val dump = privilegedExec(backend, "dumpsys window windows | grep -E 'Window #[0-9]+ Window|mDisplayId=|mHasSurface=|mOwnerUid='")
            check(dump?.exitCode == 0) { "无法核验屏幕上的窗口集合" }
            return MobileUseLogic.windowScopeFromDump(requireNotNull(dump).stdout, displayId)
        }
        val initialWindows = if ((polling || allWindows) && !cfg.bypassBuiltinGuards) windowScope() else null
        suspend fun verifyFrame() {
            ensureOperationActive()
            if (expected != null && !cfg.bypassBuiltinGuards) {
                check(detectForegroundPackage(backend) == expected) { "前台应用已变化，读取授权失效" }
            }
            if (initialWindows != null) {
                MobileUseSecurityPolicy.requireSameWindows(initialWindows, windowScope())
            }
        }
        suspend fun readFrame(): Pair<String, List<UiTreeNode>> {
            verifyFrame()
            val authSet = if (expected != null) setOf(expected) else emptySet()
            val frame = dumpNodesRaw(backend, maxNodes, allWindows, expectedWindows = if (service != null) initialWindows else null, windowFilter = { pkg ->
                MobileUseSecurityPolicy.isUiWindowPackageAuthorized(
                    pkg, cfg.safetyMode, cfg.customSensitivePackages, authSet, cfg.blockedPackages,
                    bypassBuiltinGuards = cfg.bypassBuiltinGuards,
                )
            })
            if (expected != null && !cfg.bypassBuiltinGuards) {
                check(frame.first == expected) { "采集窗口与授权前台不一致" }
            }
            verifyFrame()
            return frame
        }
        var pkg = ""
        var allNodes: List<UiTreeNode> = emptyList()
        var waitMatched = true
        val startMs = System.currentTimeMillis()
        if (waitFor != null || waitGone != null) {
            waitMatched = false
            val deadline = startMs + timeoutMs
            while (System.currentTimeMillis() <= deadline) {
                ensureOperationActive()
                val pair = readFrame()
                pkg = pair.first
                allNodes = pair.second
                val hitFor = waitFor == null || MobileUseLogic.findMatchingNodes(allNodes, text = waitFor).isNotEmpty() ||
                    MobileUseLogic.findMatchingNodes(allNodes, resourceId = waitFor).isNotEmpty()
                val hitGone = waitGone == null || (
                    MobileUseLogic.findMatchingNodes(allNodes, text = waitGone).isEmpty() &&
                        MobileUseLogic.findMatchingNodes(allNodes, resourceId = waitGone).isEmpty()
                    )
                if (hitFor && hitGone) {
                    waitMatched = true
                    break
                }
                delay(450)
            }
        } else {
            val pair = readFrame()
            pkg = pair.first
            allNodes = pair.second
        }
        verifyFrame()
        lastUiNodes = allNodes

        val nodes = if (query != null) {
            MobileUseLogic.findMatchingNodes(allNodes, text = query)
                .ifEmpty { MobileUseLogic.findMatchingNodes(allNodes, resourceId = query) }
        } else {
            allNodes
        }
        val (sw, sh) = currentScreenSize()
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        val useDiff = params.optBoolean("diff", false)
        val diffPayload = if (useDiff) {
            val packages = nodes.map { it.packageName }.distinct().sorted()
            val scope = "$displayId:$expected:$allWindows:$packages"
            uiTreeDiff.diffOrFull(scope, nodes, forceFull = params.optBoolean("forceFull", false))
        } else null
        val res = JSONObject().put("ok", waitMatched).put("backend", backend.id).put("packageName", pkg).put("allWindows", allWindows)
            .put("screenWidth", sw).put("screenHeight", sh).put("nodeCount", nodes.size).put("elapsedMs", System.currentTimeMillis() - startMs)
            .apply { if (waitFor != null || waitGone != null) put("waitMatched", waitMatched); if (diffPayload != null) put("uiTreeDiff", diffPayload) }
            .put("nodes", if (diffPayload?.optString("mode") == "diff") JSONArray() else arr)
        SkydiveMobileOps.applyUiTreePruningAndMeta(cfg, params, pkg, nodes, res)
        return res
    }

    private suspend fun doBatch(params: JSONObject, generation: Int): JSONObject {
        val steps = MobileUseSecurityPolicy.validateBatchSteps(
            params.optJSONArray("steps"),
            maxSteps = if (config.bypassBuiltinGuards) 60 else 15,
        )
        val stopOnError = params.optBoolean("stopOnError", true)
        val defaultDelayMs = params.optLong("delayMs", 180L).coerceIn(0L, 5_000L)
        val inheritedDisplayId = if (params.has("displayId") && !params.isNull("displayId")) params.optInt("displayId", -1) else -1
        val results = JSONArray()
        var succeeded = 0
        var stoppedAt = -1
        for ((idx, pair) in steps.withIndex()) {
            stopGeneration.checkCurrent(generation)
            val (stepAct, stepParams) = pair
            if (emergencyStoppedFlag.get() || !config.enabled) {
                throw CancellationException("手机操控已停止，批量任务中止于第 ${idx + 1} 步")
            }
            val stepDelay = stepParams.optLong("afterDelayMs", defaultDelayMs).coerceIn(0L, 10_000L)
            stepParams.remove("afterDelayMs")
            if (inheritedDisplayId >= 0 && !stepParams.has("displayId")) {
                stepParams.put("displayId", inheritedDisplayId)
            }
            val stepStart = System.currentTimeMillis()
            try {
                val res = executeWithGeneration(stepAct, stepParams, generation)
                stopGeneration.checkCurrent(generation)
                val stepOk = res.optBoolean("ok", true)
                if (stepOk) succeeded++
                results.put(
                    JSONObject()
                        .put("step", idx)
                        .put("action", stepAct)
                        .put("ok", stepOk)
                        .put("elapsedMs", System.currentTimeMillis() - stepStart)
                        .put("result", JSONObject(res.toString()).apply { remove("_mcpImageBase64") }),
                )
                if (!stepOk && stopOnError) {
                    stoppedAt = idx
                    break
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (unknown: MobileOutcomeUnknown) {
                throw unknown
            } catch (err: Throwable) {
                stopGeneration.checkCurrent(generation)
                results.put(
                    JSONObject()
                        .put("step", idx)
                        .put("action", stepAct)
                        .put("ok", false)
                        .put("elapsedMs", System.currentTimeMillis() - stepStart)
                        .put("error", err.message ?: err.javaClass.simpleName),
                )
                if (stopOnError) {
                    stoppedAt = idx
                    break
                }
            }
            if (idx < steps.lastIndex && stepDelay > 0L) delay(stepDelay)
        }
        return JSONObject()
            .put("ok", stoppedAt < 0 && succeeded == steps.size)
            .put("totalSteps", steps.size)
            .put("executedSteps", results.length())
            .put("succeededSteps", succeeded)
            .apply { if (stoppedAt >= 0) put("failedStep", stoppedAt) }
            .put("results", results)
    }

    private suspend fun doObserve(backend: MobileBackendKind, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val includeTree = params.optBoolean("includeUiTree", true)
        val includeShot = params.optBoolean("includeScreenshot", false)
        val annotate = params.optBoolean("annotate", includeShot)
        val useDiff = params.optBoolean("diff", true)
        val maxNodes = params.optInt("maxNodes", 120).coerceIn(10, 240)
        val fgPkg = detectForegroundPackage(backend)
        val pm = app.packageManager
        val fgLabel = fgPkg.takeIf { it.isNotEmpty() }?.let {
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrNull()
        }.orEmpty()
        val (sw, sh) = currentScreenSize()
        val powerMgr = app.getSystemService(android.os.PowerManager::class.java)
        val km = app.getSystemService(android.app.KeyguardManager::class.java)
        val out = JSONObject()
            .put("ok", true)
            .put("backend", backend.id)
            .put("controlMode", if (operationForeground) "foreground" else "background")
            .put("displayId", currentDisplayId())
            .put("packageName", fgPkg)
            .put("appLabel", fgLabel)
            .put("screenOn", powerMgr?.isInteractive ?: true)
            .put("keyguardLocked", km?.isKeyguardLocked ?: false)
            .put("screenWidth", sw)
            .put("screenHeight", sh)
        if (includeTree) {
            val treeParams = JSONObject().put("maxNodes", maxNodes).put("diff", useDiff).put("forceFull", params.optBoolean("forceFull", false))
                .put("allWindows", params.optBoolean("allWindows", false)).put("prune", params.optBoolean("prune", cfg.skydive.enabled && cfg.skydive.pruneUiTree))
            val tree = doUiTree(backend, cfg, treeParams)
            out.put("uiTree", tree).put("observationRevision", tree.optLong("observationRevision", 0L))
                .put("userInputRevision", tree.optLong("userInputRevision", 0L))
                .put("privateContextDetected", tree.optBoolean("privateContextDetected", false))
        } else {
            out.put("observationRevision", SkydiveInputGuard.markObservation(fgPkg))
        }
        if (includeShot) {
            val shotParams = JSONObject()
                .put("includeImage", params.optBoolean("includeImage", true))
                .put("annotate", annotate)
                .put("maxWidth", params.optInt("maxWidth", cfg.screenshotMaxWidth))
                .put("quality", params.optInt("quality", cfg.screenshotQuality))
            val shot = doScreenshot(backend, cfg, shotParams)
            shot.optString("_mcpImageBase64").takeIf { it.isNotEmpty() }?.let { b64 ->
                out.put("_mcpImageBase64", b64)
                out.put("_mcpMimeType", shot.optString("_mcpMimeType", "image/jpeg"))
                shot.remove("_mcpImageBase64")
                shot.remove("_mcpMimeType")
            }
            out.put("screenshot", shot)
        }
        if (cfg.allowNotifications) {
            GaliaisNotificationListenerService.instance?.let { svc ->
                val active = svc.listActiveNotifications(limit = 10)
                out.put("activeNotificationCount", active.length())
                if (params.optBoolean("includeOtp", false)) {
                    svc.findRecentOtp(180_000L)?.let { out.put("recentOtp", it) }
                }
            }
        }
        return out
    }

    private suspend fun doTap(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val longPress = params.optBoolean("longPress", false)
        val doubleTap = params.optBoolean("doubleTap", false)
        val useNodeAction = params.optBoolean("useNodeAction", false)
        val durationMs = params.optLong("durationMs", if (longPress) 650L else 80L).coerceIn(40L, 3000L)
        val hasCoords = params.has("x") && params.has("y") && !params.isNull("x") && !params.isNull("y")
        var matchedNode: UiTreeNode? = null
        val (tx, ty) = when {
            hasCoords -> params.getInt("x") to params.getInt("y")
            params.has("nodeIndex") && !params.isNull("nodeIndex") -> {
                val targetIdx = params.getInt("nodeIndex")
                val cached = lastUiNodes.firstOrNull { it.index == targetIdx }
                    ?: dumpNodesRaw(backend, 200).second.also { lastUiNodes = it }.firstOrNull { it.index == targetIdx }
                    ?: throw IllegalStateException("未找到编号 #$targetIdx 的节点。请设置 annotate=true 重新截屏，或重新读取界面树")
                matchedNode = cached
                cached.centerX to cached.centerY
            }
            else -> {
                val text = params.optString("text").trim().takeIf { it.isNotEmpty() }
                val desc = params.optString("contentDesc").trim().takeIf { it.isNotEmpty() }
                val hint = params.optString("hint").trim().takeIf { it.isNotEmpty() }
                val resId = params.optString("resourceId").trim().takeIf { it.isNotEmpty() }
                val cls = params.optString("className").trim().takeIf { it.isNotEmpty() }
                val matchIndex = params.optInt("matchIndex", 0).coerceAtLeast(0)
                val waitMs = params.optLong("waitMs", 0L).coerceIn(0L, 15_000L)
                val scrollIfNotFound = params.optBoolean("scrollIfNotFound", false)
                val maxScrolls = params.optInt("maxScrolls", 5).coerceIn(1, 15)
                val scrollDir = params.optString("scrollDirection", "up").trim().ifEmpty { "up" }
                if (text == null && desc == null && hint == null && resId == null && cls == null) {
                    throw IllegalArgumentException("点击需要坐标 x 和 y、nodeIndex 或 text、hint、contentDesc、resourceId 中的一项")
                }
                val deadline = System.currentTimeMillis() + waitMs
                var pick: UiTreeNode? = null
                var scrollsDone = 0
                while (true) {
                    ensureOperationActive()
                    val (_, nodes) = dumpNodesRaw(backend, 200)
                    lastUiNodes = nodes
                    val hits = MobileUseLogic.findMatchingNodes(nodes, text = text, contentDesc = desc, resourceId = resId, className = cls, hintText = hint)
                    pick = hits.getOrNull(matchIndex)
                    if (pick != null) break
                    if (System.currentTimeMillis() < deadline) {
                        delay(350L)
                        continue
                    }
                    if (scrollIfNotFound && scrollsDone < maxScrolls) {
                        val (sw, sh) = currentScreenSize()
                        val sc = MobileUseLogic.computeSwipeCoords(scrollDir, sw, sh, 0.5f)
                        performRawSwipe(backend, sc[0], sc[1], sc[2], sc[3], 340L, drag = false)
                        scrollsDone++
                        delay(420L)
                        continue
                    }
                    break
                }
                val chosen = pick
                    ?: throw IllegalStateException("未找到匹配元素 · text=$text · hint=$hint · contentDesc=$desc · resourceId=$resId")
                matchedNode = chosen
                chosen.centerX to chosen.centerY
            }
        }

        if (operationForeground) guardUi.avoidGesture(intArrayOf(tx, ty, tx, ty))
        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                ensureMutationAllowed(backend)
                when {
                    useNodeAction && matchedNode != null -> svc.performNodeAction(
                        matchedNode,
                        if (longPress) "long_click" else "click",
                        ::ensureOperationActive,
                    )
                    doubleTap -> svc.performDoubleTap(tx, ty, ::ensureOperationActive)
                    else -> svc.performTap(tx, ty, durationMs, ::ensureOperationActive)
                }
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val secondaryNode = matchedNode?.takeIf { !operationForeground && !longPress && !doubleTap && !it.editable }
                val service = GaliaisAccessibilityService.instance
                val a11yClicked = if (secondaryNode != null && service != null) {
                    // A tree lookup can outlive the initial check. Never fall back after a rejected guard.
                    ensureMutationAllowed(backend)
                    service.performNodeAction(
                        target = secondaryNode,
                        beforeAction = ::ensureOperationActive,
                        displayId = requireNotNull(privateDisplay).id,
                        targetPackage = displayPackage,
                    )
                } else false
                if (a11yClicked) {
                    true
                } else {
                    ensureMutationAllowed(backend)
                    val daemonReady = ensureControlDaemon(backend)
                    val semanticOk = useNodeAction && matchedNode != null && daemonReady &&
                        controlDaemon.nodeAction(currentDisplayId(), matchedNode, if (longPress) "long_click" else "click")
                    val fastOk = semanticOk || (daemonReady && controlDaemon.tap(currentDisplayId(), tx, ty, durationMs, doubleTap))
                    if (fastOk) {
                        true
                    } else {
                        val cmd = when {
                            doubleTap -> "${inputCommand()} tap $tx $ty && ${inputCommand()} tap $tx $ty"
                            longPress -> "${inputCommand()} swipe $tx $ty $tx $ty $durationMs"
                            else -> "${inputCommand()} tap $tx $ty"
                        }
                        val res = privilegedExec(backend, cmd, timeoutSec = 15, mutating = true)
                        if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 点击失败：${res?.stdout}")
                        true
                    }
                }
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject().apply {
            put("ok", ok)
            put("backend", backend.id)
            put("x", tx)
            put("y", ty)
            put("longPress", longPress)
            put("doubleTap", doubleTap)
            if (matchedNode != null) put("matchedNode", matchedNode.toJson())
        }
    }

    private suspend fun doSwipe(backend: MobileBackendKind, params: JSONObject): JSONObject {
        // 1. 双指缩放模式（pinch / scale：支持 Root/Shizuku 常驻 Binder 真多点触控及无障碍手势）
        if (params.has("scale") || params.optBoolean("pinch", false)) {
            val (sw, sh) = currentScreenSize()
            val cx = params.optInt("cx", sw / 2)
            val cy = params.optInt("cy", sh / 2)
            val scale = params.optDouble("scale", 1.5).coerceIn(0.25, 4.0)
            val baseDist = (minOf(sw, sh) * 0.28).toInt()
            val startDist = if (scale >= 1.0) baseDist else (baseDist * 1.8).toInt()
            val endDist = if (scale >= 1.0) (baseDist * scale.coerceAtMost(2.5)).toInt() else (baseDist * scale).toInt()
            val paths = MobileUseLogic.computePinchCoords(cx, cy, startDist, endDist, sw, sh)
            val dur = params.optLong("durationMs", 380L)
            if (operationForeground) guardUi.avoidGesture(paths[0], paths[1])
            ensureMutationAllowed(backend)
            if ((backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) &&
                ensureControlDaemon(backend) &&
                controlDaemon.pinch(currentDisplayId(), paths[0], paths[1], dur)
            ) {
                return JSONObject().put("ok", true).put("backend", "${backend.id}_binder").put("gesture", "pinch").put("scale", scale)
            }
            val svc = GaliaisAccessibilityService.instance
                ?: throw IllegalStateException("双指缩放需要常驻 Binder 驱动（Root/Shizuku）或启用 $APP_NAME 无障碍服务")
            val ok = svc.performPinch(paths[0], paths[1], dur, ::ensureOperationActive)
            return JSONObject().put("ok", ok).put("backend", "accessibility").put("gesture", "pinch").put("scale", scale)
        }

        // 2. 自动滚动直至找到指定文本（scrollUntilText）
        val scrollTarget = params.optString("scrollUntilText").trim()
        if (scrollTarget.isNotEmpty()) {
            val dir = params.optString("direction", "up").trim()
            val maxScrolls = params.optInt("maxScrolls", 8).coerceIn(1, 20)
            val (sw, sh) = currentScreenSize()
            val coords = MobileUseLogic.computeSwipeCoords(dir, sw, sh, params.optDouble("distanceRatio", 0.55).toFloat())
            var foundNode: UiTreeNode? = null
            var scrolled = 0
            for (step in 0..maxScrolls) {
                ensureOperationActive()
                val (_, nodes) = dumpNodesRaw(backend, 180)
                lastUiNodes = nodes
                val hit = MobileUseLogic.findMatchingNodes(nodes, text = scrollTarget).firstOrNull()
                if (hit != null) {
                    foundNode = hit
                    break
                }
                if (step < maxScrolls) {
                    performRawSwipe(backend, coords[0], coords[1], coords[2], coords[3], params.optLong("durationMs", 360L), drag = false)
                    scrolled++
                    delay(450)
                }
            }
            return JSONObject()
                .put("ok", foundNode != null)
                .put("backend", backend.id)
                .put("found", foundNode != null)
                .put("scrolls", scrolled)
                .apply { if (foundNode != null) put("matchedNode", foundNode.toJson()) }
        }

        val durationMs = params.optLong("durationMs", 320L).coerceIn(80L, 3000L)
        val drag = params.optBoolean("drag", false)
        val hasExplicit = params.has("x1") && params.has("y1") && params.has("x2") && params.has("y2")
        val coords = if (hasExplicit) {
            intArrayOf(params.getInt("x1"), params.getInt("y1"), params.getInt("x2"), params.getInt("y2"))
        } else {
            val dir = params.optString("direction").trim()
            if (dir.isEmpty()) throw IllegalArgumentException("请提供 direction、scrollUntilText、scale 或完整坐标 x1、y1、x2、y2。direction 可选 up、down、left 或 right")
            val ratio = params.optDouble("distanceRatio", 0.48).toFloat()
            val (sw, sh) = currentScreenSize()
            MobileUseLogic.computeSwipeCoords(dir, sw, sh, ratio)
        }
        val (x1, y1, x2, y2) = coords
        val ok = performRawSwipe(backend, x1, y1, x2, y2, durationMs, drag)
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("drag", drag)
            .put("from", JSONArray(listOf(x1, y1)))
            .put("to", JSONArray(listOf(x2, y2)))
            .put("durationMs", durationMs)
    }

    private suspend fun performRawSwipe(
        backend: MobileBackendKind,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        drag: Boolean,
    ): Boolean {
        if (operationForeground) guardUi.avoidGesture(intArrayOf(x1, y1, x2, y2))
        return when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                ensureMutationAllowed(backend)
                if (drag) svc.performDrag(x1, y1, x2, y2, holdMs = 450L, moveMs = durationMs, beforeAction = ::ensureOperationActive)
                else svc.performSwipe(x1, y1, x2, y2, durationMs, ::ensureOperationActive)
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                ensureMutationAllowed(backend)
                val holdMs = if (drag) 450L else 0L
                val fastOk = ensureControlDaemon(backend) && controlDaemon.swipe(currentDisplayId(), x1, y1, x2, y2, holdMs, durationMs)
                if (fastOk) {
                    true
                } else {
                    val cmd = if (drag) "${inputCommand()} draganddrop $x1 $y1 $x2 $y2 ${durationMs.coerceAtLeast(500L)}" else "${inputCommand()} swipe $x1 $y1 $x2 $y2 $durationMs"
                    val res = privilegedExec(backend, cmd, timeoutSec = 15, mutating = true)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 滑动失败：${res?.stdout}")
                    true
                }
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
    }

    private suspend fun focusTypeTargetIfSpecified(backend: MobileBackendKind, params: JSONObject) {
        val hasTarget = (params.has("x") && params.has("y") && !params.isNull("x") && !params.isNull("y")) ||
            (params.has("nodeIndex") && !params.isNull("nodeIndex")) ||
            params.optString("targetText").isNotBlank() ||
            params.optString("hint").isNotBlank() ||
            params.optString("contentDesc").isNotBlank() ||
            params.optString("resourceId").isNotBlank()
        if (!hasTarget) return
        val tapParams = JSONObject().apply {
            if (params.has("x") && params.has("y") && !params.isNull("x") && !params.isNull("y")) {
                put("x", params.getInt("x"))
                put("y", params.getInt("y"))
            }
            if (params.has("nodeIndex") && !params.isNull("nodeIndex")) put("nodeIndex", params.getInt("nodeIndex"))
            if (params.optString("targetText").isNotBlank()) put("text", params.optString("targetText"))
            if (params.optString("hint").isNotBlank()) put("hint", params.optString("hint"))
            if (params.optString("contentDesc").isNotBlank()) put("contentDesc", params.optString("contentDesc"))
            if (params.optString("resourceId").isNotBlank()) put("resourceId", params.optString("resourceId"))
            if (params.has("waitMs")) put("waitMs", params.optLong("waitMs"))
        }
        doTap(backend, tapParams)
        delay(180L)
    }

    private suspend fun doType(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val text = params.optString("text")
        if (text.isEmpty()) throw IllegalArgumentException("输入文本不能为空")
        val clearFirst = params.optBoolean("clearFirst", false)
        val submit = params.optBoolean("submit", false)
        // 支持在单次 mobile_type 中直接指定目标输入框（坐标 / nodeIndex / targetText / hint / contentDesc / resourceId）先点击聚焦再输入
        focusTypeTargetIfSpecified(backend, params)
        val isPureSafeAscii = text.all { it.code in 0x20..0x7E && it != '\'' && it != '"' && it != '\\' && it != '$' && it != '`' }
        val livePwdFocus = runCatching { GaliaisAccessibilityService.instance?.rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true }.getOrDefault(false)
        if (!config.bypassBuiltinGuards && (livePwdFocus || lastUiNodes.any { it.focused && it.isPassword })) {
            throw SecurityException("当前焦点位于密码输入框，已阻止自动输入")
        }

        var methodUsed = ""
        ensureMutationAllowed(backend)
        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                methodUsed = "accessibility_set_text"
                svc.performTextInput(
                    text, clearFirst, submit, ::ensureOperationActive,
                    bypassBuiltinGuards = config.bypassBuiltinGuards,
                    userBlockedPackages = config.blockedPackages,
                )
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val a11y = GaliaisAccessibilityService.instance
                val dispId = currentDisplayId()
                if (a11y != null && !isPureSafeAscii && a11y.performTextInput(
                        text, clearFirst, submit, ::ensureOperationActive,
                        bypassBuiltinGuards = config.bypassBuiltinGuards,
                        userBlockedPackages = config.blockedPackages,
                    )) {
                    methodUsed = "accessibility_unicode_assist"
                    true
                } else if (!isPureSafeAscii && ensureControlDaemon(backend) &&
                    controlDaemon.typeUnicode(dispId, text, clearFirst, submit, allowPasswordInput = config.bypassBuiltinGuards)
                ) {
                    methodUsed = "${backend.id}_binder_unicode"
                    true
                } else if (isPureSafeAscii && ensureControlDaemon(backend) && controlDaemon.textAscii(dispId, text, clearFirst, submit)) {
                    methodUsed = "${backend.id}_binder_ascii"
                    true
                } else {
                    if (clearFirst) {
                        val select = privilegedExec(backend, "input keycombination 113 29", timeoutSec = 10, mutating = true)
                        check(select != null && select.exitCode == 0) { "无法选择已有文本，请手动清空输入框" }
                        privilegedExec(backend, "input keyevent 67", timeoutSec = 10, mutating = true)
                    }
                    if (isPureSafeAscii) {
                        val escaped = text.replace(" ", "%s")
                        val res = privilegedExec(backend, "input text ${shQuote(escaped)}", timeoutSec = 15, mutating = true)
                        if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 输入文本失败：${res?.stdout}")
                        methodUsed = "${backend.id}_input_text"
                    } else {
                        if (!(ensureControlDaemon(backend) && controlDaemon.clipboardWrite(text))) {
                            writeClipboardInternal(text)
                        }
                        delay(90)
                        if (!(ensureControlDaemon(backend) && controlDaemon.key(dispId, 279))) {
                            val res = privilegedExec(backend, "input keyevent 279", timeoutSec = 10, mutating = true)
                            if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 粘贴中文文本失败：${res?.stdout}")
                        }
                        methodUsed = "${backend.id}_clipboard_paste"
                    }
                    if (submit) {
                        delay(60)
                        if (!(ensureControlDaemon(backend) && controlDaemon.key(dispId, 66))) {
                            privilegedExec(backend, "input keyevent 66", timeoutSec = 10, mutating = true)
                        }
                    }
                    true
                }
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("method", methodUsed)
            .put("length", text.length)
            .put("submitted", submit)
    }

    private suspend fun doKey(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val rawKey = params.optString("key").trim()
        if (rawKey.isEmpty()) throw IllegalArgumentException("请指定系统按键，如 back、home、recents 或 enter")
        val canonical = MobileUseLogic.normalizeKeyName(rawKey)
        val ok = when (backend) {
            MobileBackendKind.ACCESSIBILITY -> {
                val svc = GaliaisAccessibilityService.instance ?: throw IllegalStateException("无障碍服务未连接")
                ensureMutationAllowed(backend)
                val handled = svc.performSystemKey(canonical, ::ensureOperationActive)
                if (!handled) {
                    throw IllegalStateException("无障碍模式不支持按键「$rawKey」。支持 back / home / recents / notifications / quick_settings / power / screenshot")
                }
                true
            }
            MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU -> {
                val cmd = when (canonical) {
                    "notifications" -> "cmd statusbar expand-notifications"
                    "quick_settings" -> "cmd statusbar expand-settings"
                    else -> {
                        val code = MobileUseLogic.toAndroidKeyCode(canonical)
                            ?: throw IllegalArgumentException("无法识别的按键名称：$rawKey")
                        ensureMutationAllowed(backend)
                        if (ensureControlDaemon(backend) && controlDaemon.key(currentDisplayId(), code)) {
                            return JSONObject().put("ok", true).put("backend", "${backend.id}_binder").put("key", canonical)
                        }
                        "input keyevent $code"
                    }
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 10, mutating = true)
                if (res == null || res.exitCode != 0) throw IllegalStateException("${backend.label} 按键执行失败：${res?.stdout}")
                true
            }
            MobileBackendKind.NONE -> throw IllegalStateException("手机操控驱动未就绪")
        }
        return JSONObject()
            .put("ok", ok)
            .put("backend", backend.id)
            .put("key", canonical)
    }

    private fun resolveLaunchPackage(params: JSONObject): String {
        val explicit = params.optString("packageName").trim()
        if (explicit.isNotEmpty()) return explicit
        val name = params.optString("name").trim()
        require(name.isNotEmpty()) { "请提供 packageName 或 name 以启动应用" }
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return activities.firstOrNull { it.loadLabel(pm).toString().equals(name, ignoreCase = true) }?.activityInfo?.packageName
            ?: activities.firstOrNull { it.loadLabel(pm).toString().contains(name, ignoreCase = true) }?.activityInfo?.packageName
            ?: error("未找到名称匹配「$name」的已安装应用")
    }

    private suspend fun doApp(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val op = params.optString("operation", "list").trim().lowercase()
        val pm = app.packageManager
        when (op) {
            "foreground" -> {
                val pkg = detectForegroundPackage(backend)
                val label = pkg.takeIf { it.isNotEmpty() }?.let {
                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString() }.getOrNull()
                }.orEmpty()
                return JSONObject()
                    .put("ok", true)
                    .put("backend", backend.id)
                    .put("packageName", pkg)
                    .put("label", label)
            }
            "list" -> {
                val query = params.optString("query").trim()
                val limit = params.optInt("limit", 60).coerceIn(1, 200)
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                val seen = HashSet<String>()
                val items = resolved.mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                    if (!seen.add(pkg)) return@mapNotNull null
                    val label = ri.loadLabel(pm).toString()
                    if (query.isNotEmpty() && !pkg.contains(query, ignoreCase = true) && !label.contains(query, ignoreCase = true)) {
                        return@mapNotNull null
                    }
                    pkg to label
                }.sortedBy { it.second.lowercase() }.take(limit)
                val arr = JSONArray()
                items.forEach { (pkg, label) -> arr.put(JSONObject().put("packageName", pkg).put("label", label)) }
                return JSONObject().put("ok", true).put("count", items.size).put("apps", arr)
            }
            "launch" -> {
                val pkg = resolveLaunchPackage(params)
                val url = params.optString("url").trim()
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (hasPriv) {
                    val wake = params.optBoolean("wakeScreen", true)
                    MobileUseIntentOps.maybeWakeNonSecureScreen(app, true, wake) { cmd, timeout ->
                        privilegedExec(backend, cmd, timeoutSec = timeout)
                    }
                    if (url.isNotEmpty()) {
                        val res = privilegedExec(backend, "am start -W --user 0 -a android.intent.action.VIEW -d ${shQuote(url)} -p ${shQuote(pkg)}", timeoutSec = 18, mutating = true)
                        if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                            return JSONObject().put("ok", true).put("method", "${backend.id}_am_url").put("packageName", pkg).put("url", url)
                        }
                    }
                    val comp = pm.getLaunchIntentForPackage(pkg)?.component
                    if (comp != null) {
                        val res = privilegedExec(backend, "am start -W --user 0 -n ${shQuote(comp.flattenToString())}", timeoutSec = 18, mutating = true)
                        if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                            return JSONObject().put("ok", true).put("method", "${backend.id}_am").put("packageName", pkg).put("component", comp.flattenToShortString())
                        }
                    }
                    val monkeyRes = privilegedExec(backend, "monkey -p ${shQuote(pkg)} -c android.intent.category.LAUNCHER 1", timeoutSec = 15, mutating = true)
                    if (monkeyRes != null && monkeyRes.exitCode == 0) {
                        return JSONObject().put("ok", true).put("method", "${backend.id}_monkey").put("packageName", pkg)
                    }
                }
                if (url.isNotEmpty()) {
                    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ensureMutationAllowed(backend)
                    withContext(Dispatchers.Main) { ensureOperationActive(); app.startActivity(intent) }
                    return JSONObject().put("ok", true).put("method", "android_intent_url").put("packageName", pkg).put("url", url)
                }
                val launchIntent = pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    ensureMutationAllowed(backend)
                    withContext(Dispatchers.Main) { ensureOperationActive(); app.startActivity(launchIntent) }
                    return JSONObject().put("ok", true).put("method", "android_intent").put("packageName", pkg)
                }
                throw IllegalStateException("无法获取应用启动入口：$pkg")
            }
            "permissions" -> {
                val pkg = params.optString("packageName").trim().ifEmpty { app.packageName }
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                }
                val granted = JSONArray()
                val denied = JSONArray()
                val names = pi.requestedPermissions.orEmpty()
                val flags = pi.requestedPermissionsFlags
                for (i in names.indices) {
                    val isGranted = flags != null && i < flags.size &&
                        (flags[i] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                    if (isGranted) granted.put(names[i]) else denied.put(names[i])
                }
                return JSONObject().put("ok", true).put("packageName", pkg).put("granted", granted).put("denied", denied)
            }
            "default_apps" -> {
                fun resolveDefault(intent: Intent): String = runCatching {
                    val ri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    }
                    ri?.activityInfo?.packageName.orEmpty()
                }.getOrDefault("")
                return JSONObject()
                    .put("ok", true)
                    .put("browser", MobileUseIntentOps.resolveBrowserPackage(app))
                    .put("launcher", resolveDefault(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
                    .put("dialer", resolveDefault(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:10086"))))
                    .put("sms", runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(app).orEmpty() }.getOrDefault(""))
            }
            "running" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("查询当前运行任务列表需要 Root 或 Shizuku 驱动")
                val dump = privilegedExec(backend, "dumpsys activity recents | grep -E 'Recent #|realActivity=|baseIntent=' | head -n 60", timeoutSec = 10)
                return JSONObject().put("ok", dump?.exitCode == 0).put("backend", backend.id).put("output", dump?.stdout?.trim().orEmpty().take(12_000))
            }
            "components" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "components 操作必须提供 packageName" }
                val flags = (PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES).toLong()
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, flags.toInt())
                }
                val exportedOnly = params.optBoolean("exportedOnly", true)
                val acts = JSONArray()
                pi.activities?.filter { !exportedOnly || it.exported }?.take(80)?.forEach { acts.put(it.name) }
                val svcs = JSONArray()
                pi.services?.filter { !exportedOnly || it.exported }?.take(60)?.forEach { svcs.put(it.name) }
                return JSONObject().put("ok", true).put("packageName", pkg).put("activities", acts).put("services", svcs)
            }
            "usage_stats" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("查询应用使用统计需要 Root 或 Shizuku 驱动")
                val dump = privilegedExec(backend, "dumpsys usagestats | grep -E 'package=|totalTime=' | head -n 100", timeoutSec = 12)
                return JSONObject().put("ok", dump?.exitCode == 0).put("backend", backend.id).put("output", dump?.stdout?.trim().orEmpty().take(12_000))
            }
            "memory" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("查询应用内存占用需要 Root 或 Shizuku 驱动")
                val pkg = params.optString("packageName").trim()
                val cmd = if (pkg.isNotEmpty()) "dumpsys meminfo ${shQuote(pkg)} | head -n 80" else "dumpsys meminfo | head -n 80"
                val dump = privilegedExec(backend, cmd, timeoutSec = 12)
                return JSONObject().put("ok", dump?.exitCode == 0).put("backend", backend.id).put("output", dump?.stdout?.trim().orEmpty().take(12_000))
            }
            "clear_cache" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("清理应用缓存需要 Root 或 Shizuku 驱动")
                val pkg = params.optString("packageName").trim()
                val cmd = if (pkg.isNotEmpty()) {
                    require(Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$").matches(pkg) && pkg != app.packageName && pkg != PanelProtocol.panelPackage(app.packageName)) { "非法或受保护包名：$pkg" }
                    if (backend == MobileBackendKind.ROOT) {
                        "rm -rf /data/user/0/${shQuote(pkg)}/cache/* /data/data/${shQuote(pkg)}/cache/* 2>/dev/null; echo OK"
                    } else {
                        "pm trim-caches 128M"
                    }
                } else {
                    "pm trim-caches 512M"
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 20, mutating = true)
                return JSONObject().put("ok", res?.exitCode == 0).put("backend", backend.id).put("packageName", pkg).put("output", res?.stdout?.trim().orEmpty())
            }
            "battery_whitelist" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("管理电池优化白名单需要 Root 或 Shizuku 驱动")
                val mode = params.optString("mode", "list").trim().lowercase()
                val pkg = params.optString("packageName").trim()
                val cmd = when (mode) {
                    "list" -> "dumpsys deviceidle whitelist | head -n 100"
                    "add" -> {
                        require(Regex("^[a-zA-Z0-9._]+$").matches(pkg)) { "请提供有效的 packageName" }
                        "dumpsys deviceidle whitelist +${shQuote(pkg)}"
                    }
                    "remove" -> {
                        require(Regex("^[a-zA-Z0-9._]+$").matches(pkg)) { "请提供有效的 packageName" }
                        "dumpsys deviceidle whitelist -${shQuote(pkg)}"
                    }
                    else -> throw IllegalArgumentException("battery_whitelist mode 须为 list / add / remove")
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 12, mutating = mode != "list")
                return JSONObject().put("ok", res?.exitCode == 0).put("backend", backend.id).put("mode", mode).put("output", res?.stdout?.trim().orEmpty().take(8000))
            }
            "standby_bucket" -> {
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) throw IllegalStateException("读写应用后台待机分桶需要 Root 或 Shizuku 驱动")
                val pkg = params.optString("packageName").trim()
                require(Regex("^[a-zA-Z0-9._]+$").matches(pkg)) { "请提供有效的 packageName" }
                val bucket = params.optString("bucket").trim().lowercase()
                val cmd = if (bucket.isEmpty()) {
                    "am get-standby-bucket ${shQuote(pkg)}"
                } else {
                    require(bucket in setOf("active", "working_set", "frequent", "rare", "restricted")) {
                        "bucket 须为 active / working_set / frequent / rare / restricted"
                    }
                    "am set-standby-bucket ${shQuote(pkg)} $bucket"
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 12, mutating = bucket.isNotEmpty())
                return JSONObject().put("ok", res?.exitCode == 0).put("backend", backend.id).put("packageName", pkg).put("output", res?.stdout?.trim().orEmpty())
            }
            "info" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "info 操作必须提供 packageName" }
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                }
                val ai = pi.applicationInfo
                val perms = JSONArray()
                pi.requestedPermissions?.take(60)?.forEach { perms.put(it) }
                return JSONObject()
                    .put("ok", true)
                    .put("packageName", pkg)
                    .put("label", ai?.let { pm.getApplicationLabel(it).toString() }.orEmpty())
                    .put("versionName", pi.versionName.orEmpty())
                    .put("versionCode", pi.longVersionCode)
                    .put("enabled", ai?.enabled ?: false)
                    .put("targetSdk", ai?.targetSdkVersion ?: 0)
                    .put("sourceDir", ai?.sourceDir.orEmpty())
                    .put("requestedPermissions", perms)
            }
            "open_settings" -> {
                val pkg = params.optString("packageName").trim().ifEmpty { app.packageName }
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { MobileOperationGuard(config, ::ensureOperationActive).requireMainScreen(); app.startActivity(intent) }
                return JSONObject().put("ok", true).put("operation", "open_settings").put("packageName", pkg)
            }
            "extract_apk" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "extract_apk 必须提供 packageName" }
                val src = File(pm.getApplicationInfo(pkg, 0).sourceDir)
                require(src.isFile && src.canRead()) { "无法读取应用安装包：${src.absolutePath}" }
                val guestRel = params.optString("destPath").trim().ifEmpty { "/home/agent/workspace/extracted-$pkg.apk" }
                val dst = MobileUseExtraOps.resolveSafeGuestPath(activeLinuxRootDir(), guestRel).apply { parentFile?.mkdirs() }
                src.copyTo(dst, overwrite = true)
                dst.setReadable(true, false)
                return JSONObject().put("ok", true).put("packageName", pkg).put("guestPath", guestRel).put("bytes", dst.length())
            }
            "install" -> {
                val apkPath = params.optString("apkPath").trim()
                require(apkPath.isNotEmpty() && apkPath.endsWith(".apk") && !apkPath.contains("..") && !apkPath.contains('\u0000')) { "请提供有效的 .apk 路径" }
                val sdcardCanon = android.os.Environment.getExternalStorageDirectory().canonicalFile
                val linuxCanon = activeLinuxRootDir().canonicalFile
                val src = if (apkPath.startsWith("/sdcard/") || apkPath.startsWith("/storage/")) {
                    val norm = apkPath.replace(Regex("^/sdcard(?=/|$)"), sdcardCanon.path)
                    val cand = File(norm).canonicalFile
                    require(cand.path == sdcardCanon.path || cand.path.startsWith(sdcardCanon.path + File.separator)) {
                        "拒绝访问共享存储之外的 APK：$apkPath"
                    }
                    cand
                } else {
                    val cand = File(linuxCanon, apkPath.removePrefix("/")).canonicalFile
                    require(cand.path == linuxCanon.path || cand.path.startsWith(linuxCanon.path + File.separator)) {
                        "拒绝访问容器目录之外的 APK：$apkPath"
                    }
                    cand
                }
                require(src.isFile && src.canRead()) { "未找到 APK 文件：$apkPath" }
                @Suppress("DEPRECATION")
                fun checkExternalTarget(staged: File) {
                    val pkg = app.packageManager.getPackageArchiveInfo(staged.absolutePath, 0)?.packageName
                    require(!pkg.isNullOrBlank()) { "无法识别 APK 包名" }
                    require(pkg != app.packageName && pkg != PanelProtocol.panelPackage(app.packageName)) {
                        "请通过本机构建入口更新主程序或会话界面"
                    }
                }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (hasPriv && params.optBoolean("silent", true)) {
                    val staged = File(File(app.cacheDir, "self-build-apks").apply { mkdirs() }, "inst-${UUID.randomUUID()}.apk")
                    src.copyTo(staged, overwrite = true)
                    try {
                        checkExternalTarget(staged)
                        staged.setReadable(true, false)
                        val grantFlag = if (params.optBoolean("grantPermissions", false) && (config.bypassBuiltinGuards || config.allowAutoGrantPermissions)) " -g" else ""
                        val cmd = "cat ${shQuote(staged.absolutePath)} | pm install -r$grantFlag -S ${staged.length()} -"
                        val res = privilegedExec(backend, cmd, timeoutSec = 90, mutating = true)
                        if (res == null || res.exitCode != 0 || !res.stdout.contains("Success", ignoreCase = true)) {
                            throw IllegalStateException("静默安装失败：${res?.stdout}")
                        }
                        return JSONObject().put("ok", true).put("backend", backend.id).put("method", "pm_install").put("output", res.stdout.trim())
                    } finally {
                        runCatching { staged.delete() }
                    }
                }
                MobileOperationGuard(config, ::ensureOperationActive).requireMainScreen()
                val stageDir = File(app.cacheDir, "self-build-apks").apply { mkdirs() }
                val staged = File(stageDir, "galiais-${UUID.randomUUID()}.apk")
                try {
                    src.copyTo(staged)
                    checkExternalTarget(staged)
                } catch (failure: Exception) {
                    staged.delete()
                    throw failure
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", staged)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) { MobileOperationGuard(config, ::ensureOperationActive).requireMainScreen(); app.startActivity(intent) }
                return JSONObject().put("ok", true).put("method", "android_system_installer").put("apkPath", apkPath)
            }
            "uninstall" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty() && pkg != app.packageName && pkg != PanelProtocol.panelPackage(app.packageName)) { "请填写有效的 packageName，不能卸载 $APP_NAME 或会话界面" }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (hasPriv && params.optBoolean("silent", true)) {
                    val res = privilegedExec(backend, "pm uninstall ${shQuote(pkg)}", timeoutSec = 30, mutating = true)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("静默卸载失败：${res?.stdout}")
                    return JSONObject().put("ok", true).put("backend", backend.id).put("packageName", pkg).put("output", res.stdout.trim())
                }
                MobileOperationGuard(config, ::ensureOperationActive).requireMainScreen()
                val intent = Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { MobileOperationGuard(config, ::ensureOperationActive).requireMainScreen(); app.startActivity(intent) }
                return JSONObject().put("ok", true).put("method", "android_uninstall_prompt").put("packageName", pkg)
            }
            "stop", "clear_data", "freeze", "unfreeze", "grant", "revoke", "appops" -> {
                val pkg = params.optString("packageName").trim()
                require(pkg.isNotEmpty()) { "请提供目标 packageName" }
                if ((pkg == app.packageName || pkg == PanelProtocol.panelPackage(app.packageName)) && op in setOf("stop", "clear_data", "freeze", "revoke", "appops")) {
                    throw IllegalStateException("禁止对 $APP_NAME 或会话界面执行 $op")
                }
                val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
                if (!hasPriv) {
                    throw IllegalStateException("无障碍模式无法静默执行 $op，请启用 Root 或 Shizuku")
                }
                val cmd = when (op) {
                    "stop" -> "am force-stop ${shQuote(pkg)}"
                    "clear_data" -> "pm clear ${shQuote(pkg)}"
                    "freeze" -> "pm disable-user --user 0 ${shQuote(pkg)}"
                    "unfreeze" -> "pm enable ${shQuote(pkg)}"
                    "grant", "revoke" -> {
                        val perm = params.optString("permission").trim()
                        require(Regex("^[a-zA-Z0-9._]+$").matches(perm)) { "请填写有效的 Android 权限名，如 android.permission.CAMERA" }
                        "pm $op ${shQuote(pkg)} ${shQuote(perm)}"
                    }
                    "appops" -> {
                        val opName = params.optString("opName").trim()
                        val mode = params.optString("mode", "get").trim().lowercase()
                        require(Regex("^[A-Za-z0-9_:]+$").matches(opName)) { "请提供有效的 AppOps 名称，如 SYSTEM_ALERT_WINDOW" }
                        if (mode == "get") {
                            "appops get ${shQuote(pkg)} ${shQuote(opName)}"
                        } else {
                            require(mode in setOf("allow", "ignore", "deny", "default", "foreground")) { "mode 须为 get/allow/ignore/deny/default/foreground" }
                            "appops set ${shQuote(pkg)} ${shQuote(opName)} $mode"
                        }
                    }
                    else -> error("unreachable")
                }
                val res = privilegedExec(backend, cmd, timeoutSec = 20, mutating = op != "appops" || params.optString("mode", "get") != "get")
                if (res == null || res.exitCode != 0) throw IllegalStateException("执行 $op 失败：${res?.stdout}")
                return JSONObject().put("ok", true).put("backend", backend.id).put("operation", op).put("packageName", pkg).put("output", res.stdout.trim())
            }
            else -> throw IllegalArgumentException(
                "不支持的 app 操作：$op。可选 list / launch / foreground / info / permissions / components / default_apps / running / usage_stats / memory / open_settings / extract_apk / install / uninstall / stop / clear_cache / clear_data / freeze / unfreeze / grant / revoke / appops / battery_whitelist / standby_bucket",
            )
        }
    }

    private suspend fun doClipboard(backend: MobileBackendKind, params: JSONObject): JSONObject {
        val op = params.optString("operation", "read").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "write" -> {
                val text = params.optString("text")
                val usedDaemon = hasPriv && ensureControlDaemon(backend) && controlDaemon.clipboardWrite(text)
                if (!usedDaemon) writeClipboardInternal(text)
                JSONObject().put("ok", true).put("operation", "write").put("method", if (usedDaemon) "${backend.id}_binder" else "android_clipboard").put("length", text.length)
            }
            "clear" -> {
                val usedDaemon = hasPriv && ensureControlDaemon(backend) && controlDaemon.clipboardClear()
                if (!usedDaemon) {
                    withContext(Dispatchers.Main) {
                        val cm = app.getSystemService(ClipboardManager::class.java)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) cm?.clearPrimaryClip()
                        else cm?.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                }
                JSONObject().put("ok", true).put("operation", "clear").put("method", if (usedDaemon) "${backend.id}_binder" else "android_clipboard")
            }
            "read" -> {
                if (hasPriv && ensureControlDaemon(backend)) {
                    controlDaemon.clipboardRead()?.let { daemonText ->
                        return JSONObject().put("ok", true).put("operation", "read").put("method", "${backend.id}_binder").put("text", daemonText)
                    }
                }
                var text = withContext(Dispatchers.Main) {
                    val cm = app.getSystemService(ClipboardManager::class.java)
                    val clip = cm?.primaryClip
                    if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(app).toString() else ""
                }
                if (text.isEmpty() && hasPriv && config.allowAutoGrantPermissions) {
                    // Android 10+ 限制后台读取剪贴板：已开启自动授权时授予本应用 READ_CLIPBOARD_IN_BACKGROUND 后重读
                    privilegedExec(backend, "appops set ${shQuote(app.packageName)} READ_CLIPBOARD_IN_BACKGROUND allow", timeoutSec = 8)
                    text = withContext(Dispatchers.Main) {
                        val cm = app.getSystemService(ClipboardManager::class.java)
                        val clip = cm?.primaryClip
                        if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(app).toString() else ""
                    }
                }
                JSONObject().put("ok", true).put("operation", "read").put("method", "android_clipboard").put("text", text)
            }
            else -> throw IllegalArgumentException("不支持的剪贴板操作：$op。可选 read / write / clear")
        }
    }

    private suspend fun writeClipboardInternal(text: String) = withContext(Dispatchers.Main) {
        ensureOperationActive()
        val cm = app.getSystemService(ClipboardManager::class.java)
            ?: throw IllegalStateException("系统剪贴板服务不可用")
        cm.setPrimaryClip(ClipData.newPlainText("$APP_NAME Mobile-Use", text))
    }

    suspend fun selfBuildHostStatus(): JSONObject = selfBuildApkHost.selfBuildHostStatus()

    suspend fun cleanupSelfBuildWatchdog(): JSONObject = selfBuildApkHost.cleanupSelfBuildWatchdog()

    fun checkRecentWatchdogOutcomeOnce() = selfBuildApkHost.checkRecentWatchdogOutcomeOnce()

    suspend fun rollbackSelfBuildApk(
        requireConfirmation: Boolean = false,
        emergencyFromHostUi: Boolean = false,
    ): JSONObject = selfBuildApkHost.rollbackSelfBuildApk(requireConfirmation, emergencyFromHostUi)

    suspend fun installSelfBuildApk(
        guestApkPath: String,
        requireConfirmation: Boolean = false,
        details: String? = null,
        deferUntilIdle: Boolean = false,
        target: String = "app",
        expectedSha256: String = "",
    ): JSONObject = selfBuildApkHost.installSelfBuildApk(
        guestApkPath, requireConfirmation, details, deferUntilIdle, target, expectedSha256,
    )
    private companion object {
        /** 自动开启无障碍的最大重试次数，避免反复写系统设置。 */
        const val MAX_AUTO_ACCESSIBILITY_ATTEMPTS = 3
    }

}
