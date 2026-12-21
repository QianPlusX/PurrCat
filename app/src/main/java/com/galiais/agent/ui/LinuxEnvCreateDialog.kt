package com.galiais.agent.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.LinuxEnvOps
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LinuxEnvCreateDialog(
    app: GaliaisApplication,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val settings by app.settings.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var sourceTab by remember { mutableIntStateOf(0) }
    var envName by remember { mutableStateOf("") }
    var backend by remember { mutableStateOf(settings.effectiveRuntimeMode) }
    var selectedFamily by remember { mutableStateOf(LinuxDistroCatalog.FAMILIES[1]) } // Debian
    var selectedVersion by remember(selectedFamily.distroId) { mutableStateOf(selectedFamily.versions.first().version) }
    var customVersion by remember(selectedFamily.distroId) { mutableStateOf("") }
    var mirrorPreset by remember { mutableStateOf("tuna") }
    var onlineVersions by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf<List<String>>(emptyList()) }
    var onlineVersionStatus by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf("") }
    var loadingOnlineVersions by remember(selectedFamily.distroId, mirrorPreset) { mutableStateOf(false) }
    var ociRef by remember { mutableStateOf("alpine:3.21") }
    var selectedTarUri by remember { mutableStateOf<Uri?>(null) }
    var tarDistroHint by remember { mutableStateOf("") }
    var recipeJson by remember { mutableStateOf("") }
    var alsoCloneSuite by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(sourceTab, selectedFamily.distroId, mirrorPreset, loadingOnlineVersions) {
        if (!loadingOnlineVersions) return@LaunchedEffect
        if (sourceTab != 0) {
            loadingOnlineVersions = false
            return@LaunchedEffect
        }
        try {
            val versions = app.linuxEnvs.listOnlineVersions(selectedFamily.lxcDistroKey, mirrorPreset)
            ensureActive()
            onlineVersions = versions
            onlineVersionStatus = if (versions.isEmpty()) "镜像站暂无版本" else "镜像站提供 ${versions.size} 个版本"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ensureActive()
            onlineVersionStatus = error.message ?: "查询版本失败"
        } finally {
            loadingOnlineVersions = false
        }
    }

    val effectiveVersion = customVersion.trim().ifBlank { selectedVersion }
    val resolvedPreset = remember(selectedFamily, effectiveVersion, mirrorPreset) {
        LinuxDistroCatalog.resolveCustomVersion(selectedFamily, effectiveVersion, mirrorPreset)
    }
    fun autoNameHint(source: Int) = when (source) {
        0 -> "留空使用 ${resolvedPreset.label}"
        1 -> "留空使用镜像名"
        2 -> "留空自动命名"
        else -> ""
    }

    val tarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selectedTarUri = uri
    }

    GaliaisSheetScaffold(
        title = "新建 Linux 环境",
        subtitle = "设备架构 · ${LinuxEnvOps.hostArch()} · 默认对齐本机时区",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在创建…" else if (sourceTab == 3) "导入配方" else "创建",
                enabled = !busy,
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            val created = when (sourceTab) {
                                0 -> app.linuxEnvs.createFromPreset(envName, resolvedPreset, backend, mirrorPreset)
                                1 -> app.linuxEnvs.createFromOci(envName, ociRef, backend)
                                2 -> {
                                    val uri = selectedTarUri ?: error("请选择根文件系统归档")
                                    app.linuxEnvs.createFromLocalTar(envName, uri, backend, tarDistroHint.ifBlank { "custom" })
                                }
                                else -> app.linuxEnvs.importRecipeJson(recipeJson, backend)
                            }
                            if (alsoCloneSuite && sourceTab != 3) {
                                try {
                                    app.agentProfiles.createSuiteClone(
                                        groupName = created.name,
                                        options = AgentProfileCloneOptions(),
                                        defaultLinuxEnvId = created.id,
                                    )
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (error: Exception) {
                                    app.conversations.notify("环境已创建，分身套装创建失败 ${error.message.orEmpty()}")
                                }
                            }
                            created.id
                        }.onSuccess { id ->
                            busy = false
                            onCreated(id)
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            busy = false
                            errorText = err.message ?: "创建失败"
                        }
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "发行版", 1 to "OCI 镜像", 2 to "本地导入", 3 to "配方"),
            selected = sourceTab,
            onSelect = { sourceTab = it; errorText = null },
            enabled = !busy,
        )

        AnimatedTabContent(sourceTab, Modifier.fillMaxWidth(), label = "linuxSource") { source ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                if (source != 3) {
                    GaliaisTextField(
                        value = envName,
                        onValueChange = { envName = it },
                        label = { Text("环境名称") },
                        placeholder = { Text(autoNameHint(source)) },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SectionLabel("运行模式")
                    SegmentedPillBar(
                        options = listOf(RUNTIME_MODE_ROOT to "Root chroot", RUNTIME_MODE_PROOT to "免 Root PRoot"),
                        selected = backend,
                        onSelect = { backend = it },
                        enabled = !busy,
                    )
                }

                when (source) {
                    0 -> {
                        SectionLabel("发行版")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LinuxDistroCatalog.FAMILIES.forEach { family ->
                                SelectableChip(
                                    text = family.name,
                                    selected = selectedFamily.distroId == family.distroId,
                                    onClick = { selectedFamily = family },
                                )
                            }
                        }

                        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(resolvedPreset.label, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                    Text("约 ${resolvedPreset.approxSizeMb} MB · ${selectedFamily.pkgManager}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                                Text(selectedFamily.summary, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            }
                        }

                        SectionHeader(title = "版本") {
                            CompactActionButton(
                                text = if (loadingOnlineVersions) "查询中…" else "查询在线版本",
                                ghost = true,
                                enabled = !loadingOnlineVersions && !busy,
                                onClick = {
                                    loadingOnlineVersions = true
                                    onlineVersionStatus = ""
                                    errorText = null
                                },
                            )
                        }

                        val presetVersions = selectedFamily.versions
                        val extraOnline = remember(presetVersions, onlineVersions) {
                            val known = presetVersions.flatMap { listOf(it.version.lowercase(), it.lxcRelease.lowercase()) }.toSet()
                            onlineVersions.filterNot { it.lowercase() in known }.take(16)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            presetVersions.forEach { ver ->
                                SelectableChip(
                                    text = ver.label,
                                    selected = customVersion.isBlank() && selectedVersion == ver.version,
                                    onClick = {
                                        selectedVersion = ver.version
                                        customVersion = ""
                                    },
                                )
                            }
                            extraOnline.forEach { verStr ->
                                SelectableChip(
                                    text = verStr,
                                    selected = customVersion.isBlank() && selectedVersion == verStr,
                                    onClick = {
                                        selectedVersion = verStr
                                        customVersion = ""
                                    },
                                )
                            }
                        }
                        if (onlineVersionStatus.isNotBlank()) {
                            Text(onlineVersionStatus, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        }

                        GaliaisTextField(
                            value = customVersion,
                            onValueChange = { customVersion = it },
                            label = { Text("自定义版本") },
                            placeholder = { Text("留空使用所选版本") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        SectionLabel("镜像与软件源")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("tuna" to "清华 TUNA", "ustc" to "中科大", "aliyun" to "阿里云", "official" to "官方源").forEach { (id, label) ->
                                SelectableChip(text = label, selected = mirrorPreset == id, onClick = { mirrorPreset = id })
                            }
                        }
                    }
                    1 -> {
                        GaliaisTextField(
                            value = ociRef,
                            onValueChange = { ociRef = it },
                            label = { Text("镜像名称与标签") },
                            placeholder = { Text("如 ubuntu:24.04") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "需启动主环境。镜像须支持当前设备架构。",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    2 -> {
                        SecondaryPillButton(
                            text = selectedTarUri?.lastPathSegment ?: "选择根文件系统归档",
                            icon = GaliaisIcons.Folder,
                            onClick = { tarPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = tarDistroHint,
                            onValueChange = { tarDistroHint = it },
                            label = { Text("发行版标识") },
                            placeholder = { Text("留空自动识别，或填入 debian 等标识") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    3 -> {
                        Text("导入后重新下载镜像。请另行配置挂载、凭据、服务和启动脚本。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        SegmentedPillBar(
                            options = listOf(RUNTIME_MODE_ROOT to "Root chroot", RUNTIME_MODE_PROOT to "免 Root PRoot"),
                            selected = backend, onSelect = { backend = it }, enabled = !busy,
                        )
                        GaliaisTextField(
                            value = recipeJson,
                            onValueChange = { recipeJson = it },
                            label = { Text("环境配方 JSON") },
                            placeholder = { Text("粘贴从其他设备导出的配方 JSON") },
                            minLines = 6,
                            maxLines = 12,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (source != 3) {
                    CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                        SettingsToggleRow(
                            title = "同时创建分身套装",
                            subtitle = "将此环境设为新分身的默认环境",
                            checked = alsoCloneSuite,
                            onCheckedChange = { alsoCloneSuite = it },
                        )
                    }
                }
            }
        }

        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = SolTheme.typography.bodySmall, color = G.danger)
        }
    }
}
