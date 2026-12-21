package com.galiais.agent.ui

import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.galiais.agent.ui.ds.SolChoiceGrid
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import kotlinx.coroutines.launch

private val CLONE_BADGE_COLORS = listOf("#4F46E5", "#0EA5E9", "#10B981", "#F59E0B", "#EC4899", "#8B5CF6", "#EF4444")

private val CloneOptionsSaver = Saver<AgentProfileCloneOptions, String>(
    save = { it.toJson().toString() },
    restore = { AgentProfileCloneOptions.fromJson(org.json.JSONObject(it)) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateAgentCloneDialog(
    app: GaliaisApplication,
    initialBaseEngineId: String = "claude",
    suiteModeInitial: Boolean = false,
    onDismiss: () -> Unit,
    onCreated: () -> Unit,
    onOpenLinuxEnvs: (() -> Unit)? = null,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var suiteMode by rememberSaveable { mutableStateOf(suiteModeInitial) }
    var baseEngineId by rememberSaveable { mutableStateOf(initialBaseEngineId) }
    var name by rememberSaveable { mutableStateOf("") }
    var groupName by rememberSaveable { mutableStateOf(if (suiteModeInitial) "独立工作区" else "") }
    var sourceProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    val bases = remember { listOf("codex", "claude", "antigravity", "pi", "opencode2", "omp").map { it to AgentProfile.baseEngineLabel(it) } }
    var members by rememberSaveable { mutableStateOf(bases.take(3).map { it.first }) }
    val sources = settings.agentProfiles.filter { it.baseEngineId == baseEngineId }
    val validSource = sourceProfileId == null || sources.any { it.id == sourceProfileId }
    var targetLinuxEnvId by rememberSaveable { mutableStateOf(settings.linuxEnvs.firstOrNull { it.isDefault }?.id ?: DEFAULT_LINUX_ENV_ID) }
    var defaultCwd by rememberSaveable { mutableStateOf(DEFAULT_WORKSPACE) }
    var badgeHex by rememberSaveable { mutableStateOf(CLONE_BADGE_COLORS.first()) }
    var opts by rememberSaveable(stateSaver = CloneOptionsSaver) { mutableStateOf(AgentProfileCloneOptions()) }
    val validEnvironment = settings.linuxEnvs.any { it.id == targetLinuxEnvId }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = if (suiteMode) "创建分身套装" else "新建 Agent 分身",
        subtitle = "分身使用独立配置和会话",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在创建…" else if (suiteMode) "创建 ${members.size} 个分身" else "创建分身",
                enabled = !busy && validEnvironment && (if (suiteMode) members.isNotEmpty() else validSource),
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            if (suiteMode) {
                                app.agentProfiles.createSuiteClone(
                                    engines = members,
                                    groupName = groupName.ifBlank { "独立工作区" },
                                    options = opts,
                                    defaultLinuxEnvId = targetLinuxEnvId,
                                    defaultCwd = defaultCwd,
                                    badgeColorHex = badgeHex,
                                )
                            } else {
                                app.agentProfiles.createClone(
                                    baseEngineId = baseEngineId,
                                    name = name,
                                    groupName = groupName,
                                    sourceProfileId = sourceProfileId,
                                    options = opts,
                                    defaultLinuxEnvId = targetLinuxEnvId,
                                    defaultCwd = defaultCwd,
                                    badgeColorHex = badgeHex,
                                )
                            }
                        }.onSuccess {
                            busy = false
                            onCreated()
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "创建克隆失败"
                        }
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(false to "单个分身", true to "分身套装"),
            selected = suiteMode,
            onSelect = { suiteMode = it },
            enabled = !busy,
        )

        if (suiteMode) {
            ModelOptionGroup("套装成员", GaliaisIcons.Layers) {
                SolChoiceGrid(bases, isSelected = { it in members }, enabled = !busy) { id ->
                    members = if (id in members) members - id else members + id
                }
            }
        } else {
            ModelOptionGroup("基础引擎", GaliaisIcons.Cpu) {
                SolChoiceGrid(
                    bases,
                    isSelected = { it == baseEngineId }, enabled = !busy,
                ) { baseEngineId = it; sourceProfileId = null }
            }
            if (sources.isNotEmpty() || !validSource) {
                ModelOptionGroup("复制来源", GaliaisIcons.Copy) {
                    SolChoiceGrid(
                        listOf(baseEngineId to "基础配置") + sources.map { it.id to it.name },
                        isSelected = { it == (sourceProfileId ?: baseEngineId) }, enabled = !busy,
                    ) { sourceProfileId = it.takeUnless { id -> id == baseEngineId } }
                }
                if (!validSource) Text("来源分身已删除，请重新选择", color = G.danger)
            }
            GaliaisTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("分身名称") },
                placeholder = { Text("如：代码审查专用、实验环境") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        GaliaisTextField(
            value = groupName,
            onValueChange = { groupName = it },
            label = { Text(if (suiteMode) "套装名称" else "分组名称") },
            placeholder = { Text("如：工作项目、安全审计") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )

        if (settings.linuxEnvs.size > 1 || onOpenLinuxEnvs != null || !validEnvironment) {
            SectionHeader("默认 Linux 环境") {
                if (onOpenLinuxEnvs != null) {
                    CompactActionButton(LINUX_MANAGEMENT_TITLE, ghost = true, enabled = !busy, onClick = onOpenLinuxEnvs)
                }
            }
            if (!validEnvironment) Text("原环境已删除，请重新选择", color = G.danger)
            if (settings.linuxEnvs.isNotEmpty()) {
                SolChoiceGrid(settings.linuxEnvs.map { it.id to it.name }, isSelected = { it == targetLinuxEnvId }, enabled = !busy) {
                    targetLinuxEnvId = it
                }
            }
        }

        GaliaisTextField(
            value = defaultCwd,
            onValueChange = { defaultCwd = it },
            label = { Text("默认工作目录") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )

        SectionLabel("标识色")
        FlowRow(Modifier.fillMaxWidth().selectableGroup()) {
            CLONE_BADGE_COLORS.forEach { hex ->
                CompactColorChoice(Color(AgentManifest.parseAccentHex(hex)), hex, badgeHex == hex, enabled = !busy) { badgeHex = hex }
            }
        }

        SectionHeader(title = "选择要复制的内容") {
            CompactActionButton(text = "全选", ghost = true, onClick = { opts = AgentProfileCloneOptions.FULL_COPY })
            CompactActionButton(text = "空白开始", ghost = true, onClick = { opts = AgentProfileCloneOptions.BLANK })
        }

        CrispCard(padding = PaddingValues(0.dp)) {
            CloneDimRow("配置文件", "复制常规设置、权限与启动参数", opts.copyConfig) {
                opts = opts.copy(copyConfig = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("扩展与规则", "复制 MCP 服务、Skills、Rules 与 Hooks", opts.copyExtensions) {
                opts = opts.copy(copyExtensions = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("登录凭据", "继承当前认证信息，关闭则需在新分身独立登录", opts.copyAuth) {
                opts = opts.copy(copyAuth = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("服务商与模型路由", "继承当前服务商、默认模型与推理强度", opts.copyProviderRouting) {
                opts = opts.copy(copyProviderRouting = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("环境变量", "继承自定义环境变量", opts.copyEnvVars) {
                opts = opts.copy(copyEnvVars = it)
            }
            Hairline(Modifier.padding(start = 48.dp))
            CloneDimRow("系统指令", "复制指令文件与提示词前缀", opts.copySystemPrompt) {
                opts = opts.copy(copySystemPrompt = it)
            }
        }

        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = SolTheme.typography.bodySmall, color = G.danger)
        }
    }
}

@Composable
private fun CloneDimRow(title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onChecked).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GaliaisCheckbox(checked = checked)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
            Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentProfileEditorDialog(
    app: GaliaisApplication,
    profile: AgentProfile,
    onDismiss: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var name by remember(profile.id) { mutableStateOf(profile.name) }
    var groupName by remember(profile.id) { mutableStateOf(profile.groupName) }
    var description by remember(profile.id) { mutableStateOf(profile.description) }
    var defaultLinuxEnvId by remember(profile.id) { mutableStateOf(profile.defaultLinuxEnvId) }
    var defaultCwd by remember(profile.id) { mutableStateOf(profile.defaultCwd) }
    var providerId by remember(profile.id) { mutableStateOf(profile.providerId ?: "") }
    var model by remember(profile.id) { mutableStateOf(profile.model ?: "") }
    var effort by remember(profile.id) { mutableStateOf(profile.effort ?: "") }
    var permissionMode by remember(profile.id) { mutableStateOf(profile.permissionMode) }
    var systemPromptPrefix by remember(profile.id) { mutableStateOf(profile.systemPromptPrefix) }
    var extraEnvText by remember(profile.id) {
        mutableStateOf(profile.extraEnv.entries.joinToString("\n") { "${it.key}=${it.value}" })
    }
    var extraArgsText by remember(profile.id) {
        mutableStateOf(profile.extraCliArgs.joinToString("\n"))
    }

    val configFiles = remember(profile.baseEngineId) {
        when (profile.baseEngineId) {
            "codex" -> listOf("codex/config.toml", "codex/AGENTS.md")
            "claude" -> listOf("claude/settings.json", "claude/CLAUDE.md")
            "pi" -> listOf("pi/settings.json", "pi/AGENTS.md", "pi/mcp.json")
            "opencode2" -> listOf("opencode/opencode.json", "opencode/AGENTS.md")
            "omp" -> listOf("omp/config.yml", "omp/models.yml", "omp/mcp.json", "omp/AGENTS.md")
            else -> listOf("gemini/config/GEMINI.md", "gemini/config/mcp_config.json")
        }
    }
    var selectedFile by remember(profile.id) { mutableStateOf(configFiles.first()) }
    var fileContent by remember(profile.id, selectedFile) { mutableStateOf("") }
    var fileLoading by remember { mutableStateOf(false) }
    var fileMessage by remember { mutableStateOf<String?>(null) }
    var savedContent by remember(profile.id, selectedFile) { mutableStateOf<String?>(null) }
    var savingFile by remember { mutableStateOf(false) }
    val reloads by app.conversations.cliUpdates.reloads.collectAsState()
    val reload = reloads[profile.id]
    val queued = reload?.phase == com.galiais.agent.engine.ReloadPhase.Waiting

    LaunchedEffect(tab, selectedFile) {
        if (tab == 1) {
            fileLoading = true
            fileMessage = null
            savedContent = null
            try {
                fileContent = app.agentProfiles.readConfigFile(profile.id, selectedFile)
                savedContent = fileContent
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                fileMessage = error.message ?: "配置读取失败"
            } finally {
                fileLoading = false
            }
        }
    }

    GaliaisSheetScaffold(
        title = profile.name,
        subtitle = "隔离路径 /opt/galiais-profiles/${profile.id}",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("关闭", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存设置",
                modifier = Modifier.weight(1f),
                onClick = {
                    val envMap = linkedMapOf<String, String>()
                    extraEnvText.lineSequence().forEach { line ->
                        val idx = line.indexOf('=')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim()
                            val v = line.substring(idx + 1).trim()
                            if (k.isNotEmpty()) envMap[k] = v
                        }
                    }
                    val args = extraArgsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                    scope.launch {
                        try {
                            app.agentProfiles.updateProfile(
                                profile.copy(
                                    name = name,
                                    groupName = groupName,
                                    description = description,
                                    defaultLinuxEnvId = defaultLinuxEnvId,
                                    defaultCwd = defaultCwd,
                                    providerId = providerId.takeIf { it.isNotBlank() || profile.providerId != null },
                                    model = model.takeIf { it.isNotBlank() },
                                    effort = effort.takeIf { it.isNotBlank() },
                                    permissionMode = permissionMode.trim(),
                                    systemPromptPrefix = systemPromptPrefix,
                                    extraEnv = envMap,
                                    extraCliArgs = args,
                                ),
                            )
                            app.conversations.notify("已保存 ${name.ifBlank { profile.name }}")
                            onDismiss()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            app.conversations.notify(e.message ?: "保存分身失败")
                        }
                    }
                },
            )
        },
    ) {
        SegmentedPillBar(
            options = listOf(0 to "基础与模型", 1 to "配置文件", 2 to "环境与参数"),
            selected = tab,
            onSelect = { tab = it },
        )

        AnimatedTabContent(
            targetState = tab,
            tabOrder = listOf(0, 1, 2),
            modifier = Modifier.fillMaxWidth(),
            label = "agentProfileTab",
        ) { activeTab ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (activeTab) {
                    0 -> {
                        GaliaisTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        GaliaisTextField(value = groupName, onValueChange = { groupName = it }, label = { Text("分组名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        GaliaisTextField(value = description, onValueChange = { description = it }, label = { Text("备注") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        if (settings.linuxEnvs.size > 1) {
                            ModelOptionGroup("默认 Linux 环境", GaliaisIcons.Terminal) {
                                SolChoiceGrid(settings.linuxEnvs.map { it.id to it.name }, isSelected = { it == defaultLinuxEnvId }) {
                                    defaultLinuxEnvId = it
                                }
                            }
                        }
                        GaliaisTextField(value = defaultCwd, onValueChange = { defaultCwd = it }, label = { Text("默认工作目录") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth())
                        ModelOptionGroup("服务商绑定", GaliaisIcons.Server) {
                            SolChoiceGrid(
                                listOf("" to "官方默认") + settings.allSelectableProviders().map { it.id to it.name },
                                isSelected = { it == providerId },
                            ) { providerId = it }
                        }
                        GaliaisTextField(value = model, onValueChange = { model = it }, label = { Text("默认模型") }, placeholder = { Text("留空则跟随所选服务商") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        GaliaisTextField(value = effort, onValueChange = { effort = it }, label = { Text("推理强度") }, placeholder = { Text("low / medium / high / xhigh / max") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        GaliaisTextField(value = permissionMode, onValueChange = { permissionMode = it }, label = { Text("权限模式") }, placeholder = { Text("留空则跟随全局设置") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                        GaliaisTextField(
                            value = systemPromptPrefix,
                            onValueChange = { systemPromptPrefix = it },
                            label = { Text("系统提示词前缀") },
                            minLines = 3,
                            maxLines = 6,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    1 -> {
                        SolChoiceGrid(
                            configFiles.map { it to it.substringAfter('/') }, isSelected = { it == selectedFile },
                        ) { selectedFile = it }
                        if (fileLoading) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center) {
                                StatusProgressArc(color = G.accent, size = 20.dp, strokeWidth = 2.dp)
                            }
                        } else {
                            GaliaisTextField(
                                value = fileContent,
                                onValueChange = { fileContent = it; fileMessage = null },
                                enabled = savedContent != null && !savingFile,
                                label = { Text(selectedFile) },
                                minLines = 8,
                                maxLines = 14,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                CompactActionButton(
                                    text = "写入此文件",
                                    tonal = true,
                                    icon = GaliaisIcons.Check,
                                    enabled = !savingFile && savedContent != null && savedContent != fileContent,
                                    onClick = {
                                        val file = selectedFile
                                        val content = fileContent
                                        savingFile = true
                                        scope.launch {
                                            try {
                                                app.agentProfiles.writeConfigFile(profile.id, file, content)
                                                if (file == selectedFile) {
                                                    savedContent = content
                                                    fileMessage = "已保存 $file"
                                                }
                                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                                throw cancel
                                            } catch (error: Exception) {
                                                if (file == selectedFile) fileMessage = error.message ?: "保存失败"
                                            } finally {
                                                savingFile = false
                                            }
                                        }
                                    },
                                )
                                CompactActionButton(
                                    text = if (queued) "取消排队" else if (reload?.pending == true) "重启中" else "重启分身",
                                    enabled = queued || !savingFile && savedContent == fileContent && reload?.pending != true,
                                    onClick = {
                                        if (queued) app.conversations.cliUpdates.cancelReload(profile.id)
                                        else app.conversations.cliUpdates.reloadEngine(profile.id)
                                    },
                                )
                            }
                            fileMessage?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.accent) }
                        }
                    }
                    2 -> {
                        GaliaisTextField(
                            value = extraEnvText,
                            onValueChange = { extraEnvText = it },
                            label = { Text("独立环境变量") },
                            placeholder = { Text("每行一项，格式为 KEY=VALUE") },
                            minLines = 4,
                            maxLines = 8,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = extraArgsText,
                            onValueChange = { extraArgsText = it },
                            label = { Text("附加启动参数") },
                            placeholder = { Text("每行一个命令行参数") },
                            minLines = 3,
                            maxLines = 6,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
