package com.galiais.agent

import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.SelfBuildConfig
import com.galiais.agent.engine.mobile.buildWatchdogApplyEnv
import com.galiais.agent.engine.mobile.classifySelfBuildRuntimeHealth
import com.galiais.agent.engine.mobile.shouldAutoRestartBlockedUpgradeDaemon
import com.galiais.agent.engine.mobile.computeFileSha256Hex
import com.galiais.agent.engine.mobile.extractLastJsonObject
import com.galiais.agent.engine.mobile.formatWatchdogOutcomeNotice
import com.galiais.agent.engine.mobile.isWatchdogTerminalPhase
import com.galiais.agent.engine.mobile.parseSelfBuildHostStatus
import com.galiais.agent.engine.mobile.sanitizeHeartbeatField
import com.galiais.agent.engine.mobile.watchdogPhaseLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SelfBuildWatchdogHardeningTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun extractLastJsonObjectIgnoresLeadingWarnings() {
        val raw = """
            WARNING: linker warning on stdout
            not-json line
            {"ok":true,"txId":"tx-99","spawned":true}
        """.trimIndent()
        val parsed = extractLastJsonObject(raw)
        assertNotNull(parsed)
        assertEquals("tx-99", parsed!!.optString("txId"))
        assertNull(extractLastJsonObject("plain stderr without json"))
    }

    @Test
    fun parseSelfBuildHostStatusExtractsEnrichedDiagnostics() {
        val raw = """
            [notice] diagnostic banner
            {"status":{"txId":"tx-1","phase":"healthy","ok":true,"rolledBack":false,"dmSubmitted":true,"detail":"ok","ts":1700000000000},"heartbeat":{"versionName":"1.0.4","versionCode":14,"pid":4242},"hasBackup":true,"backupApk":"/data/adb/galiais-self-update/backup-old/base.apk","backupGeneration":"backup-old","backupVersionCode":13,"backupSizeBytes":600000000,"backupCreatedTs":1699999000000,"active":true,"activePid":9001,"activeTxId":"tx-1","diskFreeMb":24576,"logFile":"/data/adb/galiais-self-update/watchdog.log","logTail":"[1] ok\n[2] done"}
        """.trimIndent()
        val parsed = parseSelfBuildHostStatus(raw)
        assertTrue(parsed.optBoolean("hasBackup"))
        assertEquals(13L, parsed.optLong("backupVersionCode"))
        assertEquals(600000000L, parsed.optLong("backupSizeBytes"))
        assertTrue(parsed.optBoolean("watchdogActive"))
        assertEquals(9001, parsed.optInt("watchdogActivePid"))
        assertEquals("tx-1", parsed.optString("watchdogActiveTxId"))
        assertEquals(24576L, parsed.optLong("diskFreeMb"))
        assertEquals("[1] ok\n[2] done", parsed.optString("watchdogLogTail"))
        assertEquals("healthy", parsed.optJSONObject("watchdogStatus")?.optString("phase"))
        assertEquals(14L, parsed.optJSONObject("heartbeat")?.optLong("versionCode"))
    }

    @Test
    fun formatWatchdogOutcomeNoticeHandlesPostHandoffAndStartupRollback() {
        val now = 1_700_000_100_000L
        val failed = JSONObject()
            .put("txId", "tx-a")
            .put("phase", "backup_failed")
            .put("ok", false)
            .put("rolledBack", false)
            .put("detail", "pm path 失败")
            .put("ts", now - 5_000L)

        // Matching txId notifies user immediately
        val postNotice = formatWatchdogOutcomeNotice(failed, expectedTxId = "tx-a", nowMs = now)
        assertNotNull(postNotice)
        assertTrue(postNotice!!.contains("旧版备份失败"))
        assertTrue(postNotice.contains("pm path 失败"))
        // Non-matching txId is ignored
        assertNull(formatWatchdogOutcomeNotice(failed, expectedTxId = "tx-other", nowMs = now))

        // Startup notice triggers on recent automatic rollback, ignores stale or healthy
        val autoRollback = JSONObject()
            .put("txId", "tx-b")
            .put("phase", "rolled_back")
            .put("ok", false)
            .put("rolledBack", true)
            .put("detail", "新版本启动异常，已自动回滚")
            .put("ts", now - 30_000L)
        assertEquals(
            "新版本启动异常，已自动回滚",
            formatWatchdogOutcomeNotice(autoRollback, expectedTxId = null, nowMs = now),
        )
        assertNull(
            formatWatchdogOutcomeNotice(
                autoRollback.put("ts", now - 10 * 60_000L),
                expectedTxId = null,
                nowMs = now,
            ),
        )
        val healthy = JSONObject()
            .put("txId", "tx-c")
            .put("phase", "healthy")
            .put("ok", true)
            .put("rolledBack", false)
            .put("ts", now - 1_000L)
        assertNull(formatWatchdogOutcomeNotice(healthy, expectedTxId = null, nowMs = now))
        assertNull(formatWatchdogOutcomeNotice(healthy, expectedTxId = "tx-c", nowMs = now))
    }

    @Test
    fun streamingSha256AndFrameWaitAndPhaseLabelsMatchSpec() {
        val f = File(temp.root, "sample.bin").apply { writeText("galiais-watchdog") }
        assertEquals(
            "dca4233bc674749ce01ed50967e17564116791e002c69fca67f36fd18e4336bd",
            computeFileSha256Hex(f),
        )
        assertEquals(6_000L, resolveHeartbeatFrameWaitMs(isInteractive = true))
        assertEquals(1_200L, resolveHeartbeatFrameWaitMs(isInteractive = false))
        assertEquals("空间不足", watchdogPhaseLabel("insufficient_space"))
        assertEquals("候选包校验失败", watchdogPhaseLabel("stage_failed"))
        assertEquals("正在验证运行环境", watchdogPhaseLabel("verifying_runtime"))
        assertTrue(isWatchdogTerminalPhase("backup_failed"))
        assertTrue(isWatchdogTerminalPhase("healthy"))
        assertFalse(isWatchdogTerminalPhase("verifying"))
        assertFalse(isWatchdogTerminalPhase("verifying_runtime"))
    }

    @Test
    fun runtimeHealthClassificationCoversReadyErrorDegradedAndSkipped() {
        val ready = RuntimeSnapshot(state = "ready", message = "Root 环境已就绪", bound = true)
        assertEquals("ready", classifySelfBuildRuntimeHealth(ready, hubAvailable = true, requireRuntime = true, runtimeInstalled = true).state)
        assertEquals("starting", classifySelfBuildRuntimeHealth(ready, hubAvailable = false, requireRuntime = true, runtimeInstalled = true).state)

        val safeMode = RuntimeSnapshot(state = "ready", message = "Root 安全模式已就绪", bound = true)
        val degraded = classifySelfBuildRuntimeHealth(safeMode, hubAvailable = true, requireRuntime = true, runtimeInstalled = true)
        assertEquals("degraded", degraded.state)
        assertTrue(degraded.error.contains("安全模式"))

        val err = RuntimeSnapshot(state = "error", message = "启动 \"agent-hub\" 失败\nline2", bound = true)
        val errHealth = classifySelfBuildRuntimeHealth(err, hubAvailable = false, requireRuntime = true, runtimeInstalled = true)
        assertEquals("error", errHealth.state)
        assertFalse(errHealth.error.contains('"'))
        assertFalse(errHealth.error.contains('\n'))

        val idleUninstalled = RuntimeSnapshot(state = "stopped", message = "未启动", bound = true)
        assertEquals("skipped", classifySelfBuildRuntimeHealth(idleUninstalled, hubAvailable = false, requireRuntime = true, runtimeInstalled = false).state)
        assertEquals("starting", classifySelfBuildRuntimeHealth(idleUninstalled, hubAvailable = false, requireRuntime = true, runtimeInstalled = true).state)
        assertEquals("skipped", classifySelfBuildRuntimeHealth(err, hubAvailable = false, requireRuntime = false, runtimeInstalled = true).state)
        assertEquals("a b c", sanitizeHeartbeatField("a\n\"b\"\\c"))

        val blockedErr = RuntimeSnapshot(
            state = "error",
            message = "旧版引擎（Agent 服务）仍有未结束任务，可等待完成后重试，或点击「强制重启」立即升级",
            bound = true,
        )
        assertTrue(shouldAutoRestartBlockedUpgradeDaemon(blockedErr, requireRuntime = true, runtimeInstalled = true, alreadyRetried = false))
        assertFalse(shouldAutoRestartBlockedUpgradeDaemon(blockedErr, requireRuntime = true, runtimeInstalled = true, alreadyRetried = true))
        assertFalse(shouldAutoRestartBlockedUpgradeDaemon(blockedErr, requireRuntime = false, runtimeInstalled = true, alreadyRetried = false))
        assertFalse(shouldAutoRestartBlockedUpgradeDaemon(blockedErr, requireRuntime = true, runtimeInstalled = false, alreadyRetried = false))
        assertFalse(shouldAutoRestartBlockedUpgradeDaemon(err, requireRuntime = true, runtimeInstalled = true, alreadyRetried = false))
        assertFalse(shouldAutoRestartBlockedUpgradeDaemon(ready, requireRuntime = true, runtimeInstalled = true, alreadyRetried = false))
    }

    @Test
    fun buildWatchdogApplyEnvAndConfigVerifyRuntimeRoundTrip() {
        val defaultCfg = SelfBuildConfig()
        assertTrue(defaultCfg.watchdogVerifyRuntime)
        val disabledVerify = SelfBuildConfig(enabled = true, watchdogEnabled = true, watchdogVerifyRuntime = false, watchdogTimeoutSec = 30).validated()
        assertFalse(SelfBuildConfig.fromJson(disabledVerify.toJson().toString()).watchdogVerifyRuntime)

        val envHealthy = buildWatchdogApplyEnv(
            candidateVersionCode = 20L,
            installedVersionCode = 19L,
            candidateSha256 = "aa".repeat(32),
            cfg = SelfBuildConfig(enabled = true, watchdogEnabled = true, watchdogVerifyRuntime = true, watchdogTimeoutSec = 30),
            sourceDir = "/data/app/base.apk",
            splitSourceDirs = null,
            runtimeInstalled = true,
            currentRuntimeHealthy = true,
        )
        assertEquals("true", envHealthy["GALIAIS_REQUIRE_RUNTIME_HEALTH"])
        assertEquals("90", envHealthy["GALIAIS_RUNTIME_TIMEOUT"])
        assertEquals("true", envHealthy["GALIAIS_CURRENT_HEALTHY"])

        val envBrokenCurrent = buildWatchdogApplyEnv(
            candidateVersionCode = 21L,
            installedVersionCode = 20L,
            candidateSha256 = "bb".repeat(32),
            cfg = disabledVerify,
            sourceDir = "/data/app/base.apk",
            splitSourceDirs = null,
            runtimeInstalled = true,
            currentRuntimeHealthy = false,
        )
        assertEquals("false", envBrokenCurrent["GALIAIS_REQUIRE_RUNTIME_HEALTH"])
        assertEquals("false", envBrokenCurrent["GALIAIS_CURRENT_HEALTHY"])
    }

    @Test
    fun hostDirectRollbackDecouplesFromRuntimeAndAgentHub() {
        var root = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(root, "app/src/main/java").isDirectory) return@repeat
            root = root.parentFile ?: return@repeat
        }
        val selfBuildUi = File(root, "app/src/main/java/com/galiais/agent/ui/SettingsSelfBuildScreen.kt").readText(Charsets.UTF_8)
        assertFalse("UI rollback must not depend on Node Agent Hub", selfBuildUi.contains("\"selfBuild/rollback\""))
        assertFalse("UI cache cleanup must not depend on Node Agent Hub", selfBuildUi.contains("\"selfBuild/cleanup\""))
        assertTrue("UI rollback must invoke Android host MobileUseEngine directly", selfBuildUi.contains("rollbackSelfBuildApk("))
        assertTrue("UI cleanup must invoke Android host MobileUseEngine directly", selfBuildUi.contains("cleanupSelfBuildWatchdog("))

        val keepAlive = File(root, "app/src/main/java/com/galiais/agent/RuntimeKeepAliveManager.kt").readText(Charsets.UTF_8)
        assertTrue("Must provide root recovery fallback script command", keepAlive.contains("fun emergencyWatchdogCommand("))
    }
}
