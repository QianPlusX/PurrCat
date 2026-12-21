package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.*
import org.json.JSONObject

/** 编辑器顶部的智能粘贴识别入口：支持一键读取剪贴板或粘贴 cURL / .env / Claude settings / OpenCode / Deep-Link / 裸文本。 */
@Composable
internal fun SmartPasteImportBanner(
    detectedClipboardDraft: ParsedProviderDraft?,
    onApplyDraft: (ParsedProviderDraft) -> Unit,
    onOpenManualPaste: () -> Unit,
) {
    CrispCard(
        padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        background = if (detectedClipboardDraft != null) G.accentContainer.copy(alpha = if (G.dark) 0.28f else 0.45f) else G.surfaceSubtle,
        borderColor = if (detectedClipboardDraft != null) G.accent.copy(alpha = 0.45f) else G.border,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (detectedClipboardDraft != null) "检测到剪贴板配置 · ${detectedClipboardDraft.sourceLabel}" else "粘贴并导入配置",
                        style = SolTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (detectedClipboardDraft != null) G.accent else G.ink,
                    )
                    Text(
                        if (detectedClipboardDraft != null) {
                            buildString {
                                append(formatProviderHost(detectedClipboardDraft.baseUrl).ifBlank { detectedClipboardDraft.name })
                                if (detectedClipboardDraft.apiKey.isNotBlank()) append(" · 含 Key")
                                if (detectedClipboardDraft.models.isNotEmpty()) append(" · ${detectedClipboardDraft.models.size} 模型")
                            }
                        } else {
                            "支持粘贴 cURL、.env、Claude settings、OpenCode、链接或“地址+Key”"
                        },
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (detectedClipboardDraft != null) {
                    CompactActionButton(text = "填入配置", tonal = true, onClick = { onApplyDraft(detectedClipboardDraft) })
                }
                CompactActionButton(text = "粘贴解析", onClick = onOpenManualPaste)
            }
        }
    }
}

@Composable
internal fun SmartPasteInputDialog(
    onDismiss: () -> Unit,
    onParsed: (ParsedProviderDraft) -> Unit,
) {
    var rawText by remember { mutableStateOf("") }
    var parseErr by remember { mutableStateOf<String?>(null) }
    val preview = remember(rawText) { parsePastedProvider(rawText) }

    GaliaisAlertDialog(
        title = "从剪贴板导入",
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "支持地址+Key、cURL、.env、export、Claude/OpenCode 配置或 galiais:// 链接，自动忽略示例密钥",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                GaliaisTextField(
                    value = rawText,
                    onValueChange = { rawText = it; parseErr = null },
                    label = { Text("粘贴任意配置片段") },
                    minLines = 4,
                    maxLines = 8,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                preview?.let { draft ->
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(9.dp), color = G.successTint) {
                        Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("已识别：${draft.sourceLabel}", style = SolTheme.typography.labelSmall, color = G.success, fontWeight = FontWeight.SemiBold)
                            Text("地址：${draft.baseUrl}", style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val extras = buildList {
                                draft.protocol?.let { add("协议 ${it.shortLabel}") }
                                if (draft.apiKey.isNotBlank()) add("Key ${maskApiKey(draft.apiKey)}")
                                if (draft.models.isNotEmpty()) add("${draft.models.size} 个模型")
                                if (draft.headers.isNotEmpty()) add("${draft.headers.size} 个请求头")
                            }
                            if (extras.isNotEmpty()) {
                                Text(extras.joinToString(" · "), style = SolTheme.typography.labelSmall, color = G.inkMuted)
                            }
                            if (draft.warning.isNotBlank()) {
                                Text(draft.warning, style = SolTheme.typography.labelSmall, color = G.warning)
                            }
                        }
                    }
                }
                parseErr?.let {
                    Text(it, style = SolTheme.typography.bodySmall, color = G.danger)
                }
            }
        },
        confirmButton = {
            PrimaryPillButton("填入表单", enabled = rawText.isNotBlank(), onClick = {
                val parsed = parsePastedProvider(rawText)
                if (parsed == null) {
                    parseErr = "未能从中识别出有效的服务商 URL，请检查粘贴内容"
                } else {
                    onParsed(parsed)
                }
            })
        },
        dismissButton = { SecondaryPillButton("取消", onClick = onDismiss) },
    )
}

@Composable
internal fun OriginRewriteDialog(
    currentBaseUrl: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    var newOrigin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    GaliaisAlertDialog(
        title = "批量切换主机地址",
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "只修改协议、主机和端口，保留各 API 路径。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                if (currentBaseUrl.isNotBlank()) {
                    Text("当前主地址：$currentBaseUrl", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                GaliaisTextField(
                    value = newOrigin,
                    onValueChange = { newOrigin = it; err = null },
                    label = { Text("新主机地址") },
                    singleLine = true,
                    isError = err != null,
                    supportingText = err?.let { msg -> { Text(msg, color = G.danger) } },
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            PrimaryPillButton("立即替换", enabled = newOrigin.isNotBlank(), onClick = {
                runCatching { validateProviderBaseUrl(newOrigin) }
                    .onSuccess { onApply(newOrigin.trim()) }
                    .onFailure { err = it.message ?: "主机地址无效" }
            })
        },
        dismissButton = { SecondaryPillButton("取消", onClick = onDismiss) },
    )
}

/** 诊断报告卡片：展示连通性、四协议探测、模型、推理与余额结果，并提供一键自动修复。 */
@Composable
internal fun ProviderDiagnosticsResultCard(
    report: JSONObject,
    onApplyFixes: (JSONObject) -> Unit,
    onDismiss: () -> Unit,
) {
    val checks = report.optJSONArray("checks")
    val fixes = report.optJSONObject("fixes")
    val totalMs = report.optInt("totalMs")
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(11.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(0.75.dp, G.borderStrong),
    ) {
        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("诊断结果 · ${totalMs}ms", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                if (fixes != null && fixes.length() > 0) {
                    CompactActionButton(text = "应用修复", tonal = true, onClick = { onApplyFixes(fixes) })
                }
                CompactActionButton(text = "收起", onClick = onDismiss)
            }
            if (checks != null) {
                for (i in 0 until checks.length()) {
                    val item = checks.optJSONObject(i) ?: continue
                    val ok = item.optBoolean("ok", false)
                    val title = item.optString("title")
                    val detail = item.optString("detail")
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = D.shape(8.dp),
                        color = if (ok) G.successTint else G.dangerTint,
                    ) {
                        Column(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, style = SolTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = if (ok) G.success else G.danger)
                            if (detail.isNotBlank()) {
                                Text(detail, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 单模型 × 四协议矩阵探测弹窗，一键写入每模型最优协议路由。 */
@Composable
internal fun ProviderMatrixProbeDialog(
    result: JSONObject,
    onDismiss: () -> Unit,
    onApplyRecommended: (Map<String, String>) -> Unit,
) {
    val rowsArr = result.optJSONArray("rows")
    val recObj = result.optJSONObject("recommendedMap")
    val recommended = remember(result) {
        buildMap {
            recObj?.keys()?.forEach { k ->
                val v = recObj.optString(k).trim()
                if (k.isNotBlank() && v.isNotBlank()) put(k, v)
            }
        }
    }
    val rowList = remember(result) {
        buildList {
            if (rowsArr != null) {
                for (i in 0 until rowsArr.length()) {
                    rowsArr.optJSONObject(i)?.let { add(it) }
                }
            }
        }
    }
    GaliaisSheetScaffold(
        title = "单模型 × 四协议矩阵探测",
        subtitle = "共实测 ${rowList.size} 个模型 · 发现 ${recommended.size} 条协议覆写建议",
        onDismiss = onDismiss,
        scrollable = false,
        footer = {
            SecondaryPillButton("关闭", onClick = onDismiss)
            if (recommended.isNotEmpty()) {
                PrimaryPillButton("应用 ${recommended.size} 条协议路由", modifier = Modifier.weight(1f), onClick = { onApplyRecommended(recommended) })
            }
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(rowList, key = { idx, it -> "$idx:${it.optString("model")}" }) { _, row ->
                val model = row.optString("model")
                val resObj = row.optJSONObject("results")
                val rec = row.optString("recommended")
                Surface(
                    Modifier.fillMaxWidth(),
                    shape = D.shape(9.dp),
                    color = G.surfaceSubtle,
                    border = BorderStroke(0.5.dp, G.border),
                ) {
                    Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(model, style = SolTextRole.Code.style(), fontWeight = FontWeight.Medium, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (rec.isNotBlank()) {
                                TagPill("推荐 ${ProviderProtocol.of(rec).shortLabel}", fg = G.accent, bg = G.accentContainer)
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ProviderProtocol.entries.forEach { proto ->
                                val cell = resObj?.optJSONObject(proto.id)
                                val ok = cell?.optBoolean("ok", false) == true
                                val ms = cell?.optInt("ms") ?: 0
                                val code = cell?.optInt("status") ?: 0
                                val label = if (ok) "${proto.shortLabel} ✓ ${ms}ms" else "${proto.shortLabel} × ${if (code > 0) code else "ERR"}"
                                Text(
                                    label,
                                    style = SolTextRole.CodeCaption.style(),
                                    color = if (ok) G.success else G.inkSubtle,
                                    modifier = Modifier
                                        .clip(D.chipShape)
                                        .background(if (ok) G.successTint else G.surface)
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
