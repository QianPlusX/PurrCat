package com.galiais.agent

import com.galiais.agent.engine.AdaptiveAdmissionEvaluator
import com.galiais.agent.engine.ExecutionRegistry
import com.galiais.agent.engine.PressureSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveAdmissionTest {
    @Test
    fun parsesPressureUpdateRpcNotificationAndDirectPayload() {
        val rpc = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", AdaptiveAdmissionEvaluator.METHOD_PRESSURE_UPDATE)
            .put(
                "params",
                JSONObject()
                    .put("ts", 123_456L)
                    .put("mode", "adaptive")
                    .put("execCap", 2)
                    .put("gateCap", 0)
                    .put("gatePaused", true)
                    .put("execAction", "decrease")
                    .put("throttledProviders", JSONArray(listOf("anthropic")))
                    .put(
                        "classification",
                        JSONObject()
                            .put("execSignals", JSONArray(listOf("fd_pressure", "start_p95")))
                            .put("gateSignals", JSONArray(listOf("memory", "memory_critical"))),
                    )
                    .put(
                        "health",
                        JSONObject()
                            .put("status", "critical")
                            .put("memAvailMb", 420.5)
                            .put("eventLoopLagMs", 18.2),
                    ),
            )

        val snap = AdaptiveAdmissionEvaluator.parsePressureUpdate(rpc)
        assertNotNull(snap)
        snap!!
        assertEquals(123_456L, snap.ts)
        assertEquals("adaptive", snap.mode)
        assertEquals("critical", snap.status)
        assertEquals(2, snap.execCap)
        assertEquals(0, snap.gateCap)
        assertTrue(snap.gatePaused)
        assertTrue(snap.hasHostPressure)
        assertEquals(420.5, snap.memAvailMb!!, 0.01)
        assertEquals(listOf("fd_pressure", "start_p95"), snap.execSignals)
        assertEquals(listOf("memory", "memory_critical"), snap.gateSignals)
        assertEquals(listOf("anthropic"), snap.throttledProviders)

        // Round-trip through toJson / String parser
        val reparsed = AdaptiveAdmissionEvaluator.parsePressureUpdate(snap.toJson().toString())
        assertEquals(snap.execCap, reparsed?.execCap)
        assertEquals(snap.gatePaused, reparsed?.gatePaused)

        // Non-matching method & malformed JSON return null
        val other = JSONObject().put("method", "other/notify").put("params", JSONObject())
        assertNull(AdaptiveAdmissionEvaluator.parsePressureUpdate(other))
        assertNull(AdaptiveAdmissionEvaluator.parsePressureUpdate("{invalid"))
        assertNull(AdaptiveAdmissionEvaluator.parsePressureUpdate(""))
    }

    @Test
    fun evaluatorRespectsUserMaxFixedBypassAndProviderIsolation() {
        // Null snapshot preserves userMax
        val baseline = AdaptiveAdmissionEvaluator.evaluate(userMax = 3, snapshot = null)
        assertEquals(3, baseline.effectiveCap)
        assertFalse(baseline.throttled)

        // Adaptive cap lowers effectiveCap below userMax
        val cut = AdaptiveAdmissionEvaluator.evaluate(
            userMax = 3,
            snapshot = PressureSnapshot(
                ts = 5000L,
                execCap = 1,
                execSignals = listOf("fd_pressure", "proc_pressure"),
                reason = "decrease",
            ),
        )
        assertEquals(1, cut.effectiveCap)
        assertTrue(cut.throttled)
        assertEquals("decrease", cut.reason)

        // Adaptive cap never exceeds stricter userMax
        val cappedByUser = AdaptiveAdmissionEvaluator.evaluate(
            userMax = 1,
            snapshot = PressureSnapshot(ts = 5001L, execCap = 3),
        )
        assertEquals(1, cappedByUser.effectiveCap)
        assertFalse(cappedByUser.throttled)

        // Per-provider throttling alone NEVER cuts host effectiveCap
        val providerOnly = AdaptiveAdmissionEvaluator.evaluate(
            userMax = 3,
            snapshot = PressureSnapshot(
                ts = 5002L,
                throttledProviders = listOf("openai", "anthropic"),
            ),
        )
        assertEquals(3, providerOnly.effectiveCap)
        assertFalse(providerOnly.throttled)
        assertEquals(listOf("openai", "anthropic"), providerOnly.throttledProviders)

        // Fixed bypass mode ignores host cap cuts
        val fixed = AdaptiveAdmissionEvaluator.evaluate(
            userMax = 3,
            snapshot = PressureSnapshot(
                ts = 5003L,
                mode = "fixed",
                execCap = 1,
                execSignals = listOf("fd_pressure", "start_p95"),
            ),
        )
        assertEquals(3, fixed.effectiveCap)
        assertFalse(fixed.throttled)
        assertEquals("fixed", fixed.reason)
    }

    @Test
    fun executionRegistryNaturalShrinkNeverKillsActiveOwners() {
        val registry = ExecutionRegistry()
        assertEquals(0, registry.activeCount())
        assertNull(registry.effectiveCap.value)

        // Occupy all 3 slots
        assertTrue(registry.acquire("a", 3))
        assertTrue(registry.acquire("b", 3))
        assertTrue(registry.acquire("c", 3))
        assertEquals(3, registry.activeCount())
        assertEquals(0, registry.available(3))

        // Shrink effectiveCap to 1 while 3 owners are active: NONE are killed!
        registry.setEffectiveCap(1, "memory_pressure")
        assertEquals(1, registry.effectiveCap.value)
        assertEquals(3, registry.activeCount())
        assertEquals(0, registry.available(3))
        assertFalse(registry.acquire("d", 3))

        val snap = registry.snapshot()
        assertEquals(3, snap.activeCount)
        assertEquals(1, snap.effectiveCap)
        assertEquals("memory_pressure", snap.reason)
        assertEquals(setOf("a", "b", "c"), snap.owners.toSet())

        // Releasing 2 owners leaves 1 active == effectiveCap(1), still 0 available
        registry.release("a")
        registry.release("b")
        assertEquals(1, registry.activeCount())
        assertEquals(0, registry.available(3))
        assertFalse(registry.acquire("d", 3))

        // Releasing last owner frees 1 slot (respecting effectiveCap=1)
        registry.release("c")
        assertEquals(0, registry.activeCount())
        assertEquals(1, registry.available(3))
        assertTrue(registry.acquire("d", 3))
        assertEquals(0, registry.available(3))

        // Clearing effectiveCap restores full userMax=3
        registry.setEffectiveCap(null)
        assertNull(registry.effectiveCap.value)
        assertEquals(2, registry.available(3))
        assertNull(registry.snapshot().reason)
    }
}
