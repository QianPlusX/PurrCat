package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.UiComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.EnvVarEntry
import com.galiais.agent.engine.GitIdentityConfig
import com.galiais.agent.engine.LocalEnvDiscoveryResult
import com.galiais.agent.engine.LocalEnvFileDiscovery
import com.galiais.agent.engine.RuntimeEnvSnapshotResult
import com.galiais.agent.engine.ShellAlias
import com.galiais.agent.engine.detectEnvReferenceIssues
import com.galiais.agent.engine.envVarMirrorPartner
import com.galiais.agent.engine.findEnvVarReferences
import com.galiais.agent.engine.isSensitiveEnvKey
import com.galiais.agent.engine.previewDotEnvImport
import com.galiais.agent.newId
import kotlinx.coroutines.launch

/**
 * 统一环境中心：全局/项目环境变量（含 Keystore 加密 Secret）、.env 导入导出、
 * 自定义 PATH、Shell 别名与启动脚本、Git 全局身份，以及运行时生效环境快照。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EnvironmentHubScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val envConfig by app.envSsh.envConfig.collectAsState()
    val syncing by app.envSsh.syncing.collectAsState()
    val syncError by app.envSsh.envSyncError.collectAsState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    var section by rememberSaveable { mutableStateOf("vars") }
    var scopeFilter by remember { mutableStateOf("all") }
    var varSearch by remember { mutableStateOf("") }
    var editingVar by remember { mutableStateOf<EnvVarEntry?>(null) }
    var deletingVar by remember { mutableStateOf<EnvVarEntry?>(null) }
    var duplicatingVar by remember { mutableStateOf<EnvVarEntry?>(null) }
    var creatingVar by remember { mutableStateOf(false) }
    var showImportDotEnv by remember { mutableStateOf(false) }
    var showSnapshot by remember { mutableStateOf(false) }
    var localDiscovery by remember { mutableStateOf<LocalEnvDiscoveryResult?>(null) }
    var discoveryReload by remember { mutableStateOf(0) }
    var importingLocal by remember { mutableStateOf(false) }

    val projectPaths = remember(settings.projects, settings.defaultCwd) {
        (listOf(settings.defaultCwd) + settings.projects).distinct()
    }

    LaunchedEffect(runtime.ready, discoveryReload) {
        if (!runtime.ready) {
            localDiscovery = null
            return@LaunchedEffect
        }
        localDiscovery = runCatching { app.envSsh.discoverLocalEnvironment() }.getOrNull()
    }

    // Shell & Git 表单草稿状态
    var extraPathsText by remember(envConfig.extraPaths) { mutableStateOf(envConfig.extraPaths.joinToString("\n")) }
    var aliasesText by remember(envConfig.aliases) { mutableStateOf(envConfig.aliases.joinToString("\n") { "${it.name}=${it.command}" }) }
    var shellSnippet by remember(envConfig.shellSnippet) { mutableStateOf(envConfig.shellSnippet) }
    var gitName by remember(envConfig.git.userName) { mutableStateOf(envConfig.git.userName) }
    var gitEmail by remember(envConfig.git.userEmail) { mutableStateOf(envConfig.git.userEmail) }
    var gitBranch by remember(envConfig.git.defaultBranch) { mutableStateOf(envConfig.git.defaultBranch) }
    var gitAutoCrlf by remember(envConfig.git.autoCrlf) { mutableStateOf(envConfig.git.autoCrlf) }
    var gitSigningKey by remember(envConfig.git.signingKey) { mutableStateOf(envConfig.git.signingKey) }
    var gitGpgFormat by remember(envConfig.git.gpgFormat) { mutableStateOf(envConfig.git.gpgFormat) }
    var gitCommitGpgSign by remember(envConfig.git.commitGpgSign) { mutableStateOf(envConfig.git.commitGpgSign) }
    var gitAdopting by remember { mutableStateOf(false) }
    var shellSaving by remember { mutableStateOf(false) }
    var shellError by remember { mutableStateOf<String?>(null) }

    // 项目 .env 在线编辑状态
    var selectedDotEnvCwd by remember { mutableStateOf(projectPaths.firstOrNull() ?: settings.defaultCwd) }
    var dotEnvExists by remember { mutableStateOf(false) }
    var dotEnvContent by remember { mutableStateOf("") }
    var dotEnvLoading by remember { mutableStateOf(false) }
    var dotEnvError by remember { mutableStateOf<String?>(null) }
    var dotEnvLoadedCwd by remember { mutableStateOf<String?>(null) }
    var dotEnvRevision by remember { mutableStateOf<String?>(null) }
    var dotEnvOriginal by remember { mutableStateOf("") }
    var dotEnvSaving by remember { mutableStateOf(false) }
    var dotEnvReload by remember { mutableStateOf(0) }
    var dotEnvLoadedReload by remember { mutableStateOf(-1) }
    var pendingDotEnvRead by remember { mutableStateOf<String?>(null) }

    fun requestDotEnvRead(cwd: String) {
        if (dotEnvContent != dotEnvOriginal && dotEnvLoadedCwd != null) pendingDotEnvRead = cwd
        else { selectedDotEnvCwd = cwd; dotEnvReload++ }
    }

    LaunchedEffect(section, selectedDotEnvCwd, runtime.ready, dotEnvReload) {
        if (section == "dotenv" && runtime.ready && (dotEnvLoadedCwd != selectedDotEnvCwd || dotEnvLoadedReload != dotEnvReload)) {
            val readingCwd = selectedDotEnvCwd
            dotEnvLoading = true
            dotEnvError = null
            dotEnvLoadedCwd = null
            dotEnvRevision = null
            dotEnvContent = ""
            dotEnvOriginal = ""
            dotEnvExists = false
            try {
                val document = app.envSsh.readProjectDotEnv(readingCwd)
                dotEnvExists = document.exists
                dotEnvContent = document.content
                dotEnvOriginal = document.content
                dotEnvRevision = document.revision
                dotEnvLoadedCwd = readingCwd
                dotEnvLoadedReload = dotEnvReload
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                dotEnvError = e.message ?: "读取 .env 失败"
            } finally {
                dotEnvLoading = false
            }
        }
    }

    val enabledCount = envConfig.vars.count { it.enabled }
    val secretCount = envConfig.vars.count { it.secret }
    val disabledCount = envConfig.vars.count { !it.enabled }
    val managedGlobalKeys = remember(envConfig.vars) {
        envConfig.vars.filter { it.scope == "global" }.mapTo(hashSetOf()) { it.key }
    }
    val trustedLocalFiles = remember(localDiscovery) {
        localDiscovery?.files?.filter { it.trusted && it.vars.isNotEmpty() }.orEmpty()
    }
    val unmanagedLocalFiles = remember(trustedLocalFiles, managedGlobalKeys) {
        trustedLocalFiles.filter { file -> file.vars.any { !it.alreadyManaged && it.key !in managedGlobalKeys } }
    }
    val untrustedLocalFiles = remember(localDiscovery) {
        localDiscovery?.files?.filter { !it.trusted }.orEmpty()
    }
    val localAutoLoadedCount = remember(trustedLocalFiles) {
        trustedLocalFiles.flatMap { it.vars }.map { it.key }.distinct().size
    }

    SubPageScaffold(
        title = "环境变量与 Git",
        onBack = onBack,
        snackbar = snackbar,
        loading = syncing || dotEnvLoading || importingLocal || gitAdopting,
        actions = {
            if (runtime.ready) {
                CompactActionButton("快照", onClick = { showSnapshot = true })
                CompactActionButton(
                    text = if (syncing) "同步中…" else "同步",
                    primary = true,
                    enabled = !syncing,
                    onClick = {
                        scope.launch {
                            try {
                                app.envSsh.syncEnvironmentNow(force = true)
                                app.conversations.notify("环境配置已同步到 Linux 运行时")
                            } catch (e: Exception) {
                                app.conversations.notify("同步失败：${e.message}")
                            }
                        }
                    },
                )
            }
        },
    ) {
        if (!runtime.ready || syncError != null) {
            CrispCard(padding = PaddingValues(12.dp), background = if (syncError != null) G.dangerTint else G.surfaceSubtle) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            if (syncError != null) "配置尚未生效：$syncError" else "本地运行环境未就绪",
                            style = SolTheme.typography.bodySmall,
                            color = if (syncError != null) G.danger else G.ink,
                        )
                        if (!runtime.ready) {
                            Text("启动运行环境后自动同步配置。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                    if (!runtime.ready) {
                        PrimaryPillButton(
                            text = if (runtime.busy) "启动中…" else "启动",
                            enabled = runtime.bound && !runtime.busy,
                            onClick = app.runtime::start,
                        )
                    }
                }
            }
        } else {
            Text(
                buildString {
                    append("已启用 $enabledCount 条（加密 $secretCount）")
                    if (localAutoLoadedCount > 0) append("· 本机私有 $localAutoLoadedCount 项生效")
                    append("· PATH +${envConfig.extraPaths.size} · 别名 ${envConfig.aliases.size} · 全引擎生效")
                },
                style = SolTheme.typography.labelSmall,
                color = G.inkMuted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        SegmentedPillBar(
            options = listOf(
                "vars" to "环境变量 · ${envConfig.vars.size}",
                "shell" to "Shell · Git",
                "dotenv" to "项目 .env",
            ),
            selected = section,
            onSelect = { section = it },
        )

        Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = 280.dp)) {
            KeepAliveTabHost(
                activeTab = section,
                tabOrder = listOf("vars", "shell", "dotenv"),
                modifier = Modifier.fillMaxWidth(),
            ) { activeSection ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                    when (activeSection) {
            "vars" -> {
                if (unmanagedLocalFiles.isNotEmpty() || untrustedLocalFiles.isNotEmpty()) {
                    LocalEnvDiscoveryBanner(
                        unmanagedFiles = unmanagedLocalFiles,
                        untrustedFiles = untrustedLocalFiles,
                        managedGlobalKeys = managedGlobalKeys,
                        importing = importingLocal,
                        onImportAll = {
                            importingLocal = true
                            scope.launch {
                                try {
                                    app.envSsh.importLocalEnvFiles(
                                        paths = unmanagedLocalFiles.map { it.path },
                                        scopeTag = "global",
                                        treatSensitiveAsSecret = true,
                                    )
                                    discoveryReload++
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    app.conversations.notify("导入本机配置失败：${e.message ?: "请重试"}")
                                } finally {
                                    importingLocal = false
                                }
                            }
                        },
                    )
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip("全部", selected = scopeFilter == "all", onClick = { scopeFilter = "all" })
                    SelectableChip("全局", selected = scopeFilter == "global", onClick = { scopeFilter = "global" })
                    if (secretCount > 0) {
                        SelectableChip("加密 · $secretCount", selected = scopeFilter == "secret", onClick = { scopeFilter = "secret" })
                    }
                    if (disabledCount > 0) {
                        SelectableChip("已停用 · $disabledCount", selected = scopeFilter == "disabled", onClick = { scopeFilter = "disabled" })
                    }
                    projectPaths.forEach { p ->
                        val tag = "project:$p"
                        SelectableChip(p.substringAfterLast('/').ifBlank { p }, selected = scopeFilter == tag, onClick = { scopeFilter = tag })
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PrimaryPillButton("添加变量", icon = GaliaisIcons.Add, onClick = { creatingVar = true }, modifier = Modifier.weight(1f))
                    SecondaryPillButton(".env 导入", onClick = { showImportDotEnv = true }, modifier = Modifier.weight(1f))
                    if (envConfig.vars.isNotEmpty()) {
                        CompactActionButton("导出", tonal = true, onClick = {
                            val exportScope = scopeFilter.takeIf { it == "global" || it.startsWith("project:") }
                            val text = app.envSsh.exportNonSecretDotEnv(exportScope)
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("env", text).toClipEntry())
                                app.conversations.notify("已复制环境变量，敏感值已隐藏")
                            }
                        })
                    }
                }

                if (envConfig.vars.size > 1) {
                    SearchBar(value = varSearch, onValueChange = { varSearch = it }, placeholder = "搜索变量名、值或备注…")
                }

                val q = varSearch.trim().lowercase()
                val filtered = remember(envConfig.vars, scopeFilter, q) {
                    envConfig.vars.filter { v ->
                        val scopeMatch = when (scopeFilter) {
                            "all" -> true
                            "secret" -> v.secret
                            "disabled" -> !v.enabled
                            else -> v.scope == scopeFilter
                        }
                        scopeMatch && (q.isEmpty() || v.key.lowercase().contains(q) || (!v.secret && v.value.lowercase().contains(q)) || v.note.lowercase().contains(q))
                    }
                }
                if (filtered.size > 1) {
                    val hasDisabled = filtered.any { !it.enabled }
                    val hasEnabled = filtered.any { it.enabled }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("当前 ${filtered.size} 项", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                        if (hasDisabled) {
                            CompactActionButton("全部启用", tonal = true, onClick = { app.envSsh.batchSetEnabled(scopeFilter, true) })
                        }
                        if (hasEnabled) {
                            CompactActionButton("全部停用", ghost = true, onClick = { app.envSsh.batchSetEnabled(scopeFilter, false) })
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    EmptyStateView(
                        icon = GaliaisIcons.Key,
                        title = "此分组暂无环境变量",
                        description = "可点击上方「添加变量」或「.env 导入」管理环境变量。",
                        compact = true,
                    )
                } else {
                    ScrollableItems(filtered, maxHeight = 480.dp, key = { it.id }) { item ->
                        val refCount = remember(item.value, item.secret) {
                            if (item.secret) 0 else findEnvVarReferences(item.value).size
                        }
                        CrispCard(
                            padding = PaddingValues(start = 13.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
                            onClick = { editingVar = item },
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(
                                            item.key,
                                            style = SolTextRole.CodeBody.style(),
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (item.enabled) G.ink else G.inkMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (item.secret) TagPill("Secret", fg = G.warning, bg = G.warningTint)
                                        if (refCount > 0) TagPill("\${VAR}", fg = G.accent, bg = G.accentContainer)
                                        TagPill(
                                            if (item.scope == "global") "全局" else item.scope.removePrefix("project:").substringAfterLast('/'),
                                            fg = G.inkMuted,
                                            bg = G.surfaceSubtle,
                                        )
                                    }
                                    Text(
                                        if (item.secret) {
                                            if (app.envSsh.hasEnvSecret(item.id)) "••••••••（Keystore 加密）" else "未填写密钥"
                                        } else item.value.ifBlank { "空值" },
                                        style = SolTextRole.Code.style(),
                                        color = G.inkMuted,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.note.isNotBlank()) {
                                        Text(item.note, style = SolTheme.typography.bodySmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            clipboard.setClipEntry(ClipData.newPlainText("env-key", item.key).toClipEntry())
                                            app.conversations.notify("已复制变量名：${item.key}")
                                        }
                                    },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    SolIcon(GaliaisIcons.Copy, contentDescription = "复制变量名", tint = G.inkMuted, modifier = Modifier.size(15.dp))
                                }
                                GaliaisSwitch(checked = item.enabled, onCheckedChange = { app.envSsh.toggleEnvVar(item.id, it) })
                                IconButton(onClick = { deletingVar = item }, modifier = Modifier.size(34.dp)) {
                                    SolIcon(GaliaisIcons.Trash, contentDescription = "删除变量", tint = G.danger, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                }
            }

            "shell" -> {
                SectionLabel("自定义 PATH 与 Shell 初始化")
                CrispCard(padding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        GaliaisTextField(
                            value = extraPathsText,
                            onValueChange = { extraPathsText = it },
                            label = { Text("前置 PATH 目录，每行一个") },
                            placeholder = { Text("/home/agent/.local/bin\n/home/agent/.cargo/bin") },
                            minLines = 2,
                            maxLines = 5,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = aliasesText,
                            onValueChange = { aliasesText = it },
                            label = { Text("Shell 别名，每行填写 alias=command") },
                            placeholder = { Text("ll=ls -la\ngs=git status -sb") },
                            minLines = 2,
                            maxLines = 6,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = shellSnippet,
                            onValueChange = { shellSnippet = it },
                            label = { Text("Shell 启动脚本") },
                            placeholder = { Text("# 如 umask 022 或自定义导出逻辑") },
                            minLines = 3,
                            maxLines = 8,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    SectionLabel("Git 全局身份与签名")
                    if (runtime.ready) {
                        CompactActionButton(
                            text = if (gitAdopting) "读取中…" else "读取 ~/.gitconfig",
                            tonal = true,
                            enabled = !gitAdopting && !shellSaving,
                            onClick = {
                                gitAdopting = true
                                scope.launch {
                                    try {
                                        val discovered = app.envSsh.discoverLocalEnvironment()
                                        localDiscovery = discovered
                                        val g = discovered.git
                                        if (g.isEmpty) {
                                            app.conversations.notify("未在 ~/.gitconfig 中发现全局配置")
                                        } else {
                                            if (g.userName.isNotBlank()) gitName = g.userName
                                            if (g.userEmail.isNotBlank()) gitEmail = g.userEmail
                                            if (g.defaultBranch.isNotBlank()) gitBranch = g.defaultBranch
                                            if (g.autoCrlf.isNotBlank()) gitAutoCrlf = g.autoCrlf
                                            if (g.signingKey.isNotBlank()) gitSigningKey = g.signingKey
                                            if (g.gpgFormat.isNotBlank()) gitGpgFormat = g.gpgFormat
                                            if (g.commitGpgSign.isNotBlank()) gitCommitGpgSign = g.commitGpgSign
                                            app.conversations.notify("已从 ~/.gitconfig 读取，确认后点击保存同步")
                                        }
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        app.conversations.notify("读取 ~/.gitconfig 失败：${e.message ?: "请重试"}")
                                    } finally {
                                        gitAdopting = false
                                    }
                                }
                            },
                        )
                    }
                }
                CrispCard(padding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        GaliaisTextField(
                            value = gitName,
                            onValueChange = { gitName = it },
                            label = { Text("Git 提交者姓名") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = gitEmail,
                            onValueChange = { gitEmail = it.trim() },
                            label = { Text("Git 提交者邮箱") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GaliaisTextField(
                                value = gitBranch,
                                onValueChange = { gitBranch = it.trim() },
                                label = { Text("默认分支名") },
                                placeholder = { Text("main") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.weight(1f),
                            )
                            GaliaisTextField(
                                value = gitAutoCrlf,
                                onValueChange = { gitAutoCrlf = it.trim() },
                                label = { Text("core.autocrlf") },
                                placeholder = { Text("input / false") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), background = G.surfaceSubtle) {
                            SettingsToggleRow(
                                title = "自动签名提交（commit.gpgsign）",
                                subtitle = "支持 SSH 公钥或 OpenPGP 签名 GitHub Verified 提交",
                                checked = gitCommitGpgSign == "true",
                                onCheckedChange = { gitCommitGpgSign = if (it) "true" else "" },
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SelectableChip("签名格式：默认", selected = gitGpgFormat.isBlank(), onClick = { gitGpgFormat = "" })
                            SelectableChip("SSH 签名", selected = gitGpgFormat == "ssh", onClick = { gitGpgFormat = "ssh" })
                            SelectableChip("OpenPGP", selected = gitGpgFormat == "openpgp", onClick = { gitGpgFormat = "openpgp" })
                        }
                        GaliaisTextField(
                            value = gitSigningKey,
                            onValueChange = { gitSigningKey = it.trim() },
                            label = { Text("签名密钥（user.signingkey）") },
                            placeholder = { Text("~/.ssh/id_ed25519.pub 或 GPG Key ID") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        shellError?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            PrimaryPillButton(if (shellSaving) "正在保存" else "保存并同步", enabled = runtime.ready && !shellSaving, onClick = {
                                shellSaving = true
                                shellError = null
                                scope.launch {
                                try {
                                val paths = extraPathsText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                                val aliases = aliasesText.lineSequence().mapNotNull { line ->
                                    val t = line.trim()
                                    val eq = t.indexOf('=')
                                    if (t.isEmpty() || t.startsWith("#")) null
                                    else {
                                        require(eq > 0) { "别名格式应为 name=command" }
                                        ShellAlias(t.substring(0, eq).trim(), t.substring(eq + 1).trim())
                                    }
                                }.toList()
                                app.envSsh.updateShellAndGit(
                                    extraPaths = paths,
                                    aliases = aliases,
                                    shellSnippet = shellSnippet,
                                    git = GitIdentityConfig(
                                        userName = gitName.trim(),
                                        userEmail = gitEmail.trim(),
                                        defaultBranch = gitBranch.trim(),
                                        autoCrlf = gitAutoCrlf.trim(),
                                        signingKey = gitSigningKey.trim(),
                                        gpgFormat = gitGpgFormat.trim(),
                                        commitGpgSign = gitCommitGpgSign.trim(),
                                    ),
                                )
                                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                                catch (e: Exception) { shellError = e.message ?: "保存失败，请重试" }
                                finally { shellSaving = false }
                                }
                            })
                        }
                    }
                }
            }

            else -> {
                SectionLabel("选择工作区项目编辑 .env 文件")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    projectPaths.forEach { p ->
                        SelectableChip(
                            text = p.substringAfterLast('/').ifBlank { p },
                            selected = selectedDotEnvCwd == p,
                            onClick = { if (p != selectedDotEnvCwd && !dotEnvSaving) requestDotEnvRead(p) },
                        )
                    }
                }
                CrispCard(padding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("$selectedDotEnvCwd/.env", style = SolTextRole.Code.style(), color = G.inkMuted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TagPill(if (dotEnvExists) "已存在" else "新建", fg = if (dotEnvExists) G.success else G.inkMuted, bg = if (dotEnvExists) G.successTint else G.surfaceSubtle)
                            TagPill("重新读取", fg = G.accent, bg = G.accentContainer,
                                onClick = if (runtime.ready && !dotEnvLoading && !dotEnvSaving) ({ requestDotEnvRead(selectedDotEnvCwd) }) else null)
                        }
                        if (!runtime.ready) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    if (runtime.busy) "正在启动本地运行环境，就绪后自动读取 .env…" else "启动本地运行环境后即可直接读写工作区 .env 文件。",
                                    style = SolTheme.typography.bodySmall,
                                    color = G.warning,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!runtime.busy && runtime.bound) {
                                    TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                                }
                            }
                        } else {
                            dotEnvError?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
                            GaliaisTextField(
                                value = dotEnvContent,
                                onValueChange = { dotEnvContent = it },
                                enabled = !dotEnvLoading && !dotEnvSaving && dotEnvLoadedCwd == selectedDotEnvCwd,
                                label = { Text(if (dotEnvLoading) "正在读取 .env" else ".env 内容") },
                                placeholder = { Text("API_BASE_URL=https://...\nPORT=3000") },
                                minLines = 7,
                                maxLines = 16,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PrimaryPillButton(
                                    text = if (dotEnvSaving) "保存中…" else "保存 .env",
                                    enabled = !dotEnvSaving && dotEnvLoadedCwd == selectedDotEnvCwd && dotEnvRevision != null,
                                    onClick = {
                                        val savingCwd = dotEnvLoadedCwd ?: return@PrimaryPillButton
                                        val revision = dotEnvRevision ?: return@PrimaryPillButton
                                        val content = dotEnvContent
                                        dotEnvSaving = true
                                        scope.launch {
                                            try {
                                                val nextRevision = app.envSsh.writeProjectDotEnv(savingCwd, content, revision)
                                                if (dotEnvLoadedCwd == savingCwd) {
                                                    dotEnvExists = true
                                                    dotEnvRevision = nextRevision
                                                    dotEnvOriginal = content
                                                    dotEnvError = null
                                                }
                                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                                throw cancel
                                            } catch (e: Exception) {
                                                dotEnvError = "保存失败：${e.message}"
                                            } finally {
                                                dotEnvSaving = false
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                SecondaryPillButton(
                                    text = "导入到托管变量",
                                    enabled = !dotEnvSaving && dotEnvLoadedCwd == selectedDotEnvCwd && dotEnvContent.isNotBlank(),
                                    onClick = {
                                        runCatching {
                                            app.envSsh.importDotEnv(dotEnvContent, scopeTag = "project:$selectedDotEnvCwd")
                                        }.onSuccess { count ->
                                            if (count == 0) app.conversations.notify("未解析到有效 KEY=VALUE 行")
                                        }.onFailure { err ->
                                            app.conversations.notify("导入失败：${err.message ?: "格式无效"}")
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
                    }
                }
            }
        }
    }

    deletingVar?.let { target ->
        GaliaisConfirmDialog(
            title = "删除环境变量？",
            message = "将删除变量「${target.key}」${if (target.secret) "及其加密保存的 Secret 值" else ""}，不会影响已有运行中进程。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.envSsh.deleteEnvVar(target.id)
                deletingVar = null
            },
            onDismiss = { deletingVar = null },
        )
    }

    pendingDotEnvRead?.let { target ->
        GaliaisConfirmDialog(
            title = "放弃未保存的修改？",
            message = "将重新读取所选项目的 .env 文件，当前未保存改动会丢失。",
            confirmText = "重新读取",
            danger = true,
            onConfirm = {
                pendingDotEnvRead = null
                selectedDotEnvCwd = target
                dotEnvReload++
            },
            onDismiss = { pendingDotEnvRead = null },
        )
    }

    duplicatingVar?.let { source ->
        val candidateScopes = remember(source, projectPaths, envConfig.vars) {
            (listOf("global") + projectPaths.map { "project:$it" }).filter { s ->
                s != source.scope && envConfig.vars.none { it.key == source.key && it.scope == s }
            }
        }
        GaliaisAlertDialog(
            onDismissRequest = { duplicatingVar = null },
            title = "复制 ${source.key} 到其他范围",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (candidateScopes.isEmpty()) {
                        Text("所有可选范围均已包含同名变量。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        Text("选择目标生效范围（加密 Secret 将安全克隆到新范围）：", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            candidateScopes.forEach { target ->
                                val label = if (target == "global") "全局生效" else target.removePrefix("project:").substringAfterLast('/').ifBlank { target }
                                SolButton(
                                    text = label,
                                    leadingIcon = GaliaisIcons.Copy,
                                    variant = SolButtonVariant.Tonal,
                                    size = SolSize.Xs,
                                    onClick = {
                                        runCatching { app.envSsh.duplicateEnvVar(source, target) }
                                            .onFailure { app.conversations.notify(it.message ?: "复制失败") }
                                        duplicatingVar = null
                                    },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { CompactActionButton(text = "关闭", ghost = true, onClick = { duplicatingVar = null }) },
        )
    }

    if (creatingVar || editingVar != null) {
        val defaultEditorScope = scopeFilter.takeIf { it == "global" || it.startsWith("project:") } ?: "global"
        EnvVarEditorSheet(
            app = app,
            existingVars = envConfig.vars,
            initial = editingVar,
            projectPaths = projectPaths,
            defaultScope = defaultEditorScope,
            onDuplicate = editingVar?.let { target -> { editingVar = null; duplicatingVar = target } },
            onDismiss = { creatingVar = false; editingVar = null },
        )
    }
    if (showImportDotEnv) {
        val defaultImportScope = scopeFilter.takeIf { it == "global" || it.startsWith("project:") } ?: "global"
        DotEnvImportDialog(
            existingVars = envConfig.vars,
            projectPaths = projectPaths,
            defaultScope = defaultImportScope,
            trustedLocalFiles = trustedLocalFiles,
            onDismiss = { showImportDotEnv = false },
            onImport = { raw, scopeTag, autoSecret ->
                val n = app.envSsh.importDotEnv(raw, scopeTag, autoSecret)
                require(n > 0) { "未找到环境变量" }
                showImportDotEnv = false
            },
            onImportLocalFiles = if (runtime.ready && trustedLocalFiles.isNotEmpty()) { scopeTag, autoSecret ->
                importingLocal = true
                showImportDotEnv = false
                scope.launch {
                    try {
                        app.envSsh.importLocalEnvFiles(trustedLocalFiles.map { it.path }, scopeTag, autoSecret)
                        discoveryReload++
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("导入本机配置失败：${e.message ?: "请重试"}")
                    } finally {
                        importingLocal = false
                    }
                }
            } else null,
        )
    }
    if (showSnapshot) {
        RuntimeEnvSnapshotSheet(
            app = app,
            projectPaths = projectPaths,
            initialCwd = settings.defaultCwd,
            onDismiss = { showSnapshot = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun LocalEnvDiscoveryBanner(
    unmanagedFiles: List<LocalEnvFileDiscovery>,
    untrustedFiles: List<LocalEnvFileDiscovery>,
    managedGlobalKeys: Set<String>,
    importing: Boolean,
    onImportAll: () -> Unit,
) {
    CrispCard(
        padding = PaddingValues(12.dp),
        background = if (unmanagedFiles.isNotEmpty()) G.accentContainer else G.warningTint,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (unmanagedFiles.isNotEmpty()) {
                val unmanagedVars = remember(unmanagedFiles, managedGlobalKeys) {
                    unmanagedFiles.flatMap { f ->
                        f.vars.filter { !it.alreadyManaged && it.key !in managedGlobalKeys }.map { f.name to it.key }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SolIcon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("发现本机私有配置（已自动全局生效）", style = SolTheme.typography.labelLarge, color = G.ink)
                        Text(
                            unmanagedFiles.joinToString("、") { it.name } + " · " + unmanagedVars.joinToString(" · ") { it.second },
                            style = SolTextRole.CodeCaption.style(),
                            color = G.inkMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    PrimaryPillButton(
                        text = if (importing) "导入中…" else "一键加密导入全局",
                        enabled = !importing,
                        onClick = onImportAll,
                    )
                }
            }
            if (untrustedFiles.isNotEmpty()) {
                untrustedFiles.forEach { bad ->
                    val reasonText = when (bad.reason) {
                        "permissions_too_open" -> "权限过宽，请执行 chmod 600 后生效"
                        "symlink_refused" -> "拒绝加载符号链接文件"
                        "owner_mismatch" -> "文件属主不匹配"
                        "file_too_large" -> "文件超过 64 KB 上限"
                        else -> "未通过安全校验（${bad.reason}）"
                    }
                    Text(
                        "已忽略 ${bad.name}：$reasonText",
                        style = SolTheme.typography.labelSmall,
                        color = G.warning,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun EnvVarEditorSheet(
    app: GaliaisApplication,
    existingVars: List<EnvVarEntry>,
    initial: EnvVarEntry?,
    projectPaths: List<String>,
    defaultScope: String,
    onDuplicate: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var key by remember { mutableStateOf(initial?.key ?: "") }
    var value by remember { mutableStateOf(if (initial?.secret == true) "" else (initial?.value ?: "")) }
    var secret by remember { mutableStateOf(initial?.secret ?: false) }
    var revealSecret by remember { mutableStateOf(false) }
    var clearSecret by remember { mutableStateOf(false) }
    var scopeTag by remember { mutableStateOf(initial?.scope ?: defaultScope) }
    var note by remember { mutableStateOf(initial?.note ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    val mirrorPartner = remember(key) { envVarMirrorPartner(key) }
    var syncMirror by remember(initial?.id, mirrorPartner, scopeTag) {
        mutableStateOf(
            mirrorPartner != null && initial == null && existingVars.none { it.key == mirrorPartner && it.scope == scopeTag },
        )
    }
    val sensitiveSuggestion = remember(key, secret) { !secret && key.isNotBlank() && isSensitiveEnvKey(key) }
    val refs = remember(value, secret) { findEnvVarReferences(value, secret = secret) }
    val refIssues = remember(existingVars, initial?.id, key, value, scopeTag, secret) {
        detectEnvReferenceIssues(existingVars, initial?.id, key, value, scopeTag, secret)
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (initial == null) "添加环境变量" else "编辑环境变量 · ${initial.key}",
                    style = SolTheme.typography.titleLarge,
                    color = G.ink,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (onDuplicate != null && projectPaths.isNotEmpty()) {
                    CompactActionButton("复制到其他范围", tonal = true, onClick = onDuplicate)
                }
            }
            GaliaisTextField(
                value = key,
                onValueChange = { key = it.trim() },
                label = { Text("变量名") },
                placeholder = { Text("GITHUB_TOKEN") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            GaliaisTextField(
                value = value,
                onValueChange = { value = it },
                label = {
                    Text(
                        if (secret && initial != null && app.envSsh.hasEnvSecret(initial.id)) "新密钥，留空不变"
                        else if (secret) "密钥值"
                        else "变量值（支持 \${VAR} 引用与 ~/ 路径）",
                    )
                },
                visualTransformation = if (secret && !revealSecret) PasswordVisualTransformation() else VisualTransformation.None,
                trailingIcon = if (secret) {
                    {
                        IconButton(onClick = { revealSecret = !revealSecret }, modifier = Modifier.size(34.dp)) {
                            SolIcon(
                                if (revealSecret) GaliaisIcons.EyeOff else GaliaisIcons.Eye,
                                contentDescription = if (revealSecret) "隐藏密钥" else "显示密钥",
                                tint = G.inkMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else null,
                singleLine = !value.contains('\n'),
                maxLines = 4,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            if (sensitiveSuggestion) {
                CrispCard(padding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), background = G.warningTint) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("检测到敏感键名，建议开启加密存储", style = SolTheme.typography.labelSmall, color = G.warning, modifier = Modifier.weight(1f))
                        CompactActionButton("开启加密", tonal = true, onClick = { secret = true })
                    }
                }
            }
            if (refs.isNotEmpty() && refIssues.isEmpty()) {
                Text(
                    "运行时自动展开引用：${refs.joinToString("、") { "\${$it}" }}",
                    style = SolTheme.typography.labelSmall,
                    color = G.accent,
                )
            }
            refIssues.forEach { issue ->
                Text(issue, style = SolTheme.typography.labelSmall, color = G.warning)
            }
            CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalSpacing = 8.dp) {
                SettingsToggleRow(
                    title = "加密存储",
                    subtitle = "Android Keystore 加密，仅内存同步全引擎，不落盘不导出",
                    checked = secret,
                    onCheckedChange = { secret = it },
                )
                if (mirrorPartner != null) {
                    Hairline()
                    SettingsToggleRow(
                        title = "同时同步 $mirrorPartner",
                        subtitle = "让 gh CLI、Git、MCP 与所有引擎共享同一份凭证",
                        checked = syncMirror,
                        onCheckedChange = { syncMirror = it },
                    )
                }
                if (secret && initial?.secret == true && app.envSsh.hasEnvSecret(initial.id)) {
                    Hairline()
                    SettingsToggleRow(
                        title = "清除已保存的敏感值",
                        subtitle = "",
                        checked = clearSecret,
                        onCheckedChange = { clearSecret = it; if (it) value = "" },
                    )
                }
            }
            Text("生效范围", style = SolTheme.typography.labelMedium, color = G.inkMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectableChip("全局生效", selected = scopeTag == "global", onClick = { scopeTag = "global" })
                projectPaths.forEach { p ->
                    val tag = "project:$p"
                    SelectableChip(p.substringAfterLast('/').ifBlank { p }, selected = scopeTag == tag, onClick = { scopeTag = tag })
                }
            }
            GaliaisTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("备注") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SecondaryPillButton("取消", onClick = onDismiss)
                Spacer(Modifier.size(8.dp))
                PrimaryPillButton("保存", onClick = {
                    val cleanKey = key.trim()
                    if (!Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$").matches(cleanKey)) {
                        error = "变量名须以字母或下划线开头，仅含字母、数字与下划线"
                        return@PrimaryPillButton
                    }
                    val entry = EnvVarEntry(
                        id = initial?.id ?: newId().take(10),
                        key = cleanKey,
                        value = if (secret) "" else value,
                        secret = secret,
                        enabled = initial?.enabled ?: true,
                        scope = scopeTag,
                        note = note.trim(),
                    )
                    try {
                        app.envSsh.upsertEnvVar(
                            entry = entry,
                            secretPlain = if (clearSecret) "" else value.takeIf { secret && it.isNotEmpty() },
                            mirrorKey = mirrorPartner.takeIf { syncMirror },
                        )
                        onDismiss()
                    } catch (e: Exception) { error = e.message ?: "保存失败" }
                })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun DotEnvImportDialog(
    existingVars: List<EnvVarEntry>,
    projectPaths: List<String>,
    defaultScope: String,
    trustedLocalFiles: List<LocalEnvFileDiscovery>,
    onDismiss: () -> Unit,
    onImport: (raw: String, scopeTag: String, autoSecret: Boolean) -> Unit,
    onImportLocalFiles: ((scopeTag: String, autoSecret: Boolean) -> Unit)? = null,
) {
    var raw by remember { mutableStateOf("") }
    var scopeTag by remember { mutableStateOf(defaultScope) }
    var autoSecret by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    val preview = remember(raw, existingVars, scopeTag, autoSecret) {
        previewDotEnvImport(raw, existingVars, scopeTag, autoSecret)
    }

    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "批量导入 .env 变量",
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip("全局", selected = scopeTag == "global", onClick = { scopeTag = "global" })
                    projectPaths.take(4).forEach { p ->
                        val tag = "project:$p"
                        SelectableChip(p.substringAfterLast('/').ifBlank { p }, selected = scopeTag == tag, onClick = { scopeTag = tag })
                    }
                }
                if (trustedLocalFiles.isNotEmpty() && onImportLocalFiles != null) {
                    SolButton(
                        text = "直接导入本机私有配置（${trustedLocalFiles.joinToString("、") { it.name }}）",
                        leadingIcon = GaliaisIcons.ShieldCheck,
                        variant = SolButtonVariant.Tonal,
                        size = SolSize.Xs,
                        onClick = { onImportLocalFiles(scopeTag, autoSecret) },
                    )
                }
                GaliaisTextField(
                    value = raw,
                    onValueChange = { raw = it; error = null },
                    label = { Text("粘贴 KEY=VALUE 文本") },
                    placeholder = { Text("OPENAI_BASE_URL=https://...\nGITHUB_TOKEN=ghp_xxx") },
                    minLines = 5,
                    maxLines = 10,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (preview.error != null) {
                    Text(preview.error, style = SolTheme.typography.labelSmall, color = G.danger)
                } else if (preview.total > 0) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TagPill("新增 ${preview.added}", fg = G.success, bg = G.successTint)
                        if (preview.updated > 0) TagPill("更新 ${preview.updated}", fg = G.accent, bg = G.accentContainer)
                        if (preview.secretCount > 0) TagPill("自动加密 ${preview.secretCount}", fg = G.warning, bg = G.warningTint)
                    }
                }
                CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    SettingsToggleRow(
                        title = "敏感键自动加密",
                        subtitle = "含 TOKEN / SECRET / KEY / PASSWORD / DATABASE_URL 时自动加密",
                        checked = autoSecret,
                        onCheckedChange = { autoSecret = it },
                    )
                }
                error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
            }
        },
        confirmButton = {
            CompactActionButton(
                text = if (preview.total > 0) "导入 ${preview.total} 项" else "导入",
                primary = true,
                enabled = preview.error == null,
                onClick = {
                    try { onImport(raw, scopeTag, autoSecret) }
                    catch (e: Exception) { error = e.message ?: "导入失败" }
                },
            )
        },
        dismissButton = {
            CompactActionButton(text = "取消", ghost = true, onClick = onDismiss)
        },
    )
}

private fun envSourceLabel(source: String): String = when (source) {
    "global" -> "全局"
    "project" -> "项目"
    "local_file" -> "本机文件"
    "toolchain" -> "工具链"
    "user" -> "自定义"
    else -> "系统"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun RuntimeEnvSnapshotSheet(
    app: GaliaisApplication,
    projectPaths: List<String>,
    initialCwd: String,
    onDismiss: () -> Unit,
) {
    var selectedCwd by remember { mutableStateOf(initialCwd) }
    var snapshot by remember { mutableStateOf<RuntimeEnvSnapshotResult?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf("env") }
    var sourceFilter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(selectedCwd) {
        loading = true
        error = null
        try {
            snapshot = app.envSsh.fetchRuntimeEnvSnapshotDetailed(selectedCwd)
        } catch (e: Exception) {
            error = e.message ?: "读取运行时环境失败"
        } finally {
            loading = false
        }
    }

    val entries = snapshot?.entries.orEmpty()
    val pathEntries = snapshot?.pathEntries.orEmpty()
    val summary = snapshot?.summary
    val missingPathCount = remember(pathEntries) { pathEntries.count { !it.exists } }

    val filteredEnv = remember(entries, sourceFilter, query) {
        val q = query.trim().lowercase()
        entries.filter { item ->
            val srcMatch = sourceFilter == "all" || item.source == sourceFilter
            srcMatch && (q.isEmpty() || item.key.lowercase().contains(q) || item.value.lowercase().contains(q) || item.sourceDetail.lowercase().contains(q))
        }
    }
    val filteredPaths = remember(pathEntries, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) pathEntries else pathEntries.filter { it.dir.lowercase().contains(q) }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("运行时环境诊断 · 已脱敏", style = SolTheme.typography.titleMedium, color = G.ink)
                summary?.let { s ->
                    Text(
                        "共 ${s.total} 项 · 托管 ${s.global + s.project} · 本机 ${s.localFile} · 工具链 ${s.toolchain} · 脱敏 ${s.secretCount}" +
                            if (missingPathCount > 0) " · PATH 缺失 $missingPathCount" else "",
                        style = SolTheme.typography.labelSmall,
                        color = if (missingPathCount > 0) G.warning else G.inkMuted,
                    )
                }
            }
            if (projectPaths.size > 1) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    projectPaths.forEach { p ->
                        SelectableChip(p.substringAfterLast('/').ifBlank { p }, selected = selectedCwd == p, onClick = { selectedCwd = p })
                    }
                }
            }
            SegmentedPillBar(
                options = listOf(
                    "env" to "生效变量 · ${entries.size}",
                    "path" to "PATH 诊断 · ${pathEntries.size}",
                ),
                selected = tab,
                onSelect = { tab = it },
            )
            if (tab == "env" && summary != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectableChip("全部", selected = sourceFilter == "all", onClick = { sourceFilter = "all" })
                    if (summary.global > 0) SelectableChip("全局 · ${summary.global}", selected = sourceFilter == "global", onClick = { sourceFilter = "global" })
                    if (summary.project > 0) SelectableChip("项目 · ${summary.project}", selected = sourceFilter == "project", onClick = { sourceFilter = "project" })
                    if (summary.localFile > 0) SelectableChip("本机文件 · ${summary.localFile}", selected = sourceFilter == "local_file", onClick = { sourceFilter = "local_file" })
                    if (summary.toolchain > 0) SelectableChip("工具链 · ${summary.toolchain}", selected = sourceFilter == "toolchain", onClick = { sourceFilter = "toolchain" })
                    if (summary.system > 0) SelectableChip("系统 · ${summary.system}", selected = sourceFilter == "system", onClick = { sourceFilter = "system" })
                }
            }
            SearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = if (tab == "env") "搜索变量名、值或来源…" else "搜索 PATH 目录…",
            )
            HeaderProgressSlot(loading)
            error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
            if (loading) {
                Text("正在读取生效环境变量与 PATH…", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else if (tab == "env") {
                if (filteredEnv.isEmpty()) {
                    Text("没有匹配的变量。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp, max = 420.dp),
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filteredEnv, key = { it.key }, contentType = { "runtime-env" }) { item ->
                            val (srcFg, srcBg) = when (item.source) {
                                "global" -> G.accent to G.accentContainer
                                "project" -> G.success to G.successTint
                                "local_file" -> G.warning to G.warningTint
                                else -> G.inkMuted to G.surfaceSubtle
                            }
                            CrispCard(padding = PaddingValues(horizontal = 11.dp, vertical = 8.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(
                                            item.key,
                                            style = SolTextRole.Code.style(),
                                            fontWeight = FontWeight.SemiBold,
                                            color = G.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TagPill(envSourceLabel(item.source), fg = srcFg, bg = srcBg)
                                        if (item.overridden) {
                                            TagPill("覆盖 ${envSourceLabel(item.overriddenFrom)}", fg = G.accent, bg = G.accentContainer)
                                        }
                                        if (item.masked) TagPill("已脱敏", fg = G.warning, bg = G.warningTint)
                                    }
                                    Text(item.value, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    if (item.sourceDetail.isNotBlank() && item.source != "system") {
                                        Text("来源：${item.sourceDetail}", style = SolTheme.typography.labelSmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (filteredPaths.isEmpty()) {
                    Text("没有匹配的 PATH 目录。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp, max = 420.dp),
                        contentPadding = PaddingValues(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filteredPaths.indices.toList(), key = { idx -> "${idx}:${filteredPaths[idx].dir}" }, contentType = { "runtime-path" }) { idx ->
                            val item = filteredPaths[idx]
                            CrispCard(padding = PaddingValues(horizontal = 11.dp, vertical = 8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("#${idx + 1}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                                    Text(
                                        item.dir,
                                        style = SolTextRole.Code.style(),
                                        color = if (item.exists) G.ink else G.danger,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TagPill(envSourceLabel(item.source), fg = G.inkMuted, bg = G.surfaceSubtle)
                                    TagPill(
                                        if (item.exists) "存在" else "缺失",
                                        fg = if (item.exists) G.success else G.danger,
                                        bg = if (item.exists) G.successTint else G.dangerTint,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
