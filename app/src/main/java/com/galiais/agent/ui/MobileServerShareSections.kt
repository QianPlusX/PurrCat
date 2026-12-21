package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.engine.server.DropReceivedItem
import com.galiais.agent.engine.server.MobileServerSnapshot
import com.galiais.agent.engine.server.QuickShareOptions
import com.galiais.agent.engine.server.QuickTransferItem
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SHARE_TTL_OPTIONS = listOf(
    600_000L to "10 分钟",
    3_600_000L to "1 小时",
    86_400_000L to "24 小时",
    0L to "本次运行有效",
)

internal fun formatShareRemaining(expiresAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val diff = expiresAtMs - nowMs
    if (diff <= 0L) return "已过期"
    if (diff > 30L * 86_400_000L) return "本次运行有效"
    val mins = (diff / 60_000L).coerceAtLeast(1L)
    return when {
        mins >= 1440L -> "剩 ${mins / 1440L} 天"
        mins >= 60L -> "剩 ${mins / 60L} 小时"
        else -> "剩 $mins 分钟"
    }
}

/** Owned by the page. Neither share text nor access codes belong in the saved-state bundle. */
internal class QuickTransferDraft(openInbox: Boolean) {
    var shareMode by mutableStateOf(if (openInbox) "drop" else "text")
    var shareText by mutableStateOf("")
    var shareTitle by mutableStateOf("")
    var targetScope by mutableStateOf(FileScope.LINUX_WORKSPACE.id)
    var targetPath by mutableStateOf(
        if (openInbox) FileScope.LINUX_WORKSPACE.defaultRoot.trimEnd('/') + "/quick-received"
        else FileScope.LINUX_WORKSPACE.defaultRoot
    )
    var ttlMs by mutableLongStateOf(3_600_000L)
    var accessCode by mutableStateOf("")
    var maxDownloadsText by mutableStateOf("")
    var shareNote by mutableStateOf("")
    var showAdvanced by mutableStateOf(false)
    var activeShare by mutableStateOf<QuickTransferItem?>(null)
    var receiving by mutableStateOf(false)
    var creating by mutableStateOf(false)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickTransferDraft.QuickTransferTabSection(
    app: GaliaisApplication,
    snap: MobileServerSnapshot,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val clipboard = LocalClipboard.current
    var showPathPicker by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }

    fun copyText(label: String, text: String) {
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText(label, text).toClipEntry())
            app.conversations.notify("已复制$label")
        }
    }

    if (!snap.webRunning) {
        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("局域网 Web 服务尚未启动", style = SolTheme.typography.titleSmall, color = G.ink)
                    Text("启动后可生成分享访问页、来宾投递箱或扫码互传。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                PrimaryPillButton("启动服务", onClick = { app.mobileServers.startWeb() })
            }
        }
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.settingsAnchor(SettingsTarget.SHARE), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("创建局域网分享", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                CompactActionButton(
                    text = if (receiving) "接收中…" else "扫码接收",
                    tonal = true,
                    enabled = !receiving,
                    onClick = { showScanner = true },
                )
            }
            FlowRow(
                modifier = Modifier.settingsAnchor(SettingsTarget.INBOX),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("text" to "文本 / 代码", "file" to "单个文件", "folder" to "整个文件夹", "drop" to "来宾投递箱").forEach { (id, label) ->
                    SelectableChip(label, selected = shareMode == id, onClick = {
                        shareMode = id
                        if (id == "drop" && targetPath == FileScope.LINUX_WORKSPACE.defaultRoot) {
                            targetPath = "${FileScope.LINUX_WORKSPACE.defaultRoot.trimEnd('/')}/quick-received"
                        }
                    })
                }
            }
            when (shareMode) {
                "text" -> {
                    GaliaisTextField(
                        value = shareTitle,
                        onValueChange = { shareTitle = it },
                        label = { Text("标题或文件名，可选") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GaliaisTextField(
                        value = shareText,
                        onValueChange = { shareText = it },
                        label = { Text("要分享的文本、Markdown 或代码片段") },
                        maxLines = 5,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    val isDirMode = shareMode == "folder" || shareMode == "drop"
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(FileScope.LINUX_WORKSPACE, FileScope.ANDROID_STORAGE).forEach { s ->
                            SelectableChip(s.label, selected = targetScope == s.id, onClick = {
                                targetScope = s.id
                                targetPath = if (shareMode == "drop") "${s.defaultRoot.trimEnd('/')}/quick-received" else s.defaultRoot
                            })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = targetPath,
                            onValueChange = { targetPath = it },
                            label = {
                                Text(
                                    when (shareMode) {
                                        "drop" -> "投递保存目录"
                                        "folder" -> "要分享的文件夹路径"
                                        else -> "要分享的文件路径"
                                    },
                                )
                            },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryPillButton(if (isDirMode) "选目录" else "选文件", onClick = { showPathPicker = true })
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SHARE_TTL_OPTIONS.forEach { (ms, label) ->
                    SelectableChip(label, selected = ttlMs == ms, onClick = { ttlMs = ms })
                }
                SelectableChip(if (showAdvanced) "收起访问控制" else "提取码与限制", selected = showAdvanced, onClick = { showAdvanced = !showAdvanced })
            }
            AnimatedExpandable(expanded = showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = accessCode,
                            onValueChange = { accessCode = it.trim().take(16) },
                            label = { Text("提取码，选填 4 至 16 位") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.weight(1f),
                        )
                        if (shareMode != "drop") {
                            GaliaisTextField(
                                value = maxDownloadsText,
                                onValueChange = { maxDownloadsText = it.filter(Char::isDigit).take(4) },
                                label = { Text("下载上限，留空不限") },
                                singleLine = true,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    GaliaisTextField(
                        value = shareNote,
                        onValueChange = { shareNote = it.take(240) },
                        label = { Text("访问备注，可选") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val canCreate = snap.webRunning && when (shareMode) {
                "text" -> shareText.isNotBlank()
                else -> targetPath.trim().startsWith("/")
            }
            PrimaryPillButton(
                text = when (shareMode) {
                    "drop" -> "生成来宾投递箱链接"
                    "folder" -> "生成文件夹分享页"
                    "file" -> "生成文件分享页"
                    else -> "生成文本分享页"
                },
                enabled = canCreate && !creating,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val cleanCode = accessCode.trim()
                    if (cleanCode.isNotEmpty() && cleanCode.length !in 4..16) {
                        app.conversations.notify("提取码长度需为 4 至 16 位")
                        return@PrimaryPillButton
                    }
                    val opts = QuickShareOptions(
                        ttlMs = ttlMs,
                        accessCode = cleanCode,
                        maxDownloads = maxDownloadsText.toIntOrNull()?.coerceIn(0, 10_000) ?: 0,
                        note = shareNote.trim(),
                    )
                    val mode = shareMode
                    val textToShare = shareText
                    val titleToShare = shareTitle.trim().ifBlank { "text.txt" }
                    val source = targetScope
                    val path = targetPath.trim()
                    creating = true
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                when (mode) {
                                    "text" -> app.mobileServers.webServer.createQuickShareText(
                                        text = textToShare,
                                        title = titleToShare,
                                        options = opts,
                                    )
                                    "folder" -> app.mobileServers.webServer.createQuickShareFolder(source, path, opts)
                                    "drop" -> app.mobileServers.webServer.createDropBox(source, path, opts)
                                    else -> app.mobileServers.webServer.createQuickShareFile(source, path, opts)
                                }
                            }
                        }.onSuccess { created ->
                            activeShare = created
                            if (mode == "text" && shareText == textToShare) shareText = ""
                            app.conversations.notify("分享访问页已生成")
                        }.onFailure { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                            app.conversations.notify("创建失败：${err.message}")
                        }
                        creating = false
                    }
                },
            )
        }
    }

    ActiveSharesListSection(
        shares = snap.quickTransfers,
        onShowQr = { activeShare = it },
        onCopy = { item -> copyText("分享页链接", item.shareUrl) },
        onRevoke = { app.mobileServers.webServer.revokeQuickShare(it.token) },
        onRevokeAll = { app.mobileServers.webServer.revokeAllQuickShares() },
    )

    if (snap.droppedItems.isNotEmpty()) {
        DroppedItemsSection(
            items = snap.droppedItems,
            onCopyText = { copyText("投递内容", it) },
            onClear = { app.mobileServers.webServer.clearDroppedItems() },
        )
    }

    activeShare?.let { item ->
        QuickTransferQrDialog(app = app, item = item, onDismiss = { activeShare = null })
    }
    if (showPathPicker) {
        ServerPathPickerSheet(
            app = app,
            scopeId = targetScope,
            initialPath = targetPath,
            pickDirectory = shareMode == "folder" || shareMode == "drop",
            onPicked = { picked ->
                targetPath = picked
                showPathPicker = false
            },
            onDismiss = { showPathPicker = false },
        )
    }
    if (showScanner) {
        QrScannerDialog(
            title = "扫码接收局域网快传",
            subtitle = "扫描另一台 $APP_NAME 生成的分享二维码，自动还原文件名并校验 SHA-256",
            onDismiss = { showScanner = false },
            onScanned = { raw ->
                showScanner = false
                receiving = true
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val dir = File(app.fileManager.physicalPathFor(FileScope.LINUX_WORKSPACE, FileScope.LINUX_WORKSPACE.defaultRoot), "quick-received")
                            app.mobileServers.webServer.receiveQuickTransferToDirectory(raw.trim(), dir)
                        }
                    }.onSuccess { res ->
                        app.conversations.notify("已接收 ${res.file.name} · ${formatFileSize(res.size)} · SHA-256 校验通过")
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        app.conversations.notify("快传接收失败：${err.message}")
                    }
                    receiving = false
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveSharesListSection(
    shares: List<QuickTransferItem>,
    onShowQr: (QuickTransferItem) -> Unit,
    onCopy: (QuickTransferItem) -> Unit,
    onRevoke: (QuickTransferItem) -> Unit,
    onRevokeAll: () -> Unit,
) {
    if (shares.isEmpty()) return
    SectionHeader("活跃分享与投递箱 · ${shares.size}") {
        if (shares.size > 1) {
            CompactActionButton("全部撤销", danger = true, onClick = onRevokeAll)
        }
    }
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shares.forEach { item ->
                val kindLabel = when (item.kind) {
                    "text" -> "文本"
                    "folder" -> "文件夹"
                    "drop" -> "投递箱"
                    else -> "文件"
                }
                val statsText = when (item.kind) {
                    "drop" -> "已收 ${item.itemCount} 项 · ${formatShareRemaining(item.expiresAtMs)}"
                    "folder" -> "${item.itemCount} 项 · ${formatFileSize(item.size)} · ${formatShareRemaining(item.expiresAtMs)}"
                    else -> buildString {
                        append(formatFileSize(item.size))
                        append(" · ")
                        append(if (item.maxDownloads > 0) "下载 ${item.downloadCount}/${item.maxDownloads}" else "下载 ${item.downloadCount} 次")
                        append(" · ")
                        append(formatShareRemaining(item.expiresAtMs))
                    }
                }
                Surface(
                    onClick = { onShowQr(item) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(10.dp),
                    color = G.surfaceSubtle,
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TagPill(kindLabel, fg = G.accent, bg = G.accentContainer)
                            if (item.protected) {
                                TagPill("提取码 ${item.accessCodeHint.ifBlank { "已设" }}", fg = G.warning, bg = G.warningTint)
                            }
                            Text(
                                item.name,
                                style = SolTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(statsText, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactActionButton("二维码", primary = true, onClick = { onShowQr(item) })
                            CompactActionButton("复制访问页", tonal = true, onClick = { onCopy(item) })
                            CompactActionButton("撤销", danger = true, onClick = { onRevoke(item) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DroppedItemsSection(
    items: List<DropReceivedItem>,
    onCopyText: (String) -> Unit,
    onClear: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    SectionHeader("投递箱已接收 · ${items.size}") {
        CompactActionButton("清空记录", onClick = onClear)
    }
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items.take(20).forEach { rec ->
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TagPill(if (rec.kind == "text") "文本" else "文件", fg = G.success, bg = G.successTint)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(rec.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${formatFileSize(rec.size)} · ${rec.remoteIp} · ${fmt.format(Date(rec.receivedAtMs))}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        }
                        if (rec.kind == "text" && rec.textPreview.isNotBlank()) {
                            CompactActionButton("复制", onClick = { onCopyText(rec.textPreview) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerPathPickerSheet(
    app: GaliaisApplication,
    scopeId: String,
    initialPath: String,
    pickDirectory: Boolean,
    onPicked: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val fileScope = remember(scopeId) {
        if (scopeId == FileScope.ANDROID_STORAGE.id) FileScope.ANDROID_STORAGE else FileScope.LINUX_WORKSPACE
    }
    val rootVirtual = fileScope.defaultRoot
    val physicalRoot = remember(fileScope) { File(app.fileManager.physicalPathFor(fileScope, rootVirtual)).canonicalFile }
    var currentVirtual by remember(initialPath, fileScope) {
        val candidate = initialPath.trim().takeIf { it.startsWith(rootVirtual.trimEnd('/')) } ?: rootVirtual
        val phys = File(physicalRoot, candidate.removePrefix(rootVirtual.trimEnd('/')).trimStart('/'))
        mutableStateOf(if (phys.isDirectory) candidate else candidate.substringBeforeLast('/').ifBlank { rootVirtual })
    }
    var entries by remember { mutableStateOf<List<Pair<String, Boolean>>>(emptyList()) }

    LaunchedEffect(currentVirtual, physicalRoot) {
        entries = withContext(Dispatchers.IO) {
            val rel = currentVirtual.removePrefix(rootVirtual.trimEnd('/')).trimStart('/')
            val dir = if (rel.isEmpty()) physicalRoot else File(physicalRoot, rel)
            dir.listFiles().orEmpty()
                .filter { !it.name.startsWith(".galiais-stage-") }
                .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                .take(200)
                .map { it.name to it.isDirectory }
        }
    }

    val canGoUp = currentVirtual.trimEnd('/') != rootVirtual.trimEnd('/')
    GaliaisSheetScaffold(
        title = if (pickDirectory) "选择文件夹" else "选择要分享的文件",
        subtitle = currentVirtual,
        onDismiss = onDismiss,
        footer = {
            if (canGoUp) {
                SecondaryPillButton("上一级", onClick = {
                    val parent = currentVirtual.trimEnd('/').substringBeforeLast('/')
                    currentVirtual = if (parent.length < rootVirtual.trimEnd('/').length) rootVirtual else parent.ifEmpty { "/" }
                })
            }
            Spacer(Modifier.weight(1f))
            if (pickDirectory) {
                PrimaryPillButton("选定当前目录", onClick = { onPicked(currentVirtual) })
            } else {
                SecondaryPillButton("取消", onClick = onDismiss)
            }
        },
    ) {
        if (entries.isEmpty()) {
            Text("此目录暂无可选条目。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        } else {
            CrispCard(padding = PaddingValues(0.dp)) {
                entries.forEachIndexed { idx, (name, isDir) ->
                    val nextPath = currentVirtual.trimEnd('/') + "/" + name
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (isDir) currentVirtual = nextPath
                                else if (!pickDirectory) onPicked(nextPath)
                            }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TagPill(if (isDir) "目录" else "文件", fg = if (isDir) G.accent else G.inkMuted, bg = if (isDir) G.accentContainer else G.surfaceSubtle)
                        Text(name, style = SolTheme.typography.bodyMedium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (pickDirectory && isDir) {
                            CompactActionButton("选定", tonal = true, onClick = { onPicked(nextPath) })
                        }
                    }
                    if (idx < entries.lastIndex) Hairline()
                }
            }
        }
    }
}

/** 通用局域网分享访问页 QR 展示弹窗（供服务器控制台与文件管理器共用）。 */
@Composable
fun QuickTransferQrDialog(app: GaliaisApplication, item: QuickTransferItem, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val pageUrl = item.shareUrl.ifBlank { item.url }
    val kindLabel = when (item.kind) {
        "text" -> "文本分享"
        "folder" -> "文件夹分享"
        "drop" -> "来宾投递箱"
        else -> "文件分享"
    }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "$kindLabel · ${item.name}",
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QrCodeImageCard(
                    content = pageUrl,
                    caption = "${if (item.kind == "drop") "扫码即可向此手机传文件" else formatFileSize(item.size)} · ${formatShareRemaining(item.expiresAtMs)}",
                )
                if (item.protected && item.accessCodeHint.isNotBlank()) {
                    TagPill("提取码：${item.accessCodeHint}", fg = G.warning, bg = G.warningTint)
                }
                Text(pageUrl, style = SolTextRole.CodeCaption.style(), color = G.accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (item.kind != "drop" && item.kind != "folder") {
                    Text("SHA-256: ${item.sha256.take(24)}…", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactActionButton("撤销", danger = true, onClick = {
                    app.mobileServers.webServer.revokeQuickShare(item.token)
                    app.conversations.notify("已撤销分享")
                    onDismiss()
                })
                CompactActionButton("复制分享链接", primary = true, onClick = {
                    val shareText = if (item.protected && item.accessCodeHint.isNotBlank()) {
                        "$pageUrl\n提取码：${item.accessCodeHint}"
                    } else pageUrl
                    scope.launch {
                        clipboard.setClipEntry(ClipData.newPlainText("quick-transfer", shareText).toClipEntry())
                        app.conversations.notify(if (item.protected && item.accessCodeHint.isNotBlank()) "已复制分享链接与提取码" else "已复制分享访问页链接")
                    }
                })
            }
        },
        dismissButton = { CompactActionButton("关闭", ghost = true, onClick = onDismiss) },
    )
}
