package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ExecutionRegistry
import com.galiais.agent.engine.canResumeDelegationChild
import com.galiais.agent.engine.delegationWriteLockPath
import com.galiais.agent.engine.validateDelegationTrust
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationLaunchGuardsTest {
    private val cwd = "/home/agent/workspace/project"
    private val parent = ConversationKey(EngineKind.CODEX, "parent")
    private val child = ConversationState(
        summary = ConversationSummary(
            ConversationKey(EngineKind.CODEX, "child"), "Child", "", cwd, 1L, parent = parent,
        ),
        loaded = true,
        running = false,
    )

    @Test fun idleChildCanResumeWhenCurrentRunOwnsReservation() {
        // The coordinator excludes the current run, not all existing reservations.
        assertTrue(canResumeDelegationChild(child, parent, ownedByAnotherRun = false))
    }

    @Test fun anotherReservationBlocksResumeEvenBeforeRunningFlagIsSet() {
        assertFalse(canResumeDelegationChild(child, parent, ownedByAnotherRun = true))
    }

    @Test fun runningChildCannotResumeEvenForCurrentOwner() {
        assertFalse(canResumeDelegationChild(child.copy(running = true), parent, ownedByAnotherRun = false))
    }

    @Test fun deletedOrReparentedChildCannotResume() {
        assertFalse(canResumeDelegationChild(null, parent, ownedByAnotherRun = false))
        assertFalse(canResumeDelegationChild(child.copy(summary = child.summary.copy(parent = null)), parent, false))
        assertFalse(canResumeDelegationChild(child, ConversationKey(EngineKind.CODEX, "other-parent"), false))
    }

    @Test fun automaticClaudeLaunchCannotRestoreRevokedTrust() {
        assertNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, setOf(cwd), manuallyApproved = false))
        assertNotNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, emptySet(), manuallyApproved = false))
        assertNotNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, setOf("$cwd/other"), manuallyApproved = false))
    }

    @Test fun explicitManualApprovalCanAuthorizeDisplayedClaudeDirectory() {
        assertNull(validateDelegationTrust(EngineKind.CLAUDE, cwd, emptySet(), manuallyApproved = true))
    }

    @Test fun nonClaudeLaunchDoesNotRequireClaudeProjectTrust() {
        assertNull(validateDelegationTrust(EngineKind.CODEX, cwd, emptySet(), manuallyApproved = false))
        assertNull(validateDelegationTrust(EngineKind.of("antigravity"), cwd, emptySet(), manuallyApproved = false))
    }

    @Test fun readOnlyDelegationsOmitWriteLockAndRunConcurrentlyInSameCwd() {
        assertNull(delegationWriteLockPath(readOnly = true, cwd = cwd, defaultCwd = "/default"))
        assertEquals(cwd, delegationWriteLockPath(readOnly = false, cwd = cwd, defaultCwd = "/default"))
        assertEquals("/default", delegationWriteLockPath(readOnly = false, cwd = null, defaultCwd = "/default"))

        val registry = ExecutionRegistry()
        // Multiple read-only delegations in the exact same cwd do not collide on write locks
        val ro1 = delegationWriteLockPath(readOnly = true, cwd = cwd, defaultCwd = cwd)
        val ro2 = delegationWriteLockPath(readOnly = true, cwd = cwd, defaultCwd = cwd)
        assertTrue(registry.acquire("delegation:ro-1", max = 3, write = ro1))
        assertTrue(registry.acquire("delegation:ro-2", max = 3, write = ro2))
        // Writable delegation in same cwd still acquires its write lock cleanly alongside read-only slots
        val rw1 = delegationWriteLockPath(readOnly = false, cwd = cwd, defaultCwd = cwd)
        assertTrue(registry.acquire("delegation:rw-1", max = 3, write = rw1))
        registry.release("delegation:ro-1")
        // Second writable delegation in the same cwd MUST collide with active writable delegation
        assertFalse(registry.acquire("delegation:rw-2", max = 3, write = rw1))
        // Another read-only delegation still fits while rw-1 holds the write lock
        assertTrue(registry.acquire("delegation:ro-3", max = 3, write = ro1))
    }
}
