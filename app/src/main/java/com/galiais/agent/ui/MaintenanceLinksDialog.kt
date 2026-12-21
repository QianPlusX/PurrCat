package com.galiais.agent.ui

import com.galiais.agent.ui.ds.rememberSolClipboard

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolCopyAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MaintenanceLinksDialog(app: GaliaisApplication, state: MaintenanceState, dismiss: () -> Unit) {
    val manager = app.conversations.maintenance
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<LinkResult?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var ref by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var visible by remember { mutableIntStateOf(8) }
    suspend fun refresh() {
        result = manager.links(state)
        if (result == null) message = "尚无检查结果"
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { message = e.message?.take(120) ?: "操作失败，请重新检查" }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { action { refresh() } }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val digest = result?.audit?.digest
        if (uri != null && digest != null) action {
            val bytes = manager.linkPackage(state, digest)
            withContext(Dispatchers.IO) {
                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入所选位置" }.use { it.write(bytes) }
            }
            message = "已导出补丁包，原件未改动"
        }
    }
    GaliaisAlertDialog("链接与反馈", onDismissRequest = dismiss, confirmText = "关闭", dismissText = null,
        onConfirm = dismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val data = result
            if (busy) Text("正在核对", color = G.inkMuted)
            if (message.isNotEmpty()) Text(message, color = G.ink)
            if (data == null) return@Column
            val audit = data.audit
            val firstByTarget = remember(audit) { audit.failures.groupBy { it.target }.mapValues { it.value.first() } }
            Text("提交 " + audit.head.take(12) + " · 已检查 " + audit.checks + " 个链接",
                style = SolTheme.typography.labelMedium, color = G.ink)
            Text(data.sync + " · 关联 " + data.notices.size + " 条反馈", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (audit.ignored > 0) Text("未覆盖 " + audit.ignored + " 处复杂语法", color = G.warning)
            val outside = audit.json.getJSONObject("report").optInt("outside")
            if (outside > 0) Text("范围外 $outside 个链接未检查", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (audit.patch != null) {
                Text("补丁已复验，尚未合入", style = SolTheme.typography.titleSmall, color = G.accent)
                Text("导出包含补丁、检查证据和关联回复草稿，请保存到可信位置。",
                    style = SolTheme.typography.bodySmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompactActionButton(if (expanded) "收起差异" else "查看差异", onClick = { expanded = !expanded })
                    CompactActionButton("导出补丁包", primary = true, enabled = !busy,
                        onClick = { export.launch("links-" + audit.head.take(12) + ".zip") })
                }
                if (expanded) Text(audit.patch.pretty(6000), style = SolTheme.typography.bodySmall, color = G.ink)
            }
            if (data.notices.isNotEmpty()) {
                val clipboard = rememberSolClipboard()
                SolCopyAction("复制回复草稿", targetKey = data) {
                    clipboard.write("回复草稿", data.drafts())
                }
                Text(data.drafts().pretty(1500), style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            for (failure in audit.failures.take(visible)) {
                Hairline()
                Text(failure.file + " · 第 " + failure.line + " 行", style = SolTheme.typography.labelMedium, color = G.ink)
                val reason = when (failure.reason) {
                    "scope" -> "超出目录范围"
                    "anchor" -> "锚点待核对"
                    "missing" -> "目标缺失"
                    else -> "文件类型不支持"
                }
                val path = failure.target
                Text(path + (failure.replacement?.let { " → $it" } ?: " · $reason"),
                    style = SolTheme.typography.bodySmall, color = G.inkMuted)
                if (selected == path && firstByTarget[path] === failure) {
                    GaliaisTextField(value = ref, onValueChange = { ref = it }, label = { Text("本地反馈编号") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    CompactActionButton("保存关联", enabled = !busy && ref.isNotBlank(), onClick = {
                        action {
                            manager.noteLink(state, ref.trim(), path)
                            selected = null
                            ref = ""
                            refresh()
                        }
                    })
                } else if (firstByTarget[path] === failure) {
                    CompactActionButton("关联本地反馈", onClick = { selected = path; ref = "" })
                }
            }
            if (visible < audit.failures.size) CompactActionButton("显示更多", onClick = { visible += 8 })
        }
    }
}
