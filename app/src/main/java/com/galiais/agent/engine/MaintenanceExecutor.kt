package com.galiais.agent.engine

import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class PermissionChanged(message: String) : IllegalStateException(message)

internal fun MaintenancePlan.requireIdentity(actual: String) {
    if (actual.isBlank() || identity.isNotBlank() && identity != actual) throw PermissionChanged("目标身份已变化，请重新授权")
}

internal fun PcHostInfo.maintenanceIdentity(): String {
    if (!hasToken || tlsInsecure || !(tls && tlsFingerprint.isNotBlank() || transport == "relay" && pairId.isNotBlank()))
        throw PermissionChanged("请先配对电脑并固定 TLS 证书或中继身份")
    return fingerprint(id, transport, address, port, url, relayUrl, pairId, tlsFingerprint, permissionLevel, updatedAt)
}

internal fun HostPluginSnapshot.maintenanceIdentity(id: String): String {
    val plugin = plugins.singleOrNull { it.id == id }
    if (safeMode || plugin == null || !plugin.enabled || plugin.status != "active" ||
        !plugin.grantedCapabilities.containsAll(plugin.requiredCapabilities)) throw PermissionChanged("插件不可用或授权已撤销")
    return fingerprint(id, plugin.version, plugin.executionTier, plugin.grantedCapabilities.sorted(), plugin.dirPath)
}

internal fun MaintenancePlan.fileParams() = jsonOf("repoCwd" to target, "file" to file, "identity" to identity, "branch" to branch)

internal fun RegressionSpec.checkedResult(raw: JSONObject, bindOnly: Boolean, baseline: String): RegressionSpec {
    val spec = checkNotNull(RegressionSpec.from(raw)) { "没有收到项目测试记录" }
    check(spec.bound && spec.file == file && (blob.isEmpty() || blob == spec.blob) &&
        raw.getString("input").matches(Regex("[0-9a-f]{64}")) &&
        raw.getString("head").matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))) { "测试文件版本不符" }
    val code = raw.getString("code")
    val ok = code == "pass"
    check(raw.opt("ok") == ok)
    val cached = raw.opt("skipped") == true
    when {
        bindOnly -> check(code == "bound" && !cached && spec == spec.binding()) { "请核对目标文件与测试文件" }
        cached -> check(ok && raw.getString("input") == baseline && spec == this)
        code == "inconclusive" -> check(spec == this)
        else -> {
            val failed = raw.testCount("failed")
            val failures = raw.failedCases()
            val exit = raw.testCount("exitCode")
            check(spec.complete && raw.testCount("tests") == spec.tests && raw.testCount("skipped") == 0 &&
                raw.testCount("passed").toLong() + failed == spec.tests.toLong() && !raw.str("toolchain").isNullOrBlank() &&
                failed == failures.size &&
                (if (ok) failed == 0 && exit == 0 else code == "regression" && spec.validFailures(failures) && exit == 1)) {
                "项目测试结果不完整"
            }
        }
    }
    return spec
}

internal class MaintenanceExecutor(private val repo: ConversationRepository) {
    private val pc get() = (repo.runtime.app as GaliaisApplication).computerUse

    suspend fun inspect(plan: MaintenancePlan, baseline: String = "", bindOnly: Boolean = false): Pair<MaintenancePlan, CheckEvidence> {
        check(repo.runtime.snapshot.value.ready && repo.runtime.hubAvailable) { "请启动运行环境" }
        val now = System.currentTimeMillis()
        plan.validate(now)
        return when (plan.kind) {
            CheckKind.FILE, CheckKind.LINKS -> {
                val links = plan.kind == CheckKind.LINKS
                val test = plan.regression
                val method = if (links) "maintenance/links" else "maintenance/inspect"
                val params = plan.fileParams().put("baseline", baseline)
                if (links) params.put("bindOnly", bindOnly)
                fun requireTrust() {
                    if (test != null && plan.target !in repo.settings.state.value.trustedProjects)
                        throw PermissionChanged("运行项目测试前请先信任项目")
                }
                if (test != null) {
                    requireTrust()
                    check(bindOnly || test.bound) { "请先固定测试版本" }
                    params.put("regression", test.toJson()).put("bindOnly", bindOnly)
                }
                val raw = repo.runtime.hubRequest(method, params, if (test != null) 135_000 else 45_000)
                requireTrust()
                plan.requireIdentity(raw.getString("identity"))
                val result = test?.checkedResult(raw, bindOnly, baseline)
                val bound = plan.copy(identity = raw.getString("identity"), branch = raw.getString("branch"),
                    regression = result?.binding())
                val code = raw.getString("code")
                check((code == "pass") == raw.getBoolean("ok") && (plan.branch.isBlank() || plan.branch == bound.branch))
                val report = when {
                    !links -> null
                    bindOnly -> { check(code == "bound"); null }
                    raw.optBoolean("skipped") -> {
                        check(code == "pass" && baseline.isNotEmpty() && raw.getString("input") == baseline)
                        val saved = repo.agentStore.links(repo.orchestrationEnv, bound)?.audit
                        if (saved == null || saved.input != baseline || saved.head != raw.getString("head") ||
                            saved.failures.isNotEmpty() || saved.checks == 0) return inspect(bound)
                        saved
                    }
                    else -> withContext(Dispatchers.Default) { LinkAudit.parse(bound, raw) }
                }
                bound to CheckEvidence(code, raw.getString("message"), raw.getString("input"),
                    raw.getString("head"), raw.opt("skipped") == true, report, result, raw.failedCases())
            }
            CheckKind.USAGE -> {
                val since = plan.midnight(now)
                val data = repo.runtime.hubRequest("maintenance/usage", jsonOf("since" to since, "until" to now), 15_000)
                val amount = data.getLong("micros")
                val unknown = data.getInt("unknown")
                val calls = data.getInt("requests")
                val label = "今日 $calls 次 · 估算 ${amount.maintenanceDollars()} 美元"
                val evidence = when {
                    calls == 0 -> CheckEvidence("no-data", "今日暂无用量数据")
                    unknown > 0 -> CheckEvidence("unknown", "$label · $unknown 次费用待核算")
                    !plan.options.noUsageAlert && amount > checkNotNull(plan.dailyLimitMicros) -> CheckEvidence("over", "超过告警金额 · $label")
                    else -> CheckEvidence("pass", label)
                }
                plan to evidence.copy(input = fingerprint(since, calls, amount, unknown))
            }
            CheckKind.PLUGIN -> {
                val id = repo.extensions.refreshHostPlugins().maintenanceIdentity(plan.target)
                plan.requireIdentity(id)
                plan.copy(identity = id) to CheckEvidence("pass", "插件已启用，所需权限齐全", id)
            }
            CheckKind.COMPUTER -> {
                pc.refreshHosts()
                fun identity() = pc.hosts.value.singleOrNull { it.id == plan.target }?.maintenanceIdentity()
                    ?: throw PermissionChanged("电脑已解绑")
                val id = identity()
                plan.requireIdentity(id)
                val bound = plan.copy(identity = id)
                if (bindOnly) return bound to CheckEvidence("bound", "已核对配对信息")
                val answer = pc.pingHost(plan.target)
                pc.refreshHosts()
                bound.requireIdentity(identity())
                val evidence = when {
                    answer.emergencyStopActive -> throw PermissionChanged("电脑已紧急停止")
                    !answer.ok || answer.platform.isBlank() -> CheckEvidence("offline", "电脑离线或回执不完整")
                    else -> CheckEvidence("pass", "已连接 · ${answer.platform.take(32)} · ${answer.latencyMs} 毫秒", id)
                }
                bound to evidence
            }
        }
    }
}
