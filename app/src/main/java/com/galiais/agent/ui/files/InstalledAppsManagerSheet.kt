package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.engine.mobile.ApkPackageManager
import com.galiais.agent.engine.mobile.InstalledAppEntry
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.SearchBar
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.HeaderProgressSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 本机已安装应用管理器：搜索、查看签名/分包并一键提取为 .apk 或 .apks 到当前目录。 */
@Composable
internal fun InstalledAppsManagerSheet(
    app: GaliaisApplication,
    destDir: File,
    onExtracted: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var includeSystem by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var extractingPkg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(includeSystem, query) {
        loading = true
        apps = withContext(Dispatchers.IO) {
            ApkPackageManager.listInstalledApps(context, includeSystem = includeSystem, query = query)
        }
        loading = false
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("应用管理与 APK 提取 · ${apps.size}", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink, modifier = Modifier.weight(1f))
                SelectableChip(if (includeSystem) "含系统应用" else "仅用户应用", selected = includeSystem, onClick = { includeSystem = !includeSystem })
            }
            Text("提取目标目录：${destDir.absolutePath}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SearchBar(value = query, onValueChange = { query = it }, placeholder = "搜索应用名或包名…")
            HeaderProgressSlot(loading || extractingPkg != null)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                items(apps, key = { it.packageName }) { entry ->
                    val isSplit = entry.splitDirs.isNotEmpty()
                    val busy = extractingPkg == entry.packageName
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = D.shape(9.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(D.hairline, G.border),
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(entry.label, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    if (isSplit) TagPill("${entry.splitDirs.size + 1}分包", fg = G.accent, bg = G.accentContainer)
                                    if (entry.isSystem) TagPill("系统", fg = G.inkMuted, bg = G.surface)
                                }
                                Text("${entry.packageName} · v${entry.versionName} · ${entry.versionCode}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${formatFileSize(entry.totalSizeBytes)} · SDK ${entry.minSdk}/${entry.targetSdk}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                            }
                            CompactActionButton("签名", onClick = {
                                scope.launch {
                                    val sha = withContext(Dispatchers.IO) { ApkPackageManager.getInstalledSigningSha256(context, entry.packageName) }
                                    if (sha != null) {
                                        clipboard.setClipEntry(ClipData.newPlainText("apk-sha256", sha).toClipEntry())
                                        app.conversations.notify("已复制签名 SHA-256：${sha.take(20)}…")
                                    } else {
                                        app.conversations.notify("未能读取该应用签名")
                                    }
                                }
                            })
                            CompactActionButton(
                                text = if (busy) "提取中…" else if (isSplit) "提APKS" else "提APK",
                                primary = true,
                                enabled = extractingPkg == null,
                                onClick = {
                                    scope.launch {
                                        extractingPkg = entry.packageName
                                        runCatching {
                                            withContext(Dispatchers.IO) {
                                                destDir.mkdirs()
                                                ApkPackageManager.extractInstalledApp(context, entry, destDir)
                                            }
                                        }.onSuccess { out ->
                                            app.conversations.notify("已提取：${out.name} · ${formatFileSize(out.length())}")
                                            onExtracted()
                                        }.onFailure { err ->
                                            app.conversations.notify("提取失败：${err.message}")
                                        }
                                        extractingPkg = null
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
