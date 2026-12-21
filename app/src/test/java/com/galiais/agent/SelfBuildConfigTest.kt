package com.galiais.agent

import com.galiais.agent.engine.SELF_BUILD_CONFIRM_AUTO
import com.galiais.agent.engine.SELF_BUILD_CONFIRM_DIALOG
import com.galiais.agent.engine.SELF_BUILD_CONFIRM_MANUAL
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.mobile.UpdateTarget
import com.galiais.agent.engine.mobile.verifiedTarget
import com.galiais.bridge.PanelProtocol
import org.json.JSONObject
import com.galiais.agent.engine.mobile.DeferredInstallPhase
import com.galiais.agent.engine.mobile.PendingSelfBuildInstall
import com.galiais.agent.engine.mobile.SelfBuildInstallCoordinator
import com.galiais.agent.engine.mobile.computeFileSha256Hex
import com.galiais.agent.engine.mobile.copyFileWithSha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SelfBuildConfigTest {
    @Test fun confirmationRaceKeepsVerifiedCandidateUntilNextIdleWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(false)
            val attempts = CopyOnWriteArrayList<String>()
            val cleanup = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(scope, busy, 30L, executeInstall = { install ->
                attempts.add(install.candidateSha256)
                if (attempts.size == 1) {
                    busy.value = true
                    throw com.galiais.agent.engine.mobile.CoreBecameBusy()
                }
            }, onCleanupStaged = { cleanup.add(it) })
            coordinator.schedule(sampleInstall(confirm = true).copy(candidateSha256 = "ab".repeat(32)))
            kotlinx.coroutines.withTimeout(3000) {
                while (coordinator.pendingInstall.value?.phase != DeferredInstallPhase.WAITING_FOR_IDLE) delay(5)
                assertEquals(1, attempts.size)
                busy.value = false
                while (coordinator.pendingInstall.value != null) delay(5)
            }
            assertEquals(listOf("ab".repeat(32), "ab".repeat(32)), attempts)
            assertTrue(cleanup.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun panelRequiresCompatibleProtocolPackageAndSigner() {
        UpdateTarget.PANEL.verifySelection("panel", "same", "same")
        assertThrows(IllegalArgumentException::class.java) { UpdateTarget.PANEL.verifySelection("app", "", "a") }
        assertThrows(IllegalArgumentException::class.java) { UpdateTarget.CORE.verifySelection("panel", "", "a") }
        assertThrows(IllegalArgumentException::class.java) { UpdateTarget.CORE.verifySelection("app", "a", "b") }
        for (suffix in listOf("", ".acceptance", ".design")) {
            val core = "com.galiais.agent$suffix"
            val panel = "com.galiais.agent.panel$suffix"
            assertEquals(core, PanelProtocol.corePackage(panel))
            assertEquals(panel, PanelProtocol.panelPackage(core))
            val keys = setOf("official")
            assertEquals(UpdateTarget.CORE, verifiedTarget(core, core, 1, keys, keys))
            assertEquals(UpdateTarget.PANEL, verifiedTarget(core, panel, 1, keys, keys))
            assertThrows(IllegalArgumentException::class.java) { verifiedTarget(core, panel, 0, keys, keys) }
            assertThrows(IllegalArgumentException::class.java) { verifiedTarget(core, panel, 2, keys, keys) }
            assertThrows(IllegalArgumentException::class.java) { verifiedTarget(core, panel, 1, keys, setOf("other")) }
            assertThrows(IllegalArgumentException::class.java) { verifiedTarget(core, panel, 1, emptySet(), emptySet()) }
            assertThrows(IllegalStateException::class.java) { verifiedTarget(core, panel + ".other", 1, keys, keys) }
        }
    }

    @Test fun panelSnapshotIsBoundedAndDoesNotExposePrivateToolInput() {
        val key = ConversationKey(EngineKind.CODEX, "x/y")
        val summary = ConversationSummary(key, "demo", "preview", null, 42)
        val items = (1..300).map { TimelineItem.AgentMessage(it.toString(), "\u0000".repeat(6000)) } +
            TimelineItem.ToolCall("log", "copy", "secret payload", null, com.galiais.agent.engine.ItemStatus.RUNNING) +
            TimelineItem.AgentMessage("last", "newest")
        val active = ConversationState(summary, items = items, loaded = true, running = true, activeTurnId = "original")
        val list = JSONObject(panelSnapshot(listOf(active), "", true, emptySet()))
        assertEquals(key.route, list.getJSONArray("rows").getJSONObject(0).getString("route"))
        val raw = panelSnapshot(listOf(active), key.route, true, setOf(key))
        assertTrue(raw.length < 48000)
        assertFalse(raw.contains("secret payload"))
        val view = JSONObject(raw)
        assertEquals("newest", view.getJSONArray("rows").getJSONObject(0).getString("text"))
        assertTrue(view.getBoolean("running"))
        assertFalse(view.getBoolean("canSend"))
        assertTrue(view.getBoolean("approval"))
        assertEquals("original", active.activeTurnId)
        val idle = active.copy(activeTurnId = null, running = false, items = emptyList())
        assertTrue(JSONObject(panelSnapshot(listOf(idle), key.route, true, emptySet())).getBoolean("canSend"))
        assertFalse(JSONObject(panelSnapshot(listOf(idle), key.route, false, emptySet())).getBoolean("canSend"))
    }

    @Test fun replayRequiresSuccessfulHandlingAndDoesNotConsumeDuplicatesTwice() = runBlocking {
        val cursor = ReplayCursor()
        val receipts = mutableListOf<Long>()
        fun event(seq: Long) = DeliveredEvent("""{"galiaisDelivery":{"epoch":"engine-1","seq":$seq}}""") {
            receipts.add(it.getLong("seq"))
        }
        var applied = 0
        cursor.consume(event(2)) { applied++ }
        cursor.consume(event(2)) { applied++ }
        assertTrue(runCatching { cursor.consume(event(3)) { error("consumer failed") } }.isFailure)
        assertTrue(runCatching { cursor.consume(event(4)) { applied++ } }.isFailure)
        assertEquals(listOf(2L, 2L), receipts)
        cursor.consume(event(3)) { applied++ }
        cursor.consume(event(4)) { applied++ }
        assertEquals(3, applied)
        assertEquals(listOf(2L, 2L, 3L, 4L), receipts)
    }


    private fun sampleInstall(id: String = "inst-1", staged: String = "/tmp/$id.apk", confirm: Boolean = false) =
        PendingSelfBuildInstall(
            id = id,
            guestApkPath = "/home/agent/workspace/Galiais/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk",
            stagedApkPath = staged,
            fileName = "app-arm64-v8a-debug.apk",
            requireConfirmation = confirm,
            details = "test",
            phase = DeferredInstallPhase.WAITING_FOR_IDLE,
        )

    @Test
    fun newRepositoryNameDoesNotOverwriteSavedSourcePaths() {
        val defaultPath = "/home/agent/workspace/PurrCat"
        assertEquals(defaultPath, SelfBuildConfig().repoDir)
        assertEquals(defaultPath, SelfBuildConfig.fromJson("{}").repoDir)
        for (path in listOf("/home/agent/workspace/Galiais", "/home/agent/projects/my-fork")) {
            val saved = SelfBuildConfig(repoDir = path)
            assertEquals(path, SelfBuildConfig.fromJson(saved.toJson().toString()).repoDir)
        }
    }

    @Test
    fun fastDebugBuildIsOptInAndIndependentOfTestAndInstallSettings() {
        assertFalse(SelfBuildConfig().fastDebugBuild)
        assertFalse(SelfBuildConfig.fromJson("""{"enabled":true}""").fastDebugBuild)
        val config = SelfBuildConfig(fastDebugBuild = true).validated()
        val restored = SelfBuildConfig.fromJson(config.toJson().toString())
        assertEquals(config, restored)
        assertTrue(restored.runUnitTests)
        assertFalse(restored.allowAgentApply)
    }

    @Test
    fun defaultsAndRoundTripsInstallConfirmMode() {
        val def = SelfBuildConfig()
        assertEquals(SELF_BUILD_CONFIRM_DIALOG, def.installConfirmMode)
        assertEquals("release", def.variant)
        assertEquals("/home/agent/.galiais/release-signing.properties", def.signingPropertiesPath)
        assertEquals("release", SelfBuildConfig.fromJson("{}").variant)
        assertEquals("/home/agent/.galiais/release-signing.properties", SelfBuildConfig.fromJson("{}").signingPropertiesPath)

        for (mode in listOf(SELF_BUILD_CONFIRM_DIALOG, SELF_BUILD_CONFIRM_AUTO, SELF_BUILD_CONFIRM_MANUAL)) {
            val cfg = SelfBuildConfig(
                enabled = true,
                allowAgentBuild = true,
                allowAgentApply = true,
                installConfirmMode = mode,
            ).validated()
            val decoded = SelfBuildConfig.fromJson(cfg.toJson().toString())
            assertEquals(mode, decoded.installConfirmMode)
            assertEquals(true, decoded.allowAgentBuild)
            assertEquals(true, decoded.allowAgentApply)
        }
    }

    @Test
    fun rejectsUnknownInstallConfirmModeAndFallsBackGracefullyOnFromJson() {
        assertThrows(IllegalArgumentException::class.java) {
            SelfBuildConfig(installConfirmMode = "yolo").validated()
        }
        val decoded = SelfBuildConfig.fromJson("""{"enabled":true,"installConfirmMode":"unknown"}""")
        assertEquals(SELF_BUILD_CONFIRM_DIALOG, decoded.installConfirmMode)
    }

    @Test
    fun deferredInstallWaitsUntilAgentBecomesIdleAndSettles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 80L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-1"))
            delay(120L)
            assertTrue("Busy agent must not be interrupted mid-turn", executed.isEmpty())
            assertEquals(DeferredInstallPhase.WAITING_FOR_IDLE, coordinator.pendingInstall.value?.phase)

            busy.value = false
            delay(200L)
            assertEquals(listOf("job-1"), executed)
            assertNull(coordinator.pendingInstall.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallRearmsIfAgentBecomesBusyDuringSettleWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 150L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-2"))
            busy.value = false
            delay(50L)
            busy.value = true
            delay(180L)
            assertTrue("Must re-arm when another turn starts before settle expires", executed.isEmpty())

            busy.value = false
            delay(260L)
            assertEquals(listOf("job-2"), executed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallCancelCleansUpStagedFileAndPreventsExecution() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val cleaned = CopyOnWriteArrayList<String>()
            val notices = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 40L,
                executeInstall = { executed += it.id },
                onCleanupStaged = { cleaned += it },
                onNotify = { notices += it },
            )
            coordinator.schedule(sampleInstall("job-3", staged = "/tmp/cancel-me.apk"))
            assertTrue(coordinator.cancel(reason = "已取消"))
            assertFalse(coordinator.cancel())
            assertEquals(listOf("/tmp/cancel-me.apk"), cleaned)
            assertEquals(listOf("已取消"), notices)
            assertNull(coordinator.pendingInstall.value)

            busy.value = false
            delay(120L)
            assertTrue(executed.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deferredInstallNowExecutesImmediatelyOnceWithoutDuplicateTrigger() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val busy = MutableStateFlow(true)
            val executed = CopyOnWriteArrayList<String>()
            val coordinator = SelfBuildInstallCoordinator(
                scope = scope,
                agentBusyFlow = busy,
                settleDelayMs = 40L,
                executeInstall = { executed += it.id },
                onCleanupStaged = {},
            )
            coordinator.schedule(sampleInstall("job-4"))
            assertTrue(coordinator.installNow("job-4"))
            delay(80L)
            busy.value = false
            delay(120L)
            assertEquals(listOf("job-4"), executed)
            assertNull(coordinator.pendingInstall.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun copyFileWithSha256HexMatchesIndependentDigestAndBytes() {
        val dir = java.nio.file.Files.createTempDirectory("galiais-copy-sha-").toFile()
        try {
            val src = java.io.File(dir, "src.apk")
            val dst = java.io.File(dir, "dst.apk")
            val payload = ByteArray(300_000) { idx -> (idx * 31 + 7).toByte() }
            src.writeBytes(payload)
            val streamSha = copyFileWithSha256Hex(src, dst)
            assertEquals(computeFileSha256Hex(src), streamSha)
            assertEquals(streamSha, computeFileSha256Hex(dst))
            assertTrue(dst.readBytes().contentEquals(payload))
        } finally {
            dir.deleteRecursively()
        }
    }
}
