package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import org.json.JSONArray

// optInt coerces malformed values and fractions to zero, including failed counts and exit codes.
internal fun JSONObject.testCount(key: String): Int {
    val value = opt(key)
    require((value is Int || value is Long) && (value as Number).toLong() in 0..Int.MAX_VALUE.toLong()) {
        "验收计数无效"
    }
    return value.toInt()
}

/** A review opinion never populates this report. Only the local verifier can issue a receipt. */
@Immutable
data class TicketVerification(
    val previewId: String,
    val verificationId: String?,
    val sourceCommit: String,
    val targetHead: String,
    val integrationTree: String,
    val squash: Boolean,
    val testFile: String,
    val toolchain: String?,
    val tests: Int,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
    val exitCode: Int?,
    val checkedAt: Long,
    val expiresAt: Long,
    val message: String,
    val ruleFile: String = "",
    val input: String? = null,
    val code: String? = null,
    val regression: RegressionSpec? = null,
    val failedCases: List<Int> = emptyList(),
) {
    val manual get() = testFile.isEmpty() && ruleFile.isEmpty()
    val hasEvidence get() = when {
        failedCases.isNotEmpty() -> false
        regression != null -> regression.complete && tests == regression.tests && passed == tests && skipped == 0 &&
            failed == 0 && exitCode == 0 && !toolchain.isNullOrBlank() && ruleFile.isNotEmpty() &&
            testFile.isEmpty() && squash && code == "pass" && !input.isNullOrBlank()
        manual -> input == null && code == null && tests == 0 && passed == 0 && failed == 0 &&
            skipped == 0 && exitCode == null && toolchain == null
        toolchain.isNullOrBlank() || tests <= 0 || passed != tests || failed != 0 || skipped != 0 || exitCode != 0 -> false
        ruleFile.isNotEmpty() -> testFile.isEmpty() && squash && tests == 1 && code == "pass" && !input.isNullOrBlank()
        else -> testFile.isNotBlank() && code == null && input == null
    }

    fun matches(preview: String?, squash: Boolean, testFile: String, now: Long = System.currentTimeMillis()) =
        !verificationId.isNullOrBlank() && previewId.isNotBlank() && sourceCommit.isNotBlank() && targetHead.isNotBlank() &&
            integrationTree.isNotBlank() && hasEvidence && previewId == preview && this.squash == squash &&
            this.testFile == testFile && now in checkedAt until expiresAt

    fun invalidate() = copy(verificationId = null)

    fun toJson() = jsonOf(
        "previewId" to previewId, "verificationId" to verificationId, "sourceCommit" to sourceCommit,
        "targetHead" to targetHead, "integrationTree" to integrationTree, "squash" to squash,
        "ruleFile" to ruleFile, "code" to code, "input" to input, "regression" to regression?.toJson(),
        "failedCases" to JSONArray(failedCases),
        "testFile" to testFile, "toolchain" to toolchain, "tests" to tests, "passed" to passed,
        "failed" to failed, "skipped" to skipped, "exitCode" to exitCode, "checkedAt" to checkedAt,
        "expiresAt" to expiresAt, "message" to message,
    )

    companion object {
        private fun JSONObject.count(key: String) = if (has(key)) testCount(key) else 0

        fun fromJson(obj: JSONObject): TicketVerification {
            val file = obj.getString("testFile")
            val rule = obj.optString("ruleFile")
            val regression = RegressionSpec.from(obj)
            val complete = file.isEmpty() && rule.isEmpty() ||
                obj.has("tests") && obj.has("passed") && obj.has("failed") &&
                (file.isEmpty() && regression == null || obj.has("skipped")) && !obj.isNull("exitCode")
            val id = (obj.opt("verificationId") as? String)?.takeIf {
                complete && (!obj.has("ok") || obj.opt("ok") == true)
            }
            return TicketVerification(
                previewId = obj.getString("previewId"), verificationId = id,
                sourceCommit = obj.getString("sourceCommit"), targetHead = obj.getString("targetHead"),
                integrationTree = obj.getString("integrationTree"), squash = obj.getBoolean("squash"),
                testFile = file, ruleFile = rule, input = obj.str("input"), code = obj.str("code"), regression = regression,
                failedCases = obj.failedCases(),
                toolchain = obj.str("toolchain"),
                tests = obj.count("tests"), passed = obj.count("passed"),
                failed = obj.count("failed"), skipped = obj.count("skipped"),
                exitCode = if (obj.isNull("exitCode")) null else obj.count("exitCode"),
                checkedAt = obj.getLong("checkedAt"), expiresAt = obj.getLong("expiresAt"),
                message = obj.optString("message"),
            )
        }
    }
}
