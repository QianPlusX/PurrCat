package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.LINUX_TIMEZONE_MODE_CUSTOM
import com.galiais.agent.engine.LINUX_TIMEZONE_MODE_HOST
import com.galiais.agent.engine.LinuxBindMount
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxEnvRuntimeState
import com.galiais.agent.engine.LinuxManagedService
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.availableLinuxTimezones
import com.galiais.agent.engine.canonicalizeLinuxTimezoneId
import com.galiais.agent.engine.formatTimezoneClockPreview
import com.galiais.agent.engine.formatTimezoneOffsetLabel
import com.galiais.agent.engine.isKnownLinuxTimezoneId
import com.galiais.agent.engine.linuxLoginHint
import com.galiais.agent.engine.linuxLoginName
import com.galiais.agent.engine.resolveEffectiveLinuxTimezone
import com.galiais.agent.engine.resolveHostTimezoneId
import com.galiais.agent.ui.ds.SolSearchField
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LinuxNumericDraft(
    val idleSleepMinutes: String,
    val intervalHours: String,
    val maxKeep: String,
    val sshdPort: String,
    val uid: String,
    val shmSizeMb: String,
    val oomScoreAdj: String,
    val cpuQuotaPercent: String,
    val memoryMaxMb: String,
    val ulimitNoFile: String,
    val ulimitNproc: String,
) {
    companion object {
        fun from(cfg: LinuxEnvConfig) = LinuxNumericDraft(
            idleSleepMinutes = cfg.idleSleepMinutes.toString(),
            intervalHours = cfg.backup.intervalHours.toString(),
            maxKeep = cfg.backup.maxKeep.toString(),
            sshdPort = cfg.network.sshdPort.toString(),
            uid = cfg.tuning.uid.toString(),
            shmSizeMb = cfg.tuning.shmSizeMb.toString(),
            oomScoreAdj = cfg.tuning.oomScoreAdj.toString(),
            cpuQuotaPercent = cfg.tuning.cpuQuotaPercent.toString(),
            memoryMaxMb = cfg.tuning.memoryMaxMb.toString(),
            ulimitNoFile = cfg.tuning.ulimitNoFile.toString(),
            ulimitNproc = cfg.tuning.ulimitNproc.toString(),
        )
    }
}

private fun filterUnsignedDigits(raw: String): String = raw.filter { it.isDigit() }
private fun filterSignedDigits(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val neg = trimmed.startsWith('-')
    val digits = trimmed.filter { it.isDigit() }
    return if (neg) "-$digits" else digits
}

@Composable
fun LinuxEnvDetailScreen(
    app: GaliaisApplication,
    envId: String,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenEnvTerminal: (String) -> Unit,
) {
    val settings by app.settings.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val persisted = settings.linuxEnv(envId)
    if (persisted == null) {
        androidx.compose.runtime.LaunchedEffect(envId) { onBack() }
        return
    }
    ObserveLinuxEnvironments(app, envId)
    val runtimeState by remember(app, envId) {
        app.linuxEnvs.states.map { it[envId] ?: LinuxEnvRuntimeState(envId) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = app.linuxEnvs.states.value[envId] ?: LinuxEnvRuntimeState(envId))

    var draft by remember(envId) { mutableStateOf(persisted) }
    var numDraft by remember(envId) { mutableStateOf(LinuxNumericDraft.from(persisted)) }
    var lastSyncedPersisted by remember(envId) { mutableStateOf(persisted) }
    var tab by remember(envId) { mutableIntStateOf(0) }
    var pkgInput by remember(envId) { mutableStateOf("") }
    var pkgOutput by remember(envId) { mutableStateOf("") }
    var svcLogText by remember(envId) { mutableStateOf("") }
    var newMountHost by remember(envId) { mutableStateOf("") }
    var newMountGuest by remember(envId) { mutableStateOf("") }
    var newMountRo by remember(envId) { mutableStateOf(false) }
    var newSvcName by remember(envId) { mutableStateOf("") }
    var newSvcCmd by remember(envId) { mutableStateOf("") }
    var confirmDelete by remember(envId) { mutableStateOf(false) }
    var showTimezonePicker by remember(envId) { mutableStateOf(false) }
    var clockNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000L)
            clockNowMs = System.currentTimeMillis()
        }
    }
    var customDevText by remember(envId) { mutableStateOf(persisted.devices.customDevNodes.joinToString("\n")) }
    var hostsText by remember(envId) { mutableStateOf(persisted.network.hostsEntries.joinToString("\n")) }
    var dnsText by remember(envId) { mutableStateOf(persisted.network.dnsServers.joinToString(", ")) }
    var envVarsText by remember(envId) { mutableStateOf(persisted.distroOps.envVars.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    var prootArgsText by remember(envId) { mutableStateOf(persisted.tuning.prootExtraArgs.joinToString("\n")) }

    LaunchedEffect(persisted) {
        val isClean = draft == lastSyncedPersisted &&
            numDraft == LinuxNumericDraft.from(lastSyncedPersisted) &&
            customDevText == lastSyncedPersisted.devices.customDevNodes.joinToString("\n") &&
            hostsText == lastSyncedPersisted.network.hostsEntries.joinToString("\n") &&
            dnsText == lastSyncedPersisted.network.dnsServers.joinToString(", ") &&
            envVarsText == lastSyncedPersisted.distroOps.envVars.entries.joinToString("\n") { "${it.key}=${it.value}" } &&
            prootArgsText == lastSyncedPersisted.tuning.prootExtraArgs.joinToString("\n")
        if (isClean) {
            draft = persisted
            numDraft = LinuxNumericDraft.from(persisted)
            customDevText = persisted.devices.customDevNodes.joinToString("\n")
            hostsText = persisted.network.hostsEntries.joinToString("\n")
            dnsText = persisted.network.dnsServers.joinToString(", ")
            envVarsText = persisted.distroOps.envVars.entries.joinToString("\n") { "${it.key}=${it.value}" }
            prootArgsText = persisted.tuning.prootExtraArgs.joinToString("\n")
        } else if (draft.isDefault != persisted.isDefault) {
            draft = draft.copy(isDefault = persisted.isDefault)
        }
        lastSyncedPersisted = persisted
    }

    fun applyDraft(): Boolean {
        if (!linuxLoginName.matches(draft.tuning.defaultUser)) {
            app.conversations.notify(linuxLoginHint)
            return false
        }
        fun parseIntField(raw: String, fallback: Int, label: String): Int? {
            val t = raw.trim()
            if (t.isEmpty()) return fallback
            return t.toIntOrNull() ?: run {
                app.conversations.notify("请检查「$label」数值格式")
                null
            }
        }
        val idleSleepMinutes = parseIntField(numDraft.idleSleepMinutes, 0, "闲置时长") ?: return false
        val intervalHours = parseIntField(numDraft.intervalHours, 24, "备份间隔") ?: return false
        val maxKeep = parseIntField(numDraft.maxKeep, 3, "保留份数") ?: return false
        val sshdPort = parseIntField(numDraft.sshdPort, 2222, "SSH 监听端口") ?: return false
        val uid = parseIntField(numDraft.uid, 1000, "UID") ?: return false
        val shmSizeMb = parseIntField(numDraft.shmSizeMb, 64, "共享内存") ?: return false
        val oomScoreAdj = parseIntField(numDraft.oomScoreAdj, -500, "OOM 权重") ?: return false
        val cpuQuotaPercent = parseIntField(numDraft.cpuQuotaPercent, 0, "CPU 限额") ?: return false
        val memoryMaxMb = parseIntField(numDraft.memoryMaxMb, 0, "内存上限") ?: return false
        val ulimitNoFile = parseIntField(numDraft.ulimitNoFile, 65536, "文件描述符上限") ?: return false
        val ulimitNproc = parseIntField(numDraft.ulimitNproc, 4096, "进程数上限") ?: return false

        val envMap = linkedMapOf<String, String>()
        envVarsText.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (line.isBlank()) return@forEach
            val key = line.substringBefore('=').trim()
            if (i <= 0 || !Regex("[A-Za-z_][A-Za-z0-9_]*").matches(key) || key.startsWith("GALIAIS_") || key in envMap) {
                app.conversations.notify("请检查环境变量名和重复项")
                return false
            }
            envMap[key] = line.substring(i + 1)
        }
        val merged = draft.copy(
            idleSleepMinutes = idleSleepMinutes,
            backup = draft.backup.copy(intervalHours = intervalHours, maxKeep = maxKeep),
            network = draft.network.copy(
                sshdPort = sshdPort,
                dnsServers = dnsText.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() },
                hostsEntries = hostsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            ),
            devices = draft.devices.copy(
                customDevNodes = customDevText.lineSequence().map { it.trim() }.filter { it.startsWith("/dev/") }.toList(),
            ),
            tuning = draft.tuning.copy(
                uid = uid,
                shmSizeMb = shmSizeMb,
                oomScoreAdj = oomScoreAdj,
                cpuQuotaPercent = cpuQuotaPercent,
                memoryMaxMb = memoryMaxMb,
                ulimitNoFile = ulimitNoFile,
                ulimitNproc = ulimitNproc,
                prootExtraArgs = prootArgsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            ),
            distroOps = draft.distroOps.copy(envVars = envMap),
        )
        val saved = runCatching { app.linuxEnvs.saveEnvConfig(merged) }.getOrElse {
            app.conversations.notify(it.message ?: "保存失败")
            return false
        }
        draft = saved
        numDraft = LinuxNumericDraft.from(saved)
        lastSyncedPersisted = saved
        return true
    }

    fun saveAll() {
        val tzChanged = draft.tuning.timezoneMode != persisted.tuning.timezoneMode ||
            canonicalizeLinuxTimezoneId(draft.tuning.timezone) != canonicalizeLinuxTimezoneId(persisted.tuning.timezone)
        if (!applyDraft()) return
        if (tzChanged) {
            scope.launch {
                runCatching { app.linuxEnvs.applyTimezoneConfig(draft.id) }
                    .onSuccess { tz -> app.conversations.notify("已保存并对齐时区 $tz（${formatTimezoneOffsetLabel(tz)}）") }
                    .onFailure { app.conversations.notify("配置已保存，但时区应用失败：${it.message}") }
            }
        } else {
            app.conversations.notify("已保存 ${draft.name}")
        }
    }

    fun applyTimezone() {
        if (draft.tuning.timezoneMode == LINUX_TIMEZONE_MODE_CUSTOM && !isKnownLinuxTimezoneId(draft.tuning.timezone)) {
            app.conversations.notify("请输入有效的 IANA 时区标识（如 Asia/Shanghai 或 UTC）")
            return
        }
        if (!applyDraft()) return
        scope.launch {
            runCatching { app.linuxEnvs.applyTimezoneConfig(draft.id) }
                .onSuccess { tz ->
                    clockNowMs = System.currentTimeMillis()
                    app.conversations.notify("已对齐时区 $tz（${formatTimezoneOffsetLabel(tz)}），新终端与进程立即生效")
                }
                .onFailure { app.conversations.notify("时区应用失败：${it.message}") }
        }
    }

    val tabOptions = remember {
        listOf(0 to "概览与快照", 1 to "挂载与存储", 2 to "网络与 SSH", 3 to "身份与内核", 4 to "运维与服务")
    }

    SubPageScaffold(
        title = draft.name,
        onBack = onBack,
        snackbar = snackbar,
        loading = runtimeState.measuring,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { app.linuxEnvs.refreshState(envId) }) {
                SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新状态", tint = G.ink, modifier = Modifier.size(19.dp))
            }
            IconButton(enabled = runtimeState.installed || runtimeState.phase == "running", onClick = { onOpenEnvTerminal(draft.id) }) {
                SolIcon(GaliaisIcons.Terminal, contentDescription = "打开终端", tint = G.ink, modifier = Modifier.size(19.dp))
            }
            IconButton(onClick = ::saveAll) {
                SolIcon(GaliaisIcons.Check, contentDescription = "保存设置", tint = G.accent, modifier = Modifier.size(20.dp))
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            GaliaisScrollableTabBar(
                options = tabOptions,
                selected = tab,
                onSelect = { tab = it },
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp),
            )
            Hairline()
            KeepAliveTabHost(activeTab = tab, modifier = Modifier.fillMaxSize()) { active ->
                val scrollState = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .solVerticalScrollFade(scrollState)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                ) {
                    when (active) {
                        0 -> LinuxEnvOverviewTab(
                            app = app,
                            draft = draft,
                            numDraft = numDraft,
                            onNumDraftChange = { numDraft = it },
                            state = runtimeState,
                            clockNowMs = clockNowMs,
                            onDraftChange = { draft = it },
                            onSave = ::saveAll,
                            onApplyTimezone = ::applyTimezone,
                            onOpenTimezonePicker = { showTimezonePicker = true },
                            onCopyRecipe = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("env_recipe", app.linuxEnvs.exportRecipeJson(draft.id)).toClipEntry())
                                    app.conversations.notify("已复制不含敏感凭据的环境配方")
                                }
                            },
                            onRequestDelete = { confirmDelete = true },
                        )
                        1 -> LinuxEnvMountsTab(
                            app = app,
                            draft = draft,
                            state = runtimeState,
                            newHost = newMountHost,
                            onNewHost = { newMountHost = it },
                            newGuest = newMountGuest,
                            onNewGuest = { newMountGuest = it },
                            newRo = newMountRo,
                            onNewRo = { newMountRo = it },
                            onDraftChange = { draft = it },
                        )
                        2 -> LinuxEnvNetworkTab(
                            draft = draft,
                            numDraft = numDraft,
                            onNumDraftChange = { numDraft = it },
                            dnsText = dnsText,
                            onDnsText = { dnsText = it },
                            hostsText = hostsText,
                            onHostsText = { hostsText = it },
                            onDraftChange = { draft = it },
                            onApply = {
                                if (applyDraft()) scope.launch {
                                    runCatching { app.linuxEnvs.applyNetworkConfig(draft.id) }
                                        .onSuccess { app.conversations.notify("已写入网络配置") }
                                        .onFailure { app.conversations.notify("应用失败：${it.message}") }
                                }
                            },
                        )
                        3 -> LinuxEnvKernelTab(
                            draft = draft,
                            numDraft = numDraft,
                            onNumDraftChange = { numDraft = it },
                            customDevText = customDevText,
                            onCustomDevText = { customDevText = it },
                            prootArgsText = prootArgsText,
                            onProotArgsText = { prootArgsText = it },
                            onDraftChange = { draft = it },
                            onSave = ::saveAll,
                        )
                        4 -> LinuxEnvDistroOpsTab(
                            app = app,
                            draft = draft,
                            envVarsText = envVarsText,
                            onEnvVarsText = { envVarsText = it },
                            pkgInput = pkgInput,
                            onPkgInput = { pkgInput = it },
                            pkgOutput = pkgOutput,
                            onPkgOutput = { pkgOutput = it },
                            newSvcName = newSvcName,
                            onNewSvcName = { newSvcName = it },
                            newSvcCmd = newSvcCmd,
                            onNewSvcCmd = { newSvcCmd = it },
                            svcLogText = svcLogText,
                            onSvcLogText = { svcLogText = it },
                            onDraftChange = { draft = it },
                            onUpdateDraftAndSave = { transform ->
                                draft = transform(draft)
                                saveAll()
                            },
                            onSave = ::saveAll,
                        )
                    }
                    Spacer(Modifier.height(28.dp))
                }
            }
        }
    }

    if (showTimezonePicker) {
        LinuxTimezonePickerSheet(
            selectedTimezone = canonicalizeLinuxTimezoneId(draft.tuning.timezone).ifBlank { resolveHostTimezoneId() },
            clockNowMs = clockNowMs,
            onSelect = { tzId ->
                draft = draft.copy(
                    tuning = draft.tuning.copy(
                        timezoneMode = LINUX_TIMEZONE_MODE_CUSTOM,
                        timezone = tzId,
                    ),
                )
                showTimezonePicker = false
            },
            onDismiss = { showTimezonePicker = false },
        )
    }

    if (confirmDelete) {
        GaliaisConfirmDialog(
            title = "删除「${draft.name}」",
            message = "将停止环境并永久删除环境文件和本地快照。关联分身改用主环境，外部文件保留。",
            confirmText = "确认删除",
            danger = true,
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    runCatching { app.linuxEnvs.deleteEnv(draft.id) }
                        .onFailure { app.conversations.notify("删除失败：${it.message}") }
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun LinuxEnvOverviewTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    numDraft: LinuxNumericDraft,
    onNumDraftChange: (LinuxNumericDraft) -> Unit,
    state: LinuxEnvRuntimeState,
    clockNowMs: Long,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
    onApplyTimezone: () -> Unit,
    onOpenTimezonePicker: () -> Unit,
    onCopyRecipe: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var snapshots by remember(draft.id) { mutableStateOf(emptyList<Pair<java.io.File, Long>>()) }
    var snapshotError by remember(draft.id) { mutableStateOf(false) }
    var pendingRestore by remember(draft.id) { mutableStateOf<java.io.File?>(null) }
    val activeTask by app.linuxEnvs.activeTask.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(draft.id, state.snapshotRevision) {
        try {
            snapshots = withContext(Dispatchers.IO) {
                app.linuxEnvs.listSnapshots(draft.id).take(5).map { it to it.length() }
            }
            snapshotError = false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) { snapshotError = true }
    }
    pendingRestore?.let { file ->
        GaliaisConfirmDialog(
            title = "恢复快照",
            message = "将停止 ${draft.name} 并替换当前文件。未备份的改动会丢失。",
            confirmText = "恢复", danger = true, onDismiss = { pendingRestore = null },
            onConfirm = {
                pendingRestore = null
                scope.launch {
                    runCatching { app.linuxEnvs.restoreSnapshot(draft.id, file) }
                        .onFailure { app.conversations.notify(it.message ?: "快照恢复失败") }
                }
            },
        )
    }
    val backendLabel = if (draft.backend == RUNTIME_MODE_PROOT) "PRoot" else "Root"
    val size = state.storageLabel()

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(draft.distroLabel, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                    Text(listOf(backendLabel, draft.arch, size).filter { it.isNotBlank() }.joinToString(" · "),
                        style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                LinuxStatusBadge(state)
            }
            if (state.lastError.isNotBlank()) Text(state.lastError, style = SolTheme.typography.bodySmall, color = G.danger)
            GaliaisTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = { Text("环境名称") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinuxPowerButton(app, draft, state)
                CompactActionButton(
                    text = "克隆",
                    enabled = state.installed,
                    icon = GaliaisIcons.Copy,
                    onClick = {
                        scope.launch {
                            runCatching { app.linuxEnvs.cloneEnv(draft.id, "${draft.name} 副本") }
                                .onFailure { app.conversations.notify("克隆失败：${it.message}") }
                        }
                    },
                )
                if (!draft.isDefault) {
                    CompactActionButton(
                        text = "设为默认",
                        tonal = true,
                        onClick = {
                            app.settings.setDefaultLinuxEnv(draft.id)
                            app.conversations.notify("已将 ${draft.name} 设为默认环境")
                        },
                    )
                }
            }
        }
    }

    SectionLabel("时间与时区")
    val hostTz = remember(clockNowMs) { resolveHostTimezoneId() }
    val effectiveTz = remember(draft.tuning.timezoneMode, draft.tuning.timezone, hostTz) {
        resolveEffectiveLinuxTimezone(draft.tuning, hostTz)
    }
    val effectiveOffset = remember(effectiveTz, clockNowMs) { formatTimezoneOffsetLabel(effectiveTz, clockNowMs) }
    val effectiveClock = remember(effectiveTz, clockNowMs) { formatTimezoneClockPreview(effectiveTz, clockNowMs) }
    val customTzInvalid = draft.tuning.timezoneMode == LINUX_TIMEZONE_MODE_CUSTOM &&
        draft.tuning.timezone.isNotBlank() && !isKnownLinuxTimezoneId(draft.tuning.timezone)
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = effectiveTz,
                        style = SolTheme.typography.titleSmall.copy(fontFamily = Mono),
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (draft.tuning.timezoneMode == LINUX_TIMEZONE_MODE_HOST) {
                            "默认对齐 Android 本机时间 · $effectiveOffset"
                        } else {
                            "自定义时区 · $effectiveOffset（本机 $hostTz）"
                        },
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                CrispCard(background = G.surfaceSubtle, padding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(
                        text = effectiveClock,
                        style = SolTheme.typography.labelMedium.copy(fontFamily = Mono),
                        color = G.ink,
                    )
                }
            }
            SegmentedPillBar(
                options = listOf(LINUX_TIMEZONE_MODE_HOST to "跟随本机时间", LINUX_TIMEZONE_MODE_CUSTOM to "自定义时区"),
                selected = draft.tuning.timezoneMode,
                onSelect = { mode ->
                    val nextTz = if (mode == LINUX_TIMEZONE_MODE_CUSTOM && draft.tuning.timezone.isBlank()) hostTz else draft.tuning.timezone
                    onDraftChange(draft.copy(tuning = draft.tuning.copy(timezoneMode = mode, timezone = nextTz)))
                },
            )
            if (draft.tuning.timezoneMode == LINUX_TIMEZONE_MODE_CUSTOM) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GaliaisTextField(
                        value = draft.tuning.timezone,
                        onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(timezone = it.trim()))) },
                        label = { Text("IANA 时区标识") },
                        placeholder = { Text("如 Asia/Shanghai、UTC") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton(
                        text = "选择",
                        icon = GaliaisIcons.Globe,
                        tonal = true,
                        onClick = onOpenTimezonePicker,
                    )
                }
                if (customTzInvalid) {
                    Text(
                        text = "未识别的时区标识，请输入标准 IANA 时区或点击「选择」",
                        style = SolTheme.typography.labelSmall,
                        color = G.danger,
                    )
                }
            }
            PrimaryPillButton("保存并应用时区", onClick = onApplyTimezone, modifier = Modifier.fillMaxWidth())
        }
    }

    SectionLabel("资源与存储")
    val resources by produceState<HostResources?>(null, draft.id, state.phase) {
        value = withContext(Dispatchers.IO) { readHostResources() }
    }
    val diskBytes = state.diskBytes
    val workspaceBytes = state.workspaceBytes
    val cacheBytes = state.cacheBytes
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                resources?.memoryRatio?.let { ratio ->
                    NativeGaugeChart(value = ratio, label = "设备内存", valueText = "${(ratio * 100).toInt()}%",
                        color = if (ratio >= 0.85f) G.danger else G.accent)
                }
                if (state.measuredAt != null) {
                    val cacheRatio = state.cacheRatio()
                    NativeGaugeChart(
                        value = cacheRatio,
                        label = "缓存占比", valueText = "${(cacheRatio * 100).roundToInt()}%", color = G.warning,
                    )
                }
            }
            val loadAvg = resources?.load.orEmpty()
            if (loadAvg.size == 3) {
                Text("设备负载 · 1、5、15 分钟", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                Text(loadAvg.joinToString(" · ") { String.format(java.util.Locale.ROOT, "%.2f", it) },
                    style = SolTextRole.CodeCaption.style(), color = G.ink)
                NativeSparkline(values = loadAvg.reversed(), color = G.success, height = 26.dp)
            }
            if (resources != null && resources?.memoryRatio == null && loadAvg.isEmpty()) {
                Text("设备资源信息不可用", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            if (state.measuredAt != null) {
                val storageSlices = remember(diskBytes, workspaceBytes, cacheBytes) {
                    listOf(
                        NativePieSlice("rootfs", "系统与其他", (diskBytes - workspaceBytes - cacheBytes).coerceAtLeast(0L).toDouble()),
                        NativePieSlice("workspace", "工作区", workspaceBytes.toDouble()),
                        NativePieSlice("cache", "缓存", cacheBytes.toDouble()),
                    ).filter { it.value > 0.0 }
                }
                if (storageSlices.size >= 2) {
                    Hairline()
                    val total = formatEnvSize(diskBytes)
                    NativeDonutChart(
                        slices = storageSlices, totalText = total.substringBefore(' '),
                        centerLabel = total.substringAfter(' '), size = 112.dp,
                    )
                }
                Text(state.storageLabel(details = true), style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            if (state.partial) Text("部分目录无法读取，统计仅含可访问的文件", style = SolTheme.typography.bodySmall, color = G.warning)
        }
    }

    SectionLabel("休眠与自动备份")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!draft.isPrimaryDefault) {
                GaliaisTextField(
                    value = numDraft.idleSleepMinutes,
                    onValueChange = { onNumDraftChange(numDraft.copy(idleSleepMinutes = filterUnsignedDigits(it))) },
                    label = { Text("闲置时长 · 分钟") },
                    placeholder = { Text("填 0 关闭自动休眠") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Hairline()
            }
            SettingsToggleRow(
                title = "自动创建快照",
                subtitle = "仅在应用运行时检查。超过保留份数后删除最旧快照。",
                checked = draft.backup.enabled,
                onCheckedChange = { onDraftChange(draft.copy(backup = draft.backup.copy(enabled = it))) },
            )
            if (draft.backup.enabled) {
                SettingsToggleRow(
                    title = "仅充电时备份", subtitle = "未充电时顺延", checked = draft.backup.chargingOnly,
                    onCheckedChange = { onDraftChange(draft.copy(backup = draft.backup.copy(chargingOnly = it))) },
                )
                SettingsToggleRow(
                    title = "仅连接 Wi-Fi 时备份", subtitle = "未连接时顺延", checked = draft.backup.wifiOnly,
                    onCheckedChange = { onDraftChange(draft.copy(backup = draft.backup.copy(wifiOnly = it))) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = numDraft.intervalHours, onValueChange = { onNumDraftChange(numDraft.copy(intervalHours = filterUnsignedDigits(it))) }, label = { Text("间隔 · 小时") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = numDraft.maxKeep, onValueChange = { onNumDraftChange(numDraft.copy(maxKeep = filterUnsignedDigits(it))) }, label = { Text("保留份数") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = "创建快照",
                    enabled = state.installed && activeTask == null,
                    icon = GaliaisIcons.Download,
                    onClick = { scope.launch { runCatching { app.linuxEnvs.exportSnapshot(draft.id) }.onFailure { app.conversations.notify("导出失败：${it.message}") } } },
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton(text = "复制配方", icon = GaliaisIcons.Share, onClick = onCopyRecipe)
            }
            if (snapshotError) Text("无法读取快照列表", style = SolTheme.typography.bodySmall, color = G.warning)
            if (snapshots.isNotEmpty()) {
                Hairline()
                snapshots.forEach { (file, bytes) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(file.name, style = SolTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatEnvSize(bytes), style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        }
                        if (!draft.isPrimaryDefault) {
                            CompactActionButton(text = "恢复", tonal = true, onClick = {
                                pendingRestore = file
                            })
                        }
                    }
                }
            }
            PrimaryPillButton("保存配置", onClick = onSave, modifier = Modifier.fillMaxWidth())
        }
    }

    if (!draft.isPrimaryDefault) {
        SecondaryPillButton(
            text = "删除环境",
            danger = true,
            icon = GaliaisIcons.Trash,
            onClick = onRequestDelete,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private data class HostResources(val memoryRatio: Float?, val load: List<Double>)

private fun readHostResources(): HostResources {
    val memory = runCatching {
        val txt = java.io.File("/proc/meminfo").readText()
        fun kb(key: String) = txt.lineSequence().first { it.startsWith("$key:") }.substringAfter(':').trim().substringBefore(' ').toLong()
        val total = kb("MemTotal")
        val available = kb("MemAvailable")
        check(total > 0 && available in 0..total)
        (total - available).toFloat() / total
    }.getOrNull()
    val load = runCatching {
        java.io.File("/proc/loadavg").readText().trim().split(' ').take(3).map { it.toDouble() }
    }.getOrDefault(emptyList())
    return HostResources(memory, load)
}

internal fun LinuxEnvRuntimeState.cacheRatio() =
    if (diskBytes > 0) (cacheBytes.toFloat() / diskBytes).coerceIn(0f, 1f) else 0f

internal fun formatEnvSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024L -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

@Composable
private fun LinuxEnvMountsTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    state: LinuxEnvRuntimeState,
    newHost: String,
    onNewHost: (String) -> Unit,
    newGuest: String,
    onNewGuest: (String) -> Unit,
    newRo: Boolean,
    onNewRo: (Boolean) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
) {
    val scope = rememberCoroutineScope()
    SectionLabel("存储与清理")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                state.storageLabel(details = true).ifBlank { state.statusLabel() },
                style = SolTheme.typography.bodyMedium,
                color = G.ink,
            )
            Text("不计外部挂载目录。清理仅移除软件包缓存。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            CompactActionButton(
                text = "清理软件包缓存",
                enabled = state.installed,
                icon = GaliaisIcons.Eraser,
                tonal = true,
                onClick = {
                    scope.launch {
                        try { app.linuxEnvs.clearEnvCache(draft.id) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { app.conversations.notify(e.message ?: "缓存清理失败") }
                    }
                },
            )
        }
    }

    SectionLabel("添加挂载")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton(
                    text = "挂载 /sdcard",
                    icon = GaliaisIcons.FolderPlus,
                    onClick = {
                        if (draft.mounts.none { it.kind == "sdcard" }) {
                            onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = "/sdcard", guestPath = "/sdcard", kind = "sdcard", label = "内部存储")))
                        }
                    },
                )
                CompactActionButton(
                    text = "挂载 /shared",
                    icon = GaliaisIcons.Folders,
                    onClick = {
                        if (draft.mounts.none { it.kind == "shared" }) {
                            onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = "shared", guestPath = "/shared", kind = "shared", label = "跨环境共享卷")))
                        }
                    },
                )
            }
            Hairline()
            GaliaisTextField(value = newHost, onValueChange = onNewHost, label = { Text("设备路径") }, placeholder = { Text("如 /sdcard/Download") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = newGuest, onValueChange = onNewGuest, label = { Text("环境内路径") }, placeholder = { Text("如 /mnt/download") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            if (draft.backend == RUNTIME_MODE_PROOT) {
                Text(
                    "PRoot 仅支持读写挂载。需要内核级只读保护时请选择 Root 模式。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            } else SettingsToggleRow(
                title = "只读挂载",
                subtitle = "禁止在环境内修改或删除此目录中的文件",
                checked = newRo,
                onCheckedChange = onNewRo,
            )
            PrimaryPillButton(
                text = "添加挂载规则",
                enabled = newHost.startsWith("/") && newGuest.startsWith("/"),
                onClick = {
                    onDraftChange(draft.copy(mounts = draft.mounts + LinuxBindMount(hostPath = newHost.trim(), guestPath = newGuest.trim(), readOnly = newRo && draft.backend != RUNTIME_MODE_PROOT)))
                    onNewHost(""); onNewGuest("")
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (draft.mounts.isNotEmpty()) {
        SectionLabel("已配置挂载点")
        CrispCard(padding = PaddingValues(0.dp)) {
            draft.mounts.forEachIndexed { idx, m ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${m.hostPath} → ${m.guestPath}", style = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), color = G.ink)
                        Text(
                            "${if (m.readOnly && draft.backend == RUNTIME_MODE_PROOT) "PRoot 不支持只读" else if (m.readOnly) "只读" else "读写"} · ${m.label.ifBlank { "自定义目录" }}",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    GaliaisCheckbox(
                        checked = m.enabled,
                        onCheckedChange = { en -> onDraftChange(draft.copy(mounts = draft.mounts.map { if (it.id == m.id) it.copy(enabled = en) else it })) },
                    )
                    IconButton(onClick = { onDraftChange(draft.copy(mounts = draft.mounts.filterNot { it.id == m.id })) }, modifier = Modifier.size(34.dp)) {
                        SolIcon(GaliaisIcons.Trash, contentDescription = "移除挂载", tint = G.danger, modifier = Modifier.size(17.dp))
                    }
                }
                if (idx < draft.mounts.lastIndex) Hairline()
            }
        }
    }
}

@Composable
private fun LinuxEnvNetworkTab(
    draft: LinuxEnvConfig,
    numDraft: LinuxNumericDraft,
    onNumDraftChange: (LinuxNumericDraft) -> Unit,
    dnsText: String,
    onDnsText: (String) -> Unit,
    hostsText: String,
    onHostsText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onApply: () -> Unit,
) {
    SectionLabel("代理策略")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SegmentedPillBar(
                options = listOf("host" to "继承宿主", "custom" to "独立代理", "direct" to "直连"),
                selected = draft.network.proxyMode,
                onSelect = { onDraftChange(draft.copy(network = draft.network.copy(proxyMode = it))) },
            )
            if (draft.network.proxyMode == "custom") {
                GaliaisTextField(value = draft.network.proxyUrl, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(proxyUrl = it))) }, label = { Text("代理地址") }, placeholder = { Text("http:// 或 socks5h:// 地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = draft.network.noProxy, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(noProxy = it))) }, label = { Text("直连白名单") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    }

    SectionLabel("DNS、Hosts 与主机名")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SegmentedPillBar(
                options = listOf("android" to "跟随系统 DNS", "custom" to "自定义 DNS"),
                selected = draft.network.dnsMode,
                onSelect = { onDraftChange(draft.copy(network = draft.network.copy(dnsMode = it))) },
            )
            if (draft.network.dnsMode == "custom") {
                GaliaisTextField(value = dnsText, onValueChange = onDnsText, label = { Text("DNS 服务器") }, placeholder = { Text("多个地址用逗号分隔") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
            GaliaisTextField(value = draft.network.hostname, onValueChange = { onDraftChange(draft.copy(network = draft.network.copy(hostname = it))) }, label = { Text("主机名") }, placeholder = { Text("留空沿用宿主主机名") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = hostsText, onValueChange = onHostsText, label = { Text("/etc/hosts 条目") }, placeholder = { Text("每行一条，如 127.0.0.1 dev.local") }, minLines = 3, maxLines = 6, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            Hairline()
            SettingsToggleRow(
                title = "SSH 服务",
                subtitle = "仅监听本机。请先配置授权公钥和主机密钥。",
                checked = draft.network.sshdEnabled,
                onCheckedChange = { onDraftChange(draft.copy(network = draft.network.copy(sshdEnabled = it))) },
            )
            if (draft.network.sshdEnabled) {
                GaliaisTextField(value = numDraft.sshdPort, onValueChange = { onNumDraftChange(numDraft.copy(sshdPort = filterUnsignedDigits(it))) }, label = { Text("监听端口") }, placeholder = { Text("1024 至 65535") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            }
            PrimaryPillButton("保存并应用网络配置", onClick = onApply, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun LinuxEnvKernelTab(
    draft: LinuxEnvConfig,
    numDraft: LinuxNumericDraft,
    onNumDraftChange: (LinuxNumericDraft) -> Unit,
    customDevText: String,
    onCustomDevText: (String) -> Unit,
    prootArgsText: String,
    onProotArgsText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
) {
    SectionLabel("身份与 Shell")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(value = draft.tuning.defaultUser, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(defaultUser = it))) }, label = { Text("默认用户") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                GaliaisTextField(value = numDraft.uid, onValueChange = { onNumDraftChange(numDraft.copy(uid = filterUnsignedDigits(it))) }, label = { Text("UID") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
            }
            if (!linuxLoginName.matches(draft.tuning.defaultUser)) Text(linuxLoginHint, color = G.danger)
            GaliaisTextField(value = draft.tuning.loginShell, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(loginShell = it))) }, label = { Text("默认 Shell") }, placeholder = { Text("如 /bin/bash、/bin/zsh、/bin/ash") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            Hairline()
            SettingsToggleRow(
                title = "免密 sudo",
                subtitle = "默认用户执行 sudo 时无需密码",
                checked = draft.tuning.sudoNoPasswd,
                onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(sudoNoPasswd = it))) },
            )
        }
    }

    if (draft.backend != RUNTIME_MODE_PROOT) {
        SectionLabel("Root chroot 内核与资源配额")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = numDraft.shmSizeMb, onValueChange = { onNumDraftChange(numDraft.copy(shmSizeMb = filterUnsignedDigits(it))) }, label = { Text("共享内存 MB") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = numDraft.oomScoreAdj, onValueChange = { onNumDraftChange(numDraft.copy(oomScoreAdj = filterSignedDigits(it))) }, label = { Text("OOM 权重") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = numDraft.cpuQuotaPercent, onValueChange = { onNumDraftChange(numDraft.copy(cpuQuotaPercent = filterUnsignedDigits(it))) }, label = { Text("CPU 限额 %") }, placeholder = { Text("0 为不限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = numDraft.memoryMaxMb, onValueChange = { onNumDraftChange(numDraft.copy(memoryMaxMb = filterUnsignedDigits(it))) }, label = { Text("内存上限 MB") }, placeholder = { Text("0 为不限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = numDraft.ulimitNoFile, onValueChange = { onNumDraftChange(numDraft.copy(ulimitNoFile = filterUnsignedDigits(it))) }, label = { Text("文件描述符上限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = numDraft.ulimitNproc, onValueChange = { onNumDraftChange(numDraft.copy(ulimitNproc = filterUnsignedDigits(it))) }, label = { Text("进程数上限") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                GaliaisTextField(value = draft.tuning.cpuSet, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(cpuSet = it))) }, label = { Text("CPU 核心绑定") }, placeholder = { Text("如 0-3 或 4-7，留空不限制") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                Hairline()
                SettingsToggleRow("隐藏宿主进程", "以 hidepid=2 挂载 /proc", draft.tuning.hidePid, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(hidePid = it))) })
                Hairline()
                SettingsToggleRow("noexec 挂载标志", "禁止在额外数据卷上直接执行二进制", draft.tuning.mountNoExec, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoExec = it))) })
                Hairline()
                SettingsToggleRow("nosuid 挂载标志", "忽略额外挂载卷上的 SUID 提权位", draft.tuning.mountNoSuid, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoSuid = it))) })
                Hairline()
                SettingsToggleRow("nodev 挂载标志", "禁止额外挂载卷解释字符与块设备节点", draft.tuning.mountNoDev, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(mountNoDev = it))) })
            }
        }

        SectionLabel("硬件与设备节点透传")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow("USB 总线", "挂载 /dev/bus/usb", draft.devices.usb, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(usb = it))) })
                Hairline()
                SettingsToggleRow("GPU 渲染节点", "挂载 /dev/dri 与 /dev/kgsl-3d0", draft.devices.gpu, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(gpu = it))) })
                Hairline()
                SettingsToggleRow("TUN 虚拟网卡", "挂载 /dev/tun", draft.devices.tun, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(tun = it))) })
                Hairline()
                SettingsToggleRow("KVM 虚拟化节点", "设备内核支持时挂载 /dev/kvm", draft.devices.kvm, onCheckedChange = { onDraftChange(draft.copy(devices = draft.devices.copy(kvm = it))) })
                Hairline()
                Text("/sys 挂载权限", style = SolTheme.typography.titleSmall, color = G.ink)
                SegmentedPillBar(
                    options = listOf("ro" to "只读", "rw" to "读写", "off" to "不挂载"),
                    selected = draft.devices.sysMountMode,
                    onSelect = { onDraftChange(draft.copy(devices = draft.devices.copy(sysMountMode = it))) },
                )
                GaliaisTextField(value = customDevText, onValueChange = onCustomDevText, label = { Text("自定义设备节点") }, placeholder = { Text("每行一个 /dev/ 开头路径") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    } else {
        SectionLabel("PRoot 运行参数")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsToggleRow("模拟 root 身份", "启用 -0 / --root-id 权限映射", draft.tuning.prootFakeRoot, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootFakeRoot = it))) })
                Hairline()
                SettingsToggleRow("硬链接转软链接", "启用 --link2symlink 规避文件系统限制", draft.tuning.prootLink2Symlink, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootLink2Symlink = it))) })
                Hairline()
                SettingsToggleRow("退出时清理子进程", "启用 --kill-on-exit，退出时终止子进程", draft.tuning.prootKillOnExit, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootKillOnExit = it))) })
                Hairline()
                SettingsToggleRow("关闭 Seccomp 加速", "设置 PROOT_NO_SECCOMP=1 以兼容部分旧内核", draft.tuning.prootNoSeccomp, onCheckedChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootNoSeccomp = it))) })
                Hairline()
                GaliaisTextField(value = draft.tuning.prootKernelRelease, onValueChange = { onDraftChange(draft.copy(tuning = draft.tuning.copy(prootKernelRelease = it))) }, label = { Text("内核版本标识") }, placeholder = { Text("如 6.6.0-galiais，留空沿用宿主") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = prootArgsText, onValueChange = onProotArgsText, label = { Text("附加命令行参数") }, placeholder = { Text("每行一个 PRoot 参数") }, minLines = 2, maxLines = 5, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
        }
    }
    PrimaryPillButton("保存身份与内核配置", onClick = onSave, modifier = Modifier.fillMaxWidth())
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinuxEnvDistroOpsTab(
    app: GaliaisApplication,
    draft: LinuxEnvConfig,
    envVarsText: String,
    onEnvVarsText: (String) -> Unit,
    pkgInput: String,
    onPkgInput: (String) -> Unit,
    pkgOutput: String,
    onPkgOutput: (String) -> Unit,
    newSvcName: String,
    onNewSvcName: (String) -> Unit,
    newSvcCmd: String,
    onNewSvcCmd: (String) -> Unit,
    svcLogText: String,
    onSvcLogText: (String) -> Unit,
    onDraftChange: (LinuxEnvConfig) -> Unit,
    onUpdateDraftAndSave: ((LinuxEnvConfig) -> LinuxEnvConfig) -> Unit,
    onSave: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pm = LinuxDistroCatalog.pkgManagerFor(draft.distroId)
    fun saveServices(transform: (LinuxEnvConfig) -> LinuxEnvConfig) {
        onUpdateDraftAndSave(transform)
    }

    SectionHeader(title = "软件源与包管理 · $pm") {
        CompactActionButton(
            text = "检测发行版",
            ghost = true,
            onClick = {
                scope.launch {
                    runCatching { app.linuxEnvs.detectDistro(draft.id) }
                        .onSuccess { info -> app.conversations.notify("当前发行版 ${info.optString("prettyName", draft.distroLabel)}") }
                        .onFailure { app.conversations.notify(it.message ?: "检测失败") }
                }
            },
        )
    }
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("tuna" to "清华 TUNA", "ustc" to "中科大", "aliyun" to "阿里云", "official" to "官方源", "custom" to "自定义").forEach { (id, label) ->
                    SelectableChip(text = label, selected = draft.distroOps.mirrorPreset == id, onClick = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(mirrorPreset = id))) })
                }
            }
            if (draft.distroOps.mirrorPreset == "custom") {
                GaliaisTextField(value = draft.distroOps.customMirrorUrl, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(customMirrorUrl = it))) }, label = { Text("自定义镜像根地址") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            }
            PrimaryPillButton(
                text = "应用软件源",
                onClick = {
                    scope.launch {
                        runCatching { app.linuxEnvs.applyMirrors(draft.id, draft.distroOps.mirrorPreset, draft.distroOps.customMirrorUrl) }
                            .onSuccess { app.conversations.notify("已切换软件源") }
                            .onFailure { app.conversations.notify("换源失败：${it.message}") }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Hairline()
            GaliaisTextField(value = pkgInput, onValueChange = onPkgInput, label = { Text("软件包名") }, placeholder = { Text("多个包名用空格分隔，如 git curl python3") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("update" to "刷新索引", "install" to "安装", "remove" to "卸载", "upgrade" to "升级全部软件包", "clean" to "清理软件包缓存").forEach { (act, label) ->
                    CompactActionButton(
                        text = label,
                        tonal = act == "install",
                        onClick = {
                            scope.launch {
                                onPkgOutput("正在执行 $pm $act…")
                                val pkgs = pkgInput.split(" ", ",").map { it.trim() }.filter { it.isNotEmpty() }
                                runCatching { app.linuxEnvs.pkgExec(draft.id, act, pkgs) }
                                    .onSuccess { result ->
                                        val status = if (result.optBoolean("ok")) "执行完成" else "执行失败，退出码 ${result.optInt("code")}"
                                        val output = "${result.optString("stdout")}\n${result.optString("stderr")}".trim()
                                        onPkgOutput("$output\n$status".trim())
                                    }
                                    .onFailure { onPkgOutput(it.message ?: "软件包操作失败") }
                            }
                        },
                    )
                }
            }
            if (pkgOutput.isNotBlank()) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(10.dp)) {
                    Text(pkgOutput.takeLast(2000), style = SolTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.codeInk)
                }
            }
        }
    }

    SectionLabel("环境变量与启动脚本")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GaliaisTextField(value = envVarsText, onValueChange = onEnvVarsText, label = { Text("环境变量") }, placeholder = { Text("每行一项，格式为 KEY=VALUE") }, minLines = 3, maxLines = 6, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = draft.distroOps.preStartHook, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(preStartHook = it))) }, label = { Text("启动前脚本") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            GaliaisTextField(value = draft.distroOps.postStartHook, onValueChange = { onDraftChange(draft.copy(distroOps = draft.distroOps.copy(postStartHook = it))) }, label = { Text("启动后脚本") }, minLines = 2, maxLines = 4, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
            PrimaryPillButton("保存环境变量与脚本", onClick = onSave, modifier = Modifier.fillMaxWidth())
        }
    }

    SectionLabel("后台服务")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(value = newSvcName, onValueChange = onNewSvcName, label = { Text("名称") }, placeholder = { Text("如 redis") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                GaliaisTextField(value = newSvcCmd, onValueChange = onNewSvcCmd, label = { Text("启动命令") }, placeholder = { Text("如 redis-server") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.weight(2f))
            }
            PrimaryPillButton(
                text = "添加服务",
                enabled = newSvcName.isNotBlank() && newSvcCmd.isNotBlank(),
                onClick = {
                    val svcName = newSvcName.trim()
                    val svcCmd = newSvcCmd.trim()
                    saveServices { cur ->
                        cur.copy(distroOps = cur.distroOps.copy(services = cur.distroOps.services + LinuxManagedService(name = svcName, command = svcCmd, cwd = "/home/${cur.tuning.defaultUser}")))
                    }
                    onNewSvcName(""); onNewSvcCmd("")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            draft.distroOps.services.forEach { svc ->
                Hairline()
                if (!draft.isPrimaryDefault) {
                    SettingsToggleRow(
                        title = "随环境启动 ${svc.name}", subtitle = "下次启动环境时生效", checked = svc.autoStart,
                        onCheckedChange = { selected ->
                            saveServices { cur ->
                                val next = cur.distroOps.services.map { if (it.id == svc.id) it.copy(autoStart = selected) else it }
                                cur.copy(distroOps = cur.distroOps.copy(services = next))
                            }
                        },
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(svc.name, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(svc.command, style = SolTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    CompactActionButton(text = "启动", tonal = true, onClick = {
                        scope.launch {
                            runCatching { app.linuxEnvs.startService(draft.id, svc) }
                                .onSuccess { app.conversations.notify("已启动 ${svc.name}") }
                                .onFailure { app.conversations.notify(it.message ?: "服务启动失败") }
                        }
                    })
                    CompactActionButton(text = "停止", onClick = {
                        scope.launch {
                            runCatching { app.linuxEnvs.stopService(draft.id, svc.id) }
                                .onSuccess { app.conversations.notify("已停止 ${svc.name}") }
                                .onFailure { app.conversations.notify(it.message ?: "服务停止失败") }
                        }
                    })
                    CompactActionButton(text = "日志", onClick = {
                        scope.launch { onSvcLogText(runCatching { app.linuxEnvs.readServiceLogs(draft.id, svc.id) }.getOrElse { it.message ?: "日志读取失败" }.ifBlank { "暂无日志" }) }
                    })
                    IconButton(onClick = {
                        scope.launch {
                            runCatching { app.linuxEnvs.stopService(draft.id, svc.id) }
                                .onSuccess {
                                    saveServices { cur ->
                                        cur.copy(distroOps = cur.distroOps.copy(
                                            services = cur.distroOps.services.filterNot { it.id == svc.id },
                                        ))
                                    }
                                }
                                .onFailure { app.conversations.notify(it.message ?: "服务停止失败") }
                        }
                    }, modifier = Modifier.size(34.dp)) {
                        SolIcon(GaliaisIcons.Trash, contentDescription = "删除服务", tint = G.danger, modifier = Modifier.size(17.dp))
                    }
                }
            }
            if (svcLogText.isNotBlank()) {
                CrispCard(background = G.codeBg, borderColor = G.codeBorder, padding = PaddingValues(10.dp)) {
                    Text(svcLogText.takeLast(2000), style = SolTheme.typography.bodySmall.copy(fontFamily = Mono), color = G.codeInk)
                }
            }
        }
    }
}

@Composable
private fun LinuxTimezonePickerSheet(
    selectedTimezone: String,
    clockNowMs: Long,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val hostTz = remember(clockNowMs) { resolveHostTimezoneId() }
    val allZones = remember { availableLinuxTimezones() }
    var query by remember { mutableStateOf("") }
    val filtered = remember(allZones, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) allZones
        else allZones.filter {
            it.id.lowercase().contains(needle) || it.offsetLabel.lowercase().contains(needle)
        }
    }
    GaliaisSheetScaffold(
        title = "选择时区",
        subtitle = "当前本机 · $hostTz (${formatTimezoneOffsetLabel(hostTz, clockNowMs)})",
        scrollable = false,
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        },
    ) {
        SolSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = "搜索地区、城市或 UTC 偏移（如 Shanghai / +08:00）",
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = "共 ${filtered.size} 个系统时区",
            style = SolTheme.typography.labelSmall,
            color = G.inkMuted,
        )
        if (filtered.isEmpty()) {
            Text(
                text = "未找到匹配的时区，请尝试英文城市名或 UTC 偏移（如 Tokyo、+09:00）",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filtered, key = { it.id }) { option ->
                    val isSelected = option.id == selectedTimezone
                    CrispCard(
                        background = if (isSelected) G.accentContainer else G.surfaceSubtle,
                        borderColor = if (isSelected) G.accent else G.border,
                        padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        onClick = { onSelect(option.id) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = option.id,
                                    style = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isSelected) G.accent else G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = option.offsetLabel,
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            }
                            Text(
                                text = formatTimezoneClockPreview(option.id, clockNowMs, "HH:mm"),
                                style = SolTheme.typography.labelMedium.copy(fontFamily = Mono),
                                color = if (isSelected) G.accent else G.inkMuted,
                            )
                        }
                    }
                }
            }
        }
    }
}
