package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolCheckbox
import com.galiais.agent.ui.ds.SolDisclosure
import com.galiais.agent.ui.ds.SolDisclosureState
import com.galiais.agent.ui.ds.rememberSolDisclosureState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalTime

@Composable
private fun PlanInput(label: String, value: String, change: (String) -> Unit) {
    GaliaisTextField(value = value, onValueChange = { change(it.take(1024)) },
        label = { Text(label) }, singleLine = true, shape = D.fieldShape,
        colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun <T> Choices(values: List<Pair<T, String>>, selected: T, choose: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        values.forEach { (key, label) -> SelectableChip(text = label, selected = key == selected, onClick = { choose(key) }) }
    }
}

@Composable
private fun TargetFields(app: GaliaisApplication, p: MaintenancePlan, cwd: String, set: (MaintenancePlan) -> Unit) {
    Choices(CheckKind.entries.map { it to it.label }, p.kind) {
        if (p.kind != it) set(p.copy(kind = it, target = when (it) {
            CheckKind.FILE, CheckKind.LINKS -> cwd
            CheckKind.USAGE -> "usage"
            else -> ""
        }, file = if (it == CheckKind.LINKS) "docs" else "", github = "", regression = null,
            repairs = 0, onCommit = false, dailyLimitMicros = null))
    }
    when (p.kind) {
        CheckKind.FILE, CheckKind.LINKS -> {
            PlanInput("Git 仓库根目录", p.target) { set(p.copy(target = it)) }
            if (p.kind == CheckKind.LINKS) {
                PlanInput("文档目录相对路径", p.file) { set(p.copy(file = it)) }
                PlanInput("GitHub 公开仓库，可留空", p.github) { set(p.copy(github = it.trim())) }
                Text("填写所有者/仓库后，只读同步公开 Issue。留空仅在本地检查。",
                    style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                PlanInput("文件相对路径", p.file) { set(p.copy(file = it)) }
                SettingsToggleRow("项目回归测试", "只运行已确认版本的 Node 测试", p.regression != null,
                    { set(p.copy(regression = if (it) RegressionSpec("") else null)) })
                p.regression?.let { test ->
                    PlanInput("测试文件相对路径", test.file) { set(p.copy(regression = RegressionSpec(it))) }
                    Text("支持独立的 .cjs 或 .mjs 测试。临时目录只包含测试文件和目标文件。测试可能联网，仅用于可信项目。",
                        style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
            SettingsToggleRow("提交后检查", "运行环境在线时监听当前分支", p.onCommit, { set(p.copy(onCommit = it)) })
        }
        CheckKind.USAGE -> Text("仅汇总此环境的当日账本，按美元估算。缺少计价会单独提示。",
            style = SolTheme.typography.bodySmall, color = G.inkMuted)
        CheckKind.PLUGIN -> {
            val snapshot by app.extensions.hostPlugins.collectAsState()
            Choices(snapshot.plugins.filter { it.enabled }.map { it.id to it.name }, p.target) { set(p.copy(target = it)) }
            PlanInput("插件标识", p.target) { set(p.copy(target = it)) }
        }
        CheckKind.COMPUTER -> {
            val hosts by app.computerUse.hosts.collectAsState()
            Choices(hosts.map { it.id to it.name }, p.target) { set(p.copy(target = it)) }
            PlanInput("已配对电脑标识", p.target) { set(p.copy(target = it)) }
            CompactActionButton(text = "读取配对列表", onClick = { app.computerUse.refreshHostsAsync() })
        }
    }
}

internal fun MaintenancePlan.policySummary() = buildString {
    appendLine(scheduleLabel)
    if (!noExpiry) appendLine("授权到期 ${UiTimeFormat.formatFullDateTime(expires)}")
    appendLine("自动巡检 · ${options.window?.label ?: "全天"} · $zone")
    appendLine(listOfNotNull(if (charging) "充电时" else "电量充足时", "非计费网络".takeIf { unmetered },
        "提交后加查".takeIf { onCommit }, "恢复时提醒".takeIf { options.notifyRecovery }).joinToString(" · "))
    if (options.retryLimit == 0) appendLine("失败后等待下次巡检")
    else {
        val count = options.retryLimit?.let { "每周期最多 $it 次" } ?: "次数不限"
        val interval = if (options.exponentialBackoff) "首次 ${options.retryMinutes} 分钟，逐次加倍" else "每 ${options.retryMinutes} 分钟"
        appendLine("失败重试 · $interval · $count")
    }
    if (kind == CheckKind.FILE || kind == CheckKind.LINKS) {
        appendLine(when {
            !options.reuseResults -> "每次完整检查"
            options.recheckDays == null -> "内容未变时复用通过结果，期限不限"
            else -> "内容未变时每 ${options.recheckDays} 天完整复查"
        })
    }
    if (github.isNotEmpty()) appendLine(if (options.unlimitedLookback) "首次回看不限" else "首次回看 $lookbackDays 天")
    if (kind == CheckKind.USAGE) appendLine(dailyLimitMicros?.let { "超过 ${it.maintenanceDollars()} 美元时提醒" } ?: "告警金额不限，仅汇总用量")
    if (repairs > 0) {
        appendLine(repairLabel)
        appendLine(dailyLimitMicros?.let { "严格日限额 ${it.maintenanceDollars()} 美元，当前仅巡检" } ?: "计划日限额不限，仍受项目预算约束")
    }
}.trim()

private fun MaintenancePlan.preview(st: SettingsState) = buildString {
    appendLine(when (kind) {
        CheckKind.FILE -> regression?.let {
            "项目 $target · $branch\n目标 $file\n测试 ${it.file} · ${it.blob.take(12)}\n" +
                "执行这两个文件所在副本中的测试，限时 60 秒。测试可能运行目标代码和访问网络。测试文件变化后暂停。"
        } ?: "读取 $target 当前分支已提交的 $file，检查缺失、空内容、冲突标记和 JSON 格式。"
        CheckKind.LINKS -> "检查 $target 当前分支已提交的 $file 目录内的 Markdown 链接。在内存副本生成补丁，不改原件。" +
            if (github.isEmpty()) "仅本地运行。" else
                "向 GitHub 查询 $github 的公开 Issue。保存编号、修订时间和相关路径，不发送回复。"
        CheckKind.USAGE -> "汇总当日用量和待核算费用。"
        CheckKind.PLUGIN -> "核对 $target 的版本、状态和已授予权限。不会执行插件命令。"
        CheckKind.COMPUTER -> "向已配对电脑 $target 发送连通检查，核对配对身份和设备回执。"
    })
    appendLine(policySummary())
    appendLine("错过的检查合并补跑。系统可能延后执行，运行环境离线时等待重连。")
    if (repairs == 0) append(if (regression == null) "只读检查，不执行项目脚本，不调用模型。" else "仅运行测试，不调用模型。")
    else {
        val role = st.worker()
        val engine = EngineKind.of(role.engineId)
        val provider = role.providerId ?: st.defaultProviderIdFor(engine)
        val model = role.model ?: st.defaultModelFor(engine) ?: "默认模型"
        appendLine("修复由 ${engine.label} · ${st.provider(provider)?.name ?: "官方服务"} · $model 执行。")
        appendLine("项目内容可能发送给服务商并产生费用。撤权、授权到期或没有进展时停止。")
        appendLine("Agent 可在隔离工作树内修改文件和请求工具权限。工作树无法限制联网或凭据访问。仅允许交付所选文件，合并需单独确认。")
    }
}.trim()

internal data class NumberEntry<T : Number>(val text: String, val value: T?, val error: String?, val keyboard: KeyboardType)

private fun String.roundsOrDuration(optional: Boolean = false, allowZero: Boolean = optional): NumberEntry<Int> {
    val input = trim()
    val number = input.toIntOrNull()
    val error = when {
        optional && input.isEmpty() -> null
        input.isEmpty() || input.any { it !in '0'..'9' } || !allowZero && number == 0 ->
            if (allowZero) "请输入非负整数" else "请输入正整数"
        number == null -> "数值过大，最大为 ${Int.MAX_VALUE}"
        else -> null
    }
    return NumberEntry(this, number, error, KeyboardType.Number)
}

private fun String.dollarAmount(optional: Boolean): NumberEntry<Long> {
    val micros = maintenanceMicros()
    val error = when {
        optional && isBlank() || micros != null -> null
        isBlank() -> "请输入告警金额"
        else -> "请输入有效的非负金额，最多 6 位小数"
    }
    return NumberEntry(this, micros, error, KeyboardType.Decimal)
}

/** Keep the draft while the checkbox is on. Disabled text never becomes a grant. */
internal data class MaintenanceLimit(val text: String, val unlimited: Boolean = false)

@Composable
private fun NumberInput(tag: String, label: String, unit: String, entry: NumberEntry<*>,
    modifier: Modifier = Modifier, enabled: Boolean = true, unlimited: Boolean = false, change: (String) -> Unit) {
    val error = entry.error.takeUnless { unlimited }
    GaliaisTextField(value = if (unlimited) "" else entry.text, onValueChange = change, enabled = enabled && !unlimited,
        label = { Text(label) }, suffix = { if (!unlimited) Text(unit) }, singleLine = true,
        placeholder = if (unlimited) ({ Text("—") }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = entry.keyboard),
        isError = error != null, supportingText = error?.let { { Text(it) } },
        modifier = modifier.fillMaxWidth().testTag("maintenance-$tag"))
}

@Composable
private fun LimitInput(tag: String, label: String, unit: String, draft: MaintenanceLimit, entry: NumberEntry<*>,
    enabled: Boolean = true, change: (MaintenanceLimit) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        NumberInput(tag, label, unit, entry, Modifier.weight(1f), enabled, draft.unlimited) {
            change(draft.copy(text = it))
        }
        SolCheckbox(checked = draft.unlimited, onCheckedChange = { change(draft.copy(unlimited = it)) },
            modifier = Modifier.testTag("maintenance-$tag-unlimited").semantics { contentDescription = "${label}不限" },
            label = "不限", enabled = enabled)
    }
}

private fun String.clockTime(): LocalTime? {
    val digits = if (length == 5 && this[2] == ':') removeRange(2, 3) else this
    if (digits.length != 4 || digits.any { it !in '0'..'9' }) return null
    val hour = digits.take(2).toInt()
    val minute = digits.takeLast(2).toInt()
    return if (hour < 24 && minute < 60) LocalTime.of(hour, minute) else null
}

internal data class MaintenanceForm(
    val plan: MaintenancePlan,
    val interval: String = plan.interval.toString(),
    val days: MaintenanceLimit = MaintenanceLimit(plan.daysForEditor(System.currentTimeMillis())?.toString().orEmpty(), plan.noExpiry),
    val repair: Boolean = plan.repairs > 0,
    val lookback: MaintenanceLimit = MaintenanceLimit(plan.lookbackDays.toString(), plan.options.unlimitedLookback),
    val rounds: MaintenanceLimit = MaintenanceLimit(plan.repairs.coerceAtLeast(1).toString(), plan.options.unlimitedRepairs),
    val timeout: MaintenanceLimit = MaintenanceLimit(plan.timeoutMinutes.toString(), plan.options.unlimitedTimeout),
    val limit: MaintenanceLimit = MaintenanceLimit(if (repair) plan.dailyLimitMicros?.maintenanceDollars().orEmpty() else "",
        !repair || plan.dailyLimitMicros == null),
    val alert: MaintenanceLimit = MaintenanceLimit(if (plan.kind == CheckKind.USAGE) plan.dailyLimitMicros?.maintenanceDollars().orEmpty() else "",
        plan.options.noUsageAlert),
    val useWindow: Boolean = plan.options.window != null,
    val start: String = plan.options.window?.start?.toString() ?: "22:00",
    val end: String = plan.options.window?.end?.toString() ?: "07:00",
    val retry: String = plan.options.retryMinutes.toString(),
    val retries: MaintenanceLimit = MaintenanceLimit(plan.options.retryLimit?.toString() ?: "3", plan.options.retryLimit == null),
    val backoff: Boolean = plan.options.exponentialBackoff,
    val reuse: Boolean = plan.options.reuseResults,
    val recheck: MaintenanceLimit = MaintenanceLimit(plan.options.recheckDays?.toString() ?: "7", plan.options.recheckDays == null),
    val notifyRecovery: Boolean = plan.options.notifyRecovery,
) {
    val frequency = interval.roundsOrDuration()
    val validity = days.text.roundsOrDuration()
    val history = lookback.text.roundsOrDuration()
    val dailyRounds = rounds.text.roundsOrDuration()
    val minutes = timeout.text.roundsOrDuration()
    val showAmount = repair || plan.kind == CheckKind.USAGE
    val amountDraft = if (plan.kind == CheckKind.USAGE) alert else limit
    val amount = amountDraft.text.dollarAmount(optional = repair)
    val retryMinutes = retry.roundsOrDuration()
    val retryCount = retries.text.roundsOrDuration(allowZero = true)
    val recheckInterval = recheck.text.roundsOrDuration()
    val supportsReuse = plan.kind == CheckKind.FILE || plan.kind == CheckKind.LINKS
    val window = if (useWindow) {
        val from = start.clockTime()
        val until = end.clockTime()
        if (from != null && until != null && from != until) MaintenanceWindow(from, until) else null
    } else null
    val advancedValid = (!useWindow || window != null) && retryMinutes.error == null &&
        (retries.unlimited || retryCount.error == null) &&
        (!supportsReuse || !reuse || recheck.unlimited || recheckInterval.error == null)
    val valid = advancedValid && frequency.error == null && (days.unlimited || validity.error == null) &&
        (plan.github.isEmpty() || lookback.unlimited || history.error == null) &&
        (!repair || (rounds.unlimited || dailyRounds.error == null) && (timeout.unlimited || minutes.error == null)) &&
        (!showAmount || amountDraft.unlimited || amount.error == null)

    fun build(settings: SettingsState, now: Long = System.currentTimeMillis()): MaintenancePlan {
        check(valid)
        val duration = validity.value?.takeIf { it > 0 }
        val options = MaintenanceOptions(
            unlimitedRepairs = repair && rounds.unlimited, unlimitedTimeout = repair && timeout.unlimited,
            unlimitedLookback = plan.github.isNotEmpty() && lookback.unlimited,
            noUsageAlert = plan.kind == CheckKind.USAGE && alert.unlimited,
            window = window, retryMinutes = checkNotNull(retryMinutes.value),
            retryLimit = retryCount.value.takeUnless { retries.unlimited }, exponentialBackoff = backoff,
            reuseResults = !supportsReuse || reuse,
            recheckDays = when {
                !supportsReuse -> 7
                !reuse -> plan.options.recheckDays
                recheck.unlimited -> null
                else -> checkNotNull(recheckInterval.value)
            },
            notifyRecovery = notifyRecovery,
        )
        return plan.copy(interval = checkNotNull(frequency.value), validityDays = duration,
            expires = if (days.unlimited) Long.MAX_VALUE else now + checkNotNull(duration) * DAY,
            lookbackDays = history.value?.takeIf { it > 0 } ?: plan.lookbackDays,
            repairs = if (repair) dailyRounds.value?.takeIf { it > 0 } ?: plan.repairs.coerceAtLeast(1) else 0,
            timeoutMinutes = if (repair) minutes.value?.takeIf { it > 0 } ?: plan.timeoutMinutes else plan.timeoutMinutes,
            dailyLimitMicros = amount.value.takeIf { showAmount && !amountDraft.unlimited },
            options = options, route = if (repair) settings.workerFingerprint() else "")
            .also { it.validate(now) }
    }
}

@Composable
private fun AdvancedMaintenanceFields(form: MaintenanceForm, state: SolDisclosureState, update: (MaintenanceForm) -> Unit) {
    SolDisclosure("高级设置", state = state, subtitle = if (form.advancedValid) "巡检时段、重试与提醒" else "请检查高级设置",
        modifier = Modifier.testTag("maintenance-advanced")) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            SettingsToggleRow("限定自动巡检时段", "按 ${form.plan.zone} 开始，手动检查不受限", form.useWindow,
                { update(form.copy(useWindow = it)) })
            if (form.useWindow) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((tag, label, value) in listOf(Triple("start", "开始", form.start), Triple("end", "结束", form.end))) {
                        GaliaisTextField(value, { update(if (tag == "start") form.copy(start = it) else form.copy(end = it)) },
                            modifier = Modifier.weight(1f).testTag("maintenance-$tag"),
                            singleLine = true, label = { Text(label) }, isError = value.clockTime() == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    }
                }
                Text(form.window?.label ?: "请按 24 小时制输入四位数字，起止时间不能相同",
                    style = SolTheme.typography.bodySmall, color = if (form.window == null) G.danger else G.inkMuted)
            }
            Hairline()
            NumberInput("retry", "首次重试间隔", "分钟", form.retryMinutes) { update(form.copy(retry = it)) }
            LimitInput("retries", "每周期重试上限", "次", form.retries, form.retryCount) { update(form.copy(retries = it)) }
            Text("填 0 只按原计划检查。重试不会推迟下次巡检。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            SettingsToggleRow("逐次延长重试间隔", "连续失败时加倍，最多延长至 64 倍", form.backoff,
                { update(form.copy(backoff = it)) })
            if (form.supportsReuse) {
                Hairline()
                SettingsToggleRow("复用通过结果", "仅在检查内容未变时生效", form.reuse, { update(form.copy(reuse = it)) })
                if (form.reuse) {
                    LimitInput("recheck", "强制复查间隔", "天", form.recheck, form.recheckInterval) {
                        update(form.copy(recheck = it))
                    }
                }
            }
            SettingsToggleRow("恢复时提醒", "异常后首次通过检查时提醒", form.notifyRecovery,
                { update(form.copy(notifyRecovery = it)) })
        }
    }
}

@Composable
internal fun MaintenanceEditor(app: GaliaisApplication, original: MaintenancePlan, cwd: String, close: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val manager = app.conversations.maintenance
    val scope = rememberCoroutineScope()
    val advanced = rememberSolDisclosureState()
    var form by remember(original) { mutableStateOf(MaintenanceForm(original)) }
    var preview by remember(original) { mutableStateOf<MaintenancePlan?>(null) }
    var feedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun update(next: MaintenanceForm) { form = next; feedback = "" }
    fun submit(trial: Boolean) {
        if (busy || !form.valid) return
        val submitted = form
        val approved = preview
        busy = true
        feedback = ""
        scope.launch {
            try {
                when {
                    trial -> {
                        val result = manager.trial(approved ?: submitted.build(settings))
                        if (form == submitted) feedback = result.message
                    }
                    approved == null -> {
                        val plan = manager.preview(submitted.build(settings))
                        if (form == submitted) preview = plan
                    }
                    else -> { manager.enable(approved); close() }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (err: Exception) { if (form == submitted) feedback = err.message ?: "操作未完成" }
            finally { busy = false }
        }
    }
    GaliaisAlertDialog(title = if (preview == null) "维护计划" else "授权范围",
        onDismissRequest = { if (!busy) { if (preview != null) { preview = null; feedback = "" } else close() } },
        confirmText = if (preview == null) "预览计划" else "确认启用", confirmEnabled = !busy && form.valid,
        dismissText = if (preview == null) "取消" else "返回编辑", onConfirm = { submit(false) }) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val check = preview
            if (check != null) {
                Text(check.preview(settings), style = SolTheme.typography.bodyMedium, color = G.ink)
                if (check.regression != null) CompactActionButton("运行一次测试", enabled = !busy, onClick = { submit(true) })
            } else {
                val draft = form.plan
                TargetFields(app, draft, cwd) {
                    update(form.copy(plan = it, repair = form.repair && it.kind == CheckKind.FILE))
                }
                if (draft.github.isNotEmpty()) {
                    LimitInput("lookback", "首次回看", "天", form.lookback, form.history) { update(form.copy(lookback = it)) }
                }
                Hairline()
                NumberInput("interval", "检查间隔", draft.intervalUnit.label, form.frequency) { update(form.copy(interval = it)) }
                Choices(MaintenanceIntervalUnit.entries.map { it to it.label }, draft.intervalUnit) {
                    update(form.copy(plan = draft.copy(intervalUnit = it)))
                }
                LimitInput("days", "有效期", "天", form.days, form.validity) { update(form.copy(days = it)) }
                SettingsToggleRow("仅充电时", "电量低或设备过热时自动延后", draft.charging,
                    { update(form.copy(plan = draft.copy(charging = it))) })
                SettingsToggleRow("仅非计费网络", "等待网络条件满足后执行", draft.unmetered,
                    { update(form.copy(plan = draft.copy(unmetered = it))) })
                if (draft.kind == CheckKind.FILE) {
                    SettingsToggleRow("允许自动修复", "仅限信任项目，可能产生费用", form.repair, { update(form.copy(repair = it)) })
                    if (form.repair) {
                        LimitInput("rounds", "每日修复上限", "轮", form.rounds, form.dailyRounds) { update(form.copy(rounds = it)) }
                        LimitInput("timeout", "单次修复时限", "分钟", form.timeout, form.minutes) { update(form.copy(timeout = it)) }
                    }
                }
                if (form.showAmount) {
                    LimitInput("amount", if (form.repair) "严格日限额" else "告警金额", "美元", form.amountDraft, form.amount) {
                        update(if (form.repair) form.copy(limit = it) else form.copy(alert = it))
                    }
                    when {
                        form.repair && !form.limit.unlimited && form.amount.value != null ->
                            Text("无法保证金额上限，将暂停模型调用", style = SolTheme.typography.bodySmall, color = G.warning)
                        form.repair && !form.limit.unlimited && form.limit.text.isBlank() ->
                            Text("留空表示不限金额。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        form.repair && (form.days.unlimited || form.rounds.unlimited || form.timeout.unlimited) ->
                            Text("自动修复可能持续产生费用，仍受项目预算约束。", style = SolTheme.typography.bodySmall, color = G.warning)
                        !form.repair && form.alert.unlimited ->
                            Text("仅汇总用量，不发送超额提醒。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }
                Hairline()
                AdvancedMaintenanceFields(form, advanced, ::update)
                if (draft.regression == null) CompactActionButton(text = if (draft.kind == CheckKind.COMPUTER) "试连电脑" else "只读试跑",
                    enabled = !busy && form.valid, onClick = { submit(true) })
            }
            if (feedback.isNotBlank()) Text(feedback, style = SolTheme.typography.bodySmall, color = G.ink)
        }
    }
}

@Composable
internal fun ProjectBudgetDialog(app: GaliaisApplication, cwd: String, dismiss: () -> Unit) {
    val repo = app.conversations
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(cwd) }
    var rounds by remember { mutableStateOf(MaintenanceLimit("", true)) }
    var amount by remember { mutableStateOf(MaintenanceLimit("", true)) }
    var budget by remember { mutableStateOf(ProjectBudget()) }
    var summary by remember { mutableStateOf("") }
    var project by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val environment = remember { repo.orchestrationEnv }
    val settings by app.settings.state.collectAsState()
    LaunchedEffect(target) {
        project = ""
        summary = ""
        error = ""
        try {
            val id = repo.executionJournal.resources(target).getString("project")
            val spending = repo.agentStore.spending(environment, id)
            budget = spending.policy
            rounds = MaintenanceLimit(budget.calls?.toString().orEmpty(), budget.calls == null)
            amount = MaintenanceLimit(budget.micros?.maintenanceDollars().orEmpty(), budget.micros == null)
            summary = "今日 ${spending.used} 轮 · 估算 ${spending.micros.maintenanceDollars()} 美元 · ${spending.unknown} 轮待核算"
            project = id
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "无法读取项目，请确认运行环境和目录" }
    }
    val calls = rounds.text.roundsOrDuration(optional = true)
    val limit = amount.text.dollarAmount(optional = true)
    var saving by remember { mutableStateOf(false) }
    val editable = project.isNotEmpty() && !saving
    GaliaisAlertDialog("项目预算", onDismissRequest = dismiss, confirmText = "保存",
        confirmEnabled = editable && (rounds.unlimited || calls.error == null) && (amount.unlimited || limit.error == null),
        onConfirm = {
            val expected = project
            saving = true
            scope.launch {
                try {
                    check(repo.executionJournal.resources(target).getString("project") == expected &&
                        environment == repo.orchestrationEnv) { "项目已变化，请重新打开" }
                    repo.agentStore.setLimit(environment, expected, budget.copy(
                        calls = calls.value.takeUnless { rounds.unlimited },
                        micros = limit.value.takeUnless { amount.unlimited },
                    ))
                    dismiss()
                } catch (cancel: CancellationException) { throw cancel }
                catch (err: Exception) { error = err.message.orEmpty() }
                finally { saving = false }
            }
        }) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Choices((settings.projects + cwd).distinct().map { it to projectDisplayName(it) }, target) {
                if (!saving && it != target) {
                    project = ""
                    rounds = MaintenanceLimit("", true)
                    amount = MaintenanceLimit("", true)
                    target = it
                }
            }
            Text(target, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            if (summary.isNotEmpty()) Text(summary, style = SolTheme.typography.labelMedium, color = G.ink)
            LimitInput("budget-rounds", "每日编排上限", "轮", rounds, calls, editable) { rounds = it }
            LimitInput("budget-amount", "严格日限额", "美元", amount, limit, editable) { amount = it }
            Text("留空不限。轮次填 0 暂停派发。规划、工单、审查、返工和委派共用轮次。单轮可能包含多次模型请求。",
                style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (!amount.unlimited && limit.value != null) Text("当前执行器无法保证金额上限。保存后将暂停此项目的编排模型调用。",
                style = SolTheme.typography.bodySmall, color = G.warning)
            if (error.isNotBlank()) Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
        }
    }
}
