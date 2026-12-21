package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.applyAcpCurrentModeUpdate
import com.galiais.agent.engine.buildCodexApprovalSettingsParams
import com.galiais.agent.engine.detectClaudeInitPermissionDowngrade
import com.galiais.agent.engine.extractHubSessionPermissions
import com.galiais.agent.engine.isClaudeSessionDisconnectedError
import com.galiais.agent.engine.isParentInFullAccessMode
import com.galiais.agent.engine.normalizeClaudeWirePermissionMode
import com.galiais.agent.engine.parseCodexServerApprovalPolicy
import com.galiais.agent.engine.parseCodexServerSandboxMode
import com.galiais.agent.engine.reconcileCodexServerPermissions
import com.galiais.agent.engine.resolveAntigravityPermissionMode
import com.galiais.agent.ui.antigravityPermissionModeLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentFullAccessSwitchTest {
    @Test
    fun antigravityBypassPermissionsAlwaysResolvesToBypassAndResistsAcpDefaultOverwrite() {
        val agy = EngineKind.of("antigravity")
        val agyClone = EngineKind.of("ag_work")
        val openCode = EngineKind.of("opencode2")

        // Antigravity 1.6.0 acp --dangerously-skip-permissions reports mode="default" with bypassPermissions=true
        assertEquals("bypass", resolveAntigravityPermissionMode(agy, "default", bypassPermissions = true))
        assertEquals("bypass", resolveAntigravityPermissionMode(agyClone, "plan", bypassPermissions = true))
        assertEquals("完全访问", antigravityPermissionModeLabel(resolveAntigravityPermissionMode(agy, "default", bypassPermissions = true)))
        assertEquals("plan", resolveAntigravityPermissionMode(agy, "plan", bypassPermissions = false))
        // Non-Antigravity ACP agents keep independent build/plan mode alongside bypassPermissions
        assertEquals("build", resolveAntigravityPermissionMode(openCode, "build", bypassPermissions = true))

        val sessionJson = JSONObject()
            .put("mode", "default")
            .put("bypassPermissions", true)
        assertEquals("bypass" to true, extractHubSessionPermissions(agy, sessionJson))
        assertEquals("build" to true, extractHubSessionPermissions(openCode, JSONObject().put("mode", "build").put("bypassPermissions", true)))

        val key = ConversationKey(agy, "s1")
        val bypassState = ConversationState(ConversationSummary(key, "t", "", "/w", 1L), permissionMode = "bypass", bypassPermissions = true)
        val afterDefaultUpdate = applyAcpCurrentModeUpdate(agy, bypassState, "default")
        assertEquals("bypass", afterDefaultUpdate.permissionMode)
        assertTrue(afterDefaultUpdate.bypassPermissions)

        val nonBypassState = bypassState.copy(permissionMode = "default", bypassPermissions = false)
        assertEquals("plan", applyAcpCurrentModeUpdate(agy, nonBypassState, "plan").permissionMode)

        // Parent full-access detection works even for legacy saved Agy sessions where mode was "default" + bypassPermissions=true
        val legacyBypassParent = bypassState.copy(permissionMode = "default", bypassPermissions = true)
        assertTrue(isParentInFullAccessMode(agy, legacyBypassParent, SettingsState()))
    }

    @Test
    fun claudeWireNormalizationDowngradeDetectionAndDisconnectRecovery() {
        assertEquals("default", normalizeClaudeWirePermissionMode("manual"))
        assertEquals("bypassPermissions", normalizeClaudeWirePermissionMode("bypassPermissions"))
        assertNull(normalizeClaudeWirePermissionMode("unknown_mode"))
        assertNull(normalizeClaudeWirePermissionMode(null))

        assertTrue(isClaudeSessionDisconnectedError(IllegalStateException("Claude Code session is not connected")))
        assertTrue(isClaudeSessionDisconnectedError(IllegalStateException("Unknown session")))
        assertFalse(isClaudeSessionDisconnectedError(IllegalStateException("disableBypassPermissionsMode")))

        val downgraded = detectClaudeInitPermissionDowngrade(
            JSONObject().put("current_permission_mode", "default"),
            previousMode = "bypassPermissions",
        )
        assertNotNull(downgraded)
        assertEquals("default", downgraded!!.first)
        assertTrue(downgraded.second.contains("完全访问"))

        assertNull(
            detectClaudeInitPermissionDowngrade(
                JSONObject().put("current_permission_mode", "bypassPermissions"),
                previousMode = "bypassPermissions",
            ),
        )
    }

    @Test
    fun codexServerPermissionReconciliationAndThreadSettingsUpdatePayload() {
        assertEquals("danger-full-access", parseCodexServerSandboxMode(JSONObject().put("type", "dangerFullAccess")))
        assertEquals("workspace-write", parseCodexServerSandboxMode(JSONObject().put("type", "workspaceWrite")))
        assertEquals("read-only", parseCodexServerSandboxMode(JSONObject().put("type", "readOnly")))
        assertEquals("never", parseCodexServerApprovalPolicy("never"))
        assertNull(parseCodexServerApprovalPolicy(JSONObject().put("granular", JSONObject())))

        val ok = reconcileCodexServerPermissions(
            requestedPolicy = "never",
            requestedSandbox = "danger-full-access",
            serverResponse = JSONObject()
                .put("approvalPolicy", "never")
                .put("sandbox", JSONObject().put("type", "dangerFullAccess")),
        )
        assertEquals("never", ok.approvalPolicy)
        assertEquals("danger-full-access", ok.sandboxMode)
        assertNull(ok.clampNotice)

        val clamped = reconcileCodexServerPermissions(
            requestedPolicy = "never",
            requestedSandbox = "danger-full-access",
            serverResponse = JSONObject()
                .put("approvalPolicy", "on-request")
                .put("sandbox", JSONObject().put("type", "workspaceWrite")),
        )
        assertEquals("on-request", clamped.approvalPolicy)
        assertEquals("workspace-write", clamped.sandboxMode)
        assertNotNull(clamped.clampNotice)

        val params = buildCodexApprovalSettingsParams(
            threadId = "th-1",
            approvalPolicy = "never",
            approvalsReviewer = "user",
            sandboxPolicy = JSONObject().put("type", "dangerFullAccess"),
        )
        assertEquals("th-1", params.getString("threadId"))
        assertEquals("never", params.getString("approvalPolicy"))
        assertEquals("user", params.getString("approvalsReviewer"))
        assertEquals("dangerFullAccess", params.getJSONObject("sandboxPolicy").getString("type"))
    }
}
