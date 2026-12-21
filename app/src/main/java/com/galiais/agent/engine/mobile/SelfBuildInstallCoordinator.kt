package com.galiais.agent.engine.mobile

import android.app.Application
import android.os.Process
import androidx.compose.runtime.Immutable
import com.galiais.agent.BuildConfig
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.SelfBuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal class CoreBecameBusy : IllegalStateException("主程序正在执行任务，稍后重试")

internal enum class UpdateTarget(val wireName: String) {
    CORE("app"), PANEL("panel");

    fun verifySelection(expected: String, expectedDigest: String, actualDigest: String) {
        require(expected == wireName) { "安装包与所选构建目标不符" }
        require(expectedDigest.isEmpty() || expectedDigest == actualDigest) { "构建产物已更换，请重新构建" }
    }
}

internal fun verifiedTarget(core: String, pkg: String, protocol: Int, installedSigners: Set<String>,
                            archiveSigners: Set<String>): UpdateTarget {
    require(installedSigners.isNotEmpty() && installedSigners == archiveSigners) { "请使用主程序的原签名密钥" }
    return when (pkg) {
        core -> UpdateTarget.CORE
        com.galiais.bridge.PanelProtocol.panelPackage(core) -> {
            require(protocol == com.galiais.bridge.PanelProtocol.VERSION) { "会话界面和主程序的协议不兼容" }
            UpdateTarget.PANEL
        }
        else -> error("候选 APK 包名不匹配")
    }
}

enum class DeferredInstallPhase {
    /** 已完成编译与签名校验，等待当前运行的 Agent 回合结束。 */
    WAITING_FOR_IDLE,
    /** 所有 Agent 已空闲，短暂等待会话记录落盘后自动触发安装。 */
    SETTLING,
    /** 弹窗确认模式下正在等待用户确认安装。 */
    CONFIRMING,
    /** 正在交由看门狗或系统安装器执行更新重启。 */
    INSTALLING,
}

@Immutable
data class PendingSelfBuildInstall(
    val id: String,
    val guestApkPath: String,
    val stagedApkPath: String,
    val fileName: String,
    val requireConfirmation: Boolean,
    val details: String,
    val phase: DeferredInstallPhase,
    val queuedAtMs: Long = System.currentTimeMillis(),
    val candidateSha256: String = "",
)

/**
 * 延迟自更新安装协调器：
 * 当 Agent 在运行回合中调用 `galiais_self_build(action="build_and_apply")` 时，
 * 先同步完成编译与签名校验，并将已校验的暂存 APK 交由本协调器托管；
 * 等全部 Agent 回合自然结束且连续空闲 [settleDelayMs] 毫秒（确保会话与步骤清单完整落盘）后，
 * 再自动触发看门狗安装重启（或在弹窗模式下弹出确认窗口），根治重装中断导致「Agent 已停止」的问题。
 */
class SelfBuildInstallCoordinator(
    private val scope: CoroutineScope,
    private val agentBusyFlow: StateFlow<Boolean>,
    private val settleDelayMs: Long = 2_000L,
    private val executeInstall: suspend (PendingSelfBuildInstall) -> Unit,
    private val onCleanupStaged: (String) -> Unit = { path -> discardStagedFiles(File(path)) },
    private val onNotify: (String) -> Unit = {},
) {
    private val lock = Any()
    private val pendingFlow = MutableStateFlow<PendingSelfBuildInstall?>(null)
    val pendingInstall: StateFlow<PendingSelfBuildInstall?> = pendingFlow.asStateFlow()

    private var current: PendingSelfBuildInstall? = null
    private var watcherJob: Job? = null
    private var triggeredId: String? = null

    fun schedule(install: PendingSelfBuildInstall) {
        val stalePath: String?
        synchronized(lock) {
            if (current?.id != triggeredId) watcherJob?.cancel()
            watcherJob = null
            stalePath = current?.takeIf { triggeredId != it.id }?.stagedApkPath
            val initialPhase = if (agentBusyFlow.value) {
                DeferredInstallPhase.WAITING_FOR_IDLE
            } else {
                DeferredInstallPhase.SETTLING
            }
            val queued = install.copy(phase = initialPhase)
            current = queued
            pendingFlow.value = queued
            watcherJob = scope.launch {
                watchUntilIdleAndTrigger(queued)
            }
        }
        if (stalePath != null && stalePath != install.stagedApkPath) {
            onCleanupStaged(stalePath)
        }
    }

    /** 用户在横幅点击「立即安装」时跳过等待直接触发。 */
    fun installNow(id: String? = null): Boolean {
        val target: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            item
        }
        scope.launch { triggerExecution(target) }
        return true
    }

    /** 取消尚未开始安装的待安装任务（同时清理 cache 暂存副本，保留原始编译产物）。 */
    fun cancel(reason: String? = null, id: String? = null): Boolean {
        val removed: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return false
            if (id != null && item.id != id) return false
            if (triggeredId == item.id) return false
            watcherJob?.cancel()
            watcherJob = null
            current = null
            pendingFlow.value = null
            item
        }
        onCleanupStaged(removed.stagedApkPath)
        if (!reason.isNullOrBlank()) onNotify(reason)
        return true
    }

    private suspend fun watchUntilIdleAndTrigger(initial: PendingSelfBuildInstall) {
        try {
            while (true) {
                if (agentBusyFlow.value) {
                    updatePhase(initial.id, DeferredInstallPhase.WAITING_FOR_IDLE)
                    agentBusyFlow.first { !it }
                }
                updatePhase(initial.id, DeferredInstallPhase.SETTLING)
                val becameBusyAgain = if (settleDelayMs > 0L) {
                    withTimeoutOrNull(settleDelayMs) {
                        agentBusyFlow.first { it }
                        true
                    } ?: false
                } else {
                    agentBusyFlow.value
                }
                if (!becameBusyAgain) break
            }
            triggerExecution(initial)
        } catch (cancel: CancellationException) {
            throw cancel
        }
    }

    private fun updatePhase(id: String, phase: DeferredInstallPhase) {
        synchronized(lock) {
            val item = current ?: return
            if (item.id != id || triggeredId == id) return
            val updated = item.copy(phase = phase)
            current = updated
            pendingFlow.value = updated
        }
    }

    private suspend fun triggerExecution(initial: PendingSelfBuildInstall) {
        val active: PendingSelfBuildInstall = synchronized(lock) {
            val item = current ?: return
            if (item.id != initial.id || triggeredId == item.id) return
            triggeredId = item.id
            val nextPhase = if (item.requireConfirmation) {
                DeferredInstallPhase.CONFIRMING
            } else {
                DeferredInstallPhase.INSTALLING
            }
            val updated = item.copy(phase = nextPhase)
            current = updated
            pendingFlow.value = updated
            updated
        }
        var retry = false
        try {
            executeInstall(active)
        } catch (_: CoreBecameBusy) {
            retry = true
        } catch (cancel: CancellationException) {
            onCleanupStaged(active.stagedApkPath)
            throw cancel
        } catch (err: Exception) {
            onCleanupStaged(active.stagedApkPath)
            val msg = err.message.orEmpty()
            val userDeclined = active.requireConfirmation && ("拒绝" in msg || "超时" in msg || "取消" in msg)
            onNotify(
                if (userDeclined) "已暂缓安装，编译好的 APK 已保留在本地"
                else "自动安装未完成：${msg.ifBlank { "未知错误" }}",
            )
        } finally {
            val obsolete = synchronized(lock) {
                if (triggeredId == active.id) triggeredId = null
                if (current?.id == active.id) {
                    watcherJob = null
                    current = null
                    if (retry) schedule(active) else pendingFlow.value = null
                    false
                } else retry && current?.stagedApkPath != active.stagedApkPath
            }
            if (obsolete) onCleanupStaged(active.stagedApkPath)
        }
    }
}

private fun discardStagedFiles(apk: File) {
    val dm = File(apk.parentFile, apk.nameWithoutExtension + ".dm")
    for (file in listOf(apk, dm, File(dm.path + ".tmp"), File(apk.path + ".tmp"))) file.delete()
}

/** The watchdog unlinks its source only after copying both files. An ambiguous
 * IPC disconnect leaves the same grace period as the system installer. */
internal class StagedApkLeases {
    private val active = mutableSetOf<File>()
    private val handedOff = mutableMapOf<File, Long>()
    private val retentionMs = 30 * 60_000L

    @Synchronized fun acquire(apk: File) { active.add(apk) }

    @Synchronized fun handOff(apk: File) {
        val now = System.currentTimeMillis()
        // Persist the grace period across package replacement or host process death.
        for (file in listOf(apk, File(apk.parentFile, apk.nameWithoutExtension + ".dm"))) {
            if (file.exists()) check(file.setLastModified(now))
        }
        handedOff[apk] = now
        active.remove(apk)
    }

    @Synchronized fun discard(apk: File) {
        if (apk in handedOff) return
        active.remove(apk)
        discardStagedFiles(apk)
    }

    @Synchronized fun releaseFailedHandoff(apk: File) {
        handedOff.remove(apk)
        discard(apk)
    }

    @Synchronized fun prune(directory: File) {
        val cutoff = System.currentTimeMillis() - retentionMs
        handedOff.entries.removeAll { it.value <= cutoff }
        directory.listFiles()?.forEach { file ->
            val artifact = File(directory, file.name.removeSuffix(".tmp"))
            if (!artifact.name.startsWith("galiais-") || artifact.extension !in setOf("apk", "dm")) return@forEach
            val apk = File(directory, artifact.nameWithoutExtension + ".apk")
            if (apk !in active && apk !in handedOff && file.lastModified() <= cutoff) file.delete()
        }
    }
}

internal fun extractLastJsonObject(raw: String): JSONObject? {
    val trimmed = raw.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        runCatching { return JSONObject(trimmed) }
    }
    for (line in raw.lineSequence().map { it.trim() }.toList().asReversed()) {
        if (line.startsWith("{") && line.endsWith("}")) {
            runCatching { return JSONObject(line) }
        }
    }
    return null
}

internal fun computeFileSha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(128 * 1024)
    file.inputStream().use { input ->
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** 单遍流式复制候选 APK 并同步计算 SHA-256，避免对 130~170 MB 安装包重复整盘读取。 */
internal fun copyFileWithSha256Hex(source: File, dest: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(128 * 1024)
    source.inputStream().use { input ->
        dest.outputStream().use { output ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                md.update(buf, 0, n)
            }
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

internal fun parseSelfBuildHostStatus(raw: String): JSONObject {
    val data = extractLastJsonObject(raw)
        ?: throw IllegalStateException("自更新状态 JSON 解析失败：${raw.take(240)}")
    return JSONObject()
        .put("hasBackup", data.optBoolean("hasBackup", false))
        .put("backupApk", data.optString("backupApk", ""))
        .put("backupGeneration", data.optString("backupGeneration", ""))
        .put("backupVersionCode", data.optLong("backupVersionCode", 0L))
        .put("backupSizeBytes", data.optLong("backupSizeBytes", 0L))
        .put("backupCreatedTs", data.optLong("backupCreatedTs", 0L))
        .put("watchdogActive", data.optBoolean("active", false))
        .put("watchdogActivePid", data.optInt("activePid", 0))
        .put("watchdogActiveTxId", data.optString("activeTxId", ""))
        .put("diskFreeMb", data.optLong("diskFreeMb", 0L))
        .put("watchdogLogFile", data.optString("logFile", ""))
        .put("watchdogLogTail", data.optString("logTail", ""))
        .put("heartbeat", data.optJSONObject("heartbeat") ?: JSONObject())
        .put("watchdogStatus", data.optJSONObject("status") ?: JSONObject())
}

internal fun watchdogPhaseLabel(phase: String): String = when (phase) {
    "preparing" -> "准备与备份"
    "installing" -> "安装中"
    "verifying" -> "正在检查首帧"
    "verifying_runtime" -> "正在验证运行环境"
    "healthy" -> "健康通过"
    "installed_no_watchdog" -> "已直接安装"
    "rolling_back" -> "正在回滚"
    "verifying_rollback" -> "回滚校验中"
    "rolled_back" -> "已回滚"
    "backup_failed" -> "旧版备份失败"
    "insufficient_space" -> "空间不足"
    "stage_failed" -> "候选包校验失败"
    "install_failed" -> "安装失败"
    "rollback_launch_failed" -> "回滚后未确认首帧"
    "rollback_failed" -> "回滚安装失败"
    "rollback_unavailable" -> "无可用回滚点"
    "error" -> "执行错误"
    else -> phase.ifBlank { "未知状态" }
}

private val WATCHDOG_TERMINAL_FAILURE_PHASES = setOf(
    "backup_failed",
    "insufficient_space",
    "stage_failed",
    "install_failed",
    "error",
    "rollback_failed",
    "rollback_unavailable",
    "rollback_launch_failed",
)

internal fun isWatchdogTerminalPhase(phase: String): Boolean =
    phase in WATCHDOG_TERMINAL_FAILURE_PHASES || phase in setOf("healthy", "installed_no_watchdog", "rolled_back")

internal fun formatWatchdogOutcomeNotice(
    status: JSONObject,
    expectedTxId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = 5 * 60_000L,
): String? {
    val phase = status.optString("phase").trim()
    if (phase.isEmpty()) return null
    val txId = status.optString("txId").trim()
    val ok = status.optBoolean("ok", false)
    val rolledBack = status.optBoolean("rolledBack", false)
    val detail = status.optString("detail").trim()

    if (expectedTxId != null) {
        if (txId != expectedTxId) return null
        if (phase in WATCHDOG_TERMINAL_FAILURE_PHASES) {
            val label = watchdogPhaseLabel(phase)
            return if (detail.isNotEmpty()) "更新服务已停止 · $label：$detail"
            else "更新服务已停止 · $label"
        }
        if (phase == "rolled_back" && !ok) {
            return detail.ifEmpty { "新版本启动异常，已自动回滚至上一稳定版本" }
        }
        return null
    }

    val ts = status.optLong("ts", 0L)
    if (ts <= 0L || (nowMs - ts) > maxAgeMs || (ts - nowMs) > 60_000L) return null
    return when {
        phase == "rolled_back" && rolledBack && !ok ->
            detail.ifEmpty { "新版本启动异常，已自动回滚至上一稳定版本" }
        phase in setOf("rollback_launch_failed", "rollback_failed", "rollback_unavailable") ->
            "更新回滚警告 · ${watchdogPhaseLabel(phase)} · ${detail.ifEmpty { "请查看更新服务日志" }}"
        else -> null
    }
}

internal data class SelfBuildRuntimeHealth(val state: String, val error: String = "")

internal fun sanitizeHeartbeatField(raw: String, maxLen: Int = 180): String =
    raw.replace(Regex("[\\r\\n\\t\"\\\\\\u0000-\\u001F]"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()
        .take(maxLen)

internal fun shouldAutoRestartBlockedUpgradeDaemon(
    snapshot: RuntimeSnapshot,
    requireRuntime: Boolean,
    runtimeInstalled: Boolean,
    alreadyRetried: Boolean,
): Boolean = requireRuntime &&
    runtimeInstalled &&
    !alreadyRetried &&
    snapshot.state == "error" &&
    com.galiais.agent.isUpgradeBlockedRuntimeError(snapshot.message)

internal fun classifySelfBuildRuntimeHealth(
    snapshot: RuntimeSnapshot,
    hubAvailable: Boolean,
    requireRuntime: Boolean,
    runtimeInstalled: Boolean,
): SelfBuildRuntimeHealth {
    if (!requireRuntime) return SelfBuildRuntimeHealth("skipped")
    if (snapshot.state == "error") {
        return SelfBuildRuntimeHealth("error", sanitizeHeartbeatField(snapshot.message))
    }
    if (snapshot.ready && snapshot.message.contains("安全模式")) {
        return SelfBuildRuntimeHealth("degraded", sanitizeHeartbeatField(snapshot.message))
    }
    if (snapshot.ready && hubAvailable) {
        return SelfBuildRuntimeHealth("ready")
    }
    if (snapshot.ready) {
        return SelfBuildRuntimeHealth("starting", "正在等待 Agent Hub 握手")
    }
    if (!runtimeInstalled && snapshot.idle) {
        return SelfBuildRuntimeHealth("skipped")
    }
    return SelfBuildRuntimeHealth("starting", sanitizeHeartbeatField(snapshot.message))
}

internal fun buildWatchdogApplyEnv(
    candidateVersionCode: Long,
    installedVersionCode: Long,
    candidateSha256: String,
    cfg: SelfBuildConfig,
    sourceDir: String?,
    splitSourceDirs: Array<String>?,
    runtimeInstalled: Boolean,
    currentRuntimeHealthy: Boolean,
): LinkedHashMap<String, String> {
    val runtimeTimeoutSec = (cfg.watchdogTimeoutSec * 3).coerceIn(60, 150)
    return linkedMapOf(
        "GALIAIS_TARGET_VERSION" to candidateVersionCode.toString(),
        "GALIAIS_CURRENT_VERSION" to installedVersionCode.toString(),
        "GALIAIS_CANDIDATE_SHA256" to candidateSha256,
        "GALIAIS_WATCHDOG_ENABLED" to cfg.watchdogEnabled.toString(),
        "GALIAIS_WATCHDOG_TIMEOUT" to cfg.watchdogTimeoutSec.toString(),
        "GALIAIS_REQUIRE_RUNTIME_HEALTH" to (cfg.watchdogEnabled && cfg.watchdogVerifyRuntime && runtimeInstalled).toString(),
        "GALIAIS_RUNTIME_TIMEOUT" to runtimeTimeoutSec.toString(),
        "GALIAIS_CURRENT_HEALTHY" to currentRuntimeHealthy.toString(),
    ).apply {
        sourceDir?.takeIf { it.startsWith("/") && it.endsWith(".apk") }?.let {
            put("GALIAIS_CURRENT_APK", it)
        }
        splitSourceDirs
            ?.filter { it.startsWith("/") && it.endsWith(".apk") }
            ?.takeIf { it.isNotEmpty() }
            ?.let { splits ->
                put("GALIAIS_CURRENT_SPLIT_APKS", splits.joinToString("\n") { "package:$it" })
            }
    }
}

internal fun writeSelfUpdateHealthHeartbeatFile(
    filesDir: File,
    packageName: String,
    txId: String?,
    renderedFrame: Boolean,
    interactive: Boolean,
    runtimeHealth: SelfBuildRuntimeHealth,
) {
    runCatching {
        val startTime = File("/proc/self/stat").readText().substringAfterLast(") ")
            .split(' ')[19].toLong()
        val payload = JSONObject()
            // The watchdog from the previous APK launches without a transaction extra.
            .put("ok", if (txId == null) true else 1)
            .put("txId", txId)
            .put("processStartTime", startTime)
            .put("packageName", packageName)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("pid", Process.myPid())
            .put("renderedFrame", renderedFrame)
            .put("interactive", interactive)
            .put("uiReady", 1)
            .put("runtimeState", runtimeHealth.state)
            .put("runtimeError", sanitizeHeartbeatField(runtimeHealth.error))
            .put("ts", System.currentTimeMillis())
            .toString() + "\n"
        val target = File(filesDir, "self-update-healthy.json")
        val tmp = File.createTempFile("self-update-", ".tmp", filesDir)
        try {
            tmp.writeText(payload, Charsets.UTF_8)
            android.system.Os.rename(tmp.absolutePath, target.absolutePath)
        } finally {
            tmp.delete()
        }
    }
}

/**
 * 宿主直连自更新恢复器（完全独立于 Linux 运行环境与 Node Agent Hub）：
 * - 直接缓存并刷新 Root 看门狗状态与回滚点信息，运行环境启动失败时也能立刻呈现回滚入口；
 * - 在更新后冷启阶段持续观测运行环境与 Agent Hub 就绪状态并原子刷新心跳文件，异常时秒级触发看门狗回滚。
 */
internal class SelfBuildRecoveryHost(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val scope: CoroutineScope,
    private val canProbeRootWatchdog: () -> Boolean,
    private val fetchHostStatus: suspend () -> JSONObject,
) {
    private val statusFlow = MutableStateFlow<JSONObject?>(null)
    val status: StateFlow<JSONObject?> = statusFlow.asStateFlow()

    private val errorFlow = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = errorFlow.asStateFlow()

    private val loadingFlow = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = loadingFlow.asStateFlow()

    @Volatile private var verifyJob: Job? = null

    init {
        scope.launch {
            var lastErrorState = false
            runtime.snapshot.collect { snap ->
                val isErr = snap.state == "error" || (snap.ready && !runtime.hubAvailable)
                if (isErr && !lastErrorState && canProbeRootWatchdog()) {
                    refresh(silent = true)
                }
                lastErrorState = isErr
            }
        }
    }

    fun updateCachedStatus(json: JSONObject) {
        statusFlow.value = json
        errorFlow.value = null
    }

    suspend fun refresh(silent: Boolean = false): JSONObject? {
        if (!canProbeRootWatchdog()) {
            statusFlow.value = JSONObject().put("hasBackup", false)
            errorFlow.value = null
            return statusFlow.value
        }
        if (!silent) loadingFlow.value = true
        return try {
            val fresh = fetchHostStatus()
            statusFlow.value = fresh
            errorFlow.value = null
            fresh
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            errorFlow.value = e.message ?: "读取更新服务状态失败"
            null
        } finally {
            if (!silent) loadingFlow.value = false
        }
    }

    fun observePostUpdateHealth(
        txId: String?,
        renderedFrame: Boolean,
        interactive: Boolean,
        verifyRuntime: Boolean,
        runtimeInstalled: Boolean,
    ) {
        verifyJob?.cancel()
        val requireRuntime = verifyRuntime && !txId.isNullOrBlank()
        val initialSnap = runtime.snapshot.value
        val initialUpgradeBlocked = shouldAutoRestartBlockedUpgradeDaemon(
            snapshot = initialSnap,
            requireRuntime = requireRuntime,
            runtimeInstalled = runtimeInstalled,
            alreadyRetried = false,
        )
        val initial = if (initialUpgradeBlocked) {
            SelfBuildRuntimeHealth("starting", "正在重启旧版后台引擎以加载新版本")
        } else {
            classifySelfBuildRuntimeHealth(
                snapshot = initialSnap,
                hubAvailable = runtime.hubAvailable,
                requireRuntime = requireRuntime,
                runtimeInstalled = runtimeInstalled,
            )
        }
        writeSelfUpdateHealthHeartbeatFile(
            filesDir = app.filesDir,
            packageName = app.packageName,
            txId = txId,
            renderedFrame = renderedFrame,
            interactive = interactive,
            runtimeHealth = initial,
        )
        if (!requireRuntime || initial.state == "skipped") return
        verifyJob = scope.launch {
            var lastWritten = initial
            var autoStartAttempted = false
            var upgradeBlockRestarted = false
            var readyWithoutHubSinceMs = 0L
            var confirmedReadySinceMs = 0L
            val deadlineMs = System.currentTimeMillis() + 200_000L
            while (System.currentTimeMillis() < deadlineMs) {
                val snap = runtime.snapshot.value
                val hubOk = runtime.hubAvailable
                if (shouldAutoRestartBlockedUpgradeDaemon(snap, true, runtimeInstalled, upgradeBlockRestarted)) {
                    upgradeBlockRestarted = true
                    val blockedRevision = snap.revision
                    val handoffHealth = SelfBuildRuntimeHealth("starting", "正在重启旧版后台引擎以加载新版本")
                    if (handoffHealth != lastWritten) {
                        writeSelfUpdateHealthHeartbeatFile(
                            filesDir = app.filesDir,
                            packageName = app.packageName,
                            txId = txId,
                            renderedFrame = renderedFrame,
                            interactive = interactive,
                            runtimeHealth = handoffHealth,
                        )
                        lastWritten = handoffHealth
                    }
                    withContext(Dispatchers.Main) {
                        runCatching { runtime.restart() }
                    }
                    val waitUntil = System.currentTimeMillis() + 10_000L
                    while (System.currentTimeMillis() < waitUntil) {
                        delay(250L)
                        val cur = runtime.snapshot.value
                        if (cur.state != "error" || cur.revision != blockedRevision) break
                    }
                    continue
                }
                if (!autoStartAttempted && runtimeInstalled && snap.bound && snap.state in setOf("stopped", "standby")) {
                    autoStartAttempted = true
                    withContext(Dispatchers.Main) {
                        runCatching { runtime.requestAutoStart(forceForUpdateVerify = true) }
                    }
                }
                var next = classifySelfBuildRuntimeHealth(snap, hubOk, requireRuntime = true, runtimeInstalled = runtimeInstalled)
                val now = System.currentTimeMillis()
                if (snap.ready && !hubOk && next.state == "starting") {
                    if (readyWithoutHubSinceMs == 0L) readyWithoutHubSinceMs = now
                    else if (now - readyWithoutHubSinceMs >= 15_000L) {
                        next = SelfBuildRuntimeHealth("error", "运行环境已启动但 Agent Hub 握手超时")
                    }
                } else {
                    readyWithoutHubSinceMs = 0L
                }
                if (next != lastWritten) {
                    writeSelfUpdateHealthHeartbeatFile(
                        filesDir = app.filesDir,
                        packageName = app.packageName,
                        txId = txId,
                        renderedFrame = renderedFrame,
                        interactive = interactive,
                        runtimeHealth = next,
                    )
                    lastWritten = next
                }
                when (next.state) {
                    "error", "degraded", "skipped" -> return@launch
                    "ready" -> {
                        if (confirmedReadySinceMs == 0L) confirmedReadySinceMs = now
                        else if (now - confirmedReadySinceMs >= 5_000L) return@launch
                    }
                    else -> confirmedReadySinceMs = 0L
                }
                delay(500L)
            }
        }
    }
}
