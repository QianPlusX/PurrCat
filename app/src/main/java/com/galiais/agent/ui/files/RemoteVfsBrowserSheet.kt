package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.ds.SolTextRole
import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.RemoteFileEntry
import com.galiais.agent.engine.fs.RemoteMountConfig
import com.galiais.agent.engine.fs.RemoteProtocol
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.PrimaryPillButton
import com.galiais.agent.ui.SecondaryPillButton
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.HeaderProgressSlot
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** 统一远程存储 VFS 浏览器（WebDAV · S3/OSS/R2 · FTP/FTPS · SFTP + 本地流媒体边下边播）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemoteVfsBrowserSheet(
    app: GaliaisApplication,
    localDownloadDir: File,
    onDownloaded: () -> Unit,
    onDismiss: () -> Unit,
) {
    val mounts by app.remoteStorageStore.mounts.collectAsState()
    val scope = rememberCoroutineScope()
    var activeMount by remember { mutableStateOf<RemoteMountConfig?>(null) }
    var editingMount by remember { mutableStateOf<RemoteMountConfig?>(null) }
    var showAddMount by remember { mutableStateOf(false) }
    var remotePath by remember { mutableStateOf("/") }
    var downloads by remember { mutableStateOf(0) }
    var previewText by remember { mutableStateOf<Pair<String, String>?>(null) }
    var streamUrlPair by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showMkdir by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableStateOf(0) }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(activeMount?.name ?: "远程存储 VFS", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink, modifier = Modifier.weight(1f))
                if (activeMount != null) {
                    CompactActionButton("返回挂载列表", onClick = { activeMount = null })
                } else {
                    CompactActionButton("新增挂载", icon = GaliaisIcons.Add, primary = true, onClick = { showAddMount = true })
                }
            }

            val mount = activeMount
            if (mount == null) {
                if (mounts.isEmpty()) {
                    Text("支持 WebDAV、S3、阿里云 OSS、R2、MinIO、FTP、FTPS 和 SFTP，可在线播放视频。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(mounts, key = { it.id }) { m ->
                            Surface(
                                onClick = { activeMount = m; remotePath = m.basePath.ifBlank { "/" } },
                                shape = D.shape(10.dp),
                                color = G.surfaceSubtle,
                                border = BorderStroke(D.hairline, G.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TagPill(m.protocol.label, fg = G.accent, bg = G.accentContainer)
                                    Column(Modifier.weight(1f)) {
                                        Text(m.name, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${m.endpoint}:${m.port}${m.basePath}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    CompactActionButton("编辑", onClick = { editingMount = m })
                                    CompactActionButton("删", danger = true, onClick = { app.remoteStorageStore.remove(m.id) })
                                }
                            }
                        }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (remotePath != "/" && remotePath.isNotBlank()) {
                        CompactActionButton("上级", onClick = {
                            remotePath = remotePath.trimEnd('/').substringBeforeLast('/', "").ifBlank { "/" }
                        })
                    }
                    Text(remotePath, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    CompactActionButton("新建目录", icon = GaliaisIcons.FolderPlus, onClick = { showMkdir = true })
                    CompactActionButton("刷新", onClick = { reloadNonce++ })
                }
                val listing = rememberDirectoryListing(remotePath, reloadNonce, mount.id) { path ->
                    path to app.remoteVfs.list(mount, path).sortedWith(
                        compareByDescending<RemoteFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() },
                    )
                }
                HeaderProgressSlot(listing.loading || downloads > 0)
                DirectoryListContent(listing) { _, entries, _ ->
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(entries, key = { it.path }) { item ->
                            val ext = item.name.substringAfterLast('.', "").lowercase()
                            val isStreamableMedia = !item.isDirectory && ext in setOf("mp4", "mkv", "webm", "mov", "mp3", "m4a", "aac", "flac", "wav")
                            Surface(
                                shape = D.shape(8.dp),
                                color = G.surfaceSubtle,
                                border = BorderStroke(D.hairline, G.border),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    if (item.isDirectory) {
                                        remotePath = item.path
                                    } else if (isStreamableMedia) {
                                        val mime = TextCodec.guessMimeType(item.name)
                                        val url = app.mobileServers.mediaServer.registerStream(item.name, mime, item.size.coerceAtLeast(1L)) { off, len ->
                                            runBlocking { app.remoteVfs.openRangeInputStream(mount, item.path, off, len) }
                                        }
                                        streamUrlPair = item.name to url
                                    } else {
                                        scope.launch {
                                            runCatching {
                                                val bytes = app.remoteVfs.readBytes(mount, item.path, 256 * 1024)
                                                if (TextCodec.looksBinary(bytes)) "二进制文件 · ${formatFileSize(item.size)}。请点按右侧下载"
                                                else TextCodec.decodeBytes(bytes).text
                                            }.onSuccess { previewText = item.name to it }
                                                .onFailure { app.conversations.notify("预览失败：${it.message}") }
                                        }
                                    }
                                },
                            ) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SolIcon(
                                        if (item.isDirectory) GaliaisIcons.Folder else GaliaisIcons.File,
                                        contentDescription = null,
                                        tint = if (item.isDirectory) G.codex else G.inkMuted,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(item.name, style = SolTheme.typography.bodySmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (!item.isDirectory) {
                                            Text(
                                                formatFileSize(item.size) + if (isStreamableMedia) " · 点击流式秒播" else "",
                                                style = SolTextRole.CodeCaption.style(), color = if (isStreamableMedia) G.accent else G.inkMuted,
                                            )
                                        }
                                    }
                                    if (!item.isDirectory) {
                                        CompactActionButton("下载", onClick = {
                                            scope.launch {
                                                downloads++
                                                try {
                                                    val dest = File(localDownloadDir, item.name)
                                                    app.remoteVfs.downloadToFile(mount, item.path, dest) { _, _ -> }
                                                    app.conversations.notify("已下载：${dest.name}")
                                                    onDownloaded()
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (failure: Exception) {
                                                    app.conversations.notify("下载失败：${failure.message}")
                                                } finally {
                                                    downloads--
                                                }
                                            }
                                        })
                                    }
                                    CompactActionButton("删", danger = true, onClick = {
                                        scope.launch {
                                            runCatching { app.remoteVfs.delete(mount, item.path, item.isDirectory) }
                                                .onSuccess { reloadNonce++ }
                                                .onFailure { app.conversations.notify("删除失败：${it.message}") }
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showAddMount || editingMount != null) {
            RemoteMountEditorDialog(
                app = app,
                initial = editingMount,
                onSaved = { cfg -> app.remoteStorageStore.upsert(cfg); showAddMount = false; editingMount = null },
                onDismiss = { showAddMount = false; editingMount = null },
            )
        }

        if (showMkdir && activeMount != null) {
            var dirName by remember { mutableStateOf("") }
            GaliaisAlertDialog(
                onDismissRequest = { showMkdir = false },
                title = "远程新建目录",
                text = { GaliaisTextField(value = dirName, onValueChange = { dirName = it }, label = { Text("目录名") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth()) },
                confirmButton = {
                    CompactActionButton("创建", primary = true, enabled = dirName.isNotBlank(), onClick = {
                        val m = activeMount ?: return@CompactActionButton
                        val target = remotePath.trimEnd('/') + "/" + dirName.trim()
                        showMkdir = false
                        scope.launch {
                            runCatching { app.remoteVfs.mkdir(m, target) }
                                .onSuccess { reloadNonce++ }
                                .onFailure { app.conversations.notify("创建失败：${it.message}") }
                        }
                    })
                },
                dismissButton = { CompactActionButton("取消", ghost = true, onClick = { showMkdir = false }) },
            )
        }

        previewText?.let { (name, body) ->
            GaliaisAlertDialog(
                onDismissRequest = { previewText = null },
                title = name,
                text = {
                    Box(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        SelectionContainer { Text(body.take(32_000), style = SolTextRole.CodeCaption.style(), color = G.ink) }
                    }
                },
                confirmButton = { CompactActionButton("关闭", primary = true, onClick = { previewText = null }) },
            )
        }

        streamUrlPair?.let { (name, url) ->
            LocalStreamMediaDialog(name = name, url = url, onDismiss = { streamUrlPair = null })
        }
    }





}

@Composable
internal fun LocalStreamMediaDialog(name: String, url: String, onDismiss: () -> Unit) {
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "流式播放 · $name",
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("通过本地 HTTP Range 代理边下边播，无需完整下载。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                var vv by remember { mutableStateOf<VideoView?>(null) }
                DisposableEffect(url) { onDispose { runCatching { vv?.stopPlayback() } } }
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoURI(Uri.parse(url))
                            setOnPreparedListener { start() }
                            vv = this
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(220.dp),
                )
            }
        },
        confirmButton = { CompactActionButton("关闭", primary = true, onClick = onDismiss) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteMountEditorDialog(
    app: GaliaisApplication,
    initial: RemoteMountConfig?,
    onSaved: (RemoteMountConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var protocol by remember { mutableStateOf(initial?.protocol ?: RemoteProtocol.WEBDAV) }
    var endpoint by remember { mutableStateOf(initial?.endpoint ?: "") }
    var port by remember { mutableStateOf((initial?.port ?: protocol.defaultPort).toString()) }
    var basePath by remember { mutableStateOf(initial?.basePath ?: "/") }
    var username by remember { mutableStateOf(initial?.username ?: "") }
    var password by remember { mutableStateOf(initial?.password ?: "") }
    var bucket by remember { mutableStateOf(initial?.bucket ?: "") }
    var region by remember { mutableStateOf(initial?.region ?: "us-east-1") }
    var useTls by remember { mutableStateOf(initial?.useTls ?: true) }
    var testing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<String?>(null) }

    fun buildConfig() = RemoteMountConfig(
        id = initial?.id ?: UUID.randomUUID().toString(),
        name = name.ifBlank { "${protocol.label} · ${endpoint.take(20)}" },
        protocol = protocol,
        endpoint = endpoint.trim(),
        port = port.toIntOrNull()?.coerceIn(1, 65535) ?: protocol.defaultPort,
        basePath = basePath.ifBlank { "/" },
        username = username.trim(),
        password = password,
        region = region.trim().ifBlank { "us-east-1" },
        bucket = bucket.trim(),
        useTls = useTls,
    )

    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = if (initial == null) "新增远程存储挂载" else "编辑远程存储挂载",
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemoteProtocol.entries.forEach { p ->
                        SelectableChip(p.label, selected = protocol == p, onClick = { protocol = p; port = p.defaultPort.toString() })
                    }
                }
                GaliaisTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("服务器地址 / Endpoint") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GaliaisTextField(value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    GaliaisTextField(value = basePath, onValueChange = { basePath = it }, label = { Text("根目录") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                }
                GaliaisTextField(value = username, onValueChange = { username = it }, label = { Text(if (protocol == RemoteProtocol.S3) "Access Key" else "用户名") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = password, onValueChange = { password = it }, label = { Text(if (protocol == RemoteProtocol.S3) "Secret Key" else "密码") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                if (protocol == RemoteProtocol.S3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GaliaisTextField(value = bucket, onValueChange = { bucket = it }, label = { Text("Bucket") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                        GaliaisTextField(value = region, onValueChange = { region = it }, label = { Text("Region") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.weight(1f))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SelectableChip(if (useTls) "TLS/HTTPS 开启" else "明文 HTTP/FTP", selected = useTls, onClick = { useTls = !useTls })
                    SecondaryPillButton(if (testing) "测连中…" else "测试连接", enabled = !testing && endpoint.isNotBlank(), onClick = {
                        scope.launch {
                            testing = true; testMsg = null
                            val res = withContext(Dispatchers.IO) { app.remoteVfs.testConnection(buildConfig()) }
                            testMsg = res.fold({ "连接成功：$it" }, { "连接失败：${it.message}" })
                            testing = false
                        }
                    })
                }
                testMsg?.let { Text(it, style = SolTheme.typography.labelSmall, color = if (it.startsWith("连接成功")) G.success else G.danger) }
            }
        },
        confirmButton = { CompactActionButton("保存", primary = true, enabled = endpoint.isNotBlank(), onClick = { onSaved(buildConfig()) }) },
        dismissButton = { CompactActionButton("取消", ghost = true, onClick = onDismiss) },
    )
}
