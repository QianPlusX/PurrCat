package com.galiais.agent.engine.mobile

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.galiais.agent.RuntimeKeepAliveManager
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.fs.RootFsDaemon
import com.galiais.agent.engine.fs.UnifiedFileRepository
import com.galiais.agent.engine.galiaisPreferences
import com.galiais.bridge.PanelProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本机构建 APK 验签、暂存租约、Root 看门狗交接与应急回滚独立宿主控制器。
 * 从 [MobileUseEngine] 拆离，使手机无障碍/触控自动化引擎与自更新安装/验签彻底解耦。
 */
internal class SelfBuildApkHost(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val fileManager: UnifiedFileRepository,
    private val agentBusyFlow: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val runtimeModeProvider: () -> String,
    private val activeLinuxRootDirProvider: () -> File,
    private val wrapAndroidHostCommand: (String) -> String,
    private val requestApproval: suspend (MobileUseEngine.Approval, Long) -> Unit,
    private val onNotify: (String) -> Unit,
) {
    private val selfUpdateMutex = Mutex()
    private val stagedLeases = StagedApkLeases()
    @Volatile private var watchdogMonitorJob: Job? = null
    private val startupWatchdogChecked = AtomicBoolean(false)

    private val coordinator = SelfBuildInstallCoordinator(
        scope = scope,
        agentBusyFlow = agentBusyFlow,
        settleDelayMs = 2_000L,
        executeInstall = { p ->
            executeVerifiedStagedApk(
                File(p.stagedApkPath),
                p.guestApkPath,
                p.requireConfirmation,
                p.details,
                expectedDigest = p.candidateSha256,
            )
        },
        onCleanupStaged = { stagedLeases.discard(File(it)) },
        onNotify = onNotify,
    )

    private val recovery = SelfBuildRecoveryHost(
        app = app,
        runtime = runtime,
        scope = scope,
        canProbeRootWatchdog = { runtimeModeProvider() != RUNTIME_MODE_PROOT || runtime.rootAvailable.value == true },
        fetchHostStatus = { selfBuildHostStatus() },
    )

    val pendingInstall: StateFlow<PendingSelfBuildInstall?> = coordinator.pendingInstall
    val hostStatusFlow: StateFlow<JSONObject?> = recovery.status
    val hostStatusErrorFlow: StateFlow<String?> = recovery.error
    val hostStatusLoadingFlow: StateFlow<Boolean> = recovery.loading

    private fun coreBusy(): Boolean = agentBusyFlow.value ||
        (app as? com.galiais.agent.GaliaisApplication)?.conversations?.updateBlocked() == true

    suspend fun refreshHostStatus(silent: Boolean = false): JSONObject? = recovery.refresh(silent)

    fun observePostUpdateHealth(
        txId: String?,
        renderedFrame: Boolean,
        interactive: Boolean,
        verifyRuntime: Boolean,
        runtimeInstalled: Boolean,
    ) = recovery.observePostUpdateHealth(txId, renderedFrame, interactive, verifyRuntime, runtimeInstalled)

    fun triggerPendingInstallNow(id: String? = null): Boolean =
        !coreBusy() && coordinator.installNow(id)

    fun cancelPendingInstall(reason: String? = null, id: String? = null): Boolean =
        coordinator.cancel(reason = reason, id = id)

    private fun execWatchdogWithRecoveryFallback(args: List<String>, retryOnDisconnect: Boolean): RootFsDaemon.ExecOutput {
        val primary = runCatching {
            fileManager.rootDaemon.exec(
                RuntimeKeepAliveManager.trustedHostScriptCommand(app, "self-update-watchdog.sh", args),
                retryOnDisconnect = retryOnDisconnect,
            )
        }.getOrNull()
        if (primary != null && primary.exitCode == 0) return primary
        val fallback = runCatching {
            fileManager.rootDaemon.exec(
                RuntimeKeepAliveManager.emergencyWatchdogCommand(app, args),
                retryOnDisconnect = false,
            )
        }.getOrNull()
        if (fallback != null && fallback.exitCode == 0) return fallback
        return primary ?: fallback ?: RootFsDaemon.ExecOutput(1, "无法执行更新服务脚本")
    }

    suspend fun selfBuildHostStatus(): JSONObject = withContext(Dispatchers.IO) {
        if (runtimeModeProvider() == RUNTIME_MODE_PROOT && runtime.rootAvailable.value != true) {
            return@withContext JSONObject().put("hasBackup", false)
        }
        val result = execWatchdogWithRecoveryFallback(listOf("--status"), retryOnDisconnect = true)
        check(result.exitCode == 0) { "无法读取自更新状态：${result.stdout.take(300)}" }
        parseSelfBuildHostStatus(result.stdout).also { recovery.updateCachedStatus(it) }
    }

    suspend fun cleanupSelfBuildWatchdog(): JSONObject = withContext(Dispatchers.IO) {
        check(runtimeModeProvider() != RUNTIME_MODE_PROOT || runtime.rootAvailable.value == true) { "清理更新记录需要 Root 权限" }
        val result = execWatchdogWithRecoveryFallback(listOf("--cleanup"), retryOnDisconnect = false)
        check(result.exitCode == 0) { "清理更新缓存失败 · ${result.stdout.take(300)}" }
        val resp = extractLastJsonObject(result.stdout) ?: JSONObject().put("ok", true).put("cleaned", true)
        runCatching { selfBuildHostStatus() }
        resp
    }

    fun checkRecentWatchdogOutcomeOnce() {
        if (!startupWatchdogChecked.compareAndSet(false, true)) return
        if (runtimeModeProvider() == RUNTIME_MODE_PROOT && runtime.rootAvailable.value != true) return
        scope.launch {
            runCatching {
                val host = selfBuildHostStatus()
                val wd = host.optJSONObject("watchdogStatus") ?: return@launch
                val notice = formatWatchdogOutcomeNotice(wd, expectedTxId = null) ?: return@launch
                val txKey = "${wd.optString("txId")}:${wd.optString("phase")}:${wd.optLong("ts")}"
                val prefs = app.galiaisPreferences("galiais_watchdog_ui")
                if (prefs.getString("last_noticed_tx", null) == txKey) return@launch
                prefs.edit().putString("last_noticed_tx", txKey).apply()
                onNotify(notice)
            }
        }
    }

    private fun startPostHandoffWatchdogMonitor(txId: String, timeoutSec: Int) {
        if (txId.isBlank() || (runtimeModeProvider() == RUNTIME_MODE_PROOT && runtime.rootAvailable.value != true)) return
        watchdogMonitorJob?.cancel()
        watchdogMonitorJob = scope.launch {
            val deadlineMs = System.currentTimeMillis() + (timeoutSec.coerceIn(10, 300) + 45L) * 1000L
            while (System.currentTimeMillis() < deadlineMs) {
                delay(1_500L)
                val wd = runCatching { selfBuildHostStatus() }.getOrNull()?.optJSONObject("watchdogStatus") ?: continue
                val phase = wd.optString("phase").trim()
                if (wd.optString("txId").trim() != txId) continue
                val notice = formatWatchdogOutcomeNotice(wd, expectedTxId = txId)
                if (notice != null) {
                    runCatching {
                        app.galiaisPreferences("galiais_watchdog_ui").edit()
                            .putString("last_noticed_tx", "$txId:$phase:${wd.optLong("ts")}").apply()
                    }
                    onNotify(notice)
                    return@launch
                }
                if (isWatchdogTerminalPhase(phase)) return@launch
            }
        }
    }

    suspend fun rollbackSelfBuildApk(
        requireConfirmation: Boolean = false,
        emergencyFromHostUi: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        val runtimeLive = runtime.snapshot.value.ready && runtime.hubAvailable
        if (!emergencyFromHostUi || runtimeLive) check(!coreBusy()) { "任务结束后才能回滚主程序" }
        coordinator.cancel()
        selfUpdateMutex.withLock {
            if (!emergencyFromHostUi) check(settings.state.value.selfBuild.enabled) { "本机 APK 自构建已关闭" }
            check(runtimeModeProvider() != RUNTIME_MODE_PROOT || runtime.rootAvailable.value == true) { "版本回滚需要 Root 权限" }
            if (requireConfirmation) {
                requestApproval(
                    MobileUseEngine.Approval(
                        UUID.randomUUID().toString(),
                        "回滚应用",
                        app.packageName,
                        "安装上一版本并重启应用，当前任务将中断。",
                        returnToApp = false,
                    ),
                    120_000L,
                )
            }
            if (!emergencyFromHostUi || (runtime.snapshot.value.ready && runtime.hubAvailable)) {
                check(!coreBusy()) { "任务结束后才能回滚主程序" }
            }
            val result = execWatchdogWithRecoveryFallback(listOf("--spawn-rollback"), retryOnDisconnect = false)
            check(result.exitCode == 0) { "启动版本回滚失败：${result.stdout.take(300)}" }
            val resp = extractLastJsonObject(result.stdout)
                ?: throw IllegalStateException("回滚服务返回格式异常 · ${result.stdout.take(300)}")
            val txId = resp.optString("txId").trim()
            if (txId.isNotEmpty()) startPostHandoffWatchdogMonitor(txId, settings.state.value.selfBuild.watchdogTimeoutSec)
            resp
        }
    }

    suspend fun installSelfBuildApk(
        guestApkPath: String,
        requireConfirmation: Boolean = false,
        details: String? = null,
        deferUntilIdle: Boolean = false,
        target: String = "app",
        expectedSha256: String = "",
    ): JSONObject = withContext(Dispatchers.IO) {
        val cfg = settings.state.value.selfBuild
        check(cfg.enabled) { "本机 APK 自构建已关闭" }
        val clean = guestApkPath.trim()
        require(clean.startsWith("/") && clean.endsWith(".apk") && !clean.contains("..")) { "无效的 APK 路径：$clean" }
        val root = activeLinuxRootDirProvider().canonicalFile
        val src = File(root, clean.removePrefix("/")).canonicalFile
        check(src.path.startsWith(root.path + File.separator) && src.isFile) { "未在本地运行环境中找到 APK 文件：$clean" }
        val stageDir = File(app.cacheDir, "self-build-apks").apply { mkdirs() }
        stagedLeases.prune(stageDir)
        val staged = File(stageDir, "galiais-${UUID.randomUUID()}.apk")
        val stagedDm = File(stageDir, staged.name.removeSuffix(".apk") + ".dm")
        stagedLeases.acquire(staged)
        try {
            val stagedSha256 = copyFileWithSha256Hex(src, staged)
            val verified = verifyStagedSelfBuildApk(staged, precomputedSha256 = stagedSha256)
            verified.target.verifySelection(target, expectedSha256, verified.candidateSha256)
            if (verified.target == UpdateTarget.PANEL) {
                return@withContext executeVerifiedStagedApk(
                    staged, clean, requireConfirmation,
                    "仅更新独立会话界面，主程序和任务继续运行。", verified,
                )
            }
            if (hasCompatibleBaselineProfile(staged, Build.VERSION.SDK_INT)) {
                runCatching { buildBaselineDexMetadata(staged, stagedDm) }
            }
            val resolvedDetails = details?.takeIf { it.isNotBlank() } ?: buildDefaultSelfBuildDetails(clean, src.length(), cfg)
            if (!coreBusy() && !deferUntilIdle) {
                coordinator.cancel()
                try {
                    return@withContext executeVerifiedStagedApk(staged, clean, requireConfirmation, resolvedDetails, verified)
                } catch (_: CoreBecameBusy) {
                    // Work started while the user was confirming. Keep the same verified candidate.
                }
            }
            val pending = PendingSelfBuildInstall(
                id = UUID.randomUUID().toString(),
                guestApkPath = clean,
                stagedApkPath = staged.absolutePath,
                fileName = File(clean).name,
                requireConfirmation = requireConfirmation,
                details = resolvedDetails,
                phase = DeferredInstallPhase.WAITING_FOR_IDLE,
                candidateSha256 = verified.candidateSha256,
            )
            coordinator.schedule(pending)
            JSONObject()
                .put("ok", true)
                .put("deferred", true)
                .put("deferredUntilTurnIdle", true)
                .put("requireConfirmation", requireConfirmation)
                .put("apkPath", clean)
                .put("stagedPath", staged.absolutePath)
                .put(
                    "message",
                    if (requireConfirmation) "主程序已通过校验，任务结束后将请求确认安装。"
                    else "主程序已通过校验，任务结束后将自动安装。",
                )
        } catch (error: Exception) {
            stagedLeases.discard(staged)
            throw error
        }
    }

    private data class VerifiedSelfBuildApk(
        val target: UpdateTarget,
        val candidateVersionCode: Long,
        val installedVersionCode: Long,
        val candidateSha256: String,
    )

    private fun verifyStagedSelfBuildApk(staged: File, precomputedSha256: String? = null): VerifiedSelfBuildApk {
        val pm = app.packageManager
        val candidate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                staged.absolutePath,
                PackageManager.PackageInfoFlags.of((PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA).toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(staged.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA)
        } ?: error("无法解析候选 APK，请重新构建")
        val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        val installedSigners = installed.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
        val candidateSigners = candidate.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
        val target = verifiedTarget(
            app.packageName,
            candidate.packageName,
            candidate.applicationInfo?.metaData?.getInt(PanelProtocol.METADATA) ?: 0,
            installedSigners,
            candidateSigners,
        )
        return VerifiedSelfBuildApk(
            target = target,
            candidateVersionCode = candidate.longVersionCode,
            installedVersionCode = installed.longVersionCode,
            candidateSha256 = precomputedSha256?.takeIf { it.isNotEmpty() } ?: computeFileSha256Hex(staged),
        )
    }

    private fun buildDefaultSelfBuildDetails(guestApkPath: String, byteSize: Long, cfg: SelfBuildConfig): String = buildString {
        append(File(guestApkPath).name)
        append(" · %.1f MB".format(byteSize / (1024.0 * 1024.0)))
        append('\n')
        if (cfg.watchdogEnabled) {
            append(
                if (cfg.watchdogVerifyRuntime) "已启用启动检查，首帧或运行环境异常将自动回滚。"
                else "已启用启动检查，${cfg.watchdogTimeoutSec} 秒内未显示首帧将自动回滚。",
            )
        } else {
            append("启动保护已关闭，安装后应用将重启。")
        }
    }

    private suspend fun executeVerifiedStagedApk(
        staged: File,
        guestApkPath: String,
        requireConfirmation: Boolean,
        details: String?,
        initial: VerifiedSelfBuildApk? = null,
        expectedDigest: String = initial?.candidateSha256.orEmpty(),
    ): JSONObject = withContext(Dispatchers.IO) {
        selfUpdateMutex.withLock {
            val cfg = settings.state.value.selfBuild
            check(cfg.enabled) { "本机 APK 自构建已关闭" }
            check(staged.isFile) { "待安装 APK 暂存文件已失效，请重新触发安装" }
            var handedOff = false
            try {
                val panel = initial?.target == UpdateTarget.PANEL
                if (requireConfirmation) {
                    val resolvedDetails = details?.takeIf { it.isNotBlank() } ?: buildDefaultSelfBuildDetails(guestApkPath, staged.length(), cfg)
                    requestApproval(
                        MobileUseEngine.Approval(
                            id = UUID.randomUUID().toString(),
                            action = if (panel) PANEL_INSTALL_APPROVAL_ACTION else SELF_BUILD_INSTALL_APPROVAL_ACTION,
                            packageName = if (panel) PanelProtocol.panelPackage(app.packageName) else app.packageName,
                            details = resolvedDetails,
                            returnToApp = false,
                        ),
                        180_000L,
                    )
                }
                val verified = if (initial == null || requireConfirmation) verifyStagedSelfBuildApk(staged) else initial
                check((verified.target == UpdateTarget.PANEL) == panel &&
                    expectedDigest.isNotEmpty() && expectedDigest == verified.candidateSha256) { "安装包已发生变化，请重新校验" }
                val mode = runtimeModeProvider()
                val hasRootInstall = mode != RUNTIME_MODE_PROOT || runtime.rootAvailable.value == true
                if (panel && hasRootInstall) {
                    val peer = PanelProtocol.panelPackage(app.packageName)
                    val uid = app.applicationInfo.uid
                    val command = "cat ${shQuote(staged.absolutePath)} | pm install --user ${uid / 100000} -r -t -S ${staged.length()} -"
                    val output = fileManager.rootDaemon.exec(wrapAndroidHostCommand(command), retryOnDisconnect = false, timeoutMs = 90_000L)
                    check(output.exitCode == 0 && output.stdout.lineSequence().any { it.trim() == "Success" }) {
                        "会话界面安装结果未确认，请检查系统安装记录"
                    }
                    check(PanelProtocol.trusted(app.packageManager, app.packageName, peer)) { "会话界面身份校验失败" }
                    stagedLeases.discard(staged)
                    return@withLock JSONObject().put("ok", true).put("mode", "panel").put("packageName", peer)
                        .put("message", "会话界面已安装，主程序继续运行")
                }
                if (hasRootInstall) {
                    val snap = runtime.snapshot.value
                    val linux = com.galiais.agent.LinuxRuntime(app, mode)
                    val extraEnv = buildWatchdogApplyEnv(
                        candidateVersionCode = verified.candidateVersionCode,
                        installedVersionCode = verified.installedVersionCode,
                        candidateSha256 = verified.candidateSha256,
                        cfg = cfg,
                        sourceDir = app.applicationInfo.sourceDir,
                        splitSourceDirs = app.applicationInfo.splitSourceDirs,
                        runtimeInstalled = linux.ready && linux.vmProvisioned,
                        currentRuntimeHealthy = snap.ready && runtime.hubAvailable && !snap.message.contains("安全模式"),
                    )
                    val command = RuntimeKeepAliveManager.trustedHostScriptCommand(app, "self-update-watchdog.sh", listOf("--spawn", staged.absolutePath), extraEnv)
                    if (coreBusy()) throw CoreBecameBusy()
                    stagedLeases.handOff(staged)
                    handedOff = true
                    val result = fileManager.rootDaemon.exec(command, retryOnDisconnect = false)
                    if (result.exitCode != 0) {
                        // 仅在进程明确返回非零且输出有效错误时释放租约，断连/空输出时保留租约宽限期避免删掉看门狗正在拷贝的包
                        if (result.exitCode > 0 && result.stdout.isNotBlank()) stagedLeases.releaseFailedHandoff(staged)
                        error("启动自更新失败：${result.stdout.take(300)}")
                    }
                    val resp = extractLastJsonObject(result.stdout)
                        ?: throw IllegalStateException("更新服务返回格式异常 · ${result.stdout.take(300)}")
                    val txId = resp.optString("txId").trim()
                    if (txId.isNotEmpty()) {
                        val totalWait = if (resp.optBoolean("verifyRuntime", false)) cfg.watchdogTimeoutSec + resp.optInt("runtimeTimeoutSec", 90) else cfg.watchdogTimeoutSec
                        startPostHandoffWatchdogMonitor(txId, totalWait.coerceAtMost(300))
                    }
                    return@withLock resp
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", staged)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                withContext(Dispatchers.Main) {
                    if (!panel && coreBusy()) throw CoreBecameBusy()
                    stagedLeases.handOff(staged)
                    try {
                        app.startActivity(intent)
                    } catch (failure: Exception) {
                        stagedLeases.releaseFailedHandoff(staged)
                        throw failure
                    }
                    handedOff = true
                }
                JSONObject().put("ok", true).put("mode", "android_system_installer")
                    .put("apkPath", guestApkPath).put("stagedPath", staged.absolutePath)
                    .put("message", "已调起系统安装器，请确认更新")
            } catch (error: Exception) {
                if (!handedOff && error !is CoreBecameBusy) stagedLeases.discard(staged)
                throw error
            }
        }
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
}
