package com.galiais.agent.ui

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
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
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
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.PcGuardBuiltinRule
import com.galiais.agent.engine.PcGuardCustomRule
import com.galiais.agent.engine.PcGuardPolicy
import com.galiais.agent.engine.PcGuardTestResult
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.launch

/**
 * 电脑操控底层命令安全护栏面板（独立于 Codex「Guardian 子代理」审批策略）：
 * - 总开关与敏感窗口防护开关；
 * - 全部内置规则（含 DISK_WIPE / RM_RF_ROOT 等）逐条可切「拦截 / 确认 / 放行」；
 * - 用户可自由添加、启停、编辑与删除自定义命令规则（包含 / 前缀 / 正则，支持白名单放行、弹窗确认、直接拦截）；
 * - 内置实时命令试测，所见即所得验证命中结果。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComputerUseGuardPanel(
    app: GaliaisApplication,
    policy: PcGuardPolicy,
    runtimeReady: Boolean,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var builtinExpanded by remember { mutableStateOf(true) }
    var editingRule by remember { mutableStateOf<PcGuardCustomRule?>(null) }
    var creatingRule by remember { mutableStateOf(false) }
    var testInput by remember { mutableStateOf("") }
    var testBusy by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<PcGuardTestResult?>(null) }
    var confirmReset by remember { mutableStateOf(false) }

    fun runPolicyUpdate(block: suspend () -> Unit) {
        if (saving || !runtimeReady) return
        saving = true
        scope.launch {
            try {
                block()
            } catch (err: Exception) {
                app.conversations.notify("更新安全护栏失败：${err.message ?: "请重试"}")
            } finally {
                saving = false
            }
        }
    }

    // 1. 总开关与定位说明卡
    SectionHeader("命令安全护栏") {
        if (policy.hasRelaxedDefaults && runtimeReady) {
            CompactActionButton("恢复默认", enabled = !saving, onClick = { confirmReset = true })
        }
        CompactActionButton(
            text = "添加命令",
            icon = GaliaisIcons.Add,
            primary = true,
            enabled = runtimeReady && !saving,
            onClick = { creatingRule = true },
        )
    }

    CrispCard(
        background = if (policy.enabled) G.surface else G.warningTint,
        borderColor = if (policy.enabled) G.border else G.warning.copy(alpha = 0.5f),
        padding = PaddingValues(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "启用电脑操控底层安全护栏",
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                        )
                        TagPill(
                            text = if (policy.enabled) "已开启" else "已关闭",
                            fg = if (policy.enabled) G.success else G.warning,
                            bg = if (policy.enabled) G.successTint else G.surface,
                        )
                    }
                    Text(
                        "仅管控远程电脑操控命令与敏感窗口，独立于 Codex「Guardian 子代理」，AI 不可修改",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }
                GaliaisSwitch(
                    checked = policy.enabled,
                    enabled = runtimeReady && !saving,
                    onCheckedChange = { checked ->
                        runPolicyUpdate { app.computerUse.updateGuardPolicy(enabled = checked) }
                    },
                )
            }

            if (policy.enabled) {
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "密码框与敏感应用保护",
                            style = SolTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = G.ink,
                        )
                        Text(
                            "拦截密码管理器、系统认证窗口与密码框的自动化操作",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    GaliaisSwitch(
                        checked = policy.sensitiveAppGuard,
                        enabled = runtimeReady && !saving,
                        onCheckedChange = { checked ->
                            runPolicyUpdate { app.computerUse.updateGuardPolicy(sensitiveAppGuard = checked) }
                        },
                    )
                }

                Hairline()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CompactActionButton(
                        text = "极高危全改弹窗确认",
                        tonal = true,
                        enabled = runtimeReady && !saving,
                        onClick = {
                            runPolicyUpdate {
                                app.computerUse.updateGuardPolicy(allCriticalConfirm = true)
                                app.conversations.notify("已将高危内置规则改为「弹窗确认」")
                            }
                        },
                    )
                    CompactActionButton(
                        text = if (builtinExpanded) "收起内置规则 (${policy.builtinRules.size})" else "展开内置规则 (${policy.builtinRules.size})",
                        onClick = { builtinExpanded = !builtinExpanded },
                    )
                }
            } else {
                Text(
                    "命令拦截与弹窗确认已关闭，仅保留主机权限档位与急停",
                    style = SolTheme.typography.bodySmall,
                    color = G.warning,
                )
            }

            Text(
                "执行 rm -rf、mkfs 等底层命令时，主机权限需为「完全管理」",
                style = SolTheme.typography.labelSmall,
                color = G.inkSubtle,
            )
        }
    }

    // 2. 自定义命令规则（白名单放行 / 弹窗确认 / 直接拦截）
    SectionHeader("自定义命令规则 · ${policy.customRules.size}") {
        CompactActionButton(
            text = "新增规则",
            icon = GaliaisIcons.Add,
            tonal = true,
            enabled = runtimeReady && !saving,
            onClick = { creatingRule = true },
        )
    }

    if (policy.customRules.isEmpty()) {
        CrispCard(padding = PaddingValues(12.dp)) {
            Text(
                "暂无自定义规则，可点击右上角「新增规则」按命令配置放行、确认或拦截。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    } else {
        CrispCard(padding = PaddingValues(0.dp)) {
            policy.customRules.forEachIndexed { idx, rule ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = runtimeReady && !saving) { editingRule = rule }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    rule.title.ifBlank { rule.pattern },
                                    style = SolTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (rule.enabled) G.ink else G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                GuardActionBadge(rule.action)
                                TagPill(rule.matchTypeLabel, fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                            Text(
                                rule.pattern,
                                style = SolTextRole.CodeCaption.style(),
                                color = if (rule.enabled) G.inkMuted else G.inkSubtle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        GaliaisSwitch(
                            checked = rule.enabled,
                            enabled = runtimeReady && !saving,
                            onCheckedChange = { checked ->
                                runPolicyUpdate {
                                    app.computerUse.upsertCustomGuardRule(
                                        id = rule.id,
                                        title = rule.title,
                                        pattern = rule.pattern,
                                        matchType = rule.matchType,
                                        action = rule.action,
                                        enabled = checked,
                                    )
                                }
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactActionButton("编辑", enabled = runtimeReady && !saving, onClick = { editingRule = rule })
                        CompactActionButton("删除", danger = true, enabled = runtimeReady && !saving, onClick = {
                            runPolicyUpdate { app.computerUse.removeCustomGuardRule(rule.id) }
                        })
                    }
                }
                if (idx < policy.customRules.lastIndex) Hairline()
            }
        }
    }

    // 3. 内置防护规则逐条切换（拦截 / 确认 / 放行）
    if (policy.enabled && builtinExpanded && policy.builtinRules.isNotEmpty()) {
        SectionHeader("内置防护规则 · ${policy.builtinRules.size}") {
            Text("优先级：自定义拦截 > 自定义放行 > 内置", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
        }
        CrispCard(padding = PaddingValues(0.dp)) {
            policy.builtinRules.forEachIndexed { idx, rule ->
                BuiltinGuardRuleRow(
                    rule = rule,
                    enabled = runtimeReady && !saving && (rule.id != "SENSITIVE_INPUT_GUARD" || policy.sensitiveAppGuard),
                    onSelectAction = { nextAction ->
                        runPolicyUpdate {
                            app.computerUse.updateGuardPolicy(builtinActions = mapOf(rule.id to nextAction))
                        }
                    },
                )
                if (idx < policy.builtinRules.lastIndex) Hairline()
            }
        }
    }

    // 4. 实时命令试测（验证当前策略对具体命令的实际生效结果）
    if (runtimeReady) {
        CrispCard(padding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("命令策略试测", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GaliaisTextField(
                        value = testInput,
                        onValueChange = { testInput = it },
                        placeholder = { Text("输入命令试测，如 mkfs.ext4 /dev/sdb1 或 rm -rf ./dist") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTextRole.CodeCaption.style().copy(color = G.ink),
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton(
                        text = if (testBusy) "试测中" else "试测",
                        primary = true,
                        enabled = !testBusy && testInput.isNotBlank(),
                        onClick = {
                            testBusy = true
                            scope.launch {
                                try {
                                    testResult = app.computerUse.testGuardCommand(testInput.trim())
                                } catch (err: Exception) {
                                    app.conversations.notify("试测失败：${err.message}")
                                } finally {
                                    testBusy = false
                                }
                            }
                        },
                    )
                }
                testResult?.let { res ->
                    val (badgeText, fg, bg) = when (res.verdict) {
                        "denied" -> Triple("直接拦截", G.danger, G.dangerTint)
                        "require_confirm" -> Triple("弹窗确认", G.warning, G.warningTint)
                        else -> Triple("直接放行", G.success, G.successTint)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TagPill(badgeText, fg = fg, bg = bg)
                        if (res.matchedRuleTitle.isNotBlank()) {
                            TagPill(res.matchedRuleTitle, fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                        if (res.requiredTier == "admin") {
                            TagPill("需完全管理档位", fg = G.accent, bg = G.accentContainer)
                        }
                    }
                    if (res.rationale.isNotBlank()) {
                        Text(res.rationale, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }
            }
        }
    }

    if (creatingRule || editingRule != null) {
        PcGuardRuleEditorDialog(
            initial = editingRule,
            onDismiss = { creatingRule = false; editingRule = null },
            onSave = { id, title, pattern, matchType, action, enabled ->
                app.computerUse.upsertCustomGuardRule(
                    id = id,
                    title = title,
                    pattern = pattern,
                    matchType = matchType,
                    action = action,
                    enabled = enabled,
                )
            },
        )
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "恢复默认安全护栏？",
            message = "恢复开启安全护栏并重置内置规则，保留自定义规则。",
            confirmText = "恢复默认",
            onConfirm = {
                confirmReset = false
                runPolicyUpdate { app.computerUse.resetGuardPolicy(keepCustomRules = true) }
            },
            onDismiss = { confirmReset = false },
        )
    }
}

@Composable
private fun BuiltinGuardRuleRow(
    rule: PcGuardBuiltinRule,
    enabled: Boolean,
    onSelectAction: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = rule.title,
                    style = SolTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (enabled) G.ink else G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (rule.action != rule.defaultAction) {
                    TagPill("已调整", fg = G.accent, bg = G.accentContainer)
                }
            }
            GuardActionBadge(rule.action)
        }
        if (rule.patternPreview.isNotBlank()) {
            Text(
                text = rule.patternPreview,
                style = SolTextRole.CodeCaption.style(),
                color = G.inkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (rule.detail.isNotBlank()) {
            Text(
                text = rule.detail,
                style = SolTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "deny" to "拦截",
                "confirm" to "弹窗确认",
                "allow" to "放行",
            ).forEach { (act, label) ->
                SelectableChip(
                    text = label,
                    selected = rule.action == act,
                    enabled = enabled,
                    onClick = { if (rule.action != act) onSelectAction(act) },
                )
            }
        }
    }
}

@Composable
private fun GuardActionBadge(action: String) {
    val (label, fg, bg) = when (action) {
        "deny" -> Triple("直接拦截", G.danger, G.dangerTint)
        "allow" -> Triple("放行", G.success, G.successTint)
        else -> Triple("弹窗确认", G.warning, G.warningTint)
    }
    TagPill(label, fg = fg, bg = bg)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PcGuardRuleEditorDialog(
    initial: PcGuardCustomRule?,
    onDismiss: () -> Unit,
    onSave: suspend (id: String, title: String, pattern: String, matchType: String, action: String, enabled: Boolean) -> Unit,
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var pattern by remember(initial) { mutableStateOf(initial?.pattern.orEmpty()) }
    var matchType by remember(initial) { mutableStateOf(initial?.matchType ?: "contains") }
    var action by remember(initial) { mutableStateOf(initial?.action ?: "allow") }
    var enabled by remember(initial) { mutableStateOf(initial?.enabled ?: true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val regexValidationError = remember(pattern, matchType) {
        if (matchType != "regex" || pattern.isBlank()) null
        else runCatching { Regex(pattern.trim(), RegexOption.IGNORE_CASE); null }.getOrElse { it.message ?: "正则语法错误" }
    }

    GaliaisAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = if (initial == null) "添加自定义命令规则" else "编辑命令规则",
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GaliaisTextField(
                    value = pattern,
                    onValueChange = { pattern = it; error = null },
                    enabled = !saving,
                    label = { Text("命令或匹配模式") },
                    placeholder = { Text("例如 rm -rf ./dist、mkfs、docker system prune") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTextRole.CodeCaption.style().copy(color = G.ink),
                    modifier = Modifier.fillMaxWidth(),
                )
                GaliaisTextField(
                    value = title,
                    onValueChange = { title = it },
                    enabled = !saving,
                    label = { Text("规则名称（留空自动生成）") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("触发动作", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "allow" to "放行（白名单）",
                        "confirm" to "弹窗确认",
                        "deny" to "直接拦截",
                    ).forEach { (id, label) ->
                        SelectableChip(label, selected = action == id, enabled = !saving, onClick = { action = id })
                    }
                }
                Text("匹配方式", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "contains" to "包含关键词",
                        "prefix" to "命令前缀",
                        "regex" to "正则表达式",
                    ).forEach { (id, label) ->
                        SelectableChip(label, selected = matchType == id, enabled = !saving, onClick = { matchType = id })
                    }
                }
                Text(
                    text = when (action) {
                        "allow" -> "高于内置规则，放行匹配命令"
                        "deny" -> "最高优先级，直接拒绝执行"
                        else -> "命中后在手机端弹窗确认"
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkSubtle,
                )
                val shownError = regexValidationError ?: error
                if (shownError != null) {
                    Text(shownError, style = SolTheme.typography.bodySmall, color = G.danger)
                }
            }
        },
        dismissButton = {
            CompactActionButton("取消", enabled = !saving, onClick = onDismiss)
        },
        confirmButton = {
            CompactActionButton(
                text = if (saving) "保存中…" else "保存规则",
                primary = true,
                enabled = !saving && pattern.isNotBlank() && regexValidationError == null,
                onClick = {
                    val cleanPattern = pattern.trim()
                    if (cleanPattern.isEmpty()) {
                        error = "请输入要匹配的命令或模式"
                        return@CompactActionButton
                    }
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            onSave(initial?.id.orEmpty(), title.trim(), cleanPattern, matchType, action, enabled)
                            onDismiss()
                        } catch (err: Exception) {
                            error = err.message ?: "保存失败"
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        },
    )
}
