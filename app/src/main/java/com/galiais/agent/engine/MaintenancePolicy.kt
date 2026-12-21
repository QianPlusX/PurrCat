package com.galiais.agent.engine

import com.galiais.agent.newId
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal const val HOUR = 3_600_000L
internal const val DAY = 24 * HOUR
internal fun fingerprint(vararg inputs: Any?): String =
    MessageDigest.getInstance("SHA-256").digest(JSONArray(inputs.toList()).toString().toByteArray())
        .joinToString("") { "%02x".format(it) }

enum class CheckKind(val label: String) { FILE("项目文件"), LINKS("文档链接"), USAGE("用量账本"), PLUGIN("插件"), COMPUTER("电脑") }

enum class MaintenanceIntervalUnit(val label: String, val millis: Long) {
    MINUTES("分钟", 60_000L), HOURS("小时", HOUR), DAYS("天", DAY), WEEKS("周", 7 * DAY)
}

internal fun Long.maintenanceDollars(): String = BigDecimal.valueOf(this, 6).stripTrailingZeros().toPlainString()

internal fun String.maintenanceMicros(): Long? {
    val value = trim()
    if (value.isEmpty() || value == "." || value.any { it !in '0'..'9' && it != '.' }) return null
    val fraction = value.substringAfter('.', "").trimEnd('0')
    if (fraction.length > 6 || '.' in fraction) return null
    return (value.substringBefore('.') + fraction.padEnd(6, '0')).toLongOrNull()
}

/** A plan pins the test blob. A repair additionally pins every test observed at reproduction. */
data class RegressionSpec(val file: String, val blob: String = "", val tests: Int = 0, val cases: String = "") {
    val bound get() = blob.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))
    val complete get() = bound && tests > 0 && cases.matches(Regex("[0-9a-f]{64}"))
    fun binding() = copy(tests = 0, cases = "")
    fun validFailures(numbers: List<Int>) = complete && numbers.size in 1..minOf(tests, 256) &&
        numbers.withIndex().all { (i, n) -> n in 1..tests && (i == 0 || n > numbers[i - 1]) }
    fun toJson() = jsonOf("file" to file, "blob" to blob, "tests" to tests, "cases" to cases)

    companion object {
        fun from(parent: JSONObject): RegressionSpec? {
            if (parent.isNull("regression")) return null
            val r = parent.getJSONObject("regression")
            val tests = if (r.has("tests")) r.testCount("tests") else 0
            return RegressionSpec(r.getString("file"), r.getString("blob"), tests, r.optString("cases")).also {
                require(it.tests == 0 && it.cases.isEmpty() || it.complete) { "测试记录不完整" }
            }
        }
    }
}

internal fun JSONObject.failedCases(): List<Int> {
    if (!has("failedCases")) return emptyList()
    val list = getJSONArray("failedCases")
    require(list.length() <= 256)
    return List(list.length()) { i ->
        val n = list.get(i)
        require((n is Int || n is Long) && (n as Number).toLong() in 1..Int.MAX_VALUE.toLong())
        n.toInt()
    }
}

/** Local start inclusive, end exclusive. A later start crosses midnight. */
data class MaintenanceWindow(val start: LocalTime, val end: LocalTime) {
    init {
        require(start != end && listOf(start, end).all { it.second == 0 && it.nano == 0 }) { "请检查自动巡检时段" }
    }

    val label get() = if (start > end) "$start 至次日 $end" else "$start 至 $end"

    fun nextAllowed(at: Long, zone: ZoneId): Long {
        var instant = Instant.ofEpochMilli(at)
        while (true) {
            val local = instant.atZone(zone)
            val time = local.toLocalTime()
            val inside = if (start < end) time >= start && time < end else time >= start || time < end
            if (inside) return instant.toEpochMilli()
            val day = if (time < start) local.toLocalDate() else local.toLocalDate().plusDays(1)
            val opening = day.atTime(start).toInstant(local.offset)
            // A clock change may skip the opening or reopen a window that just ended.
            val change = zone.rules.nextTransition(instant)
            if (change == null || opening < change.instant) return opening.toEpochMilli()
            instant = change.instant
        }
    }
}

data class MaintenanceOptions(
    val unlimitedRepairs: Boolean = false,
    val unlimitedTimeout: Boolean = false,
    val unlimitedLookback: Boolean = false,
    val noUsageAlert: Boolean = false,
    val window: MaintenanceWindow? = null,
    val retryMinutes: Int = 15,
    val retryLimit: Int? = null,
    val exponentialBackoff: Boolean = true,
    val reuseResults: Boolean = true,
    val recheckDays: Int? = 7,
    val notifyRecovery: Boolean = false,
) {
    init {
        require(retryMinutes > 0 && (retryLimit == null || retryLimit >= 0)) { "请检查重试间隔和次数" }
        require(recheckDays == null || recheckDays > 0) { "请检查强制复查间隔" }
    }

    fun toJson() = jsonOf(
        "unlimitedRepairs" to unlimitedRepairs, "unlimitedTimeout" to unlimitedTimeout,
        "unlimitedLookback" to unlimitedLookback, "noUsageAlert" to noUsageAlert,
        "start" to window?.start?.toString(), "end" to window?.end?.toString(),
        "retryMinutes" to retryMinutes, "retryLimit" to retryLimit, "exponentialBackoff" to exponentialBackoff,
        "reuseResults" to reuseResults, "recheckDays" to (recheckDays ?: JSONObject.NULL),
        "notifyRecovery" to notifyRecovery,
    )

    companion object {
        fun parse(o: JSONObject): MaintenanceOptions {
            fun flag(key: String, default: Boolean = false) = if (o.has(key)) o.get(key) as Boolean else default
            fun number(key: String) = o.get(key).toString().toInt()
            return MaintenanceOptions(
                unlimitedRepairs = flag("unlimitedRepairs"), unlimitedTimeout = flag("unlimitedTimeout"),
                unlimitedLookback = flag("unlimitedLookback"), noUsageAlert = flag("noUsageAlert"),
                window = if (!o.has("start") && !o.has("end")) null else
                    MaintenanceWindow(LocalTime.parse(o.getString("start")), LocalTime.parse(o.getString("end"))),
                retryMinutes = if (o.has("retryMinutes")) number("retryMinutes") else 15,
                retryLimit = if (o.has("retryLimit")) number("retryLimit") else null,
                exponentialBackoff = flag("exponentialBackoff", true), reuseResults = flag("reuseResults", true),
                recheckDays = when {
                    !o.has("recheckDays") -> 7
                    o.isNull("recheckDays") -> null
                    else -> number("recheckDays")
                },
                notifyRecovery = flag("notifyRecovery"),
            )
        }
    }
}

data class MaintenancePlan(
    val id: String = newId(), val version: Long = 1, val kind: CheckKind = CheckKind.FILE,
    val target: String, val file: String = "", val identity: String = "", val branch: String = "",
    val interval: Int = 24, val zone: String = ZoneId.systemDefault().id,
    val charging: Boolean = true, val unmetered: Boolean = false, val onCommit: Boolean = false,
    val expires: Long = System.currentTimeMillis() + 30 * DAY,
    val repairs: Int = 0, val route: String = "", val dailyLimitMicros: Long? = null,
    val timeoutMinutes: Int = 15,
    val intervalUnit: MaintenanceIntervalUnit = MaintenanceIntervalUnit.HOURS,
    val validityDays: Int? = null,
    val github: String = "",
    val lookbackDays: Int = 7,
    val regression: RegressionSpec? = null,
    val options: MaintenanceOptions = MaintenanceOptions(),
) {
    val intervalMillis get() = interval * intervalUnit.millis
    val intervalLabel get() = "每 $interval ${intervalUnit.label}"
    val noExpiry get() = expires == Long.MAX_VALUE
    val scheduleLabel get() = when {
        noExpiry -> "$intervalLabel · 有效期不限"
        validityDays != null -> "$intervalLabel · 有效期 $validityDays 天"
        else -> intervalLabel
    }
    val repairLabel get() = listOf(
        if (options.unlimitedRepairs) "每日修复轮次不限" else "每天最多 $repairs 轮",
        if (options.unlimitedTimeout) "单次修复时限不限" else "每次修复限时 $timeoutMinutes 分钟",
    ).joinToString(" · ")
    internal fun permitsRound(used: Int) =
        repairs > 0 && used >= 0 && (options.unlimitedRepairs || used < repairs)
    internal fun retryDelay(failures: Int): Long {
        val shift = if (options.exponentialBackoff) (failures - 1).coerceIn(0, 6) else 0
        return minOf(intervalMillis, options.retryMinutes * 60_000L * (1L shl shift))
    }

    // Older plans only stored the absolute expiry. Never silently renew an expired grant.
    internal fun daysForEditor(now: Long): Int? {
        validityDays?.let { return it }
        if (expires <= now) return null
        val days = 1 + (expires - now - 1) / DAY
        return days.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }

    internal fun repairDeadline(now: Long) = if (options.unlimitedTimeout) expires
        else minOf(now + timeoutMinutes * 60_000L, expires)

    val title get() = when (kind) {
        CheckKind.FILE -> file
        CheckKind.LINKS -> "文档链接 · $file"
        CheckKind.USAGE -> "今日用量"
        else -> target
    }
    fun validate(now: Long) {
        require(interval > 0 && (validityDays == null || validityDays > 0) && expires > now && version > 0) { "请检查频率和有效期" }
        ZoneId.of(zone)
        require(target.isNotBlank() && target.length <= 1024 && target.none { it.isISOControl() }) { "请选择检查目标" }
        require(repairs >= 0 && timeoutMinutes > 0) { "请检查修复次数和时限" }
        require(repairs > 0 || !options.unlimitedRepairs && !options.unlimitedTimeout) { "请先允许自动修复" }
        require(!options.unlimitedLookback || github.isNotEmpty()) { "请先指定公开仓库" }
        require(!options.noUsageAlert || kind == CheckKind.USAGE && dailyLimitMicros == null) { "请检查用量告警" }
        require(dailyLimitMicros == null || dailyLimitMicros >= 0) { "金额无效" }
        require(github.isEmpty() || kind == CheckKind.LINKS && validIssueRepo(github)) { "请填写公开仓库，格式为所有者/仓库" }
        regression?.let {
            val name = it.file
            require(kind == CheckKind.FILE && name != file && name.length in 1..512 &&
                (name.endsWith(".cjs") || name.endsWith(".mjs")) && name.none { c -> c.isISOControl() || c == '\\' } &&
                name.split('/').none { part -> part in setOf("", ".", "..", ".git") } &&
                it == it.binding() && (it.blob.isEmpty() || it.bound)) { "请指定独立的 .cjs 或 .mjs 测试文件" }
        }
        if (kind == CheckKind.LINKS) {
            require(repairs == 0 && dailyLimitMicros == null && lookbackDays > 0) { "请检查文档巡检范围和回看天数" }
            require(target.startsWith('/') && validDocsPath(file)) { "请填写仓库内的文档目录，不含隐藏目录和发布说明" }
        } else if (kind == CheckKind.FILE) {
            require(target.startsWith('/') && file.length in 1..512 && file.none { it.isISOControl() || it == '\\' } &&
                file.split('/').none { it in listOf("", ".", "..", ".git") }) { "请填写项目根目录和文件相对路径" }
        } else require(repairs == 0 && !onCommit) { "此检查仅支持只读巡检" }
        if (kind == CheckKind.USAGE) require(options.noUsageAlert || dailyLimitMicros != null) { "请输入告警金额" }
    }
    fun midnight(now: Long): Long {
        val z = ZoneId.of(zone)
        return Instant.ofEpochMilli(now).atZone(z).toLocalDate().atStartOfDay(z).toInstant().toEpochMilli()
    }
    // Whole days preserve local time through DST. Other intervals use elapsed time.
    fun next(now: Long): Long = nextAfter(now, now)

    // Coalesce missed windows in constant time, anchored to the scheduled instant.
    fun nextAfter(scheduled: Long, now: Long): Long {
        if (scheduled > now) return scheduled
        val step = intervalMillis
        require(step > 0)
        if (step % DAY != 0L) {
            return scheduled + ((now - scheduled) / step + 1) * step
        }
        val tz = ZoneId.of(zone)
        val origin = Instant.ofEpochMilli(scheduled).atZone(tz)
        val day = Instant.ofEpochMilli(now).atZone(tz).toLocalDate()
        val period = step / DAY
        val days = ChronoUnit.DAYS.between(origin.toLocalDate(), day) / period * period
        val candidate = origin.plusDays(days).toInstant().toEpochMilli()
        return if (candidate > now) candidate else origin.plusDays(days + period).toInstant().toEpochMilli()
    }

    fun toJson() = jsonOf("id" to id, "version" to version, "kind" to kind.name, "target" to target,
        "file" to file, "identity" to identity, "branch" to branch, "interval" to interval,
        "intervalUnit" to intervalUnit.name, "validityDays" to validityDays, "zone" to zone,
        "charging" to charging, "unmetered" to unmetered, "onCommit" to onCommit, "expires" to expires,
        "repairs" to repairs, "route" to route, "limit" to dailyLimitMicros, "timeout" to timeoutMinutes,
        "github" to github, "lookbackDays" to lookbackDays, "regression" to regression?.toJson(),
        "options" to options.toJson())
    companion object {
        // JSONObject.getInt narrows out-of-range numbers, which can change a saved grant.
        private fun JSONObject.exactInt(key: String) = get(key).toString().toInt()
        fun parse(o: JSONObject) = MaintenancePlan(
            id = o.getString("id"), version = o.getLong("version"), kind = CheckKind.valueOf(o.getString("kind")),
            target = o.getString("target"), file = o.optString("file"), identity = o.optString("identity"),
            branch = o.optString("branch"), interval = o.exactInt("interval"), zone = o.getString("zone"),
            charging = o.getBoolean("charging"), unmetered = o.getBoolean("unmetered"), onCommit = o.getBoolean("onCommit"),
            expires = o.get("expires").toString().toLong(), repairs = if (o.has("repairs")) o.exactInt("repairs") else 0,
            route = o.optString("route"), dailyLimitMicros = if (o.isNull("limit")) null else o.get("limit").toString().toLong(),
            timeoutMinutes = o.exactInt("timeout"),
            intervalUnit = if (o.has("intervalUnit")) MaintenanceIntervalUnit.valueOf(o.getString("intervalUnit"))
                else MaintenanceIntervalUnit.HOURS,
            validityDays = if (o.isNull("validityDays")) null else o.exactInt("validityDays"),
            github = o.optString("github"), lookbackDays = if (o.has("lookbackDays")) o.exactInt("lookbackDays") else 7,
            regression = RegressionSpec.from(o),
            options = if (o.has("options")) MaintenanceOptions.parse(o.getJSONObject("options")) else MaintenanceOptions(),
        )
    }
}

data class RepairAuthorization(
    val goal: String, val version: Long, val file: String, val head: String, val problem: String,
    val input: String, val deadline: Long, val runId: String,
    val regression: RegressionSpec? = null,
    val failedCases: List<Int> = emptyList(),
) {
    internal suspend fun <T> withinDeadline(block: suspend () -> T): T? {
        if (deadline == Long.MAX_VALUE) return block()
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return null
        return kotlinx.coroutines.withTimeoutOrNull(remaining) { block() }
    }

    fun matchesRule(plan: MaintenancePlan) = file == plan.file && regression?.binding() == plan.regression &&
        (if (regression == null) problem != "regression" && failedCases.isEmpty()
        else regression.validFailures(failedCases) && problem == "regression")

    fun toJson() = jsonOf("goal" to goal, "version" to version, "file" to file, "head" to head, "problem" to problem,
        "input" to input, "deadline" to deadline, "run" to runId, "regression" to regression?.toJson(),
        "failedCases" to JSONArray(failedCases))
    companion object {
        fun parse(o: JSONObject) = RepairAuthorization(o.getString("goal"), o.getLong("version"), o.getString("file"),
            o.getString("head"), o.getString("problem"), o.getString("input"), o.getLong("deadline"), o.getString("run"),
            RegressionSpec.from(o), o.failedCases())
    }
}

data class CheckEvidence(val code: String, val message: String, val input: String = "", val head: String = "",
    val skipped: Boolean = false, internal val links: LinkAudit? = null, val regression: RegressionSpec? = null,
    val failedCases: List<Int> = emptyList()) {
    val passed get() = code == "pass"
    val repairable get() = head.isNotEmpty() && input.isNotEmpty() && !skipped &&
        (if (regression == null) code in setOf("missing", "empty", "invalid-json", "conflict")
         else code == "regression" && regression.validFailures(failedCases))
    val environmentFailure get() = code in setOf("offline", "unavailable", "revoked", "interrupted", "inconclusive")
}

data class Finding(val code: String, val first: Long, val last: Long, val count: Int, val recurrences: Int, val active: Boolean) {
    fun toJson() = jsonOf("code" to code, "first" to first, "last" to last, "count" to count, "again" to recurrences, "active" to active)
    companion object {
        fun parse(o: JSONObject) = Finding(o.getString("code"), o.getLong("first"), o.getLong("last"),
            o.getInt("count"), o.getInt("again"), o.getBoolean("active"))
    }
}

data class MaintenanceState(
    val plan: MaintenancePlan, val revision: Long = 1, val enabled: Boolean = true,
    val nextAt: Long, val lastPassed: Long = 0, val baseline: String = "", val lastHead: String = "",
    val failures: Int = 0, val findings: List<Finding> = emptyList(), val status: String = "已启用",
    val lastAt: Long = 0, val missedSince: Long = 0, val lastMissedMs: Long = 0, val retryAt: Long = 0,
    val lastRepairInput: String = "", val repairTicket: String = "", val triggered: Boolean = false,
    val githubRetryAt: Long = 0, val retriesScheduled: Int = 0,
    val blindErrors: Int = 0, val blindAlertedAt: Long = 0L,
) {
    fun active(now: Long) = enabled && now < plan.expires
    // retryAt throttles both scheduled and event-driven work, even before the next regular window.
    val dueAt: Long get() = when {
        retryAt > 0 -> retryAt
        triggered -> 0L
        else -> nextAt
    }
    fun nextWake(now: Long): Long {
        val window = plan.options.window ?: return dueAt
        val at = maxOf(dueAt, now)
        val allowed = window.nextAllowed(at, ZoneId.of(plan.zone))
        return if (allowed == at) dueAt else allowed
    }
    fun due(now: Long) = active(now) && now >= nextWake(now)
    fun baselineFor(now: Long) = baseline.takeIf {
        val days = plan.options.recheckDays
        plan.options.reuseResults && failures == 0 && lastPassed > 0 && now >= lastPassed &&
            (days == null || now - lastPassed < days * DAY)
    }.orEmpty()
    fun triggerKey(input: String, now: Long) = fingerprint(plan.id, plan.version, plan.identity, plan.file, input, now / 60_000)
    fun deferred(now: Long, reason: String, retry: Long = now + plan.retryDelay(1)) = copy(
        revision = revision + 1, status = reason, missedSince = missedSince.takeIf { it > 0 } ?: minOf(nextAt, now),
        retryAt = if (nextAt > now) minOf(retry, nextAt) else retry,
    )
    fun finish(now: Long, result: CheckEvidence): MaintenanceState {
        val fail = if (result.passed) 0 else (failures + 1).coerceAtMost(30)
        val fresh = result.passed && !result.skipped
        val prior = findings.firstOrNull { it.code == result.code }
        val closed = findings.map { it.copy(active = false) }
        val issues = when {
            result.environmentFailure -> findings
            result.passed -> closed
            else -> listOf(Finding(result.code, prior?.first ?: now, now, (prior?.count ?: 0) + 1,
                (prior?.recurrences ?: 0) + if (prior?.active == false) 1 else 0, true)) +
                closed.filterNot { it.code == result.code }.take(15)
        }
        val regular = plan.nextAfter(nextAt, now)
        val missed = missedSince.takeIf { it > 0 } ?: minOf(nextAt, now)
        val attempts = if (now >= nextAt) 0 else retriesScheduled
        val limit = plan.options.retryLimit
        val retry = now + plan.retryDelay(fail)
        val shouldRetry = fail > 0 && result.code != "revoked" && retry < regular && (limit == null || attempts < limit)
        return copy(revision = revision + 1, lastAt = now, failures = fail, status = result.message,
            lastPassed = if (fresh) now else lastPassed, baseline = if (fresh) result.input else baseline,
            lastHead = result.head.ifEmpty { lastHead }, findings = issues, triggered = false,
            lastMissedMs = if (result.environmentFailure) lastMissedMs else (now - missed).coerceAtLeast(0),
            missedSince = if (result.environmentFailure) missed else 0,
            retryAt = if (shouldRetry) retry else 0, nextAt = regular,
            retriesScheduled = if (shouldRetry && attempts < Int.MAX_VALUE) attempts + 1 else attempts,
            lastRepairInput = if (fresh) "" else lastRepairInput, enabled = enabled && result.code != "revoked")
    }
    fun toJson() = jsonOf("plan" to plan.toJson(), "revision" to revision, "enabled" to enabled, "next" to nextAt,
        "lastPassed" to lastPassed, "baseline" to baseline, "head" to lastHead, "failures" to failures,
        "findings" to JSONArray(findings.map { it.toJson() }), "status" to status, "last" to lastAt,
        "missed" to missedSince, "delay" to lastMissedMs, "retryAt" to retryAt,
        "lastRepair" to lastRepairInput, "ticket" to repairTicket, "triggered" to triggered, "githubRetryAt" to githubRetryAt,
        "retriesScheduled" to retriesScheduled, "blindErrors" to blindErrors, "blindAlertedAt" to blindAlertedAt)
    companion object {
        fun parse(o: JSONObject) = MaintenanceState(MaintenancePlan.parse(o.getJSONObject("plan")),
            o.getLong("revision"), o.getBoolean("enabled"), o.getLong("next"), o.optLong("lastPassed"),
            o.optString("baseline"), o.optString("head"), o.optInt("failures"),
            o.arr("findings").objects().map(Finding::parse), o.optString("status"), o.optLong("last"),
            o.optLong("missed"), o.optLong("delay"), o.optLong("retryAt"), o.optString("lastRepair"),
            o.optString("ticket"), o.optBoolean("triggered"), o.optLong("githubRetryAt"), o.optInt("retriesScheduled"),
            o.optInt("blindErrors"), o.optLong("blindAlertedAt"))
    }
}

/** 盲区兜底状态机：连续环境故障达到阈值且距上次告警超过 realertMillis（或时钟回拨）时触发告警；任一非环境结果立即清零恢复。 */
fun recordBlindOutcome(
    state: MaintenanceState,
    isEnvironmentFailure: Boolean,
    nowMillis: Long,
    threshold: Int = 6,
    realertMillis: Long = 6 * 3_600_000L,
): Pair<MaintenanceState, Boolean> {
    if (!isEnvironmentFailure) {
        return if (state.blindErrors == 0 && state.blindAlertedAt == 0L) {
            state to false
        } else {
            state.copy(blindErrors = 0, blindAlertedAt = 0L) to false
        }
    }
    val nextErrors = if (state.blindErrors < Int.MAX_VALUE) state.blindErrors + 1 else Int.MAX_VALUE
    val effectiveThreshold = threshold.coerceAtLeast(1)
    val elapsed = nowMillis - state.blindAlertedAt
    val blindFresh = state.blindAlertedAt > 0L && elapsed >= 0L && elapsed < realertMillis
    val shouldNotify = nextErrors >= effectiveThreshold && !blindFresh
    val nextAlertedAt = if (shouldNotify) nowMillis else state.blindAlertedAt
    return state.copy(blindErrors = nextErrors, blindAlertedAt = nextAlertedAt) to shouldNotify
}

internal class RepairProgress(private val grant: RepairAuthorization) {
    private val seenInputs = mutableSetOf(grant.input)
    private val seenIssues = mutableSetOf(grant.problem)
    private var remaining = grant.failedCases.toSet()
    fun canContinue(report: TicketVerification, now: Long): Boolean {
        val input = report.input?.takeIf { it.isNotBlank() } ?: return false
        val issue = report.code ?: return false
        val suite = grant.regression
        if (suite != null) {
            val failed = report.failedCases
            if (now >= grant.deadline || issue != "regression" || report.regression != suite ||
                report.targetHead != grant.head || report.ruleFile != grant.file || !report.squash ||
                report.testFile.isNotEmpty() || report.skipped != 0 || report.exitCode != 1 || report.verificationId != null ||
                report.tests != suite.tests || report.failed != failed.size || report.passed != suite.tests - failed.size ||
                !suite.validFailures(failed) || failed.size >= remaining.size || !remaining.containsAll(failed) ||
                !seenInputs.add(input)) return false
            remaining = failed.toSet()
            return true
        }
        return now < grant.deadline && report.ruleFile == grant.file && report.failed == 1 &&
            report.tests == 1 && report.skipped == 0 && report.exitCode == 1 && report.verificationId == null &&
            issue in setOf("missing", "empty", "conflict", "invalid-json") && seenInputs.add(input) && seenIssues.add(issue)
    }
}
