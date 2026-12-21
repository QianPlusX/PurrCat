package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.shape.CircleShape

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.engine.setClaudeAlwaysTrust
import com.galiais.agent.engine.AgentAuthState
import com.galiais.agent.engine.ClaudeAgentSummary
import com.galiais.agent.engine.CliAuthStatus
import com.galiais.agent.engine.CodexAccountSessionsSnapshot
import com.galiais.agent.engine.CodexHookSummary
import com.galiais.agent.engine.CodexPluginSummary
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ExperimentalFeatureItem
import com.galiais.agent.engine.McpServerSummary
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ParsedProviderDraft
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderBalanceSnapshot
import com.galiais.agent.engine.ProviderHealthSnapshot
import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.RoutingGroup
import com.galiais.agent.engine.RoutingTarget
import com.galiais.agent.engine.SkillSummary
import com.galiais.agent.engine.WEB_SEARCH_APIS
import com.galiais.agent.engine.buildProviderShareUri
import com.galiais.agent.engine.exportProvidersBundleJson
import com.galiais.agent.engine.newProviderId
import com.galiais.agent.engine.parseModelCatalogCapabilities
import com.galiais.agent.engine.parsePastedProvider
import com.galiais.agent.engine.parseProvidersBundleJson
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.str
import com.galiais.agent.engine.reasoningEfforts
import com.galiais.agent.engine.selectedModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch


private val claudeAliases = listOf(
    ModelOption("sonnet", "Sonnet"),
    ModelOption("sonnet[1m]", "Sonnet 1M"),
    ModelOption("opus", "Opus"),
    ModelOption("opus[1m]", "Opus 1M"),
    ModelOption("haiku", "Haiku"),
    ModelOption("fable", "Fable"),
)


@Composable
private fun AgentInstallSettings(app: GaliaisApplication, id: String, title: String, snackbar: SnackbarHostState, onBack: () -> Unit) {
    SubPageScaffold(title = "$title 设置", onBack = onBack, snackbar = snackbar) {
        CrispCard(verticalSpacing = SolSpacing.Sm) {
            Text("安装并加载 $title 后可配置账号和模型。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            CliUpdateControls(app, id)
        }
    }
}

/** Codex 设置专属设置子页面。 */
@Composable
fun CodexSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenExtensions: (() -> Unit)? = null,
    onOpenComputerUse: (() -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    if (runtime.ready && runtime.engineInfo?.has("codex") != true) {
        AgentInstallSettings(app, "codex", "Codex", snackbar, onBack)
        return
    }
    val settings by app.settings.state.collectAsState()
    val accountVersion by app.conversations.codex.accountVersion.collectAsState()
    val loginFlow by app.conversations.codex.loginFlow.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    var account by remember { mutableStateOf<String?>(null) }
    var accountSessionsSnapshot by remember { mutableStateOf(CodexAccountSessionsSnapshot()) }
    val accountSessions = accountSessionsSnapshot.sessions
    var codexModels by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var mcpServers by remember { mutableStateOf<List<McpServerSummary>>(emptyList()) }
    var skills by remember { mutableStateOf<List<SkillSummary>>(emptyList()) }
    var nativeHooks by remember { mutableStateOf<List<CodexHookSummary>>(emptyList()) }
    var nativePlugins by remember { mutableStateOf<List<CodexPluginSummary>>(emptyList()) }
    var codexApps by remember { mutableStateOf<List<com.galiais.agent.engine.CodexAppSummary>>(emptyList()) }
    var inspectingPluginDetail by remember { mutableStateOf<com.galiais.agent.engine.CodexPluginDetail?>(null) }
    var addMarketplaceDialog by remember { mutableStateOf(false) }
    var pluginActionBusy by remember { mutableStateOf<String?>(null) }
    var rateLimits by remember { mutableStateOf<List<RateLimitSummary>>(emptyList()) }
    var expFeatures by remember { mutableStateOf<List<ExperimentalFeatureItem>>(emptyList()) }
    val reloads by app.conversations.cliUpdates.reloads.collectAsState()
    val reload = reloads["codex"]
    val reloadingMcp = reload?.pending == true
    val waitingForReload = reload?.phase == com.galiais.agent.engine.ReloadPhase.Waiting
    var codexKey by remember { mutableStateOf("") }

    fun report(action: String, block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { app.conversations.notify("$action：${e.message}") }
    }

    val navSettled = rememberNavTransitionSettled(key = "codex-settings")

    LaunchedEffect(runtime.ready, accountVersion, navSettled, reload?.phase) {
        if (reloadingMcp) return@LaunchedEffect
        if (!runtime.ready) {
            account = null; accountSessionsSnapshot = CodexAccountSessionsSnapshot(); mcpServers = emptyList(); skills = emptyList()
            nativeHooks = emptyList(); nativePlugins = emptyList(); codexApps = emptyList(); rateLimits = emptyList(); expFeatures = emptyList()
            return@LaunchedEffect
        }
        if (!navSettled) return@LaunchedEffect
        coroutineScope {
            val accDef = async {
                try {
                    val result = app.conversations.codex.account()
                    val value = result.optJSONObject("account")
                    when (value?.cleanStr("type")) {
                        null -> if (result.optBoolean("requiresOpenaiAuth")) "未登录" else "无需登录"
                        "apiKey" -> "已使用 API Key 登录"
                        "chatgpt" -> "ChatGPT 账号" + (value.cleanStr("email")?.let { " · $it" } ?: "")
                        else -> value.cleanStr("type") ?: "已登录"
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) { "读取失败：${e.message}" }
            }
            val sessionsDef = async { try { app.conversations.codex.accountSessionsSnapshot() } catch (_: Exception) { CodexAccountSessionsSnapshot() } }
            val mcpDef = async { try { app.conversations.codex.mcpServers() } catch (_: Exception) { emptyList() } }
            val skillsDef = async { try { app.conversations.codex.skills(settings.defaultCwd) } catch (_: Exception) { emptyList() } }
            val hooksDef = async { try { app.conversations.codex.listHooks() } catch (_: Exception) { emptyList() } }
            val pluginsDef = async { try { app.conversations.codex.listNativePlugins(settings.defaultCwd) } catch (_: Exception) { emptyList() } }
            val appsDef = async { try { app.conversations.codex.listApps() } catch (_: Exception) { emptyList() } }
            val limitsDef = async { try { app.conversations.codex.rateLimits() } catch (_: Exception) { emptyList() } }
            val expDef = async { try { app.conversations.codex.experimentalFeatures() } catch (_: Exception) { emptyList() } }
            kotlinx.coroutines.joinAll(accDef, sessionsDef, mcpDef, skillsDef, hooksDef, pluginsDef, appsDef, limitsDef, expDef)
            account = accDef.await()
            accountSessionsSnapshot = sessionsDef.await()
            mcpServers = mcpDef.await()
            skills = skillsDef.await()
            nativeHooks = hooksDef.await()
            nativePlugins = pluginsDef.await()
            codexApps = appsDef.await()
            rateLimits = limitsDef.await()
            expFeatures = expDef.await()
        }
        val accText = account
        if (accText != null && accText != "未登录" && !accText.startsWith("读取失败") && loginFlow?.running != true) {
            runCatching { app.conversations.codex.accountSessionsSnapshot(refreshWorkspaceMetadata = true) }
                .getOrNull()
                ?.takeIf { it.sessions.isNotEmpty() || it.supportsChatgptAccountSwitching }
                ?.let { accountSessionsSnapshot = it }
        }
    }

    val codexProvider = settings.provider(settings.codexProviderId)
    var codexLoading by remember { mutableStateOf(false) }
    var codexPendingPoolLogin by remember { mutableStateOf(false) }
    var showCodexOfficialAuth by remember { mutableStateOf(false) }
    LaunchedEffect(runtime.ready, settings.codexProviderId, settings.provider(settings.codexProviderId), accountVersion, navSettled) {
        if (!runtime.ready) { codexModels = emptyList(); return@LaunchedEffect }
        if (!navSettled) return@LaunchedEffect
        codexLoading = true
        try { codexModels = app.conversations.codex.models(null) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { app.conversations.notify("读取 Codex 模型选项失败：${error.message}") }
        finally { codexLoading = false }
    }
    val codexModelOption = codexModels.selectedModel(settings.codexModel ?: codexProvider?.models?.firstOrNull())

    SubPageScaffold(
        title = "Codex 设置",
        onBack = onBack,
        snackbar = snackbar,
        loading = codexLoading,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
        ) {
        item(key = "codex-header") {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentAppIcon(engine = EngineKind.CODEX, size = 42.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("OpenAI Codex CLI", style = SolTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("配置模型、审批和工具", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
        }
        item(key = "codex-cli-update") { CrispCard { CliUpdateControls(app, "codex") } }
        item(key = "codex-config-entry") { AgentConfigurationEntry(app, "codex") }
        item(key = "codex-model-efforts") { ProviderModelEffortsCard(app, "codex") }
        item(key = "codex-account-pool") {
        AgentMultiAccountPoolCard(
            app = app,
            agentId = "codex",
            refreshTrigger = accountVersion,
            onAccountChanged = { app.conversations.codex.notifyAccountChanged() },
            onPendingSwitchChanged = { codexPendingPoolLogin = it },
        )
        }
        item(key = "codex-model-section") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("模型与接入方式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderPickerRow("默认服务商", settings.codexProviderId, "OpenAI", settings.allSelectableProviders()) { app.settings.setCodexProvider(it) }
                Hairline()
                if (codexProvider != null) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.codexTint) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (codexPendingPoolLogin) "正在新增官方隔离账号，请在下方完成登录（当前服务商保持不变）。"
                                else "使用「${codexProvider.name}」，无需登录 OpenAI。",
                                style = SolTheme.typography.bodySmall,
                                color = G.codex,
                                modifier = Modifier.weight(1f),
                            )
                            if (!codexPendingPoolLogin) {
                                CompactActionButton(
                                    text = if (showCodexOfficialAuth) "收起登录" else "官方登录",
                                    onClick = { showCodexOfficialAuth = !showCodexOfficialAuth },
                                )
                            }
                        }
                    }
                    val options = codexModels.ifEmpty { codexProvider.models.map { ModelOption(it, it) } }
                    ModelPickerRow("默认模型", settings.codexModel ?: codexProvider.models.firstOrNull(), options, allowDefault = false) { app.settings.setCodexModel(it) }
                    if (options.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("该服务商尚未配置模型。", style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                            TagPill("管理服务商", fg = G.accent, bg = G.accentContainer, onClick = onOpenProviders)
                        }
                    }
                }
                if (codexProvider == null || codexPendingPoolLogin || showCodexOfficialAuth || loginFlow?.running == true) {
                    if (codexProvider != null) Hairline()
                    val codexLoggedIn = account != null && account != "未登录" && !account!!.startsWith("读取失败")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("账号：${account ?: if (runtime.busy) "运行环境启动中…" else "运行环境未就绪"}", style = SolTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.weight(1f))
                        if (!runtime.ready && !runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        }
                        if (runtime.ready && codexLoggedIn) {
                            CompactActionButton(text = "退出登录", danger = true, onClick = {
                                report("退出失败") { app.conversations.codex.logout(); app.conversations.notify("已退出 Codex 账号") }
                            })
                        }
                    }
                    if (runtime.ready && (accountSessions.isNotEmpty() || (codexLoggedIn && accountSessionsSnapshot.supportsChatgptAccountSwitching))) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("已保存的账号会话 · ${accountSessions.size}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                accountSessions.forEach { sess ->
                                    val baseLabel = buildString {
                                        append(sess.email ?: sess.label)
                                        if (!sess.workspaceName.isNullOrBlank()) append(" · ${sess.workspaceName}")
                                        if (sess.isFedrampCompliantWorkspace) append(" · FedRAMP")
                                        if (sess.isDeactivated) append(" · 已停用")
                                        else if (sess.canAccessWithSession == false) append(" · 需重签")
                                    }
                                    val switchable = !sess.active && !sess.isDeactivated && loginFlow?.running != true
                                    TagPill(
                                        text = baseLabel + if (sess.active) " · 当前" else "",
                                        fg = when {
                                            sess.active -> G.onAccent
                                            sess.isDeactivated -> G.inkMuted
                                            else -> G.ink
                                        },
                                        bg = if (sess.active) G.codex else G.surfaceSubtle,
                                        border = if (sess.active) null else G.border,
                                        onClick = if (switchable) ({
                                            report("切换账号失败") {
                                                val authUrl = app.conversations.codex.switchAccountSession(sess.id, sess.accountId)
                                                if (!authUrl.isNullOrBlank()) {
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                                                    app.conversations.notify("请在浏览器中完成工作区 SSO 授权")
                                                } else {
                                                    app.conversations.notify("已切换 Codex 账号：$baseLabel")
                                                }
                                            }
                                        }) else null,
                                    )
                                }
                                if (accountSessionsSnapshot.supportsChatgptAccountSwitching) {
                                    TagPill(
                                        text = "+ 添加账号",
                                        fg = if (loginFlow?.running == true) G.inkMuted else G.codex,
                                        bg = if (loginFlow?.running == true) G.surfaceSubtle else G.codexTint,
                                        border = if (loginFlow?.running == true) G.border else G.codex.copy(alpha = 0.35f),
                                        onClick = if (loginFlow?.running != true) ({
                                            report("添加账号失败") {
                                                val authUrl = app.conversations.codex.addAccountSession(switchToAddedAccount = true)
                                                if (!authUrl.isNullOrBlank()) {
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                                                    app.conversations.notify("请在浏览器中登录要添加的 Codex 账号")
                                                } else {
                                                    app.conversations.notify("已发起 Codex 账号添加流程")
                                                }
                                            }
                                        }) else null,
                                    )
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = "设备码登录",
                            solid = true,
                            enabled = runtime.ready && loginFlow?.running != true,
                            onClick = {
                                report("启动设备码登录失败") {
                                    val flow = app.conversations.codex.startDeviceCodeLogin()
                                    if (!flow.userCode.isNullOrBlank()) {
                                        clipboard.setClipEntry(ClipData.newPlainText("deviceCode", flow.userCode).toClipEntry())
                                        app.conversations.notify("设备码 ${flow.userCode} 已复制，请打开验证页完成授权")
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(
                            text = "浏览器 OAuth",
                            enabled = runtime.ready && loginFlow?.running != true,
                            onClick = {
                                report("启动 OAuth 登录失败") {
                                    val flow = app.conversations.codex.startChatGptOAuthLogin()
                                    flow.authUrl?.let { url ->
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    loginFlow?.takeIf { it.running || it.error != null }?.let { flow ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(10.dp),
                            color = if (flow.error != null) G.dangerTint else G.codexTint,
                            border = BorderStroke(0.75.dp, if (flow.error != null) G.danger.copy(alpha = 0.35f) else G.codex.copy(alpha = 0.35f)),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        when {
                                            flow.error != null -> "授权失败：${flow.error}"
                                            flow.type == "chatgptDeviceCode" -> "等待设备码授权…"
                                            else -> "请在浏览器完成授权…"
                                        },
                                        style = SolTheme.typography.bodySmall,
                                        color = if (flow.error != null) G.danger else G.codex,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (!flow.running) {
                                        CompactActionButton(text = "关闭", onClick = { app.conversations.codex.dismissLoginError() })
                                    }
                                }
                                if (flow.running) {
                                    flow.userCode?.let { code ->
                                        Surface(shape = D.shape(8.dp), color = G.surface) {
                                            Row(
                                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                SelectionContainer(Modifier.weight(1f)) {
                                                    Text(code, style = SolTextRole.CodeHeading.style(), fontWeight = FontWeight.Bold, color = G.ink, letterSpacing = 1.5.sp)
                                                }
                                                CompactActionButton(text = "复制代码", tonal = true, onClick = {
                                                    scope.launch {
                                                        clipboard.setClipEntry(ClipData.newPlainText("deviceCode", code).toClipEntry())
                                                        app.conversations.notify("已复制设备码：$code")
                                                    }
                                                })
                                            }
                                        }
                                    }
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        flow.authUrl?.let { url ->
                                            PrimaryPillButton(
                                                text = if (flow.userCode != null) "复制并打开验证页" else "打开授权页面",
                                                solid = true,
                                                onClick = {
                                                    scope.launch {
                                                        flow.userCode?.let { clipboard.setClipEntry(ClipData.newPlainText("deviceCode", it).toClipEntry()) }
                                                    }
                                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                                },
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            flow.authUrl?.let { url ->
                                                SecondaryPillButton(
                                                    text = "复制链接",
                                                    onClick = {
                                                        scope.launch {
                                                            clipboard.setClipEntry(ClipData.newPlainText("authUrl", url).toClipEntry())
                                                            app.conversations.notify("已复制授权链接")
                                                        }
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            SecondaryPillButton(
                                                text = "取消登录",
                                                danger = true,
                                                onClick = {
                                                    report("取消登录失败") { app.conversations.codex.cancelLogin() }
                                                },
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Hairline()
                    Text("或使用 OpenAI API Key 登录", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    GaliaisTextField(
                        value = codexKey,
                        onValueChange = { codexKey = it.trim() },
                        label = { Text("OpenAI API Key") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PrimaryPillButton(
                        text = "用 Key 登录",
                        enabled = runtime.ready && codexKey.isNotBlank(),
                        onClick = {
                            val key = codexKey; codexKey = ""
                            report("Codex 登录失败") { app.conversations.codex.loginWithApiKey(key); app.conversations.notify("Codex 已登录") }
                        },
                    )
                    Text("订阅账号推荐设备码登录；API Key 仅保存在本机。", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                    if (codexProvider == null) {
                        ModelPickerRow("默认模型", settings.codexModel, codexModels) { app.settings.setCodexModel(it) }
                    }
                }
                val efforts = codexModelOption?.reasoningEfforts().orEmpty()
                var showCodexCustomEffort by remember { mutableStateOf(false) }
                var showCodexCustomTier by remember { mutableStateOf(false) }
                if (efforts.isNotEmpty() || settings.codexEffort != null) {
                    Hairline()
                    AgentOptionChips(
                        title = "默认推理强度",
                        icon = GaliaisIcons.Lightbulb,
                        options = listOf(null to "默认") + efforts.map { it to effortLabel(it) },
                        selected = settings.codexEffort,
                        enabled = true,
                        onManageCustom = if (codexProvider != null) ({ showCodexCustomEffort = true }) else null,
                        onSelect = app.settings::setCodexEffort,
                    )
                }
                val codexTiers = if (codexProvider != null) {
                    codexModelOption?.serviceTiers.orEmpty()
                } else {
                    com.galiais.agent.engine.mergeServiceTiers(
                        codexModelOption?.serviceTiers.orEmpty(),
                        emptyList(),
                        includeBuiltinDefaults = true,
                    )
                }
                if (codexTiers.isNotEmpty() || settings.codexServiceTier != null) {
                    AgentOptionChips(
                        title = "默认速度档位",
                        icon = GaliaisIcons.Activity,
                        options = listOf(null to "默认") + codexTiers.map { it.id to serviceTierLabel(it.id, it.name) },
                        selected = settings.codexServiceTier,
                        enabled = true,
                        onManageCustom = if (codexProvider != null) ({ showCodexCustomTier = true }) else null,
                        onSelect = app.settings::setCodexServiceTier,
                    )
                }
                if (showCodexCustomEffort) {
                    CustomModelOptionDialog(
                        title = "自定义推理强度",
                        placeholder = "如 deep、turbo、xhigh",
                        hint = "添加后所有模型均可选用。",
                        customItems = settings.customReasoningEfforts,
                        onAdd = { raw ->
                            val added = app.settings.addCustomReasoningEffort(raw)
                            app.settings.setCodexEffort(added)
                            app.conversations.notify("已添加默认推理强度：$added")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomReasoningEffort(value)
                            app.conversations.notify("已删除自定义推理强度：$value")
                        },
                        onDismiss = { showCodexCustomEffort = false },
                    )
                }
                if (showCodexCustomTier) {
                    CustomModelOptionDialog(
                        title = "自定义速度档位",
                        placeholder = "如 ultrafast、turbo、batch",
                        hint = "请填写服务商支持的速度档位。",
                        customItems = settings.customServiceTiers,
                        onAdd = { raw ->
                            val added = app.settings.addCustomServiceTier(raw)
                            app.settings.setCodexServiceTier(added)
                            app.conversations.notify("已添加默认速度档位：${serviceTierLabel(added)}")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomServiceTier(value)
                            app.conversations.notify("已删除自定义速度档位：$value")
                        },
                        onDismiss = { showCodexCustomTier = false },
                    )
                }
                AgentOptionChips("默认工作模式", listOf("default" to "执行", "plan" to "计划"), settings.codexCollaborationMode, enabled = true, icon = GaliaisIcons.GitBranch) {
                    if (it != null) app.settings.setCodexCollaborationMode(it)
                }
                AgentOptionChips("网页搜索", listOf(null to "默认", "disabled" to "关闭", "cached" to "缓存", "indexed" to "索引", "live" to "实时"),
                    settings.codexWebSearch, enabled = true, icon = GaliaisIcons.Globe, onSelect = app.settings::setCodexWebSearch)
                AgentOptionChips("搜索方式", listOf(null to "默认", "native" to "原生", "mcp" to "MCP"),
                    settings.codexSearchRoute, enabled = true, icon = GaliaisIcons.Search, onSelect = app.settings::setCodexSearchRoute)
            }
        }
        }
        }

        item(key = "codex-approval") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("操作审批")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val activePosture = when {
                    settings.approvalPolicy == "never" -> "never"
                    settings.approvalsReviewer == "guardian_subagent" -> "guardian_subagent"
                    settings.approvalsReviewer == "auto_review" -> "auto_review"
                    settings.approvalPolicy == "untrusted" -> "untrusted"
                    else -> "on-request"
                }
                RadioChoiceRow("按需审批", activePosture == "on-request") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("user")
                }
                RadioChoiceRow("严格审批，仅免确认只读操作", activePosture == "untrusted") {
                    app.settings.setApprovalPolicy("untrusted")
                    app.settings.setApprovalsReviewer("user")
                }
                RadioChoiceRow("AI 自动审校", activePosture == "auto_review") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("auto_review")
                }
                RadioChoiceRow("Guardian 子代理审校（仅限 Codex）", activePosture == "guardian_subagent") {
                    app.settings.setApprovalPolicy("on-request")
                    app.settings.setApprovalsReviewer("guardian_subagent")
                }
                RadioChoiceRow("完全访问，跳过确认", activePosture == "never") {
                    app.settings.setApprovalPolicy("never")
                    app.settings.setApprovalsReviewer("user")
                }
                Text(
                    "下轮生效，可按会话切换。仅控制 Codex 审批，不影响「电脑操控」安全护栏。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkSubtle,
                )
                if (onOpenComputerUse != null) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                        CompactActionButton(
                            text = "管理电脑操控安全护栏 →",
                            tonal = true,
                            onClick = onOpenComputerUse,
                        )
                    }
                }
            }
        }
        }
        }

        if (runtime.ready && rateLimits.isNotEmpty()) {
            item(key = "codex-rate-limits") {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
            SectionLabel("账号额度")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    rateLimits.forEach { rl ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(rl.label, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                                Text(
                                    rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""),
                                    style = SolTextRole.Code.style(),
                                    color = if (rl.usedPercent >= 85) G.danger else G.inkMuted,
                                )
                            }
                            SolLinearProgress(
                                progress = rl.progressFraction(),
                                modifier = Modifier.fillMaxWidth(),
                                color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else G.codex,
                                trackColor = G.surfaceSubtle,
                                height = 5.dp,
                                shape = CircleShape,
                            )
                        }
                    }
                }
            }
            }
            }
        }

        if (runtime.ready) {
            item(key = "codex-mcp-skills") {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
            SectionLabel("MCP 服务与技能")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("MCP 服务器 · ${mcpServers.size}", style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        TagPill(
                            text = if (waitingForReload) "取消排队" else if (reloadingMcp) "正在重载" else "重载 MCP 与技能",
                            fg = G.accent,
                            bg = G.accentContainer,
                            onClick = when {
                                waitingForReload -> { { app.conversations.cliUpdates.cancelReload("codex") } }
                                reloadingMcp -> null
                                else -> { {
                                    app.conversations.cliUpdates.schedule(com.galiais.agent.engine.ReloadRequest(
                                        "codex", com.galiais.agent.engine.ReloadAction.Tools, cwd = settings.defaultCwd,
                                    ))
                                } }
                            },
                        )
                    }
                    if (mcpServers.isEmpty()) {
                        Text("暂无 MCP 服务。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        mcpServers.forEach { s ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(s.name, style = SolTextRole.Code.style(), color = G.ink, modifier = Modifier.weight(1f))
                                TagPill("${s.toolCount} 工具 · ${s.status}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                CompactActionButton(text = "OAuth", tonal = true, onClick = {
                                    report("MCP OAuth 授权失败") {
                                        val authUrl = app.conversations.codex.startMcpOAuthLogin(s.name)
                                        if (!authUrl.isNullOrBlank()) {
                                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                                            app.conversations.notify("已打开 ${s.name} OAuth 授权页")
                                        } else {
                                            app.conversations.notify("${s.name} 未返回 OAuth 链接")
                                        }
                                    }
                                })
                            }
                        }
                    }
                    Hairline()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("工作区技能 · ${skills.size}", style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton(text = "刷新", onClick = {
                            report("刷新技能失败") {
                                skills = app.conversations.codex.skills(settings.defaultCwd, forceReload = true)
                            }
                        })
                        if (onOpenExtensions != null) {
                            CompactActionButton(text = "资源库", tonal = true, onClick = onOpenExtensions)
                        }
                    }
                    if (skills.isEmpty()) {
                        Text("当前工作区未发现 Codex 技能。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(skills) { sk ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(sk.name, style = SolTextRole.Code.style(), color = if (sk.enabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        if (sk.scope.isNotBlank()) TagPill(sk.scope, fg = G.inkMuted, bg = G.surfaceSubtle)
                                    }
                                    if (sk.description.isNotBlank()) Text(sk.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                GaliaisSwitch(checked = sk.enabled, onCheckedChange = { checked ->
                                    report("切换技能失败") {
                                        app.conversations.codex.setSkillEnabled(sk, checked)
                                        skills = skills.map { if (it.name == sk.name && it.path == sk.path) it.copy(enabled = checked) else it }
                                    }
                                })
                            }
                        }
                    }
                }
            }
            }
            }

            item(key = "codex-plugins-hooks") {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
            SectionLabel("原生插件与 Hooks")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader("Codex 原生插件 · ${nativePlugins.size}") {
                        CompactActionButton("添加市场", icon = GaliaisIcons.Add, tonal = true, onClick = { addMarketplaceDialog = true })
                        CompactActionButton(text = "刷新", tonal = true, onClick = {
                            report("刷新原生插件失败") {
                                nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                                nativeHooks = app.conversations.codex.listHooks()
                                codexApps = app.conversations.codex.listApps(forceRefetch = true)
                            }
                        })
                        if (onOpenExtensions != null) {
                            CompactActionButton(text = "资源库", onClick = onOpenExtensions)
                        }
                    }
                    if (nativePlugins.isEmpty()) {
                        Text("暂无可用的 Codex 原生插件。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(nativePlugins) { pl ->
                            val busy = pluginActionBusy == pl.id
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(pl.name, style = SolTextRole.Code.style(), color = if (pl.enabled || !pl.installed) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        if (pl.version.isNotBlank()) TagPill("v${pl.version}", fg = G.inkMuted, bg = G.surfaceSubtle)
                                        if (pl.marketplaceName.isNotBlank()) TagPill(pl.marketplaceName, fg = G.codex, bg = G.codexTint)
                                    }
                                    if (pl.description.isNotBlank()) {
                                        Text(pl.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                CompactActionButton(text = "详情", enabled = pluginActionBusy == null, onClick = {
                                    report("读取插件详情失败") {
                                        val detail = app.conversations.codex.readNativePluginDetail(pl)
                                        if (detail != null) inspectingPluginDetail = detail
                                        else app.conversations.notify("未返回插件 ${pl.name} 的更多详情")
                                    }
                                })
                                if (pl.installed) {
                                    GaliaisSwitch(checked = pl.enabled, onCheckedChange = { checked ->
                                        if (pluginActionBusy != null) return@GaliaisSwitch
                                        pluginActionBusy = pl.id
                                        scope.launch {
                                            try {
                                                app.conversations.codex.setNativePluginEnabled(pl.id, checked)
                                                nativePlugins = nativePlugins.map { if (it.id == pl.id) it.copy(enabled = checked) else it }
                                                app.conversations.notify("${if (checked) "已启用" else "已停用"}插件 ${pl.name}")
                                            } catch (e: Exception) {
                                                app.conversations.notify("切换插件失败：${e.message}")
                                            } finally {
                                                pluginActionBusy = null
                                            }
                                        }
                                    })
                                }
                                TagPill(
                                    text = when {
                                        busy -> "处理中…"
                                        pl.installed -> "卸载"
                                        else -> "安装"
                                    },
                                    fg = if (pl.installed) G.danger else G.onAccent,
                                    bg = if (pl.installed) G.dangerTint else G.accent,
                                    onClick = if (pluginActionBusy == null) ({
                                        pluginActionBusy = pl.id
                                        scope.launch {
                                            try {
                                                if (pl.installed) app.conversations.codex.uninstallNativePlugin(pl.id)
                                                else app.conversations.codex.installNativePlugin(pl)
                                                nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                                                app.conversations.notify(if (pl.installed) "已卸载插件 ${pl.name}" else "已安装插件 ${pl.name}")
                                            } catch (e: Exception) {
                                                app.conversations.notify("操作插件失败：${e.message}")
                                            } finally {
                                                pluginActionBusy = null
                                            }
                                        }
                                    }) else null,
                                )
                            }
                        }
                    }
                    Hairline()
                    Text("已加载 Hooks · ${nativeHooks.size}", style = SolTheme.typography.titleSmall, color = G.ink)
                    if (nativeHooks.isEmpty()) {
                        Text("暂无 Codex 钩子，可在「资源库 → 钩子」添加。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        ScrollableItems(nativeHooks) { hk ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(hk.name, style = SolTextRole.Code.style(), color = if (hk.enabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium)
                                    if (hk.event.isNotBlank()) TagPill(hk.event, fg = G.codex, bg = G.codexTint)
                                }
                                if (hk.command.isNotBlank()) {
                                    Text(hk.command, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (codexApps.isNotEmpty()) {
                        Hairline()
                        Text("已接入应用与连接器 · ${codexApps.size}", style = SolTheme.typography.titleSmall, color = G.ink)
                        ScrollableItems(codexApps) { appItem ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(appItem.name, style = SolTextRole.Code.style(), color = if (appItem.isEnabled) G.ink else G.inkSubtle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (appItem.description.isNotBlank()) {
                                        Text(appItem.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                TagPill(
                                    if (appItem.isAccessible) "已连接" else if (appItem.isEnabled) "待授权" else "已停用",
                                    fg = if (appItem.isAccessible) G.success else G.inkMuted,
                                    bg = if (appItem.isAccessible) G.successTint else G.surfaceSubtle,
                                )
                            }
                        }
                    }
                }
            }
            }
            }

            if (expFeatures.isNotEmpty()) {
                item(key = "codex-exp-features") {
                Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                SectionLabel("实验功能 · ${expFeatures.size}")
                CrispCard {
                    Collapsible("查看实验功能", initiallyOpen = false) {
                        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            expFeatures.forEachIndexed { idx, f ->
                                if (idx > 0) Hairline()
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(f.displayName, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            if (f.stage.isNotBlank()) TagPill(f.stage, fg = G.inkMuted, bg = G.surfaceSubtle)
                                        }
                                        if (f.description.isNotBlank()) {
                                            Text(f.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    GaliaisSwitch(checked = f.enabled, onCheckedChange = { checked ->
                                        report("更新实验特性失败") {
                                            app.conversations.codex.setExperimentalFeature(f.name, checked)
                                            expFeatures = expFeatures.map { if (it.name == f.name) it.copy(enabled = checked) else it }
                                            app.conversations.notify("已${if (checked) "开启" else "关闭"} ${f.displayName}")
                                        }
                                    })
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
    }
    if (addMarketplaceDialog) {
        TextInputDialog(
            title = "添加 Codex 插件市场",
            initial = "",
            onDismiss = { addMarketplaceDialog = false },
        ) { raw ->
            val src = raw.trim()
            addMarketplaceDialog = false
            if (src.isNotEmpty()) {
                report("添加插件市场失败") {
                    val added = app.conversations.codex.addMarketplace(src)
                    nativePlugins = app.conversations.codex.listNativePlugins(settings.defaultCwd, forceRefetch = true)
                    app.conversations.notify("已添加插件市场：$added")
                }
            }
        }
    }
    inspectingPluginDetail?.let { detail ->
        GaliaisAlertDialog(
            title = detail.name,
            onDismissRequest = { inspectingPluginDetail = null },
            confirmText = "关闭",
            onConfirm = { inspectingPluginDetail = null },
            dismissText = null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (detail.description.isNotBlank()) {
                    Text(detail.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                if (detail.skills.isNotEmpty()) {
                    Text("包含技能：${detail.skills.joinToString("、")}", style = SolTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.mcpServers.isNotEmpty()) {
                    Text("包含 MCP：${detail.mcpServers.joinToString("、")}", style = SolTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.hooks.isNotEmpty()) {
                    Text("包含 Hooks：${detail.hooks.joinToString("、")}", style = SolTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.apps.isNotEmpty()) {
                    Text("关联应用：${detail.apps.joinToString("、")}", style = SolTheme.typography.bodySmall, color = G.ink)
                }
                if (detail.skills.isEmpty() && detail.mcpServers.isEmpty() && detail.hooks.isEmpty() && detail.apps.isEmpty()) {
                    Text("此插件未声明额外组件清单。", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                }
            }
        }
    }
}

/**
 * Host-side web search proxy settings, opened from the Agent management page.
 * Saved config applies to sessions created afterwards.
 */
@Composable
fun WebSearchProxySheet(app: GaliaisApplication, onDismiss: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var api by remember(settings.webSearchApi) { mutableStateOf(settings.webSearchApi) }
    var webSearchUrl by remember(settings.webSearchUrl) { mutableStateOf(settings.webSearchUrl) }
    var webSearchKey by remember(api, webSearchUrl) { mutableStateOf("") }
    val changed = api != settings.webSearchApi || webSearchUrl != settings.webSearchUrl
    val savedKey = !changed && settings.hasWebSearchKey

    var saving by remember { mutableStateOf(false) }
    fun save(delete: Boolean = false) = scope.launch {
        if (saving) return@launch
        saving = true
        val selected = api
        val address = webSearchUrl
        val key = webSearchKey
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (delete) app.settings.deleteWebSearchKey(selected, address)
                else app.settings.saveWebSearch(selected, address, key)
            }
            if (selected == api && address == webSearchUrl && key == webSearchKey) webSearchKey = ""
            app.conversations.notify(if (delete) "已删除密钥" else "已保存，新会话生效")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            app.conversations.notify("保存失败：${e.message}")
        } finally {
            saving = false
        }
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("网页搜索代搜", style = SolTheme.typography.titleLarge, color = G.ink)
                    Text("自定义服务商无法联网时由本机调用搜索 API", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
                SecondaryPillButton("关闭", onClick = onDismiss)
            }
            SettingsToggleRow(
                title = "由本机代搜",
                subtitle = "上游无法联网时由本机调用搜索 API 并回传结果",
                checked = settings.webSearchEnabled,
                onCheckedChange = app.settings::setWebSearchEnabled,
            )
            AgentOptionChips(
                "搜索 API",
                listOf("none" to "关闭") + WEB_SEARCH_APIS,
                api,
            ) {
                val selected = it ?: "none"
                if (selected != api) {
                    api = selected
                    webSearchUrl = if (api == settings.webSearchApi) settings.webSearchUrl else ""
                }
            }
            GaliaisTextField(
                value = webSearchUrl,
                onValueChange = { webSearchUrl = it.trim() },
                label = { Text(if (api == "searxng") "SearXNG 搜索地址" else "自定义搜索地址，官方服务留空") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                if (savedKey) "当前服务与地址已有密钥" else "密钥仅用于当前服务和地址。You.com、Context.dev 和 SearXNG 可留空",
                style = SolTheme.typography.labelSmall,
                color = if (savedKey) G.success else G.inkMuted,
            )
            GaliaisTextField(
                value = webSearchKey,
                onValueChange = { webSearchKey = it.trim() },
                label = { Text("搜索 API Key") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryPillButton(
                    text = "保存代搜设置",
                    enabled = !saving && (webSearchKey.isNotBlank() || changed),
                    onClick = { save() },
                )
                if (savedKey) {
                    SecondaryPillButton("删除密钥", danger = true, enabled = !saving, onClick = { save(delete = true) })
                }
            }
            Text(
                "密钥在本机加密保存。旧版密钥未绑定服务和地址，请重新填写。",
                style = SolTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
        }
    }
}

/** Claude Code 设置专属设置子页面。 */
@Composable
fun ClaudeSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenExtensions: (() -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    if (runtime.ready && runtime.engineInfo?.has("claude") != true) {
        AgentInstallSettings(app, "claude", "Claude Code", snackbar, onBack)
        return
    }
    val settings by app.settings.state.collectAsState()
    val authMap by app.conversations.hub.authStates.collectAsState()
    val authCompletedVersion by app.conversations.hub.authCompletedVersion("claude").collectAsState()
    var appliedRefresh by remember { mutableStateOf(0) }
    val claudeAuthState = authMap["claude"]
    val scope = rememberCoroutineScope()
    var claudeModels by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var claudeMcpServers by remember { mutableStateOf<List<McpServerSummary>>(emptyList()) }
    var claudeAgents by remember { mutableStateOf<List<ClaudeAgentSummary>>(emptyList()) }
    var claudeAuthStatus by remember { mutableStateOf<CliAuthStatus?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var claudeKey by remember { mutableStateOf("") }
    var claudeOauthInput by remember { mutableStateOf("") }
    var claudeUrl by remember(settings.claudeBaseUrl) { mutableStateOf(settings.claudeBaseUrl ?: "") }
    var claudeModel by remember(settings.claudeModel) { mutableStateOf(settings.claudeModel ?: "") }
    var addingProject by remember { mutableStateOf(false) }

    fun report(action: String, block: suspend () -> Unit) = scope.launch {
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { app.conversations.notify("$action：${e.message}") }
    }

    val navSettled = rememberNavTransitionSettled(key = "claude-settings")

    var claudeLoading by remember { mutableStateOf(false) }
    val reloads by app.conversations.cliUpdates.reloads.collectAsState()
    val reload = reloads["claude"]
    LaunchedEffect(runtime.ready, refreshTick, authCompletedVersion, settings.claudeProviderId, settings.provider(settings.claudeProviderId), claudeAuthState?.done, settings.hasClaudeKey, settings.hasClaudeOauthToken, navSettled, reload?.phase) {
        if (reload?.pending == true) return@LaunchedEffect
        if (!runtime.ready) {
            claudeAuthStatus = null
            claudeModels = emptyList()
            claudeMcpServers = emptyList()
            claudeAgents = emptyList()
            return@LaunchedEffect
        }
        if (!navSettled) return@LaunchedEffect
        claudeLoading = true
        try {
            val tick = refreshTick
            val version = authCompletedVersion
            val forceRefresh = tick != appliedRefresh || app.conversations.hub.needsAuthRefresh("claude", version)
            coroutineScope {
                val authDef = async { runCatching { app.conversations.hub.queryAuthStatus("claude") }.getOrNull() }
                val modelsDef = async {
                    try { app.conversations.claude.models(null, forceRefresh = forceRefresh) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        app.conversations.notify("读取 Claude Code 模型选项失败：${error.message}")
                        claudeModels
                    }
                }
                val mcpDef = async { try { app.conversations.claude.mcpServers(null) } catch (_: Exception) { claudeMcpServers } }
                val agentsDef = async { try { app.conversations.claude.agents(null) } catch (_: Exception) { claudeAgents } }
                kotlinx.coroutines.joinAll(authDef, modelsDef, mcpDef, agentsDef)
                appliedRefresh = tick
                if (authDef.await() != null) app.conversations.hub.markAuthRefreshed("claude", version)
                claudeAuthStatus = authDef.await() ?: claudeAuthStatus
                claudeModels = modelsDef.await()
                claudeMcpServers = mcpDef.await()
                claudeAgents = agentsDef.await()
            }
        } finally {
            claudeLoading = false
        }
    }

    val claudeProvider = settings.provider(settings.claudeProviderId)
    val claudeModelOption = claudeModels.selectedModel(settings.claudeModel ?: claudeProvider?.models?.firstOrNull())
    var claudeAuthTab by rememberSaveable {
        mutableStateOf(
            when {
                settings.hasClaudeOauthToken -> "token"
                settings.hasClaudeKey -> "apikey"
                else -> "oauth"
            },
        )
    }

    var claudePendingPoolLogin by remember { mutableStateOf(false) }
    var showClaudeOfficialAuth by remember { mutableStateOf(false) }

    SubPageScaffold(
        title = "Claude Code 设置",
        onBack = onBack,
        snackbar = snackbar,
        loading = claudeLoading,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
        ) {
        item(key = "claude-header") {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentAppIcon(engine = EngineKind.CLAUDE, size = 42.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Anthropic Claude Code", style = SolTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("配置模型、权限和工具", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
        }
        item(key = "claude-cli-update") { CrispCard { CliUpdateControls(app, "claude") } }
        item(key = "claude-config-entry") { AgentConfigurationEntry(app, "claude") }
        item(key = "claude-account-pool") {
            AgentMultiAccountPoolCard(
                app = app,
                agentId = "claude",
                refreshTrigger = refreshTick + authCompletedVersion,
                onAccountChanged = { refreshTick++ },
                onPendingSwitchChanged = { claudePendingPoolLogin = it },
            )
        }
        item(key = "claude-model-efforts") { ProviderModelEffortsCard(app, "claude") }
        item(key = "claude-model-section") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("模型与接入方式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderPickerRow("默认服务商", settings.claudeProviderId, "Anthropic", settings.allSelectableProviders()) { app.settings.setClaudeProvider(it) }
                Hairline()
                if (claudeProvider != null) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.claudeTint) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (claudePendingPoolLogin) "正在新增官方隔离账号，请在下方完成登录（当前服务商保持不变）。"
                                else "使用「${claudeProvider.name}」的模型和 API Key。",
                                style = SolTheme.typography.bodySmall,
                                color = G.claude,
                                modifier = Modifier.weight(1f),
                            )
                            if (!claudePendingPoolLogin) {
                                CompactActionButton(
                                    text = if (showClaudeOfficialAuth) "收起登录" else "官方登录",
                                    onClick = { showClaudeOfficialAuth = !showClaudeOfficialAuth },
                                )
                            }
                        }
                    }
                    val options = claudeModels.ifEmpty { claudeProvider.models.map { ModelOption(it, it) } }
                    ModelPickerRow("默认模型", settings.claudeModel ?: claudeProvider.models.firstOrNull(), options, allowDefault = false) { app.settings.setClaudeModel(it) }
                    if (options.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("该服务商尚未配置模型。", style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                            TagPill("管理服务商", fg = G.accent, bg = G.accentContainer, onClick = onOpenProviders)
                        }
                    }
                }
                if (claudeProvider == null || claudePendingPoolLogin || showClaudeOfficialAuth || claudeAuthState?.shouldShowPanel == true) {
                    if (claudeProvider != null) Hairline()
                    val authLabel = when {
                        !runtime.ready -> "运行环境未就绪"
                        claudeAuthStatus?.loggedIn == true -> buildString {
                            append("Claude.ai 已登录")
                            claudeAuthStatus?.email?.takeIf { it.isNotBlank() && !it.equals("null", true) }?.let { append(" · $it") }
                            claudeAuthStatus?.subscriptionType?.takeIf { it.isNotBlank() && !it.equals("null", true) }?.let { append(" · $it") }
                        }
                        settings.hasClaudeOauthToken -> "已保存长效 OAuth Token"
                        settings.hasClaudeKey -> "已保存 Anthropic API Key"
                        else -> "未登录"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            authLabel,
                            style = SolTheme.typography.bodyMedium,
                            color = if (claudeAuthStatus?.loggedIn == true || settings.hasClaudeOauthToken || settings.hasClaudeKey) G.success else G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (runtime.ready) {
                            CompactActionButton(text = "刷新", onClick = { refreshTick++ })
                        } else if (!runtime.busy && runtime.bound) {
                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        }
                    }
                    SegmentedPillBar(
                        options = listOf("oauth" to "OAuth 登录", "token" to "长效 Token", "apikey" to "API Key"),
                        selected = claudeAuthTab,
                        onSelect = { claudeAuthTab = it },
                    )
                    AnimatedTabContent(
                        claudeAuthTab, Modifier.fillMaxWidth(),
                        tabOrder = listOf("oauth", "token", "apikey"), label = "claudeAuth",
                    ) { method ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (method) {
                                "oauth" -> {
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PrimaryPillButton(
                                            text = if (claudeAuthState?.running == true) "等待授权完成…" else "Claude.ai OAuth 登录",
                                            solid = true,
                                            enabled = runtime.ready && claudeAuthState?.running != true,
                                            onClick = { report("启动 Claude OAuth 失败") { app.conversations.hub.startCliAuth("claude", "oauth") } },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            SecondaryPillButton(
                                                text = "setup-token 登录",
                                                enabled = runtime.ready && claudeAuthState?.running != true,
                                                onClick = { report("启动 setup-token 失败") { app.conversations.hub.startCliAuth("claude", "setup-token") } },
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (runtime.ready && claudeAuthStatus?.loggedIn == true) {
                                                SecondaryPillButton(
                                                    text = "退出登录",
                                                    danger = true,
                                                    onClick = {
                                                        report("退出登录失败") {
                                                            app.conversations.hub.logoutAuth("claude")
                                                            refreshTick++
                                                            app.conversations.notify("已退出 Claude 账号")
                                                        }
                                                    },
                                                    modifier = Modifier.weight(0.8f),
                                                )
                                            }
                                        }
                                    }
                                    if (claudeAuthState?.shouldShowPanel == true) {
                                        CliInteractiveAuthCard(
                                            app = app,
                                            agentId = "claude",
                                            authState = claudeAuthState,
                                            onCancel = { report("取消登录失败") { app.conversations.hub.cancelAuth("claude") } },
                                            onDismiss = { app.conversations.hub.dismissAuthState("claude") },
                                        )
                                    }
                                }
                                "token" -> {
                                    Text(
                                        if (settings.hasClaudeOauthToken) "已保存长效 OAuth Token" else "粘贴 claude setup-token 生成的 Token",
                                        style = SolTheme.typography.labelSmall,
                                        color = if (settings.hasClaudeOauthToken) G.success else G.inkMuted,
                                    )
                                    GaliaisTextField(
                                        value = claudeOauthInput,
                                        onValueChange = { claudeOauthInput = it.trim() },
                                        label = { Text("CLAUDE_CODE_OAUTH_TOKEN") },
                                        singleLine = true,
                                        shape = D.fieldShape,
                                        colors = galiaisTextFieldColors(),
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PrimaryPillButton(
                                            text = "保存 Token",
                                            enabled = claudeOauthInput.isNotBlank(),
                                            onClick = {
                                                report("保存 Token 失败") {
                                                    app.settings.setClaudeOauthToken(claudeOauthInput)
                                                    claudeOauthInput = ""
                                                    app.conversations.notify("已加密保存 OAuth Token，新会话生效")
                                                }
                                            },
                                        )
                                        if (settings.hasClaudeOauthToken) {
                                            SecondaryPillButton("删除 Token", danger = true, onClick = { app.settings.setClaudeOauthToken(null) })
                                        }
                                    }
                                }
                                else -> {
                                    Text(
                                        if (settings.hasClaudeKey) "已保存 Anthropic API Key" else "输入 Anthropic API Key",
                                        style = SolTheme.typography.labelSmall,
                                        color = if (settings.hasClaudeKey) G.success else G.inkMuted,
                                    )
                                    GaliaisTextField(
                                        value = claudeKey,
                                        onValueChange = { claudeKey = it.trim() },
                                        label = { Text("Anthropic API Key") },
                                        singleLine = true,
                                        shape = D.fieldShape,
                                        colors = galiaisTextFieldColors(),
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PrimaryPillButton(
                                            text = "保存密钥",
                                            enabled = claudeKey.isNotBlank(),
                                            onClick = {
                                                report("保存失败") {
                                                    app.settings.setClaudeApiKey(claudeKey)
                                                    claudeKey = ""
                                                    app.conversations.notify("已保存，新会话生效")
                                                }
                                            },
                                        )
                                        if (settings.hasClaudeKey) SecondaryPillButton("删除密钥", danger = true, onClick = { app.settings.setClaudeApiKey(null) })
                                    }
                                }
                            }
                        }
                    }
                    if (claudeProvider == null) {
                        Hairline()
                        ModelPickerRow("默认模型", settings.claudeModel, claudeModels.ifEmpty { claudeAliases }) {
                            app.settings.setClaudeModel(it)
                            claudeModel = it ?: ""
                        }
                        Collapsible(
                            title = if (claudeUrl.isNotBlank()) "自定义 API 地址和模型 · 已配置" else "自定义 API 地址和模型",
                            initiallyOpen = claudeUrl.isNotBlank(),
                        ) {
                            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                GaliaisTextField(
                                    value = claudeUrl,
                                    onValueChange = { claudeUrl = it.trim() },
                                    label = { Text("HTTPS API 地址") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                GaliaisTextField(
                                    value = claudeModel,
                                    onValueChange = { claudeModel = it.trim() },
                                    label = { Text("自定义模型") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                SecondaryPillButton("保存地址与模型", onClick = {
                                    report("保存失败") {
                                        app.settings.setClaudeBaseUrl(claudeUrl)
                                        app.settings.setClaudeModel(claudeModel.ifBlank { null })
                                        app.conversations.notify("已保存")
                                    }
                                })
                            }
                        }
                    }
                    Text("凭据仅加密保存在本机。", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                }
                val efforts = claudeModelOption?.reasoningEfforts().orEmpty()
                var showClaudeCustomEffort by remember { mutableStateOf(false) }
                if (efforts.isNotEmpty() || settings.claudeEffort != null) {
                    Hairline()
                    AgentOptionChips(
                        title = "默认推理强度",
                        icon = GaliaisIcons.Lightbulb,
                        options = listOf(null to "默认") + efforts.map { it to effortLabel(it) },
                        selected = settings.claudeEffort,
                        enabled = true,
                        onManageCustom = if (claudeProvider != null) ({ showClaudeCustomEffort = true }) else null,
                        onSelect = app.settings::setClaudeEffort,
                    )
                }
                if (showClaudeCustomEffort) {
                    CustomModelOptionDialog(
                        title = "自定义推理强度",
                        placeholder = "如 deep、turbo、xhigh",
                        hint = "添加后所有模型均可选用。",
                        customItems = settings.customReasoningEfforts,
                        onAdd = { raw ->
                            val added = app.settings.addCustomReasoningEffort(raw)
                            app.settings.setClaudeEffort(added)
                            app.conversations.notify("已添加默认推理强度：$added")
                        },
                        onDelete = { value ->
                            app.conversations.removeCustomReasoningEffort(value)
                            app.conversations.notify("已删除自定义推理强度：$value")
                        },
                        onDismiss = { showClaudeCustomEffort = false },
                    )
                }
                if (claudeModelOption?.supportsFastMode == true) {
                    AgentOptionChips("默认快速模式", listOf(null to "默认", "true" to "开启", "false" to "关闭"), settings.claudeFastMode?.toString(), enabled = true, icon = GaliaisIcons.Activity) {
                        app.settings.setClaudeFastMode(it?.toBooleanStrict())
                    }
                }
                AgentOptionChips("网页搜索", listOf(null to "默认", "disabled" to "关闭", "live" to "实时"),
                    settings.claudeWebSearch, app.settings::setClaudeWebSearch)
                Hairline()
                AgentOptionChips(
                    title = "推理摘要",
                    icon = GaliaisIcons.FileLines, enabled = true,
                    options = claudeThinkingDisplayOptions,
                    selected = settings.claudeThinkingDisplay,
                    onSelect = { if (it != null) app.settings.setClaudeThinkingDisplay(it) },
                )
                AgentOptionChips(
                    title = "Prompt 缓存窗口",
                    options = listOf(null to "默认", "5m" to "5 分钟", "1h" to "1 小时"),
                    selected = settings.claudePromptCacheTtl,
                    onSelect = app.settings::setClaudePromptCacheTtl,
                )
                SettingsToggleRow(
                    title = "预计算上下文压缩",
                    subtitle = "在后台提前准备压缩摘要以缩短等待耗时",
                    checked = settings.claudePrecomputeCompaction,
                    onCheckedChange = app.settings::setClaudePrecomputeCompaction,
                )
                SettingsToggleRow(
                    title = "Git 提交附加署名",
                    subtitle = "在提交信息中附带 Co-Authored-By",
                    checked = settings.claudeCommitAttribution,
                    onCheckedChange = { app.settings.setClaudeCommitAttribution(it) },
                )
                var fallbackDraft by remember(settings.claudeFallbackModel) { mutableStateOf(settings.claudeFallbackModel.orEmpty()) }
                var budgetDraft by remember(settings.claudeMaxBudgetUsd) { mutableStateOf(settings.claudeMaxBudgetUsd?.toString().orEmpty()) }
                Collapsible("容灾模型与预算上限", initiallyOpen = !settings.claudeFallbackModel.isNullOrBlank() || settings.claudeMaxBudgetUsd != null) {
                    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = fallbackDraft,
                            onValueChange = { fallbackDraft = it.trim() },
                            label = { Text("回退模型 ID") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = budgetDraft,
                            onValueChange = { budgetDraft = it.trim() },
                            label = { Text("单次会话费用上限，单位为美元") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SecondaryPillButton("保存回退与预算", onClick = {
                            val parsedBudget = budgetDraft.toDoubleOrNull()?.takeIf { it > 0.0 }
                            app.settings.setClaudeFallbackModel(fallbackDraft.ifBlank { null })
                            app.settings.setClaudeMaxBudgetUsd(parsedBudget)
                            app.conversations.notify("已保存回退模型与预算设置")
                        })
                    }
                }
            }
        }
        }
        }

        item(key = "claude-artifacts") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("Artifacts 产物")
        CrispCard {
            SettingsToggleRow(
                title = "启用 Artifacts 产物",
                subtitle = "支持生成并预览网页、图表、组件与文档",
                checked = settings.artifactsModeEnabled,
                onCheckedChange = app.settings::setArtifactsModeEnabled,
            )
        }
        }
        }

        item(key = "claude-permissions") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("默认权限模式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RadioChoiceRow("高风险操作需确认", settings.claudePermissionMode == "default") { app.settings.setClaudePermissionMode("default") }
                RadioChoiceRow("自动允许编辑", settings.claudePermissionMode == "acceptEdits") { app.settings.setClaudePermissionMode("acceptEdits") }
                RadioChoiceRow("计划模式", settings.claudePermissionMode == "plan") { app.settings.setClaudePermissionMode("plan") }
                RadioChoiceRow("自动拒绝未授权操作", settings.claudePermissionMode == "dontAsk") { app.settings.setClaudePermissionMode("dontAsk") }
                if (claudeModelOption?.supportsAutoMode == true) {
                    RadioChoiceRow("AI 自动审校", settings.claudePermissionMode == "auto") { app.settings.setClaudePermissionMode("auto") }
                }
                RadioChoiceRow("完全访问，跳过确认", settings.claudePermissionMode == "bypassPermissions") { app.settings.setClaudePermissionMode("bypassPermissions") }
                Text("新会话默认使用，对话中可随时切换。", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
            }
        }
        }
        }

        if (runtime.ready) {
            item(key = "claude-mcp-agents") {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
            SectionLabel("MCP 服务器与子代理")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("MCP 服务器 · ${claudeMcpServers.size}", style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                        CompactActionButton(text = "刷新", tonal = true, onClick = { refreshTick++ })
                    }
                    if (claudeMcpServers.isEmpty()) {
                        Text("暂无活动 MCP 服务，打开会话后查看。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    } else {
                        claudeMcpServers.forEach { s ->
                            var mcpPermOverride by remember(s.name, refreshTick) {
                                mutableStateOf(app.conversations.claude.mcpPermissionOverride(s.name))
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(s.name, style = SolTextRole.Code.style(), color = G.ink, fontWeight = FontWeight.Medium)
                                        val detail = buildString {
                                            append(s.status)
                                            if (s.toolCount > 0) append(" · ${s.toolCount} 工具")
                                            s.scope?.let { append(" · $it") }
                                            s.error?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                        }
                                        Text(detail, style = SolTheme.typography.labelSmall, color = if (s.status == "failed") G.danger else G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (s.status != "connected" && s.enabled) {
                                        CompactActionButton(text = "重连", tonal = true, onClick = {
                                            report("重连 MCP 失败") {
                                                app.conversations.claude.reconnectMcpServer(s.name)
                                                refreshTick++
                                                app.conversations.notify("已请求重连 ${s.name}")
                                            }
                                        })
                                    }
                                    GaliaisSwitch(checked = s.enabled, onCheckedChange = { checked ->
                                        report("切换 MCP 失败") {
                                            app.conversations.claude.toggleMcpServer(s.name, checked)
                                            refreshTick++
                                        }
                                    })
                                }
                                if (s.enabled) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        listOf(null to "跟随会话权限", "default" to "逐次审批", "auto" to "AI 审校").forEach { (mode, label) ->
                                            val sel = mcpPermOverride == mode
                                            TagPill(
                                                text = label,
                                                fg = if (sel) G.onAccent else G.inkMuted,
                                                bg = if (sel) G.claude else G.surfaceSubtle,
                                                onClick = {
                                                    report("设置 MCP 权限覆写失败") {
                                                        val warn = app.conversations.claude.setMcpPermissionOverride(s.name, mode)
                                                        mcpPermOverride = mode
                                                        warn?.takeIf { it.isNotBlank() }?.let(app.conversations::notify)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (claudeAgents.isNotEmpty()) {
                        Hairline()
                        Text("可用子代理 · ${claudeAgents.size}", style = SolTheme.typography.titleSmall, color = G.ink)
                        claudeAgents.take(12).forEach { ag ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(ag.name, style = SolTextRole.Code.style(), color = G.ink, fontWeight = FontWeight.Medium)
                                    ag.model?.let { TagPill(it, fg = G.claude, bg = G.claudeTint) }
                                }
                                if (ag.description.isNotBlank()) Text(ag.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            }
            }
            item(key = "claude-ecosystem") {
            Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
            ClaudeEcosystemSection(
                app = app,
                cwd = settings.defaultCwd,
                runtimeReady = runtime.ready,
                onOpenExtensions = onOpenExtensions,
            )
            }
            }
        }

        item(key = "claude-trusted-projects") {
        Column(verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        SectionLabel("已信任的项目目录")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("信任后可加载目录内的项目配置与钩子。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("始终信任", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                        Text("开启后所有项目目录自动信任，无需手动逐个添加。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    GaliaisSwitch(checked = settings.claudeAlwaysTrust, onCheckedChange = { app.settings.setClaudeAlwaysTrust(it) })
                }
                if (settings.trustedProjects.isEmpty()) {
                    Text("暂无已信任的目录。", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                } else {
                    settings.trustedProjects.sorted().forEach { project ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(project, style = SolTextRole.Code.style(), color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            CompactActionButton(text = "移除", danger = true, onClick = { app.settings.untrust(project) })
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                SecondaryPillButton("添加信任目录", onClick = { addingProject = true })
            }
        }
        }
        }
        }
    }

    if (addingProject) {
        TextInputDialog("添加信任目录", settings.defaultCwd, onDismiss = { addingProject = false }) { raw ->
            val p = raw.trim().trimEnd('/').ifEmpty { "/" }
            if (p.startsWith("/")) { app.settings.trust(p); app.conversations.notify("已信任：$p") }
            else app.conversations.notify("目录必须以 / 开头")
            addingProject = false
        }
    }
}

@Composable
private fun RadioChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(10.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
    ) {
        GaliaisRadio(selected)
        Text(label, style = SolTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun ProviderPickerRow(label: String, currentId: String?, officialLabel: String, providers: List<CustomProvider>, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val currentName = providers.firstOrNull { it.id == currentId }?.let { "${it.name} · ${it.displayTypeBadge()}" } ?: officialLabel
    Box {
        PickerField(label, currentName, onClick = { open = true }, icon = GaliaisIcons.Server)
        GaliaisDropdownMenu(expanded = open, onDismissRequest = { open = false }, matchAnchorWidth = true) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                GaliaisMenuRow(title = officialLabel, selected = currentId == null, onClick = { onSelect(null); open = false })
                providers.forEach { p ->
                    GaliaisMenuRow(
                        title = p.name,
                        subtitle = p.displayTypeBadge(),
                        selected = currentId == p.id,
                        onClick = { onSelect(p.id); open = false },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ModelPickerRow(
    label: String, current: String?, options: List<ModelOption>, allowDefault: Boolean = true, onSelect: (String?) -> Unit,
) {
    val catalog = remember(options) { deduplicateModelOptions(options) }
    var open by remember(catalog, allowDefault) { mutableStateOf(false) }
    val selectedId = current?.let { id -> catalog.selectedModel(id)?.id ?: id }
    val currentText = catalog.firstOrNull { it.id == selectedId }?.label ?: current ?: "引擎默认"
    Box {
        PickerField(label, currentText, onClick = { open = true }, enabled = catalog.isNotEmpty(), icon = GaliaisIcons.Cpu)
        GaliaisAnchoredPopover(
            expanded = open, onDismissRequest = { open = false }, matchAnchorWidth = true, preferAbove = false,
            scrollContent = false, contentPadding = PaddingValues(6.dp),
        ) {
            val index = catalog.indexOfFirst { it.id == selectedId }
            val initial = if (index < 0) 0 else index + if (allowDefault) 1 else 0
            val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxWidth().solLazyListEdgeFade(list, topFadeHeight = 8.dp, bottomFadeHeight = 12.dp),
            ) {
                if (allowDefault) {
                    item(key = "default") {
                        GaliaisMenuRow(title = "引擎默认", selected = current == null, onClick = { onSelect(null); open = false })
                    }
                }
                items(catalog, key = { "model:" + it.id }, contentType = { "model" }) { option ->
                    GaliaisMenuRow(
                        title = option.label + if (option.isDefault) " · 默认" else "",
                        subtitle = option.id.takeIf { it != option.label },
                        selected = selectedId == option.id,
                        onClick = { onSelect(option.id); open = false },
                    )
                }
            }
        }
    }
}

/** 通用 CLI 交互式 OAuth 授权助手卡片：授权成功后自动隐藏，仅在进行中或授权失败时展示。 */
@Composable
fun CliInteractiveAuthCard(
    app: GaliaisApplication,
    agentId: String,
    authState: AgentAuthState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit = { app.conversations.hub.dismissAuthState(agentId) },
) {
    if (!authState.shouldShowPanel) return
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var inputDraft by remember(agentId) { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = if (authState.done && authState.ok != true) G.dangerTint else G.surfaceSubtle,
        border = BorderStroke(
            0.75.dp,
            when {
                authState.needsInput -> G.accent
                authState.done && authState.ok != true -> G.danger.copy(alpha = 0.4f)
                else -> G.border
            },
        ),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        authState.running && authState.needsInput -> "请粘贴授权码"
                        authState.running -> "等待授权完成…"
                        else -> "授权未完成"
                    },
                    style = SolTheme.typography.titleSmall,
                    color = when {
                        authState.needsInput -> G.accent
                        authState.done && authState.ok != true -> G.danger
                        else -> G.ink
                    },
                    modifier = Modifier.weight(1f),
                )
                if (authState.running) {
                    TagPill("取消", fg = G.danger, bg = G.dangerTint, onClick = onCancel)
                } else {
                    CompactActionButton(text = "关闭", onClick = onDismiss)
                }
            }
            if (authState.running) {
                authState.deviceCode?.let { code ->
                    Surface(shape = D.shape(8.dp), color = G.surface) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectionContainer(Modifier.weight(1f)) {
                                Text(code, style = SolTextRole.CodeHeading.style(), fontWeight = FontWeight.Bold, color = G.ink, letterSpacing = 1.2.sp)
                            }
                            CompactActionButton(text = "复制代码", tonal = true, onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("deviceCode", code).toClipEntry())
                                    app.conversations.notify("已复制设备码：$code")
                                }
                            })
                        }
                    }
                }
                authState.url?.let { loginUrl ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PrimaryPillButton("打开授权链接", onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl))) }
                                .onFailure { app.conversations.notify("无法打开浏览器：${it.message}") }
                        })
                        SecondaryPillButton("复制链接", onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("authUrl", loginUrl).toClipEntry())
                                app.conversations.notify("已复制授权链接")
                            }
                        })
                    }
                }
                GaliaisTextField(
                    value = inputDraft,
                    onValueChange = { inputDraft = it },
                    label = { Text(if (authState.needsInput) "粘贴授权码或回调链接" else "输入授权码 / 回调链接") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "提交",
                        enabled = inputDraft.isNotBlank(),
                        onClick = {
                            val text = inputDraft.trim()
                            inputDraft = ""
                            scope.launch {
                                runCatching { app.conversations.hub.sendAuthInput(agentId, text) }
                                    .onFailure { app.conversations.notify("发送失败：${it.message}") }
                            }
                        },
                    )
                    SecondaryPillButton("发送回车", onClick = {
                        scope.launch {
                            runCatching { app.conversations.hub.sendAuthInput(agentId, "") }
                                .onFailure { app.conversations.notify("发送失败：${it.message}") }
                        }
                    })
                }
            }
            if (authState.lines.isNotEmpty()) {
                Surface(shape = D.shape(8.dp), color = G.codeBg, border = BorderStroke(D.borderWidth, G.codeBorder)) {
                    Text(
                        authState.lines.takeLast(14).joinToString("\n"),
                        style = SolTextRole.CodeCaption.style(),
                        lineHeight = 15.sp,
                        color = G.codeInk,
                        modifier = Modifier.fillMaxWidth().padding(9.dp),
                    )
                }
            }
        }
    }
}
