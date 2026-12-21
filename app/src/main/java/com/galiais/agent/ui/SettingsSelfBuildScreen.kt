package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.SELF_BUILD_HEAP_OPTIONS
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.engine.mobile.watchdogPhaseLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 本机纯本地 ARM64 APK 自迭代配置与运维中心：默认关闭，全部权限护栏、目录、构建与看门狗参数完全自由配置。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SelfBuildSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()

    val requestChange = rememberRuntimeChange(app)
    val saved = settings.selfBuild
    var repoDir by remember(saved.repoDir) { mutableStateOf(saved.repoDir) }
    var androidHome by remember(saved.androidHome) { mutableStateOf(saved.androidHome) }
    var javaHome by remember(saved.javaHome) { mutableStateOf(saved.javaHome) }
    var aapt2Path by remember(saved.aapt2Path) { mutableStateOf(saved.aapt2Path) }
    var signingPropertiesPath by remember(saved.signingPropertiesPath) { mutableStateOf(saved.signingPropertiesPath) }
    var timeoutText by remember(saved.watchdogTimeoutSec) { mutableStateOf(saved.watchdogTimeoutSec.toString()) }
    var customGradleArgs by remember(saved.customGradleArgs) { mutableStateOf(saved.customGradleArgs) }

    var statusJson by remember { mutableStateOf<JSONObject?>(null) }
    val hostStatusJson by app.mobileUse.selfBuildHostStatusFlow.collectAsState()
    val hostStatusError by app.mobileUse.selfBuildHostStatusErrorFlow.collectAsState()
    val hostStatusLoading by app.mobileUse.selfBuildHostStatusLoadingFlow.collectAsState()
    val rootAvailable by app.runtime.rootAvailable.collectAsState()
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var panelOnly by remember { mutableStateOf(false) }
    var lastDigest by remember { mutableStateOf("") }
    var lastPanel by remember { mutableStateOf(false) }
    var lastApkPath by remember { mutableStateOf<String?>(null) }
    var lastOutputTail by remember { mutableStateOf<String?>(null) }
    var confirmDialog by remember { mutableStateOf<String?>(null) }
    var showWatchdogLog by remember { mutableStateOf(false) }

    fun persistAndSync(next: SelfBuildConfig, toast: String? = null, refreshFields: Boolean = false) {
        try {
            val validated = next.validated()
            app.settings.setSelfBuildConfig(validated)
            // Normalization can leave the persisted value unchanged, so remember(saved.*) alone is insufficient.
            if (refreshFields) {
                repoDir = validated.repoDir
                androidHome = validated.androidHome
                javaHome = validated.javaHome
                aapt2Path = validated.aapt2Path
                signingPropertiesPath = validated.signingPropertiesPath
                timeoutText = validated.watchdogTimeoutSec.toString()
                customGradleArgs = validated.customGradleArgs
            }
            scope.launch {
                runCatching { app.conversations.syncSelfBuildConfigNow() }
                    .onFailure { if (runtime.ready && app.runtime.hubAvailable) app.conversations.notify("已保存本地设置，但同步运行环境失败：${it.message}") }
            }
            if (!toast.isNullOrBlank()) app.conversations.notify(toast)
        } catch (e: Exception) {
            app.conversations.notify("配置校验失败：${e.message}")
        }
    }

    suspend fun syncForBuild() {
        app.conversations.syncSelfBuildConfigNow()
        check(app.runtime.hubAvailable && app.settings.state.value.selfBuild == saved) {
            "构建配置或运行环境已变化，请核对后重试"
        }
    }

    var statusRequest by remember { mutableStateOf(0L) }
    fun toolchainParams() = jsonOf("repoDir" to saved.repoDir, "abis" to saved.targetAbis,
        "target" to if (panelOnly) "panel" else "app")

    fun refreshStatus(silent: Boolean = false) {
        if (!runtime.ready || !app.runtime.hubAvailable) return
        val ticket = ++statusRequest
        val params = toolchainParams()
        scope.launch {
            if (!silent) busyLabel = "正在检测本机编译工具链…"
            try {
                val result = app.hostOps.selfBuildRequest("status", params, timeoutMs = 25_000)
                if (ticket == statusRequest) statusJson = result
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (!silent) app.conversations.notify("工具链检查失败 · ${e.message}")
            } finally {
                if (!silent) busyLabel = null
            }
        }
    }

    LaunchedEffect(settings.effectiveRuntimeMode, rootAvailable) {
        app.mobileUse.refreshSelfBuildHostStatus(silent = true)
    }

    LaunchedEffect(runtime.ready, app.runtime.hubAvailable, saved.repoDir, saved.androidHome, saved.javaHome,
        saved.aapt2Path, saved.signingPropertiesPath, saved.targetAbis, panelOnly) {
        statusRequest++
        statusJson = null
        if (runtime.ready && app.runtime.hubAvailable) {
            runCatching { app.conversations.syncSelfBuildConfigNow() }
            refreshStatus(silent = true)
        }
    }

    val hasTextChanges = repoDir != saved.repoDir ||
        androidHome != saved.androidHome ||
        javaHome != saved.javaHome ||
        aapt2Path != saved.aapt2Path ||
        signingPropertiesPath != saved.signingPropertiesPath ||
        timeoutText != saved.watchdogTimeoutSec.toString() ||
        customGradleArgs != saved.customGradleArgs

    SettingsTabs("本机构建 APK", listOf("构建配置", "检查与执行"), onBack, snackbar, loading = busyLabel != null, first = {
        CrispCard(
            modifier = Modifier.settingsAnchor(SettingsTarget.BUILD),
            background = if (saved.enabled) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (saved.enabled) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TagPill(
                        text = if (saved.enabled) "已启用" else "已关闭",
                        fg = if (saved.enabled) G.accent else G.inkMuted,
                        bg = if (saved.enabled) G.accentContainer else G.surfaceSubtle,
                    )
                    TagPill(
                        text = if (saved.watchdogEnabled) "启动检查 · ${saved.watchdogTimeoutSec} 秒" else "启动检查已关闭",
                        fg = if (saved.watchdogEnabled) G.success else G.warning,
                        bg = if (saved.watchdogEnabled) G.successTint else G.warningTint,
                    )
                }
                SettingsToggleRow(
                    title = "启用本机构建与更新",
                    subtitle = "使用本机 JDK 和 Android SDK 编译、安装 APK",
                    checked = saved.enabled,
                    onCheckedChange = { enabled -> persistAndSync(saved.copy(enabled = enabled)) },
                    icon = GaliaisIcons.Cpu,
                )
            }
        }

        if (!saved.enabled) {
            val requested = LocalSettingsTarget.current
            val hint = if (requested != null && requested.tab == 0 && requested != SettingsTarget.BUILD) {
                Modifier.settingsAnchor(requested)
            } else Modifier
            Text(
                "启用后可设置工具链路径、构建权限、目标架构和启动检查。",
                modifier = hint,
                style = SolTheme.typography.bodySmall, color = G.inkMuted,
            )
        } else {
            // 2. Agent 构建与安装权限
            SectionLabel("构建与安装权限", Modifier.settingsAnchor(SettingsTarget.BUILD_PERMISSIONS))
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsToggleRow(
                        title = "允许 Agent 触发编译",
                        subtitle = "关闭时仅允许在此页手动编译",
                        checked = saved.allowAgentBuild,
                        onCheckedChange = { persistAndSync(saved.copy(allowAgentBuild = it)) },
                    )
                    Hairline()
                    SettingsToggleRow(
                        title = "允许 Agent 触发安装",
                        subtitle = "编译后按下方策略执行安装",
                        checked = saved.allowAgentApply,
                        onCheckedChange = { persistAndSync(saved.copy(allowAgentApply = it)) },
                    )
                    AnimatedExpandable(expanded = saved.allowAgentApply) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("安装确认策略", style = SolTheme.typography.labelMedium, color = G.ink)
                            SegmentedPillBar(
                                options = listOf(
                                    com.galiais.agent.engine.SELF_BUILD_CONFIRM_DIALOG to "弹窗确认",
                                    com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO to "自动安装",
                                    com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL to "仅手动",
                                ),
                                selected = saved.installConfirmMode,
                                onSelect = { persistAndSync(saved.copy(installConfirmMode = it)) },
                            )
                            Text(
                                when (saved.installConfirmMode) {
                                    com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO ->
                                        "独立会话界面立即更新，主程序等待任务结束。"
                                    com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL ->
                                        "仅保留编译后的 APK，需手动触发安装。"
                                    else ->
                                        "编译完成后弹窗确认，再执行安装重启。"
                                },
                                style = SolTheme.typography.labelSmall,
                                color = G.inkMuted,
                            )
                        }
                    }
                    Hairline()
                    SettingsToggleRow(
                        title = "编译前运行单元测试",
                        subtitle = "测试失败时中止打包",
                        checked = saved.runUnitTests,
                        onCheckedChange = { persistAndSync(saved.copy(runUnitTests = it)) },
                    )
                    Hairline()
                    SettingsToggleRow(
                        modifier = Modifier.settingsAnchor(SettingsTarget.BUILD_HEALTH),
                        title = "启动健康检查与自动回滚",
                        subtitle = "新版本启动超时或崩溃时自动回滚",
                        checked = saved.watchdogEnabled,
                        onCheckedChange = { persistAndSync(saved.copy(watchdogEnabled = it)) },
                    )
                    AnimatedExpandable(expanded = saved.watchdogEnabled) {
                        Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SettingsToggleRow(
                                title = "同时验证运行环境启动",
                                subtitle = "安装后等待本地环境与引擎就绪，失败自动回滚",
                                checked = saved.watchdogVerifyRuntime,
                                onCheckedChange = { persistAndSync(saved.copy(watchdogVerifyRuntime = it)) },
                            )
                        }
                    }
                }
            }

            // 3. 构建与看门狗参数
            SectionLabel("构建与启动检查参数", Modifier.settingsAnchor(SettingsTarget.BUILD_PARAMS))
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("目标 ABI 架构", style = SolTheme.typography.labelMedium, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("arm64-v8a" to "仅 arm64-v8a", "arm64-v8a,x86_64" to "arm64 + x86_64"),
                        selected = saved.targetAbis,
                        onSelect = { persistAndSync(saved.copy(targetAbis = it)) },
                    )
                    Hairline()
                    Text("构建变体", style = SolTheme.typography.labelMedium, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("release" to "Release 发布版", "debug" to "Debug 调试版"),
                        selected = saved.variant,
                        onSelect = { persistAndSync(saved.copy(variant = it)) },
                    )
                    AnimatedExpandable(expanded = saved.variant == "debug") {
                        SettingsToggleRow(
                            title = "快速构建",
                            subtitle = "跳过 R8 与资源裁剪以提速，保留签名与校验，仅限开发",
                            checked = saved.fastDebugBuild,
                            onCheckedChange = { persistAndSync(saved.copy(fastDebugBuild = it)) },
                        )
                    }
                    Hairline()
                    Text("Gradle JVM 堆内存上限", style = SolTheme.typography.labelMedium, color = G.ink)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SELF_BUILD_HEAP_OPTIONS.sorted().forEach { mb ->
                            SelectableChip(
                                text = "${mb} MB",
                                selected = saved.gradleHeapMb == mb,
                                onClick = { persistAndSync(saved.copy(gradleHeapMb = mb)) },
                            )
                        }
                    }
                    Text(
                        "推荐 4096 MB，避免重复启动守护进程与内存交换",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    Hairline()
                    Text("启动检查超时，范围为 10 至 120 秒", style = SolTheme.typography.labelMedium, color = G.ink)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(10, 20, 30, 60).forEach { sec ->
                            SelectableChip(
                                text = "${sec}s",
                                selected = saved.watchdogTimeoutSec == sec,
                                onClick = {
                                    timeoutText = sec.toString()
                                    persistAndSync(saved.copy(watchdogTimeoutSec = sec))
                                },
                            )
                        }
                    }
                    GaliaisTextField(
                        value = timeoutText,
                        onValueChange = { s -> timeoutText = s.filter { it.isDigit() }.take(3) },
                        label = { Text("自定义超时秒数") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GaliaisTextField(
                        value = customGradleArgs,
                        onValueChange = { customGradleArgs = it },
                        label = { Text("附加 Gradle 参数") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 4. 工具链与目录配置
            SectionLabel("工具链与目录路径", Modifier.settingsAnchor(SettingsTarget.BUILD_PATH))
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GaliaisTextField(
                        value = signingPropertiesPath,
                        onValueChange = { signingPropertiesPath = it },
                        label = { Text("签名配置文件路径") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("签名配置应存放于项目外私有目录，安装前核对证书", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    GaliaisTextField(
                        value = repoDir,
                        onValueChange = { repoDir = it },
                        label = { Text("$APP_NAME 源码仓库目录") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GaliaisTextField(
                        value = androidHome,
                        onValueChange = { androidHome = it },
                        label = { Text("Android SDK 目录") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GaliaisTextField(
                        value = javaHome,
                        onValueChange = { javaHome = it },
                        label = { Text("JDK 17 目录，留空自动检测") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GaliaisTextField(
                        value = aapt2Path,
                        onValueChange = { aapt2Path = it },
                        label = { Text("ARM64 aapt2 路径，留空自动检测") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = "保存全部配置",
                            enabled = hasTextChanges,
                            onClick = {
                                val sec = timeoutText.toIntOrNull()
                                if (sec == null) {
                                    app.conversations.notify("请输入启动检查超时秒数")
                                    return@PrimaryPillButton
                                }
                                persistAndSync(
                                    saved.copy(
                                        repoDir = repoDir,
                                        androidHome = androidHome,
                                        javaHome = javaHome,
                                        aapt2Path = aapt2Path,
                                        signingPropertiesPath = signingPropertiesPath,
                                        watchdogTimeoutSec = sec,
                                        customGradleArgs = customGradleArgs,
                                    ),
                                    toast = "已保存构建配置", refreshFields = true,
                                )
                            },
                        )
                        SecondaryPillButton(
                            text = "恢复默认",
                            onClick = { confirmDialog = "reset" },
                        )
                    }
                }
            }
        }
    }, second = {
        if (hasTextChanges) {
            Text("检查使用已保存的配置。请先保存修改再执行构建。", style = SolTheme.typography.bodySmall, color = G.warning)
        }
        // 5a. 启动保护与应急回滚（直连宿主 Root 看门狗，完全不依赖 Linux 运行环境与 Agent Hub）
        val hostSt = hostStatusJson ?: statusJson
        val canUseRootWatchdog = settings.effectiveRuntimeMode != com.galiais.agent.engine.RUNTIME_MODE_PROOT || rootAvailable == true
        val hasBackup = hostSt?.optBoolean("hasBackup", false) == true
        val backupVer = hostSt?.optLong("backupVersionCode", 0L) ?: 0L
        val runtimeBroken = runtime.state == "error" || (runtime.ready && !app.runtime.hubAvailable)
        SectionLabel("启动保护与应急回滚")
        CrispCard(
            background = if (runtimeBroken && hasBackup) G.dangerTint.copy(alpha = 0.45f) else G.surface,
            borderColor = if (runtimeBroken && hasBackup) G.danger.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!canUseRootWatchdog) {
                    Text(
                        "当前为免 Root 模式，无法在应用内静默降级回滚；异常时请通过 ADB 执行 adb install -r -d 恢复旧版。",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                } else {
                    if (runtimeBroken && hasBackup) {
                        Text(
                            "检测到本地运行环境异常，可直接回滚至上一稳定版本，无需先启动环境。",
                            style = SolTheme.typography.bodySmall,
                            color = G.danger,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (!hostStatusError.isNullOrBlank()) {
                        Text(
                            "读取更新服务状态失败 · $hostStatusError",
                            style = SolTheme.typography.labelSmall,
                            color = G.warning,
                        )
                    }
                    if (hostSt != null) {
                        val wdObj = hostSt.optJSONObject("watchdogStatus")
                        val wdDetail = wdObj?.cleanStr("detail").orEmpty()
                        val wdPhase = wdObj?.cleanStr("phase").orEmpty()
                        val wdTs = wdObj?.optLong("ts", 0L) ?: 0L
                        val wdTx = wdObj?.cleanStr("txId").orEmpty()
                        val wdTargetVer = wdObj?.optLong("targetVersionCode", 0L) ?: 0L
                        val wdDmSubmitted = wdObj?.optBoolean("dmSubmitted", false) == true
                        val wdActive = hostSt.optBoolean("watchdogActive", false)
                        val wdActivePid = hostSt.optInt("watchdogActivePid", 0)
                        val backupSizeBytes = hostSt.optLong("backupSizeBytes", 0L)
                        val diskFreeMb = hostSt.optLong("diskFreeMb", 0L)
                        val hbObj = hostSt.optJSONObject("heartbeat")
                        val hbVerName = hbObj?.cleanStr("versionName").orEmpty()
                        val hbVerCode = hbObj?.optLong("versionCode", 0L) ?: 0L
                        val hbPid = hbObj?.optInt("pid", 0) ?: 0
                        val hbRtState = hbObj?.cleanStr("runtimeState").orEmpty()
                        val wdLogTail = hostSt.optString("watchdogLogTail", "").trim()
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    TagPill(
                                        text = if (wdActive) "更新服务运行中 · PID $wdActivePid" else "更新服务就绪",
                                        fg = if (wdActive) G.accent else G.success,
                                        bg = if (wdActive) G.accentContainer else G.successTint,
                                    )
                                    if (wdPhase.isNotBlank()) {
                                        val phaseColor = when {
                                            wdObj?.optBoolean("rolledBack") == true -> G.warning
                                            wdObj?.optBoolean("ok") == true -> G.success
                                            wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.danger
                                            else -> G.inkMuted
                                        }
                                        val phaseBg = when {
                                            wdObj?.optBoolean("rolledBack") == true -> G.warningTint
                                            wdObj?.optBoolean("ok") == true -> G.successTint
                                            wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.dangerTint
                                            else -> G.surface
                                        }
                                        TagPill(text = watchdogPhaseLabel(wdPhase), fg = phaseColor, bg = phaseBg)
                                    }
                                    TagPill(
                                        text = if (hasBackup) {
                                            buildString {
                                                append("回滚点")
                                                if (backupVer > 0L) append(" v$backupVer")
                                                if (backupSizeBytes > 0L) append(" · %.0fMB".format(backupSizeBytes / (1024.0 * 1024.0)))
                                            }
                                        } else "无回滚点",
                                        fg = if (hasBackup) G.success else G.inkMuted,
                                        bg = if (hasBackup) G.successTint else G.surface,
                                    )
                                    if (wdDmSubmitted) {
                                        TagPill(text = "含 .dm 优化", fg = G.accent, bg = G.accentContainer)
                                    }
                                    if (diskFreeMb > 0L) {
                                        val lowSpace = diskFreeMb < 2048L
                                        val spaceLabel = if (diskFreeMb >= 1024L) "可用 %.1f GB".format(diskFreeMb / 1024.0) else "可用 ${diskFreeMb} MB"
                                        TagPill(
                                            text = spaceLabel,
                                            fg = if (lowSpace) G.warning else G.inkMuted,
                                            bg = if (lowSpace) G.warningTint else G.surface,
                                        )
                                    }
                                }
                                if (wdDetail.isNotBlank()) {
                                    val metaParts = buildList {
                                        if (wdTs > 0L) add(UiTimeFormat.formatMonthDayTimeSec(wdTs))
                                        if (wdTargetVer > 0L) add("v$wdTargetVer")
                                        if (wdTx.isNotBlank()) add(wdTx.take(8))
                                    }
                                    if (metaParts.isNotEmpty()) {
                                        Text(metaParts.joinToString(" · "), style = SolTheme.typography.labelSmall, fontFamily = Mono, color = G.inkSubtle)
                                    }
                                    Text(
                                        wdDetail,
                                        style = SolTheme.typography.labelSmall,
                                        color = when {
                                            wdObj?.optBoolean("rolledBack") == true -> G.warning
                                            wdObj?.optBoolean("ok") == true -> G.success
                                            wdPhase.contains("fail", ignoreCase = true) || wdPhase == "error" || wdPhase == "insufficient_space" -> G.danger
                                            else -> G.inkMuted
                                        },
                                    )
                                }
                                if (hbVerCode > 0L || hbPid > 0) {
                                    Text(
                                        buildString {
                                            append("当前心跳")
                                            if (hbVerName.isNotBlank()) append(" · $hbVerName")
                                            if (hbVerCode > 0L) append(" · 版本号 $hbVerCode")
                                            if (hbPid > 0) append(" · PID $hbPid")
                                            if (hbRtState.isNotBlank()) append(" · 环境 $hbRtState")
                                        },
                                        style = SolTheme.typography.labelSmall,
                                        fontFamily = Mono,
                                        color = G.inkSubtle,
                                    )
                                }
                                if (wdLogTail.isNotBlank()) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("更新服务日志", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                        TagPill(
                                            text = if (showWatchdogLog) "收起日志" else "展开日志",
                                            fg = G.accent,
                                            bg = G.accentContainer,
                                            onClick = { showWatchdogLog = !showWatchdogLog },
                                        )
                                    }
                                    AnimatedExpandable(expanded = showWatchdogLog) {
                                        Surface(
                                            Modifier.fillMaxWidth().padding(top = 4.dp),
                                            shape = D.shape(8.dp),
                                            color = G.codeBg,
                                        ) {
                                            Text(
                                                wdLogTail,
                                                style = SolTheme.typography.labelSmall,
                                                fontFamily = Mono,
                                                color = G.codeInk,
                                                modifier = Modifier.padding(8.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (hostStatusLoading) {
                        Text("正在读取宿主更新服务与回滚点状态…", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (hasBackup) {
                            SecondaryPillButton(
                                text = "回滚上一稳定版",
                                enabled = busyLabel == null && !hostStatusLoading,
                                danger = true,
                                onClick = { confirmDialog = "rollback" },
                                modifier = Modifier.weight(1.1f),
                            )
                        }
                        SecondaryPillButton(
                            text = "清理更新缓存",
                            enabled = busyLabel == null && !hostStatusLoading,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在清理更新记录和无关联的备份…"
                                    try {
                                        val res = app.mobileUse.cleanupSelfBuildWatchdog()
                                        val freeMb = res.optLong("diskFreeMb", 0L)
                                        app.conversations.notify(
                                            if (freeMb > 0L) "已清理更新缓存 · 剩余 %.1f GB".format(freeMb / 1024.0)
                                            else "更新缓存已清理",
                                        )
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("清理更新缓存失败 · ${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "刷新状态",
                            enabled = busyLabel == null && !hostStatusLoading,
                            onClick = {
                                scope.launch {
                                    val res = app.mobileUse.refreshSelfBuildHostStatus(silent = false)
                                    if (res == null) app.conversations.notify("刷新更新服务状态失败")
                                }
                            },
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }
            }
        }
        // 5b. 本机工具链体检与编译执行
        SectionLabel("工具链检查与手动操作", Modifier.settingsAnchor(SettingsTarget.BUILD_ACTIONS))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val st = statusJson
                if (!runtime.ready || !app.runtime.hubAvailable) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            when {
                                runtime.busy -> "运行环境准备中…"
                                !runtime.ready -> "运行环境未启动，启动后可检测工具链并编译。"
                                else -> "服务暂未连接，请重启运行环境。"
                            },
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (!runtime.ready && !runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        } else if (runtime.ready && !app.runtime.hubAvailable) {
                            TagPill("重启恢复", fg = G.danger, bg = G.dangerTint, onClick = { requestChange(RuntimeChange.RESTART) })
                        }
                    }
                } else if (st != null) {
                    val checks = listOf(
                        Triple("CPU 架构", !st.cleanStr("arch").isNullOrBlank(), st.cleanStr("arch") ?: "unknown"),
                        Triple("JDK 17+", st.optBoolean("javaOk"), st.cleanStr("javaHome") ?: "未检测到"),
                        Triple("Android SDK 36", st.optBoolean("platform36Ok"), st.cleanStr("androidHome") ?: "未配置"),
                        Triple("原生 ARM64 aapt2", st.optBoolean("aapt2Ok"), st.cleanStr("aapt2Bin") ?: "未检测到"),
                        Triple("源码仓库", st.optBoolean("repoOk"), st.cleanStr("repoDir") ?: "未检测到"),
                        Triple("签名配置", st.optBoolean("keystoreOk"), if (st.optBoolean("keystoreOk")) "已配置，安装前校验证书" else "请配置原签名密钥"),
                        Triple("内置原生组件", st.optBoolean("nativeOfflineHydratable"), if (st.optBoolean("nativeOfflineHydratable")) "/opt/galiais-native 可用" else "不可用"),
                    )
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            checks.forEach { (label, ok, detail) ->
                                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatusGlyph(
                                        visual = if (ok) StatusVisual.SUCCESS else StatusVisual.WARNING,
                                        color = if (ok) G.success else G.warning,
                                        size = 14.5.dp,
                                        modifier = Modifier.padding(top = 1.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(label, style = SolTheme.typography.labelSmall, color = G.ink, fontWeight = FontWeight.Medium)
                                        Text(detail, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                    }
                                }
                            }
                        }
                    }
                }
                if (busyLabel != null) {
                    Text(busyLabel!!, style = SolTheme.typography.bodySmall, color = G.accent)
                }
                val canOperate = saved.enabled && runtime.ready && app.runtime.hubAvailable && busyLabel == null
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsToggleRow(
                        title = "仅构建独立会话界面",
                        subtitle = "单独安装 PurrCat 会话，更新时主程序和任务继续运行",
                        checked = panelOnly,
                        enabled = busyLabel == null,
                        onCheckedChange = { panelOnly = it },
                    )
                    if (panelOnly) {
                        SecondaryPillButton(
                            text = "打开 PurrCat 会话",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val wire = com.galiais.bridge.PanelProtocol
                                val peer = wire.panelPackage(app.packageName)
                                val pm = app.packageManager
                                val opened = wire.trusted(pm, app.packageName, peer) && runCatching {
                                    app.startActivity(checkNotNull(pm.getLaunchIntentForPackage(peer)))
                                }.isSuccess
                                if (!opened) app.conversations.notify("请先安装同签名的独立会话界面")
                            },
                        )
                    }
                    PrimaryPillButton(
                        text = if (panelOnly) "编译并安装会话界面" else "编译并安装主程序",
                        solid = true,
                        enabled = canOperate && !hasTextChanges,
                        onClick = {
                            scope.launch {
                                busyLabel = "正在编译，校验通过后将提交安装请求…"
                                try {
                                    syncForBuild()
                                    val res = app.hostOps.selfBuildRequest(
                                        "buildAndApply",
                                        jsonOf("repoDir" to saved.repoDir, "variant" to saved.variant, "abis" to saved.targetAbis,
                                                "target" to if (panelOnly) "panel" else "app"),
                                        timeoutMs = 920_000,
                                    )
                                    lastPanel = panelOnly
                                    lastDigest = res.optString("sha256")
                                    lastApkPath = res.optString("apkPath").takeIf { it.isNotBlank() }
                                    lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                    val sec = (res.optLong("durationMs") / 1000L).coerceAtLeast(1)
                                    app.conversations.notify(res.optString("message").ifBlank { "编译完成，耗时 ${sec} 秒。正在安装" })
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("编译或安装失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryPillButton(
                            text = "仅编译 APK",
                            enabled = canOperate && !hasTextChanges,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在手机端本地执行 Gradle 编译…"
                                    try {
                                        syncForBuild()
                                        val res = app.hostOps.selfBuildRequest(
                                            "build",
                                            jsonOf("repoDir" to saved.repoDir, "variant" to saved.variant, "abis" to saved.targetAbis,
                                                "target" to if (panelOnly) "panel" else "app"),
                                            timeoutMs = 920_000,
                                        )
                                        lastPanel = panelOnly
                                        lastDigest = res.optString("sha256")
                                        lastApkPath = res.optString("apkPath").takeIf { it.isNotBlank() }
                                        lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                        val sec = (res.optLong("durationMs") / 1000L).coerceAtLeast(1)
                                        app.conversations.notify("编译完成 · ${sec} 秒 · ${lastApkPath ?: "已输出"}")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("本地编译失败：${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "初始化工具链",
                            enabled = canOperate && !hasTextChanges,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在初始化工具链和离线资源"
                                    statusRequest++
                                    try {
                                        syncForBuild()
                                        val res = app.hostOps.selfBuildRequest("bootstrap", toolchainParams(), timeoutMs = 480_000)
                                        statusJson = res
                                        lastOutputTail = res.optString("outputTail").takeIf { it.isNotBlank() }
                                        app.conversations.notify("工具链初始化完成")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("初始化失败：${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "重新检查",
                            enabled = runtime.ready && app.runtime.hubAvailable && busyLabel == null,
                            onClick = { refreshStatus(silent = false) },
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                    if (!lastApkPath.isNullOrBlank()) {
                        SecondaryPillButton(
                            text = "安装刚编译 APK",
                            enabled = canOperate,
                            onClick = { confirmDialog = "apply" },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (!saved.enabled) {
                    Text("请先在构建配置页启用本机构建。", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                }
                if (!lastOutputTail.isNullOrBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            lastOutputTail!!.takeLast(900),
                            style = SolTheme.typography.labelSmall,
                            fontFamily = Mono,
                            color = G.inkMuted,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    })

    if (confirmDialog == "apply" && !lastApkPath.isNullOrBlank()) {
        val isProot = settings.effectiveRuntimeMode == com.galiais.agent.engine.RUNTIME_MODE_PROOT
        GaliaisConfirmDialog(
            title = "安装自编译 APK？",
            message = if (lastPanel) {
                "将安装独立会话界面，主程序继续运行。"
            } else if (isProot) {
                "将通过系统安装器安装 $lastApkPath"
            } else {
                "将安装 $lastApkPath 并重启应用。" +
                    if (saved.watchdogEnabled) "已启用自动回滚，启动超时为 ${saved.watchdogTimeoutSec} 秒。"
                    else "当前未启用自动回滚，异常时需手动回滚。"
            },
            confirmText = if (isProot) "打开系统安装器" else if (lastPanel) "确认安装" else "确认安装并重启",
            onConfirm = {
                val apk = lastApkPath!!
                confirmDialog = null
                scope.launch {
                    busyLabel = if (isProot) "正在打开 Android 系统安装器…" else "正在提交 APK 安装请求…"
                    try {
                        val res = app.hostOps.selfBuildRequest("apply", jsonOf("apkPath" to apk, "confirmInstall" to true,
                            "target" to if (lastPanel) "panel" else "app", "expectedSha256" to lastDigest), timeoutMs = 30_000)
                        val mode = res.optString("mode")
                        app.conversations.notify(
                            if (res.optString("message").isNotBlank()) res.optString("message")
                            else if (mode == "android_system_installer") "请在系统安装器中确认安装"
                            else "已提交安装请求，应用即将重启…",
                        )
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("触发安装失败：${e.message}")
                    } finally {
                        busyLabel = null
                    }
                }
            },
            onDismiss = { confirmDialog = null },
        )
    }

    if (confirmDialog == "rollback") {
        val bakVer = (hostStatusJson ?: statusJson)?.optLong("backupVersionCode", 0L) ?: 0L
        EmergencySelfBuildRollbackDialog(
            app = app,
            backupVersionCode = bakVer,
            onBusyChange = { busyLabel = it },
            onDismiss = { confirmDialog = null },
        )
    }

    if (confirmDialog == "reset") {
        GaliaisConfirmDialog(
            title = "恢复默认构建设置？",
            message = "将清空自定义路径与 Gradle 参数，并关闭本机构建。",
            confirmText = "恢复默认",
            danger = true,
            onConfirm = {
                confirmDialog = null
                persistAndSync(SelfBuildConfig(), toast = "已恢复默认设置并关闭本机构建", refreshFields = true)
            },
            onDismiss = { confirmDialog = null },
        )
    }
}

/** 宿主直连应急回滚确认弹窗：直接通过 Root 看门狗恢复上一稳定版 APK，不依赖 Linux 运行环境或 Agent Hub。 */
@Composable
internal fun EmergencySelfBuildRollbackDialog(
    app: GaliaisApplication,
    backupVersionCode: Long,
    onBusyChange: (String?) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val verText = if (backupVersionCode > 0L) " v$backupVersionCode" else ""
    GaliaisConfirmDialog(
        title = "确认回滚到上一稳定版本？",
        message = "将直接通过本机更新服务恢复备份版本$verText 并重启 $APP_NAME，无需启动运行环境。",
        confirmText = "确认回滚",
        danger = true,
        onConfirm = {
            onDismiss()
            app.appScope.launch {
                onBusyChange("正在触发回滚安装…")
                try {
                    app.mobileUse.rollbackSelfBuildApk(requireConfirmation = false, emergencyFromHostUi = true)
                    app.conversations.notify("已触发回滚，应用即将自动重启…")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    app.conversations.notify("回滚失败：${e.message}")
                } finally {
                    onBusyChange(null)
                }
            }
        },
        onDismiss = onDismiss,
    )
}
