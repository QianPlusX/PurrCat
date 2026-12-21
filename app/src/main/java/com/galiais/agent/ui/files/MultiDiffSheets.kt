package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.ArchiveDiffResult
import com.galiais.agent.engine.fs.DiffStatus
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FolderCompareEngine
import com.galiais.agent.engine.fs.FolderDiffResult
import com.galiais.agent.engine.fs.HexCompareSummary
import com.galiais.agent.engine.fs.HexDiffRow
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.PrimaryPillButton
import com.galiais.agent.ui.SecondaryPillButton
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.HeaderProgressSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 1. 文件夹递归对比与单向同步面板。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FolderCompareSheet(
    app: GaliaisApplication,
    leftDir: File,
    rightDir: File,
    onSynced: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var compareHash by remember { mutableStateOf(false) }
    var filterStatus by remember { mutableStateOf<DiffStatus?>(null) }
    var result by remember { mutableStateOf<FolderDiffResult?>(null) }
    var loading by remember { mutableStateOf(true) }
    var syncing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var nonce by remember { mutableStateOf(0) }

    LaunchedEffect(leftDir, rightDir, compareHash, nonce) {
        loading = true; error = null
        runCatching { withContext(Dispatchers.IO) { FolderCompareEngine.compareFolders(leftDir, rightDir, compareContentHash = compareHash) } }
            .onSuccess { result = it }
            .onFailure { error = "对比失败：${it.message}" }
        loading = false
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("文件夹对比与同步", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink)
            Text("左：${leftDir.name}  ⇄  右：${rightDir.name}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectableChip("按 SHA-256 精比", selected = compareHash, onClick = { compareHash = !compareHash })
                result?.let { r ->
                    SelectableChip("全部 · ${r.entries.size}", selected = filterStatus == null, onClick = { filterStatus = null })
                    SelectableChip("仅左 · ${r.onlyLeftCount}", selected = filterStatus == DiffStatus.ONLY_LEFT, onClick = { filterStatus = DiffStatus.ONLY_LEFT })
                    SelectableChip("仅右 · ${r.onlyRightCount}", selected = filterStatus == DiffStatus.ONLY_RIGHT, onClick = { filterStatus = DiffStatus.ONLY_RIGHT })
                    SelectableChip("不同 · ${r.modifiedCount}", selected = filterStatus == DiffStatus.MODIFIED, onClick = { filterStatus = DiffStatus.MODIFIED })
                }
            }
            HeaderProgressSlot(loading || syncing)
            error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }
            val visible = remember(result, filterStatus) {
                val all = result?.entries.orEmpty()
                if (filterStatus == null) all.filter { it.status != DiffStatus.IDENTICAL } else all.filter { it.status == filterStatus }
            }
            result?.let { r ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton("同步 左 → 右", enabled = !syncing && (r.onlyLeftCount + r.modifiedCount > 0), modifier = Modifier.weight(1f), onClick = {
                        scope.launch {
                            syncing = true
                            runCatching { withContext(Dispatchers.IO) { FolderCompareEngine.syncFolderEntries(leftDir, rightDir, r.entries, leftToRight = true) } }
                                .onSuccess { n -> app.conversations.notify("已同步 $n 项到右侧目录"); onSynced(); nonce++ }
                                .onFailure { error = "同步失败：${it.message}" }
                            syncing = false
                        }
                    })
                    SecondaryPillButton("同步 右 → 左", enabled = !syncing && (r.onlyRightCount + r.modifiedCount > 0), modifier = Modifier.weight(1f), onClick = {
                        scope.launch {
                            syncing = true
                            runCatching { withContext(Dispatchers.IO) { FolderCompareEngine.syncFolderEntries(leftDir, rightDir, r.entries, leftToRight = false) } }
                                .onSuccess { n -> app.conversations.notify("已同步 $n 项到左侧目录"); onSynced(); nonce++ }
                                .onFailure { error = "同步失败：${it.message}" }
                            syncing = false
                        }
                    })
                }
            }
            if (!loading && error == null && visible.isEmpty()) {
                Text("当前筛选条件下无差异项。", style = SolTheme.typography.bodySmall, color = G.success, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(visible.take(400), key = { it.relativePath }) { item ->
                        val (label, fg, bg) = diffBadge(item.status)
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle, border = BorderStroke(D.hairline, G.border)) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TagPill(label, fg = fg, bg = bg)
                                Column(Modifier.weight(1f)) {
                                    Text(item.relativePath, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (!item.isDirectory) {
                                        val ls = if (item.leftSize >= 0) formatFileSize(item.leftSize) else "-"
                                        val rs = if (item.rightSize >= 0) formatFileSize(item.rightSize) else "-"
                                        Text("左 $ls · 右 $rs", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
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

/** 2. ZIP / APK 压缩包差异对比面板。 */
@Composable
internal fun ArchiveCompareSheet(app: GaliaisApplication, first: FileRef, second: FileRef, onDismiss: () -> Unit) {
    var result by remember(first, second) { mutableStateOf<ArchiveDiffResult?>(null) }
    var loading by remember(first, second) { mutableStateOf(true) }
    var error by remember(first, second) { mutableStateOf<String?>(null) }

    LaunchedEffect(first, second) {
        loading = true; error = null
        runCatching {
            val f1 = app.fileManager.stageReadableFile(first)
            val f2 = app.fileManager.stageReadableFile(second)
            withContext(Dispatchers.IO) { FolderCompareEngine.compareArchives(f1, f2) }
        }.onSuccess { result = it }.onFailure { error = "压缩包对比失败：${it.message}" }
        loading = false
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("ZIP / APK 差异对比", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink)
            Text("${first.name}  vs  ${second.name}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            HeaderProgressSlot(loading)
            error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }
            result?.let { r ->
                val delta = r.rightTotalBytes - r.leftTotalBytes
                val sign = if (delta >= 0) "+" else "-"
                Text(
                    "新增 ${r.addedCount} · 删除 ${r.removedCount} · 修改 ${r.modifiedCount} · 未变 ${r.unchangedCount} · 体积变化 $sign${formatFileSize(kotlin.math.abs(delta))}",
                    style = SolTextRole.CodeCaption.style(), color = G.accent,
                )
                val changed = remember(r) { r.entries.filter { it.status != DiffStatus.IDENTICAL } }
                if (changed.isEmpty()) {
                    Text("两个压缩包所有条目与 CRC32 完全一致。", style = SolTheme.typography.bodySmall, color = G.success, modifier = Modifier.padding(vertical = 10.dp))
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(changed.take(400), key = { it.path }) { item ->
                            val (label, fg, bg) = diffBadge(item.status)
                            Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TagPill(label, fg = fg, bg = bg)
                                    Column(Modifier.weight(1f)) {
                                        Text(item.path, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val ls = if (item.leftSize >= 0) formatFileSize(item.leftSize) else "-"
                                        val rs = if (item.rightSize >= 0) formatFileSize(item.rightSize) else "-"
                                        Text("$ls → $rs", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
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

/** 3. Hex 二进制逐字节对比面板。 */
@Composable
internal fun HexCompareSheet(app: GaliaisApplication, first: FileRef, second: FileRef, onDismiss: () -> Unit) {
    var files by remember(first, second) { mutableStateOf<Pair<File, File>?>(null) }
    var summary by remember(first, second) { mutableStateOf<HexCompareSummary?>(null) }
    var offset by remember(first, second) { mutableLongStateOf(0L) }
    var rows by remember(first, second) { mutableStateOf<List<HexDiffRow>>(emptyList()) }
    var loading by remember(first, second) { mutableStateOf(true) }
    var error by remember(first, second) { mutableStateOf<String?>(null) }

    LaunchedEffect(first, second) {
        loading = true; error = null
        runCatching {
            val f1 = app.fileManager.stageReadableFile(first)
            val f2 = app.fileManager.stageReadableFile(second)
            val sum = withContext(Dispatchers.IO) { FolderCompareEngine.compareBinaryFiles(f1, f2) }
            Triple(f1, f2, sum)
        }.onSuccess { (f1, f2, sum) ->
            files = f1 to f2; summary = sum
            offset = ((sum.firstDiffOffset ?: 0L) / 16L) * 16L
        }.onFailure { error = "二进制对比失败：${it.message}" }
        loading = false
    }

    LaunchedEffect(files, offset) {
        val pair = files ?: return@LaunchedEffect
        rows = runCatching { withContext(Dispatchers.IO) { FolderCompareEngine.readHexComparePage(pair.first, pair.second, offset, 512) } }.getOrDefault(emptyList())
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Hex 二进制对比", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink)
            Text("${first.name}  vs  ${second.name}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            HeaderProgressSlot(loading)
            error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }
            summary?.let { s ->
                Text(
                    "左 ${formatFileSize(s.leftSize)} · 右 ${formatFileSize(s.rightSize)} · 差异 ${s.diffByteCount} 字节",
                    style = SolTextRole.CodeCaption.style(), color = if (s.diffByteCount == 0L) G.success else G.warning,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("偏移 0x%X".format(offset), style = SolTextRole.CodeCaption.style(), color = G.inkMuted, modifier = Modifier.weight(1f))
                    CompactActionButton("上一页", enabled = offset > 0L, onClick = { offset = (offset - 512L).coerceAtLeast(0L) })
                    CompactActionButton("下一页", enabled = offset + 512L < maxOf(s.leftSize, s.rightSize), onClick = { offset += 512L })
                    s.firstDiffOffset?.let { firstOff ->
                        CompactActionButton("首处差异", tonal = true, onClick = { offset = (firstOff / 16L) * 16L })
                    }
                }
            }
            Surface(Modifier.fillMaxWidth().heightIn(max = 360.dp), shape = D.codeShape, color = G.codeBg, border = BorderStroke(D.borderWidth, G.codeBorder)) {
                LazyColumn(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(rows, key = { it.offset }) { row ->
                        val lHex = row.leftBytes.joinToString(" ") { "%02X".format(it) }.padEnd(47, ' ')
                        val rHex = row.rightBytes.joinToString(" ") { "%02X".format(it) }
                        Text(
                            "%08X | %s | %s".format(row.offset, lHex, rHex),
                            style = SolTextRole.CodeCaption.style(),
                            color = if (row.differs) G.warning else G.codeInk.copy(alpha = 0.72f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun diffBadge(status: DiffStatus): Triple<String, androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> = when (status) {
    DiffStatus.ONLY_LEFT -> Triple("仅左", G.warning, G.warningTint)
    DiffStatus.ONLY_RIGHT -> Triple("仅右", G.success, G.successTint)
    DiffStatus.MODIFIED -> Triple("不同", G.accent, G.accentContainer)
    DiffStatus.IDENTICAL -> Triple("相同", G.inkMuted, G.surfaceSubtle)
}
