package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolBanner
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun CliUpdateControls(
    app: GaliaisApplication,
    agentId: String,
    showCheck: Boolean = true,
    showVersionLine: Boolean = true,
    onlyWhenActionable: Boolean = false,
) {
    val updater = app.conversations.cliUpdates
    val states = updater.states.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val restarting by updater.restarting.collectAsState()
    val reloads by updater.reloads.collectAsState()
    val reload = reloads[agentId]
    val isThisReloading = reload?.phase == com.galiais.agent.engine.ReloadPhase.Running
    val supportsHotReload = agentId in setOf("codex", "claude")
    val state = remember(states, agentId) { derivedStateOf { states.value[agentId] } }.value
    val anyInstall by remember(states) { derivedStateOf { states.value.values.any { it.installing } } }
    val scope = rememberCoroutineScope()
    var confirmInstall by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    var changelogText by remember { mutableStateOf<String?>(null) }
    var loadingChangelog by remember { mutableStateOf(false) }
    val navSettled = rememberNavTransitionSettled(key = "cli-upd:$agentId")
    LaunchedEffect(runtime.ready, agentId, navSettled) {
        if (runtime.ready && state == null && navSettled) {
            try { updater.refresh() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { app.conversations.notify("读取版本状态失败：" + (error.message ?: "请重试")) }
        }
    }
    val hasActionable = state != null && (
        state.missing || state.updateAvailable || state.pendingRestart || state.working || state.error != null || state.canRestore || isThisReloading
    )
    if (onlyWhenActionable && !hasActionable && !showCheck) return

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state?.let {
            if (showVersionLine && !it.working && !it.pendingRestart && !isThisReloading) {
                Text(
                    if (it.missing) "未安装" else "已安装 ${it.installedVersion}",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
            if (isThisReloading) {
                Text("正在加载 ${it.installedVersion}…", style = SolTheme.typography.bodySmall, color = G.accent)
            } else if (it.pendingRestart && it.error.isNullOrBlank()) {
                Text(
                    if (supportsHotReload) "已安装 ${it.installedVersion}，重新加载引擎后生效" else "已安装 ${it.installedVersion}，重启后生效",
                    style = SolTheme.typography.bodySmall,
                    color = G.accent,
                )
            } else if (!it.working && it.latestVersion != null && it.error == null) {
                if (showVersionLine || it.updateAvailable && !it.missing) {
                    Text(
                        if (it.missing && it.checkedAt == null) "推荐版本 " + it.latestVersion else if (it.latestVersion == it.installedVersion) "已是最新版本" else "最新发布 " + it.latestVersion,
                        style = SolTheme.typography.bodySmall,
                        color = if (it.updateAvailable) G.accent else G.inkMuted,
                    )
                }
            }
            if (it.working) {
                CliInstallProgress(it)
            } else if (it.cachedBytes > 0L && it.updateAvailable && it.error == null) {
                val cachedMb = String.format(Locale.ROOT, "%.1f", it.cachedBytes / 1048576.0)
                val totalHint = it.totalBytes?.takeIf { t -> t > 0L }?.let { t ->
                    " / " + String.format(Locale.ROOT, "%.1f MB", t / 1048576.0)
                } ?: " MB"
                Text("已保留断点缓存 $cachedMb$totalHint，点击继续下载", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            it.error?.takeIf { message -> message.isNotBlank() }?.let { message -> SolBanner(message, tone = SolTone.Danger) }
        }
        if (state?.working == true || isThisReloading) {
            if (state?.installing == true && state.phase != "publishing" && state.phase != "cancelling") {
                CompactActionButton("取消", danger = true, enabled = runtime.ready, onClick = { updater.cancel(agentId) })
            }
        } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (showCheck || state?.missing == true && !state.updateAvailable) {
                CompactActionButton(
                    if (state?.missing == true) "查询版本" else "检查更新",
                    icon = GaliaisIcons.Refresh, enabled = runtime.ready, onClick = { updater.check(agentId) },
                )
            }
            if (state?.updateAvailable == true && !state.pendingRestart) {
                val installBtnText = if (state.cachedBytes > 0L) "继续下载" else if (state.missing) "安装 ${state.latestVersion.orEmpty()}" else "安装更新"
                CompactActionButton(installBtnText, primary = true, enabled = runtime.ready && !anyInstall, onClick = { confirmInstall = true })
            }
            if (reload?.phase == com.galiais.agent.engine.ReloadPhase.Waiting) {
                CompactActionButton("取消排队", onClick = { updater.cancelReload(agentId) })
            } else if (state?.pendingRestart == true) {
                if (supportsHotReload) {
                    CompactActionButton(
                        "重新加载",
                        primary = true,
                        enabled = runtime.ready && !anyInstall && !restarting && reload?.pending != true,
                        onClick = { updater.reloadEngine(agentId) },
                    )
                } else {
                    CompactActionButton(
                        if (restarting) "重启中…" else "重启生效",
                        primary = true,
                        enabled = runtime.ready && !anyInstall && !restarting,
                        onClick = { confirmRestart = true },
                    )
                }
            }
            if (state?.canRestore == true) {
                CompactActionButton("恢复内置", enabled = runtime.ready && !anyInstall && reload?.pending != true, onClick = { confirmRestore = true })
            }
            if (showCheck && agentId == "antigravity" && runtime.ready && state?.missing == false) {
                CompactActionButton(
                    if (loadingChangelog) "读取日志…" else "更新日志",
                    enabled = !loadingChangelog,
                    onClick = {
                        loadingChangelog = true
                        scope.launch {
                            runCatching { app.conversations.hub.fetchAgyChangelog() }
                                .onSuccess { changelogText = it.ifBlank { "暂无更新日志输出" } }
                                .onFailure { app.conversations.notify("读取更新日志失败：${it.message}") }
                            loadingChangelog = false
                        }
                    },
                )
            }
        }
    }
    changelogText?.let { logBody ->
        GaliaisAlertDialog(
            title = "Antigravity CLI 更新日志",
            onDismissRequest = { changelogText = null },
            confirmText = "关闭",
            onConfirm = { changelogText = null },
            dismissText = null,
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text(logBody.take(12_000), style = SolTextRole.Code.style(), lineHeight = 16.sp, color = G.inkMuted)
            }
        }
    }
    if (confirmInstall) {
        val hasCache = (state?.cachedBytes ?: 0L) > 0L
        val cachedMb = String.format(Locale.ROOT, "%.1f", (state?.cachedBytes ?: 0L) / 1048576.0)
        GaliaisConfirmDialog(
            title = if (hasCache) "继续下载？" else "安装 ${com.galiais.agent.engine.AgentCatalog.find(agentId)?.name ?: agentId}？",
            message = if (hasCache) {
                "将从已缓存的 $cachedMb MB 断点续传并校验 " + state?.latestVersion.orEmpty() + "，安装完成后生效。"
            } else {
                "从官方来源下载并校验 " + state?.latestVersion.orEmpty() + "，安装完成后生效。"
            },
            confirmText = if (hasCache) "继续下载" else "安装",
            onConfirm = { confirmInstall = false; state?.latestVersion?.let { updater.install(agentId, it) } },
            onDismiss = { confirmInstall = false },
        )
    }
    if (confirmRestore) {
        GaliaisConfirmDialog(
            title = "恢复内置版本？",
            message = "恢复使用安装包内的内置版本，保留配置和会话。",
            confirmText = "恢复",
            onConfirm = { confirmRestore = false; updater.restore(agentId) },
            onDismiss = { confirmRestore = false },
        )
    }
    if (confirmRestart) {
        GaliaisConfirmDialog(
            title = "重启本地运行环境？",
            message = "将结束正在运行的任务和终端，使新版本组件立即生效。",
            confirmText = "重启",
            danger = true,
            onConfirm = { confirmRestart = false; updater.restart() },
            onDismiss = { confirmRestart = false },
        )
    }
}
