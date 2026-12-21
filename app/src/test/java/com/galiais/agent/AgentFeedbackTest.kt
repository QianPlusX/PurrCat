package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AgentFeedbackTest {
    @Test fun onlyOneProgressOwnerPerAgent() {
        for (agent in BuiltInAgents.ALL) {
            val status = AgentRuntimeStatus(agent.id, installing = true)
            assertEquals(!agent.managedCli, status.showInstallationProgress(agent))
            for (phase in AgentInstallPhase.entries) {
                val progress = AgentInstallProgress("test", phase, 1)
                assertEquals(!agent.managedCli && phase != AgentInstallPhase.COMPLETED,
                    status.copy(installation = progress).showInstallationProgress(agent))
            }
            val clone = agent.copy(id = "other", builtIn = false, baseEngineId = agent.id)
            assertFalse(status.showInstallationProgress(clone))
        }
    }

    @Test fun byteCountsAndProgressAreOnlyForActiveTransfers() {
        val state = CliUpdateState("codex", "", "", "0.177.3", "downloading", true, false, false,
            1048576, 2097152, null, null, false, speedBytesPerSec = 2048)
        assertEquals(0.5f, state.downloadFraction())
        assertEquals("1.0 / 2.0 MB · 2 KB/s", state.transferSummary())
        assertEquals(1f, state.copy(downloadedBytes = Long.MAX_VALUE).downloadFraction())
        assertEquals(0f, state.copy(downloadedBytes = -1).downloadFraction())
        assertNull(state.copy(totalBytes = 0).downloadFraction())
        assertNull(state.copy(totalBytes = null).downloadFraction())
        assertEquals("1.0 MB", state.copy(totalBytes = null, speedBytesPerSec = 0).transferSummary())
        for (phase in listOf("checking", "extracting", "verifying", "publishing", "cancelling", "failed", "completed")) {
            val current = state.copy(phase = phase)
            assertNull(current.transferSummary())
            assertNull(current.downloadFraction())
            assertEquals(phase in listOf("extracting", "verifying", "publishing", "cancelling"), current.installing)
        }
    }

    @Test fun feedbackPrioritizesErrorsOverPartialSuccess() {
        assertEquals(SolTone.Success, noticeTone("Claude Code 2.1.346 已生效"))
        assertEquals(SolTone.Success, noticeTone("Pi 安装完成"))
        assertEquals(SolTone.Danger, noticeTone("已安装，启动失败"))
        assertEquals(SolTone.Warning, noticeTone("存储空间不足"))
        assertEquals(SolTone.Info, noticeTone("已取消安装"))
    }

    @Test fun notificationDismissalAndCancellationDoNotRetainOldActions() = runBlocking {
        val host = SnackbarHostState()
        val first = async(start = CoroutineStart.UNDISPATCHED) { host.showNotice("已保存") }
        val old = requireNotNull(host.currentSnackbarData)
        assertEquals(SolTone.Success, old.visuals.tone)
        first.cancelAndJoin()
        assertNull(host.currentSnackbarData)
        val next = async(start = CoroutineStart.UNDISPATCHED) { host.showSnackbar("已删除", actionLabel = "撤销") }
        old.dismiss()
        assertTrue(next.isActive)
        requireNotNull(host.currentSnackbarData).performAction()
        assertEquals(SnackbarResult.ActionPerformed, next.await())
        assertNull(host.currentSnackbarData)
    }
}
