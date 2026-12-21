package com.galiais.sol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolCoreContractTest {
    @Test
    fun phaseWireLookupAndRuntimeDerivedFlagsMatchContract() {
        assertEquals(SolPhase.READY, SolPhase.of("ready"))
        assertEquals(SolPhase.STARTING_VM, SolPhase.of("starting-vm"))
        assertEquals(SolPhase.UNKNOWN, SolPhase.of("nonexistent-phase"))

        val running = SolRuntime(SolPhase.READY)
        assertEquals("运行中", running.label)
        assertEquals(SolAction.STOP, running.action)
        assertFalse(running.busy)
        assertFalse(running.idle)

        val backingUp = SolRuntime(SolPhase.BACKING_UP, SolOperation.RESTORE)
        assertEquals("恢复中", backingUp.label)
        assertTrue(backingUp.maintenance)
        assertTrue(backingUp.busy)

        val stopped = SolRuntime(SolPhase.STOPPED)
        assertTrue(stopped.idle)
        assertFalse(stopped.busy)
    }

    @Test
    fun capabilityResolutionEnforcesLockPlatformAndAccess() {
        assertEquals(SolFallback.BLOCKED, SolCapability.CLIPBOARD.resolve(SolAccess.AVAILABLE, locked = true))
        assertEquals(SolFallback.NATIVE, SolCapability.CLIPBOARD.resolve(SolAccess.AVAILABLE, locked = false))
        assertEquals(SolFallback.MANUAL, SolCapability.CLIPBOARD.resolve(SolAccess.DENIED, locked = false))
        assertEquals(SolFallback.IN_APP, SolCapability.ISLAND.resolve(SolAccess.AVAILABLE, platform = SolPlatform.LINUX))
        assertEquals(SolFallback.NATIVE, SolCapability.ISLAND.resolve(SolAccess.AVAILABLE, platform = SolPlatform.ANDROID))
        assertEquals(SolFallback.IN_APP, SolCapability.TRAY.resolve(SolAccess.AVAILABLE, platform = SolPlatform.ANDROID))
    }

    @Test
    fun viewportScalesDownLogicalWidthWhenFontScaleIncreases() {
        assertEquals(SolViewport.EXPANDED, solViewport(900f, fontScale = 1.0f))
        assertEquals(SolViewport.COMPACT, solViewport(900f, fontScale = 1.6f))
        assertEquals(SolViewport.ULTRA, solViewport(1600f, fontScale = 1.0f))
        assertEquals(SolViewport.WIDE, solViewport(600f, fontScale = 0.5f))
    }

    @Test
    fun keyboardFocusMovementSkipsDisabledAndWrapsCleanly() {
        assertEquals(-1, solMoveIndex(0, 1, emptyList()))
        assertEquals(-1, solMoveIndex(0, 1, listOf(false, false)))
        assertEquals(2, solMoveIndex(0, 1, listOf(true, false, true)))
        assertEquals(0, solMoveIndex(2, 1, listOf(true, false, true)))
        assertEquals(2, solMoveIndex(0, -1, listOf(true, false, true)))
    }

    @Test
    fun requestGatePreventsDuplicateClaimsAndResetsOnFailure() {
        val gate = SolRequestGate()
        assertTrue(gate.claim(revision = 1, now = 1000))
        assertFalse(gate.claim(revision = 1, now = 3000))
        assertTrue(gate.claim(revision = 1, now = 7000))
        assertFalse(gate.claim(revision = 0, now = 8000))
        gate.failed(revision = 1)
        assertTrue(gate.claim(revision = 1, now = 7500))
    }

    @Test
    fun holdShortcutsAndWorkAreaFitRespectBounds() {
        assertEquals(SolHoldResult.HOLD_COMPLETED, resolveHold(600, completed = false, releasedInside = true, durationMs = 500))
        assertEquals(SolHoldResult.TAP, resolveHold(120, completed = false, releasedInside = true, durationMs = 500))
        assertEquals(SolHoldResult.CANCELLED, resolveHold(600, completed = false, releasedInside = false, durationMs = 500))

        assertTrue(SolPlatform.MACOS.primaryShortcut(ctrl = false, meta = true, alt = false))
        assertFalse(SolPlatform.MACOS.primaryShortcut(ctrl = true, meta = false, alt = false))
        assertTrue(SolPlatform.LINUX.primaryShortcut(ctrl = true, meta = false, alt = false))

        val area = SolWorkArea(width = 800, height = 600)
        assertEquals(SolFrame(600, 400, 200, 200), area.fit(SolFrame(750, 500, 200, 200)))
        assertEquals(SolFrame(0, 0, 800, 600), area.fit(SolFrame(-20, -10, 1200, 900)))
        assertTrue(SolTokens.TOUCH_TARGET >= 48)
    }
}
