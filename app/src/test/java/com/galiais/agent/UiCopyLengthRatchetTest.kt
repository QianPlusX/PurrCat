package com.galiais.agent

import com.galiais.agent.ui.ds.SolComponentRegistry
import com.galiais.agent.ui.ds.SolComponentSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * UI 文案长度单向棘轮回归测试（Shrink-Only Copy-Length Ratchet）：
 * - 所有 SolComponentSpec 的标题 <= 16、摘要 <= 45、各项规范文案 <= 55；
 * - 若历史条目超过上限，必须登记在 `ui-copy-length-baseline.json` 中且实际长度 <= 基线；
 * - 基线禁止保留已达标或不存在的过期条目（stale entries），督促持续收紧基线。
 */
class UiCopyLengthRatchetTest {
    companion object {
        const val TITLE_CAP = 16
        const val SUMMARY_CAP = 45
        const val RULE_CAP = 55
        private const val BASELINE_RESOURCE = "ui-copy-length-baseline.json"
    }

    internal data class CopyMeasurement(val key: String, val length: Int, val cap: Int)

    internal data class RatchetResult(
        val violations: List<String>,
        val staleEntries: List<String>,
    ) {
        val ok: Boolean get() = violations.isEmpty() && staleEntries.isEmpty()
    }

    private fun loadBaseline(): Map<String, Int> {
        val rawText = javaClass.classLoader
            ?.getResourceAsStream(BASELINE_RESOURCE)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: listOf(
                File("src/test/resources/$BASELINE_RESOURCE"),
                File("app/src/test/resources/$BASELINE_RESOURCE"),
            ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8)
            ?: error("Missing test resource: $BASELINE_RESOURCE")

        val obj = JSONObject(rawText)
        val rawKeyOrder = Regex("""^\s*"([^"]+)"\s*:""", RegexOption.MULTILINE)
            .findAll(rawText)
            .map { it.groupValues[1] }
            .toList()
        assertEquals(
            "ui-copy-length-baseline.json keys must remain sorted lexicographically",
            rawKeyOrder.sorted(),
            rawKeyOrder,
        )
        return obj.keys().asSequence().toList().sorted().associateWith { key -> obj.getInt(key) }
    }

    internal fun measureSpec(spec: SolComponentSpec): List<CopyMeasurement> = listOf(
        CopyMeasurement("${spec.id}.title", spec.title.length, TITLE_CAP),
        CopyMeasurement("${spec.id}.summary", spec.summary.length, SUMMARY_CAP),
        CopyMeasurement("${spec.id}.accessibilityRule", spec.accessibilityRule.length, RULE_CAP),
        CopyMeasurement("${spec.id}.narrowScreenRule", spec.narrowScreenRule.length, RULE_CAP),
        CopyMeasurement("${spec.id}.reducedMotionRule", spec.reducedMotionRule.length, RULE_CAP),
        CopyMeasurement("${spec.id}.focusRule", spec.focusRule.length, RULE_CAP),
        CopyMeasurement("${spec.id}.fallbackRule", spec.fallbackRule.length, RULE_CAP),
    )

    internal fun evaluateRatchet(
        measurements: List<CopyMeasurement>,
        baseline: Map<String, Int>,
    ): RatchetResult {
        val violations = mutableListOf<String>()
        val seenOverCap = mutableSetOf<String>()
        val knownKeys = measurements.mapTo(mutableSetOf()) { it.key }

        for (m in measurements) {
            if (m.length > m.cap) {
                seenOverCap += m.key
                val allowed = baseline[m.key]
                when {
                    allowed == null -> violations += "${m.key}: length=${m.length} exceeds cap=${m.cap} (not in baseline)"
                    m.length > allowed -> violations += "${m.key}: length=${m.length} regressed past baseline=$allowed (cap=${m.cap})"
                }
            }
        }

        val staleEntries = baseline.keys.filter { key ->
            key !in knownKeys || key !in seenOverCap
        }.map { key ->
            if (key !in knownKeys) {
                "$key: unknown component field in baseline; remove stale entry"
            } else {
                "$key: now within cap; remove stale entry from ui-copy-length-baseline.json to tighten ratchet"
            }
        }
        return RatchetResult(violations = violations, staleEntries = staleEntries)
    }

    @Test
    fun allSolComponentCopyLengthsRespectCapsAndShrinkOnlyBaseline() {
        val baseline = loadBaseline()
        val measurements = SolComponentRegistry.all.flatMap(::measureSpec)
        val result = evaluateRatchet(measurements, baseline)
        assertTrue(
            buildString {
                if (result.violations.isNotEmpty()) {
                    appendLine("UI copy length cap violations:")
                    result.violations.forEach { appendLine("  - $it") }
                }
                if (result.staleEntries.isNotEmpty()) {
                    appendLine("Stale baseline entries (tighten ui-copy-length-baseline.json):")
                    result.staleEntries.forEach { appendLine("  - $it") }
                }
            },
            result.ok,
        )
    }

    @Test
    fun ratchetFlagsUnbaselinedOveragesRegressionsAndStaleBaselineEntries() {
        val samples = listOf(
            CopyMeasurement("sol-demo.title", 20, TITLE_CAP),
            CopyMeasurement("sol-demo.summary", 30, SUMMARY_CAP),
        )
        // Missing baseline -> violation
        val missing = evaluateRatchet(samples, emptyMap())
        assertEquals(1, missing.violations.size)
        assertTrue(missing.staleEntries.isEmpty())

        // Exact baseline -> ok
        val exact = evaluateRatchet(samples, mapOf("sol-demo.title" to 20))
        assertTrue(exact.ok)

        // Regression above baseline -> violation
        val regressed = evaluateRatchet(samples, mapOf("sol-demo.title" to 18))
        assertEquals(1, regressed.violations.size)

        // Stale entry (key now within cap) -> stale error
        val stale = evaluateRatchet(
            samples,
            mapOf("sol-demo.title" to 20, "sol-demo.summary" to 50),
        )
        assertTrue(stale.violations.isEmpty())
        assertEquals(1, stale.staleEntries.size)
    }
}
