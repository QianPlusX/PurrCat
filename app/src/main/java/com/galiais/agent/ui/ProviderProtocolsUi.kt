package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.BUILTIN_PROTOCOL_CATALOG
import com.galiais.agent.engine.CUSTOM_BASE_PROTOCOL_OPTIONS
import com.galiais.agent.engine.CUSTOM_PROTOCOL_PRESETS
import com.galiais.agent.engine.CustomProtocolSpec
import com.galiais.agent.engine.HostPluginTranslator
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.sanitizeCustomProtocolSlug
import com.galiais.agent.ui.ds.SolTextRole

/** 服务商中心「协议接口」管理页签：展示 4 套内置完整标准协议接口、插件协议与用户自定义协议接口增删改查。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderProtocolsTab(
    customProtocols: List<CustomProtocolSpec>,
    pluginTranslators: List<HostPluginTranslator>,
    onAddCustom: () -> Unit,
    onAddFromPreset: (CustomProtocolSpec) -> Unit,
    onEditCustom: (CustomProtocolSpec) -> Unit,
    onDuplicateCustom: (CustomProtocolSpec) -> Unit,
    onDeleteCustom: (CustomProtocolSpec) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 1. 用户自定义协议接口区
        SectionLabel("自定义协议接口 · ${customProtocols.size}")
        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "可自由添加私有网关、决策模型或第三方 REST/JSON 协议接口（标识 custom:<id>），自动接入密钥池、代理、TLS 与模型拉取。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactActionButton(text = "+ 新建协议接口", tonal = true, onClick = onAddCustom)
                    CUSTOM_PROTOCOL_PRESETS.forEach { preset ->
                        CompactActionButton(
                            text = "模板：${preset.shortLabel}",
                            onClick = { onAddFromPreset(preset) },
                        )
                    }
                }
                if (customProtocols.isEmpty()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            "暂未添加自定义协议接口。可点上方按钮从空白或模板创建，创建后即可在添加/编辑服务商时直接选用。",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkMuted,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else {
                    customProtocols.forEach { spec ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(10.dp),
                            color = G.surfaceSubtle,
                            border = BorderStroke(D.hairline, G.border),
                        ) {
                            Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(spec.name, style = SolTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                                    TagPill(spec.wireId, fg = G.accent, bg = G.accentContainer)
                                    if (spec.isDecisionProtocol) {
                                        TagPill("决策协议", fg = G.success, bg = G.surface)
                                    }
                                }
                                if (spec.description.isNotBlank()) {
                                    Text(spec.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                }
                                Text(
                                    "${spec.httpMethod} ${spec.endpointPath}" +
                                        (if (spec.extraEndpoints.isNotEmpty()) "  ·  +${spec.extraEndpoints.size} 子端点" else "") +
                                        (if (spec.customAuthHeader.isNotBlank()) "  ·  Header: ${spec.customAuthHeader}" else ""),
                                    style = SolTextRole.CodeCaption.style(),
                                    color = G.inkSubtle,
                                )
                                if (spec.extraEndpoints.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        spec.extraEndpoints.entries.take(8).forEach { (k, v) ->
                                            TagPill("$k: $v", fg = G.inkMuted, bg = G.surface)
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    CompactActionButton(text = "编辑", tonal = true, onClick = { onEditCustom(spec) })
                                    CompactActionButton(text = "复制", onClick = { onDuplicateCustom(spec) })
                                    CompactActionButton(text = "删除", onClick = { onDeleteCustom(spec) })
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. 内置完整标准协议接口总览
        SectionLabel("内置完整协议接口 · ${BUILTIN_PROTOCOL_CATALOG.size}")
        BUILTIN_PROTOCOL_CATALOG.forEach { item ->
            CrispCard(padding = PaddingValues(13.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(item.title, style = SolTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                        TagPill(item.protocol.id, fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                    Text(item.summary, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            item.endpoints.forEach { (method, ep) ->
                                Text("$method  $ep", style = SolTextRole.CodeCaption.style(), color = G.ink)
                            }
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        item.capabilities.forEach { cap ->
                            TagPill(cap, fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                    }
                }
            }
        }

        // 3. 插件热注册协议
        if (pluginTranslators.isNotEmpty()) {
            SectionLabel("插件协议转换器 · ${pluginTranslators.size}")
            CrispCard(padding = PaddingValues(13.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pluginTranslators.forEach { tr ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(tr.name, style = SolTheme.typography.labelMedium, color = G.ink)
                                if (tr.description.isNotBlank()) {
                                    Text(tr.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                }
                            }
                            TagPill("plugin:${tr.id}", fg = G.artifact, bg = G.artifactTint)
                        }
                    }
                }
            }
        }
    }
}

private fun parseProtocolKeyValueLines(raw: String, sep: Char): Map<String, String> {
    val out = linkedMapOf<String, String>()
    raw.lineSequence().forEach { line ->
        val t = line.trim()
        val idx = t.indexOf(sep)
        if (idx > 0) {
            val k = t.substring(0, idx).trim()
            val v = t.substring(idx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
    }
    return out
}

/** 自定义协议接口新建/编辑全屏表单。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CustomProtocolEditorDialog(
    initial: CustomProtocolSpec?,
    existingIds: Set<String>,
    onDismiss: () -> Unit,
    onSave: (CustomProtocolSpec) -> Unit,
) {
    val isEditing = initial != null && initial.id in existingIds
    var idText by remember(initial) { mutableStateOf(initial?.id ?: "") }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var shortLabel by remember(initial) { mutableStateOf(initial?.shortLabel ?: "") }
    var description by remember(initial) { mutableStateOf(initial?.description ?: "") }
    var baseProtocol by remember(initial) { mutableStateOf(initial?.baseProtocol ?: ProviderProtocol.OPENAI_CHAT.id) }
    var httpMethod by remember(initial) { mutableStateOf(initial?.httpMethod ?: "POST") }
    var endpointPath by remember(initial) { mutableStateOf(initial?.endpointPath ?: "/v1/chat/completions") }
    var modelsPath by remember(initial) { mutableStateOf(initial?.modelsPath ?: "/v1/models") }
    var healthPath by remember(initial) { mutableStateOf(initial?.healthPath ?: "/health") }
    var defaultAuth by remember(initial) { mutableStateOf(initial?.defaultAuth ?: ProviderAuthMode.BEARER) }
    var customAuthHeader by remember(initial) { mutableStateOf(initial?.customAuthHeader ?: "") }
    var extraEndpointsText by remember(initial) {
        mutableStateOf(initial?.extraEndpoints?.entries?.joinToString("\n") { "${it.key}=${it.value}" } ?: "")
    }
    var defaultHeadersText by remember(initial) {
        mutableStateOf(initial?.defaultHeaders?.entries?.joinToString("\n") { "${it.key}: ${it.value}" } ?: "")
    }
    var requestTemplateJson by remember(initial) { mutableStateOf(initial?.requestTemplateJson ?: "") }
    var responseTextPath by remember(initial) { mutableStateOf(initial?.responseTextPath ?: "") }
    var supportsStreaming by remember(initial) { mutableStateOf(initial?.supportsStreaming ?: true) }
    var supportsVision by remember(initial) { mutableStateOf(initial?.supportsVision ?: true) }
    var isDecisionProtocol by remember(initial) { mutableStateOf(initial?.isDecisionProtocol ?: false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = if (isEditing) "编辑协议接口" else "添加自定义协议接口",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存协议接口",
                modifier = Modifier.weight(1f),
                onClick = {
                    val slug = sanitizeCustomProtocolSlug(idText.ifBlank { name })
                    if (!isEditing && slug in existingIds) {
                        errorMsg = "协议标识 custom:$slug 已存在，请换一个标识"
                        return@PrimaryPillButton
                    }
                    runCatching {
                        CustomProtocolSpec(
                            id = slug,
                            name = name,
                            shortLabel = shortLabel,
                            description = description,
                            baseProtocol = baseProtocol,
                            endpointPath = endpointPath,
                            modelsPath = modelsPath,
                            healthPath = healthPath,
                            httpMethod = httpMethod,
                            defaultAuth = defaultAuth,
                            customAuthHeader = customAuthHeader,
                            defaultHeaders = parseProtocolKeyValueLines(defaultHeadersText, ':'),
                            extraEndpoints = parseProtocolKeyValueLines(extraEndpointsText, '='),
                            requestTemplateJson = requestTemplateJson,
                            responseTextPath = responseTextPath,
                            supportsStreaming = supportsStreaming,
                            supportsVision = supportsVision,
                            isDecisionProtocol = isDecisionProtocol,
                        ).validated()
                    }.onSuccess { validated ->
                        errorMsg = null
                        onSave(validated)
                    }.onFailure { err ->
                        errorMsg = err.message ?: "请检查协议字段格式"
                    }
                },
            )
        },
    ) {
        if (!isEditing) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CUSTOM_PROTOCOL_PRESETS.forEach { preset ->
                    CompactActionButton(
                        text = "套用：${preset.shortLabel}",
                        onClick = {
                            if (idText.isBlank()) idText = preset.id
                            name = preset.name
                            shortLabel = preset.shortLabel
                            description = preset.description
                            baseProtocol = preset.baseProtocol
                            httpMethod = preset.httpMethod
                            endpointPath = preset.endpointPath
                            modelsPath = preset.modelsPath
                            healthPath = preset.healthPath
                            defaultAuth = preset.defaultAuth
                            customAuthHeader = preset.customAuthHeader
                            extraEndpointsText = preset.extraEndpoints.entries.joinToString("\n") { "${it.key}=${it.value}" }
                            requestTemplateJson = preset.requestTemplateJson
                            responseTextPath = preset.responseTextPath
                            supportsStreaming = preset.supportsStreaming
                            supportsVision = preset.supportsVision
                            isDecisionProtocol = preset.isDecisionProtocol
                            errorMsg = null
                        },
                    )
                }
            }
        }

        errorMsg?.let { err ->
            Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.dangerTint) {
                Text(err, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(10.dp))
            }
        }

        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("基础标识与兼容适配", style = SolTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                GaliaisTextField(
                    value = name,
                    onValueChange = { name = it.take(48); if (!isEditing && idText.isBlank()) idText = sanitizeCustomProtocolSlug(it) },
                    label = { Text("协议接口名称（如 自研决策网关）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = idText,
                    onValueChange = { idText = it.lowercase().take(48) },
                    enabled = !isEditing,
                    label = { Text("协议标识 slug（路由为 custom:${sanitizeCustomProtocolSlug(idText).ifEmpty { "slug" }}）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = shortLabel,
                    onValueChange = { shortLabel = it.take(16) },
                    label = { Text("短徽章文案（可选，如 决策V2）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = description,
                    onValueChange = { description = it.take(200) },
                    label = { Text("协议说明（可选）") },
                    singleLine = false,
                    maxLines = 3,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("底层协议适配", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CUSTOM_BASE_PROTOCOL_OPTIONS.forEach { (id, label) ->
                        SelectableChip(
                            text = label,
                            selected = baseProtocol == id,
                            onClick = { baseProtocol = id },
                        )
                    }
                }
            }
        }

        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("端点路径与认证", style = SolTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                SegmentedPillBar(
                    options = listOf("POST" to "POST", "GET" to "GET", "PUT" to "PUT"),
                    selected = httpMethod,
                    onSelect = { httpMethod = it },
                )
                GaliaisTextField(
                    value = endpointPath,
                    onValueChange = { endpointPath = it.trim() },
                    label = { Text("主接口路径（支持 {model}，如 /v1/chat/completions）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = modelsPath,
                        onValueChange = { modelsPath = it.trim() },
                        label = { Text("模型列表路径") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    GaliaisTextField(
                        value = healthPath,
                        onValueChange = { healthPath = it.trim() },
                        label = { Text("健康探活路径") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                }
                Text("默认认证方式", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ProviderAuthMode.entries.forEach { am ->
                        SelectableChip(text = am.label, selected = defaultAuth == am, onClick = { defaultAuth = am })
                    }
                }
                GaliaisTextField(
                    value = customAuthHeader,
                    onValueChange = { customAuthHeader = it.trim() },
                    label = { Text("自定义认证请求头（可选，如 X-Api-Token，留空按上方方式）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = extraEndpointsText,
                    onValueChange = { extraEndpointsText = it },
                    label = { Text("扩展子端点映射（每行 key=/path，如 guard=/v1/guard）") },
                    minLines = 2,
                    maxLines = 6,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = defaultHeadersText,
                    onValueChange = { defaultHeadersText = it },
                    label = { Text("默认附加请求头（每行 Header: Value）") },
                    minLines = 2,
                    maxLines = 4,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = requestTemplateJson,
                    onValueChange = { requestTemplateJson = it },
                    label = { Text("默认请求 JSON 模板（可选，如 {\"temperature\":0.1}）") },
                    minLines = 2,
                    maxLines = 5,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = responseTextPath,
                    onValueChange = { responseTextPath = it.trim() },
                    label = { Text("响应 JSONPath 提取（可选，如 choices[0].message.content）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Hairline()
                SettingsToggleRow(title = "支持流式响应（SSE）", subtitle = "对话流式输出协议开启", checked = supportsStreaming, onCheckedChange = { supportsStreaming = it })
                SettingsToggleRow(title = "支持多模态图像输入", subtitle = "允许携带屏幕截图或图片", checked = supportsVision, onCheckedChange = { supportsVision = it })
                SettingsToggleRow(title = "可用于 Skydive 决策模型", subtitle = "在 Skydive 决策模型配置中作为可选服务商协议展示", checked = isDecisionProtocol, onCheckedChange = { isDecisionProtocol = it })
            }
        }
    }
}
