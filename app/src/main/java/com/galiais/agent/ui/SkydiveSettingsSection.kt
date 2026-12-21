package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CUSTOM_PROTOCOL_PREFIX
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.SKYDIVE_BACKEND_AUTO
import com.galiais.agent.engine.mobile.SKYDIVE_BACKEND_CUSTOM
import com.galiais.agent.engine.mobile.SKYDIVE_BACKEND_GATEWAY
import com.galiais.agent.engine.mobile.SKYDIVE_BACKEND_OPENAI
import com.galiais.agent.engine.mobile.SKYDIVE_MODE_ACT
import com.galiais.agent.engine.mobile.SKYDIVE_MODE_GUIDE
import com.galiais.agent.engine.mobile.SKYDIVE_MODE_HYBRID
import com.galiais.agent.engine.mobile.SKYDIVE_ROLE_BOTH
import com.galiais.agent.engine.mobile.SKYDIVE_ROLE_GUARDIAN
import com.galiais.agent.engine.mobile.SKYDIVE_ROLE_PLANNER
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Skydive 核心交互架构与决策模型绑定配置区块（默认关闭，挂载于「手机操控 → 能力与策略」标签内）。
 * 不内置任何专有第三方模型，完全复用 PurrCat 服务商、标准 OpenAI 兼容协议或用户自定义协议接口。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SkydiveSettingsSection(
    app: GaliaisApplication,
    cfg: MobileUseConfig,
    providers: List<CustomProvider>,
    onUpdateConfig: (MobileUseConfig, String?) -> Unit,
) {
    val sky = cfg.skydive
    val dm = sky.decisionModel
    val scope = rememberCoroutineScope()

    var endpointText by remember(dm.endpointUrl) { mutableStateOf(dm.endpointUrl) }
    var apiKeyText by remember(dm.apiKey) { mutableStateOf(dm.apiKey) }
    var modelText by remember(dm.model) { mutableStateOf(dm.model) }
    var providerIdText by remember(dm.providerId) { mutableStateOf(dm.providerId) }
    var customProtocolIdText by remember(dm.customProtocolId) { mutableStateOf(dm.customProtocolId) }
    var fallbackProviderText by remember(dm.fallbackProviderId) { mutableStateOf(dm.fallbackProviderId) }
    var fallbackModelText by remember(dm.fallbackModel) { mutableStateOf(dm.fallbackModel) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    fun buildEditedConfig(): MobileUseConfig = cfg.copy(
        skydive = sky.copy(
            decisionModel = dm.copy(
                endpointUrl = endpointText.trim(),
                apiKey = apiKeyText.trim(),
                model = modelText.trim(),
                providerId = providerIdText.trim(),
                customProtocolId = customProtocolIdText.trim(),
                fallbackProviderId = fallbackProviderText.trim(),
                fallbackModel = fallbackModelText.trim(),
            ),
        ),
    )

    SectionLabel("Skydive 视觉协同引擎")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsToggleRow(
                title = "启用 Skydive 视觉协同引擎",
                subtitle = if (sky.enabled) "已开启 · 支持屏幕引导、虚拟指针、触屏 NACK、ClickPacing 与决策模型协同" else "默认关闭 · 开启后可配置屏幕引导、防触屏抢占、UI 树裁剪与外部决策模型",
                checked = sky.enabled,
                onCheckedChange = {
                    onUpdateConfig(
                        cfg.copy(skydive = sky.copy(enabled = it)),
                        if (it) "已开启 Skydive 视觉协同引擎" else "已关闭 Skydive 视觉协同引擎",
                    )
                },
            )
            if (sky.enabled) {
                Hairline()
                SegmentedPillBar(
                    options = listOf(
                        SKYDIVE_MODE_ACT to "自动执行",
                        SKYDIVE_MODE_GUIDE to "仅引导",
                        SKYDIVE_MODE_HYBRID to "混合确认",
                    ),
                    selected = sky.defaultMode,
                    onSelect = { onUpdateConfig(cfg.copy(skydive = sky.copy(defaultMode = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "AI 虚拟指针与点击波纹",
                    subtitle = "执行点击/滑动前展示平滑移动的虚拟光标与触点反馈",
                    checked = sky.showVirtualCursor,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(showVirtualCursor = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "屏幕矢量引导浮层",
                    subtitle = "允许在屏幕叠加非阻塞方框、箭头、圆圈与文字指引（截屏自动隐身）",
                    checked = sky.enableGuideOverlay,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(enableGuideOverlay = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "用户触屏即时让权（NACK）",
                    subtitle = "检测到真实物理点击、滚动或切窗后立即阻断过期坐标操作并重感知",
                    checked = sky.pauseOnUserTouch,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(pauseOnUserTouch = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "ClickPacing 原地倒计时确认",
                    subtitle = "高风险或低置信度步骤在目标坐标附近弹出倒计时确认卡（超时默认取消）",
                    checked = sky.clickPacingConfirm,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(clickPacingConfirm = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "9 阶段 UI 树语义裁剪",
                    subtitle = "折叠冗余包装容器、合并同行文本、缩短超长链接并提取焦点上下文",
                    checked = sky.pruneUiTree,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(pruneUiTree = it)), null) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "隐私与密码屏自动保护",
                    subtitle = "检测到无痕浏览页或活跃密码输入框时自动暂停自主操作",
                    checked = sky.detectPrivateScreens,
                    onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(detectPrivateScreens = it)), null) },
                )
            }
        }
    }

    if (!sky.enabled) return

    SectionLabel("Skydive 决策模型（可选协同）")
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsToggleRow(
                title = "启用决策模型协同",
                subtitle = "通过标准 OpenAI JSON Schema 协议调用任意 PurrCat 服务商、兼容端点或自定义协议接口",
                checked = dm.enabled,
                onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(decisionModel = dm.copy(enabled = it))), null) },
            )
            Hairline()
            Text("调用通道", style = SolTheme.typography.labelMedium, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    SKYDIVE_BACKEND_AUTO to "自动匹配",
                    SKYDIVE_BACKEND_GATEWAY to "PurrCat 服务商",
                    SKYDIVE_BACKEND_OPENAI to "OpenAI 兼容直连",
                    SKYDIVE_BACKEND_CUSTOM to "自定义协议接口",
                ).forEach { (id, label) ->
                    CompactActionButton(
                        text = label,
                        tonal = dm.backend == id,
                        onClick = { onUpdateConfig(cfg.copy(skydive = sky.copy(decisionModel = dm.copy(backend = id))), null) },
                    )
                }
            }
            Text("协作角色", style = SolTheme.typography.labelMedium, color = G.ink)
            SegmentedPillBar(
                options = listOf(
                    SKYDIVE_ROLE_BOTH to "规划 + 守护",
                    SKYDIVE_ROLE_PLANNER to "仅规划",
                    SKYDIVE_ROLE_GUARDIAN to "仅安全守护",
                ),
                selected = dm.role,
                onSelect = { onUpdateConfig(cfg.copy(skydive = sky.copy(decisionModel = dm.copy(role = it))), null) },
            )

            if (providers.isNotEmpty() && dm.backend != SKYDIVE_BACKEND_OPENAI) {
                Text("选择已配置的服务商（复用加密密钥池）", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    providers.take(10).forEach { p ->
                        val selected = providerIdText == p.id
                        CompactActionButton(
                            text = "${p.name.ifBlank { p.id }.take(16)} · ${p.displayTypeBadge()}",
                            tonal = selected,
                            onClick = {
                                providerIdText = if (selected) "" else p.id
                                if (!selected) {
                                    endpointText = ""
                                    if (p.customProtocolId.startsWith(CUSTOM_PROTOCOL_PREFIX)) {
                                        customProtocolIdText = p.customProtocolId
                                    } else {
                                        customProtocolIdText = ""
                                    }
                                    if (modelText.isBlank() && p.models.isNotEmpty()) {
                                        modelText = p.models.first()
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (dm.backend == SKYDIVE_BACKEND_OPENAI || (dm.backend == SKYDIVE_BACKEND_AUTO && providerIdText.isBlank())) {
                GaliaisTextField(
                    value = endpointText,
                    onValueChange = { endpointText = it },
                    label = { Text("OpenAI 兼容接口地址（如 https://api.example.com/v1）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = apiKeyText,
                    onValueChange = { apiKeyText = it },
                    label = { Text("API Key（本地加密存储，不外泄）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (dm.backend == SKYDIVE_BACKEND_CUSTOM) {
                GaliaisTextField(
                    value = customProtocolIdText,
                    onValueChange = { customProtocolIdText = it.trim() },
                    label = { Text("自定义协议标识（如 custom:my_proto）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            GaliaisTextField(
                value = modelText,
                onValueChange = { modelText = it },
                label = { Text("决策模型 ID（填写服务商支持的模型名）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (providers.isNotEmpty()) {
                Text("可选 System-2 生成式兜底服务商", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    providers.take(8).forEach { p ->
                        val selected = fallbackProviderText == p.id
                        CompactActionButton(
                            text = p.name.ifBlank { p.id }.take(18),
                            tonal = selected,
                            onClick = {
                                fallbackProviderText = if (selected) "" else p.id
                                if (!selected && fallbackModelText.isBlank() && p.models.isNotEmpty()) {
                                    fallbackModelText = p.models.first()
                                }
                            },
                        )
                    }
                }
                if (fallbackProviderText.isNotBlank()) {
                    GaliaisTextField(
                        value = fallbackModelText,
                        onValueChange = { fallbackModelText = it },
                        label = { Text("System-2 兜底模型 ID（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Hairline()
            SettingsToggleRow(
                title = "多模态截图联合决策",
                subtitle = "在决策与安全守护调用中附带当前屏幕截图",
                checked = dm.sendScreenshot,
                onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(decisionModel = dm.copy(sendScreenshot = it))), null) },
            )
            Hairline()
            SettingsToggleRow(
                title = "标准 JSON Schema 结构化输出",
                subtitle = "优先使用标准 OpenAI response_format: json_schema 约束决策结果（不支持时自动降级）",
                checked = dm.useJsonSchema,
                onCheckedChange = { onUpdateConfig(cfg.copy(skydive = sky.copy(decisionModel = dm.copy(useJsonSchema = it))), null) },
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton(
                    text = "保存决策配置",
                    tonal = true,
                    enabled = !testing,
                    onClick = { onUpdateConfig(buildEditedConfig(), "已保存并同步 Skydive 决策配置") },
                )
                SecondaryPillButton(
                    text = if (testing) "实测中…" else "测试决策模型",
                    enabled = !testing,
                    onClick = {
                        val edited = buildEditedConfig()
                        onUpdateConfig(edited, null)
                        scope.launch {
                            testing = true
                            testResult = null
                            try {
                                val res = app.runtime.hubRequest(
                                    "skydive/testDecisionModel",
                                    JSONObject().put("config", edited.skydive.toJson(redactSecret = false)),
                                    timeoutMs = 25_000L,
                                )
                                val ok = res.optBoolean("ok", false)
                                val backend = res.optString("backend", "")
                                val ms = res.optDouble("latencyMs", 0.0).toInt()
                                val dec = res.optJSONObject("smokeDecision")
                                testResult = if (ok) {
                                    buildString {
                                        append("连接通过 · 通道: $backend · 耗时: ${ms}ms")
                                        if (dec != null) {
                                            append("\n结构化决策验证: ${dec.optString("label", "")} · safe=${dec.optBoolean("safe", true)}")
                                        }
                                    }
                                } else {
                                    "连接失败（$backend）：${res.optString("error", "未知错误")}"
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                testResult = "测试异常：${e.message}"
                            } finally {
                                testing = false
                            }
                        }
                    },
                )
            }
            if (!testResult.isNullOrBlank()) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Text(
                        testResult!!,
                        style = SolTheme.typography.labelSmall,
                        fontFamily = Mono,
                        color = G.inkMuted,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
    }
}
