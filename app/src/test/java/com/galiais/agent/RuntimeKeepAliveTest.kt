package com.galiais.agent

import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.mobile.parseShizukuSentinelExitCode
import com.galiais.agent.ui.AmbientAnimationClock
import com.galiais.agent.ui.RefreshTier
import com.galiais.agent.ui.SharedWallSecondClock
import com.galiais.agent.ui.SmartRefreshRateController
import com.galiais.agent.ui.computeAnalyticalShadowGeometry
import com.galiais.agent.ui.resolveAmbientBurstActive
import com.galiais.agent.ui.resolveRefreshTier
import com.galiais.agent.ui.searchSettingsDestinations
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeKeepAliveTest {

    @Test
    fun parseChrootKeepAliveStatusParsesChannelsAndFlags() {
        val raw = """
            [debug] probing cgroup
            {"systemHardeningEnabled":true,"appProcessHardened":true,"appPid":1288,"appOomScoreAdj":-700,"sysWhitelisted":true,"zeroBrickSafe":true,"bootCircuitTripped":false,"guardRunning":true,"guardPid":4321,"kernelWakelockHeld":false,"activeTurnChannels":"","kernelWakelockSupported":true,"dozeWhitelisted":true,"phantomKillerExempt":true,"bootDirAvailable":true,"bootScriptInstalled":false,"liveCount":2,"cgroupEscaped":true,"sampleCgroup":"0::/","oomProtected":true,"channels":[{"name":"codex","pid":1001,"oomScoreAdj":-500,"cgroup":"0::/","escaped":true,"rssKb":51200},{"name":"agent-hub","pid":1002,"oomScoreAdj":-500,"cgroup":"0::/","escaped":true,"rssKb":30720}]}
        """.trimIndent()
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            ignoringBatteryOptimizations = false,
            rootAvailable = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertTrue(parsed.systemHardeningEnabled)
        assertTrue(parsed.appProcessHardened)
        assertEquals(1288, parsed.appPid)
        assertEquals(-700, parsed.appOomScoreAdj)
        assertTrue(parsed.sysWhitelisted)
        assertTrue(parsed.zeroBrickSafe)
        assertFalse(parsed.bootCircuitTripped)
        assertTrue(parsed.guardRunning)
        assertEquals(4321, parsed.guardPid)
        assertFalse(parsed.kernelWakelockHeld)
        assertTrue(parsed.kernelWakelockSupported)
        assertTrue(parsed.dozeWhitelisted)
        assertEquals(true, parsed.phantomKillerExempt)
        assertTrue(parsed.bootDirAvailable)
        assertFalse(parsed.bootScriptInstalled)
        assertEquals(2, parsed.liveCount)
        assertTrue(parsed.cgroupEscaped)
        assertTrue(parsed.oomProtected)
        assertEquals(2, parsed.channels.size)
        assertEquals("codex", parsed.channels[0].name)
        assertEquals(-500, parsed.channels[0].oomScoreAdj)
        assertEquals(80.0, parsed.totalRssMb, 0.01)
        assertTrue(parsed.chrootFullyHardened)
    }

    @Test
    fun parseChrootKeepAliveStatusHandlesNullPhantomAndMergesBatteryFlag() {
        val raw = """{"guardRunning":true,"guardPid":99,"kernelWakelockHeld":true,"activeTurnChannels":"claude","kernelWakelockSupported":true,"dozeWhitelisted":false,"phantomKillerExempt":null,"bootDirAvailable":false,"bootScriptInstalled":false,"liveCount":0,"cgroupEscaped":false,"sampleCgroup":"","oomProtected":false,"channels":[]}"""
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            ignoringBatteryOptimizations = true,
            rootAvailable = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertNull(parsed.phantomKillerExempt)
        assertTrue(parsed.kernelWakelockHeld)
        assertEquals("claude", parsed.activeTurnChannels)
        // Base ignoringBatteryOptimizations = true merges into dozeWhitelisted
        assertTrue(parsed.dozeWhitelisted)
        // With liveCount == 0, guardRunning + dozeWhitelisted counts as fully hardened
        assertTrue(parsed.chrootFullyHardened)
    }

    @Test
    fun parseChrootKeepAliveStatusReportsInvalidOutputGracefully() {
        val base = KeepAliveDiagnostics(mode = RUNTIME_MODE_ROOT)
        val noJson = parseChrootKeepAliveStatus("su: permission denied", base)
        assertEquals("保活状态输出无效", noJson.error)
        assertFalse(noJson.chrootFullyHardened)

        val brokenJson = parseChrootKeepAliveStatus("{not valid json}", base)
        assertEquals("保活状态 JSON 解析失败", brokenJson.error)
    }

    @Test
    fun chrootAndProotHardenedFlagsReflectActualReadiness() {
        val unescapedChroot = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            guardRunning = true,
            dozeWhitelisted = true,
            liveCount = 1,
            cgroupEscaped = false,
            oomProtected = true,
        )
        assertFalse(unescapedChroot.chrootFullyHardened)

        val noGuardChroot = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            guardRunning = false,
            dozeWhitelisted = true,
            liveCount = 1,
            cgroupEscaped = true,
            oomProtected = true,
        )
        assertFalse(noGuardChroot.chrootFullyHardened)

        val prootReady = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_PROOT,
            ignoringBatteryOptimizations = true,
            backgroundRestricted = false,
        )
        assertTrue(prootReady.prootHardened)

        val prootRestricted = prootReady.copy(backgroundRestricted = true)
        assertFalse(prootRestricted.prootHardened)
    }

    @Test
    fun adbShellBoostCommandContainsAppScopedDozeAndAppOpsWithoutGlobalDeviceConfig() {
        val cmd = RuntimeKeepAliveManager.adbShellBoostCommand("com.galiais.agent")
        assertTrue(cmd.contains("dumpsys deviceidle whitelist +com.galiais.agent"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent RUN_IN_BACKGROUND allow"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent WAKE_LOCK allow"))
        assertFalse(cmd.contains("max_phantom_processes"))
        assertFalse(cmd.contains("settings_enable_monitor_phantom_procs"))
    }

    @Test
    fun settingsSearchFindsRuntimeKeepAliveKeywords() {
        for (keyword in listOf("保活", "低耗能", "熄屏", "幻影进程", "cgroup", "Doze")) {
            val hits = searchSettingsDestinations(keyword)
            assertTrue("Expected settings/runtime for keyword=$keyword", hits.any { it.route == "settings/runtime" })
        }
    }

    @Test
    fun parseShizukuSentinelExitCodeHandlesValidAndNoiseLines() {
        val marker = "__GALIAIS_SHIZUKU_END_abc123__"
        assertEquals(0, parseShizukuSentinelExitCode("$marker:0", marker))
        assertEquals(127, parseShizukuSentinelExitCode("$marker:127  ", marker))
        assertEquals(1, parseShizukuSentinelExitCode("$marker:bad", marker))
        assertNull(parseShizukuSentinelExitCode("normal stdout line", marker))
        assertNull(parseShizukuSentinelExitCode("prefix $marker:0", marker))
    }

    @Test
    fun runtimeServiceStopIfRunningAndRpcTimeoutContractsAreSafe() {
        // When no VmRuntimeService instance is running, requestStopIfRunning must safely return false without crashing
        assertFalse(VmRuntimeService.requestStopIfRunning())
        assertFalse(VmRuntimeService.requestStartIfRunning())
        assertFalse(VmRuntimeService.requestExitStandbyIfRunning())
        // CliRpcConnection.NO_TIMEOUT_MS must be 0L so long-running toolchain installs never violate MAX_TIMEOUT_MS
        assertEquals(0L, CliRpcConnection.NO_TIMEOUT_MS)
    }

    @Test
    fun parseChrootKeepAliveStatusParsesSystemModuleTelemetryAndStandbySnapshot() {
        val raw = """{"guardRunning":false,"modulesDirAvailable":true,"systemModuleInstalled":true,"systemModulePendingRemove":false,"systemModuleMode":"privapp","systemWhitelistMounted":true,"liveCount":0,"channels":[]}"""
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            rootAvailable = true,
            isSystemApp = true,
            isPersistentApp = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertTrue(parsed.modulesDirAvailable)
        assertTrue(parsed.systemModuleInstalled)
        assertFalse(parsed.systemModulePendingRemove)
        assertEquals("privapp", parsed.systemModuleMode)
        assertTrue(parsed.systemWhitelistMounted)
        assertTrue(parsed.isSystemApp)
        assertTrue(parsed.isPersistentApp)

        val standby = RuntimeSnapshot(state = "standby", message = "Agent 与耗电模块已停止，随时可启动", bound = true)
        assertTrue(standby.standby)
        assertTrue(standby.idle)
        assertFalse(standby.ready)
        assertFalse(standby.busy)
    }

    @Test
    fun buildRootVerifyAndKillCommandAvoidsDirectProcTrRedirectAndBoundsRead() {
        val cmdPgrp = buildRootVerifyAndKillCommand(group = 4242L, launchKey = "test-key-123", usePgrp = true)
        assertFalse(
            "Must never feed /proc/*/environ directly into Toybox tr (can spin 100% CPU on exiting PIDs)",
            cmdPgrp.contains("tr '\\000' '\\n' < /proc/"),
        )
        assertTrue(cmdPgrp.contains("/system/bin/timeout -k 1 2 /system/bin/dd if=\"/proc/\$_mp/environ\" bs=65536 count=1"))
        assertTrue(cmdPgrp.contains("| /system/bin/tr '\\000' '\\n' | /system/bin/grep -qFx 'GALIAIS_LAUNCH_ID=test-key-123'"))
        assertTrue(cmdPgrp.contains("/system/bin/timeout -k 1 2 /system/bin/grep -a -qF 'GALIAIS_LAUNCH_ID=test-key-123' \"/proc/\$_mp/environ\""))
        assertTrue(cmdPgrp.contains("kill -TERM -- -4242"))
        assertTrue("Must check whole process group rather than only /proc/4242 before SIGKILL", cmdPgrp.contains("if kill -0 -- -4242 2>/dev/null; then kill -KILL -- -4242"))

        val cmdLegacy = buildRootVerifyAndKillCommand(group = 4242L, launchKey = "test-key-123", usePgrp = false)
        assertFalse(cmdLegacy.contains("tr '\\000' '\\n' < /proc/"))
        assertTrue("Legacy API 28-29 cleanup must snapshot pid:starttime before TERM", cmdLegacy.contains("_entries=\"\$_entries \$_tp:\$_ts\""))
        assertTrue(cmdLegacy.contains("kill -TERM \"\${_e%%:*}\""))
        assertTrue(cmdLegacy.contains("kill -KILL \"\${_e%%:*}\""))
    }

    @Test
    fun ambientAnimationClockPacesVsyncCleanlyAndComputesPeriodicPhaseAndBreath() {
        assertEquals(33L, AmbientAnimationClock.STEP_MS)
        assertEquals(16L, AmbientAnimationClock.SMOOTH_STEP_MS)
        assertEquals(1000L, AmbientAnimationClock.liveTimerIntervalMs(windowFocused = true))
        assertEquals(5000L, AmbientAnimationClock.liveTimerIntervalMs(windowFocused = false))
        // 共享整秒时钟严格对齐整秒/5秒边界，防止多秒表错峰触发 3~5 FPS
        assertEquals(700L, SharedWallSecondClock.computeNextAlignedSecondDelayMs(nowMs = 1_300L, intervalMs = 1_000L))
        assertEquals(1_020L, SharedWallSecondClock.computeNextAlignedSecondDelayMs(nowMs = 1_980L, intervalMs = 1_000L))
        assertEquals(3_500L, SharedWallSecondClock.computeNextAlignedSecondDelayMs(nowMs = 6_500L, intervalMs = 5_000L))
        // VSync 提前唤醒延迟：60 FPS 居中于 120Hz VSync#1(8.33ms) 与 VSync#2(16.67ms) 之间，30 FPS 居中于 25ms 与 33.33ms 之间
        assertEquals(11L, AmbientAnimationClock.computeVsyncPreWakeDelayMs(16L, lastFrameNs = 100_000_000L, nowNs = 100_500_000L))
        assertEquals(27L, AmbientAnimationClock.computeVsyncPreWakeDelayMs(33L, lastFrameNs = 100_000_000L, nowNs = 100_500_000L))
        assertEquals(0L, AmbientAnimationClock.computeVsyncPreWakeDelayMs(16L, lastFrameNs = 100_000_000L, nowNs = 130_000_000L))
        // 绝对截止时间门控：90/120Hz 提前唤醒不得突破频道限频，允许 2ms 抖动容差
        assertFalse(AmbientAnimationClock.shouldPublishClockFrame(frameTimeNanos = 125_000_000L, nextDeadlineNanos = 133_333_333L))
        assertTrue(AmbientAnimationClock.shouldPublishClockFrame(frameTimeNanos = 131_500_000L, nextDeadlineNanos = 133_333_333L))
        assertTrue(AmbientAnimationClock.shouldPublishClockFrame(frameTimeNanos = 134_000_000L, nextDeadlineNanos = 133_333_333L))
        assertTrue("smoothState and slowState must be separate State channels", AmbientAnimationClock.smoothState !== AmbientAnimationClock.slowState)
        assertEquals(0f, AmbientAnimationClock.phaseOf(0L, 1000), 1e-5f)
        assertEquals(0.25f, AmbientAnimationClock.phaseOf(250L, 1000), 1e-5f)
        assertEquals(0.25f, AmbientAnimationClock.phaseOf(1250L, 1000), 1e-5f)
        assertEquals(0.86f, AmbientAnimationClock.phaseOf(-140L, 1000), 1e-5f)
        assertEquals(0f, AmbientAnimationClock.phaseOf(500L, 0), 1e-5f)

        assertEquals(0f, AmbientAnimationClock.breathOf(0L, 1600), 1e-4f)
        assertEquals(1f, AmbientAnimationClock.breathOf(800L, 1600), 1e-4f)
        assertEquals(0f, AmbientAnimationClock.breathOf(1600L, 1600), 1e-4f)
        for (ms in 0L..3200L step 33L) {
            val b = AmbientAnimationClock.breathOf(ms, 1600)
            assertTrue("breath must remain within [0, 1], got $b at $ms", b in -1e-5f..1.00001f)
        }
    }

    @Test
    fun analyticalShadowGeometryPreservesComponentBoundsInsideOffscreenLayer() {
        // 40dp 圆形 FAB @3x = 120x120px, blur=36px, offsetY=9px
        val geom = computeAnalyticalShadowGeometry(
            boxWidthPx = 120f,
            boxHeightPx = 120f,
            blurPx = 36f,
            offsetYPx = 9f,
        )
        // 遮罩与阴影尺寸必须严格等于宿主组件尺寸 120x120，绝不能被离屏 layer 尺寸(280x289)撑大
        assertEquals(120f, geom.maskRight - geom.maskLeft, 1e-3f)
        assertEquals(120f, geom.maskBottom - geom.maskTop, 1e-3f)
        assertEquals(120f, geom.shadowRight - geom.shadowLeft, 1e-3f)
        assertEquals(120f, geom.shadowBottom - geom.shadowTop, 1e-3f)
        // 阴影框相对遮罩框精确向下偏移 offsetY，且四边均留足 >= spreadPx 的高斯扩散余量
        assertEquals(9f, geom.shadowTop - geom.maskTop, 1e-3f)
        assertEquals(9f, geom.shadowBottom - geom.maskBottom, 1e-3f)
        val spreadPx = kotlin.math.ceil(36f * 2.2f)
        assertTrue(geom.shadowLeft >= spreadPx)
        assertTrue(geom.layerWidth - geom.shadowRight >= spreadPx)
        assertTrue(geom.shadowTop >= spreadPx)
        assertTrue(geom.layerHeight - geom.shadowBottom >= spreadPx)
    }

    private fun chatScreenSource(): String {
        val root = listOf(File("."), File("..")).first { File(it, "app/src/main/java").isDirectory }
        return File(root, "app/src/main/java/com/galiais/agent/ui/ChatScreen.kt").readText()
    }

    @Test
    fun scrollingChatNeverRecordsOrOverlaysTheTimelineForComposerEffects() {
        val screen = chatScreenSource()
        assertFalse(screen.contains("ChatComposerGlassOverlay("))
        assertFalse(screen.contains("timelineCaptureLayer"))
        assertFalse(screen.contains("rememberGraphicsLayer()"))
        val viewport = screen.substringBefore("ChatTimelineViewport(").substringAfterLast(".padding(bottom = composerBottomPadDp)")
        assertTrue(viewport.contains(".clipToBounds()"))
        assertFalse(viewport.contains(".drawWithContent"))
    }

    @Test
    fun scrollControlIsCenteredAboveTheMeasuredComposer() {
        val placement = chatScreenSource().substringBefore("ScrollToBottomFab(").substringAfterLast("modifier = Modifier.align(")
        assertTrue(placement.startsWith("Alignment.BottomCenter)"))
        assertTrue(placement.contains(".padding(bottom = composerBottomPadDp"))
        assertFalse(placement.contains("end ="))
    }

    @Test
    fun uiPowerGuardsEliminate120FpsInfiniteLoopsOffscreenShimmerAndUncachedShadows() {
        val repoRoot = listOf(File("."), File("..")).first { File(it, "app/src/main/java").isDirectory }
        fun readSrc(rel: String): String = File(repoRoot, rel).readText()
        fun readCode(rel: String): String = readSrc(rel)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")

        val motion = readCode("app/src/main/java/com/galiais/agent/ui/Motion.kt")
        val components = readCode("app/src/main/java/com/galiais/agent/ui/Components.kt")
        val streaming = readCode("app/src/main/java/com/galiais/agent/ui/StreamingOutput.kt")
        val glass = readCode("app/src/main/java/com/galiais/agent/ui/ProgressiveGlassChrome.kt")
        val codexTimeline = readCode("app/src/main/java/com/galiais/agent/ui/CodexTurnTimeline.kt")
        val timelineItems = readCode("app/src/main/java/com/galiais/agent/ui/TimelineItems.kt")
        val islandDesign = readCode("app/src/main/java/com/galiais/agent/island/DynamicIslandDesign.kt")
        val islandNotif = readCode("app/src/main/java/com/galiais/agent/island/DynamicIslandNotificationAdapter.kt")
        val selfBuild = readSrc("runtime/self-build-apk.sh")

        assertFalse("Motion.kt must not use 120Hz rememberInfiniteTransition", motion.contains("rememberInfiniteTransition"))
        assertFalse("ActivityStatusText must not allocate per-frame CompositingStrategy.Offscreen", motion.contains("CompositingStrategy.Offscreen"))
        assertTrue("ElapsedTimerText must gate updates on Lifecycle.State.RESUMED", motion.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue("AmbientAnimationClock must pause when multi-resume floating window loses focus", motion.contains("LocalWindowInfo.current.isWindowFocused"))

        assertFalse("Components.kt must not use 120Hz rememberInfiniteTransition", components.contains("rememberInfiniteTransition"))
        assertFalse("StreamingOutput.kt must not use 120Hz rememberInfiniteTransition", streaming.contains("rememberInfiniteTransition"))
        assertFalse("StreamingOutput.kt must not spin 120Hz withFrameNanos", streaming.contains("withFrameNanos"))

        assertTrue("analyticalGlassShadow must cache AGSL output via rememberGraphicsLayer", glass.contains("rememberGraphicsLayer()"))
        assertTrue("analyticalGlassShadow cache layer must rasterize Offscreen once", glass.contains("LayerCompositingStrategy.Offscreen"))
        assertTrue("analyticalGlassShadow must compute bounds outside shadowLayer.record to avoid DrawScope.size shadowing", glass.contains("computeAnalyticalShadowGeometry("))
        assertFalse("shadowLayer.record must never read shadowed DrawScope size.width", glass.contains("spreadPx + size.width"))
        assertTrue("AmbientAnimationClock must lock to Choreographer VSync", motion.contains("Choreographer.getInstance()"))
        assertTrue("AmbientAnimationClock must isolate left-page consumers via frozenSnapshot", motion.contains("frozenSnapshot"))
        assertTrue("AmbientAnimationClock must stop only on leaving page (LocalPageAnimationsActive + RESUMED)", motion.contains("LocalPageAnimationsActive.current"))
        val layers = readCode("app/src/main/java/com/galiais/agent/ui/NavigationMotion.kt")
        assertTrue("Pause hidden tabs and preview content", layers.contains("LocalPageAnimationsActive provides (parentActive && current)"))
        assertTrue(components.contains("SolProgressArc(color, size, progress, strokeWidth, modifier)"))
        val arc = readCode("app/src/main/java/com/galiais/agent/ui/ds/SolTextAndProgress.kt")
        assertTrue("StatusProgressArc must request smoothMotion for judder-free spinning", arc.contains("rememberAmbientElapsedMsState(smoothMotion = true"))
        assertTrue("StatusProgressArc must respect page visibility via rememberAmbientAnimationActive", arc.contains("rememberAmbientAnimationActive("))
        assertFalse("StreamingOutput pacing loops must gate on RESUMED instead of STARTED", streaming.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertFalse("DynamicIslandDesign must not animate APPROVAL phase indefinitely", islandDesign.contains("nextPhase == IslandPhase.APPROVAL"))
        assertTrue("DynamicIslandDesign must enforce strict frame pacing deadline", islandDesign.contains("nextFrameDeadlineMs"))
        val vmService = readCode("app/src/main/java/com/galiais/agent/VmRuntimeService.kt")
        val convRepo = readCode("app/src/main/java/com/galiais/agent/engine/ConversationRepository.kt")
        assertTrue("VmRuntimeService must bound continuous WakeLock renewal", vmService.contains("MAX_ACTIVE_TURN_WAKELOCK_MS"))
        assertTrue("ConversationRepository must not hold WakeLock while all running turns await user approval", convRepo.contains("state.summary.key !in awaitingKeys"))
        val scrollFabStart = components.indexOf("fun ScrollToBottomFab(")
        val scrollFabEnd = components.indexOf("fun GaliaisDropdownMenu(", startIndex = scrollFabStart.coerceAtLeast(0))
        assertTrue("ScrollToBottomFab must be present in Components.kt", scrollFabStart >= 0 && scrollFabEnd > scrollFabStart)
        val scrollFabBody = components.substring(scrollFabStart, scrollFabEnd)
        assertFalse(
            "ScrollToBottomFab must not attach analyticalGlassShadow on clickable 40dp Surface (avoids 48dp minimumInteractiveComponentSize outer halo ring)",
            scrollFabBody.contains("analyticalGlassShadow"),
        )
        assertTrue("ScrollToBottomFab must keep shadowElevation = 0.dp to avoid extra outer ring", scrollFabBody.contains("shadowElevation = 0.dp"))

        assertTrue("LiveTraceHeaderText must share wall-second clock to coalesce frames to <=1 FPS", codexTimeline.contains("rememberSharedSecondClockMs("))
        assertTrue("ThinkingHeaderText & DelegationCard must share wall-second clock to coalesce frames to <=1 FPS", timelineItems.contains("rememberSharedSecondClockMs("))
        val delegationSheets = readCode("app/src/main/java/com/galiais/agent/ui/DelegationSheets.kt")
        val agentsDrawer = readCode("app/src/main/java/com/galiais/agent/ui/ChatAgentsDrawer.kt")
        assertTrue("DelegationSheets must share wall-second clock", delegationSheets.contains("rememberSharedSecondClockMs("))
        assertTrue("ChatAgentsDrawer must share wall-second clock", agentsDrawer.contains("rememberSharedSecondClockMs("))
        assertTrue("SharedWallSecondClock must gate on RESUMED", motion.contains("SharedWallSecondClock.acquire"))

        assertFalse("DynamicIslandDesign must not spin 120Hz ValueAnimator.INFINITE", islandDesign.contains("ValueAnimator.INFINITE"))
        assertTrue("DynamicIslandNotificationAdapter must cache agent brand icons", islandNotif.contains("brandIconCache"))
        assertTrue("Self-build must not spawn a separate Kotlin daemon", selfBuild.contains("-Pkotlin.compiler.execution.strategy=in-process"))
        assertTrue("An idle Gradle daemon must exit", selfBuild.contains("-Dorg.gradle.daemon.idletimeout=300000"))
        assertFalse("Self-build must not stop other projects' daemons", selfBuild.contains("gradlew --stop"))

        val mainActivity = readCode("app/src/main/java/com/galiais/agent/MainActivity.kt")
        val smartRefresh = readCode("app/src/main/java/com/galiais/agent/ui/SmartRefreshRate.kt")
        assertTrue("MainActivity must enable Android 15+ ARR window balance & touch boost", mainActivity.contains("configureAdaptiveRefreshRateWindow(window)"))
        assertTrue("MainActivity must apply root smartAdaptiveFrameRate modifier", mainActivity.contains("smartAdaptiveFrameRate()"))
        assertTrue("MainActivity must forward touch events to SmartRefreshRateController", mainActivity.contains("SmartRefreshRateController.onDispatchTouchEvent"))
        assertTrue("MainActivity must release refresh-rate leases in onPause", mainActivity.contains("SmartRefreshRateController.onActivityPaused()"))
        assertTrue("SmartRefreshRate must enable platform ARR power-savings balance", smartRefresh.contains("isFrameRatePowerSavingsBalanced = true"))
        assertTrue("SmartRefreshRate must enable hardware touch frame-rate boost", smartRefresh.contains("frameRateBoostOnTouchEnabled = true"))
        assertFalse("SmartRefreshRate must never force preferredDisplayModeId switching (causes OLED flicker)", smartRefresh.contains("preferredDisplayModeId"))
    }

    @Test
    fun smartRefreshRatePolicyAdaptsSeamlesslyAcrossIdleAmbientStreamingAndInteractiveTiers() {
        // 1. 静止阅读无动画 -> IDLE（允许 LTPO 跌落 1~10Hz）
        assertEquals(
            RefreshTier.IDLE,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = false,
            ),
        )
        // 2. 前台聚焦仅有慢速呼吸文字（无旋转圆环/波浪三点） -> AMBIENT_LOW（30Hz + 30 FPS VSync 锁相）
        assertEquals(
            RefreshTier.AMBIENT_LOW,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = true,
                hasSmoothAmbientSubscribers = false,
            ),
        )
        // 2b. 前台停留本页静默等待（无近期触摸/流式突发，仍有圆环/三点） -> AMBIENT_LOW（30Hz + 30 FPS 省电续跑，绝不突兀停顿）
        assertEquals(
            RefreshTier.AMBIENT_LOW,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = true,
                hasSmoothAmbientSubscribers = true,
            ),
        )
        // 3. 浮窗/弹窗失焦但仍停留在此页（有活跃动画） -> 立即释放 High 票回落 AMBIENT_LOW（30 FPS 持续运行不停止）
        assertEquals(
            RefreshTier.AMBIENT_LOW,
            resolveRefreshTier(
                windowFocused = false,
                touchActive = true,
                interactiveHoldCount = 1,
                nowMs = 5_000L,
                interactiveUntilMs = 6_000L,
                smoothUntilMs = 5_500L,
                hasAmbientSubscribers = true,
                hasSmoothAmbientSubscribers = true,
            ),
        )
        // 3a. 离开此页/后台/静止阅读（所有动画已退订，即使失焦且原交互租约未清） -> 立即归落 IDLE（0 FPS）
        assertEquals(
            RefreshTier.IDLE,
            resolveRefreshTier(
                windowFocused = false,
                touchActive = true,
                interactiveHoldCount = 1,
                nowMs = 5_000L,
                interactiveUntilMs = 6_000L,
                smoothUntilMs = 5_500L,
                hasAmbientSubscribers = false,
                hasSmoothAmbientSubscribers = false,
            ),
        )
        // 3b. 活跃装饰动画租约：仅聚焦且存在交互/近期内容活动时为 true，静默超时或失焦立即归 false（0 FPS）
        assertTrue(
            resolveAmbientBurstActive(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 5_500L,
            ),
        )
        assertFalse(
            resolveAmbientBurstActive(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_600L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 5_500L,
            ),
        )
        assertFalse(
            resolveAmbientBurstActive(
                windowFocused = false,
                touchActive = true,
                interactiveHoldCount = 1,
                nowMs = 5_000L,
                interactiveUntilMs = 5_900L,
                smoothUntilMs = 5_900L,
            ),
        )
        // 4. 前台聚焦且流式吐字中 -> CONTENT_SMOOTH（60Hz + 60 FPS 旋转/光标 + 30 FPS 淡入）
        assertEquals(
            RefreshTier.CONTENT_SMOOTH,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 5_500L,
                hasAmbientSubscribers = true,
                hasSmoothAmbientSubscribers = false,
            ),
        )
        // 5. 任意触摸 / 滚动租约 / 抬手冷却窗口 -> INTERACTIVE_HIGH（满血 120Hz + 60 FPS VSync 锁相）
        assertEquals(
            RefreshTier.INTERACTIVE_HIGH,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = true,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = false,
            ),
        )
        assertEquals(
            RefreshTier.INTERACTIVE_HIGH,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 1,
                nowMs = 5_000L,
                interactiveUntilMs = 0L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = false,
            ),
        )
        assertEquals(
            RefreshTier.INTERACTIVE_HIGH,
            resolveRefreshTier(
                windowFocused = true,
                touchActive = false,
                interactiveHoldCount = 0,
                nowMs = 5_000L,
                interactiveUntilMs = 5_800L,
                smoothUntilMs = 0L,
                hasAmbientSubscribers = false,
            ),
        )
        // 档位帧步进与低动态硬件投票检查
        assertEquals(30f, SmartRefreshRateController.AMBIENT_HARDWARE_HZ, 0.001f)
        assertEquals(16L, RefreshTier.INTERACTIVE_HIGH.ambientStepMs)
        assertEquals(16L, RefreshTier.CONTENT_SMOOTH.ambientStepMs)
        assertEquals(33L, RefreshTier.AMBIENT_LOW.ambientStepMs)
    }

    @Test
    fun formatKeepAliveScriptFailureNeverEmitsBlankTrailingColonAndSourceGuardsHold() {
        assertEquals(
            "应用系统保活策略失败：exit 1",
            RuntimeKeepAliveManager.formatKeepAliveScriptFailure("应用系统保活策略失败", 1, "", "   "),
        )
        assertEquals(
            "应用系统保活策略失败：不可信的 /data/adb 目录",
            RuntimeKeepAliveManager.formatKeepAliveScriptFailure(
                "应用系统保活策略失败",
                1,
                "stdout fallback",
                "不可信的 /data/adb 目录\n",
            ),
        )
        assertEquals(
            "Root 状态读取失败：stdout detail",
            RuntimeKeepAliveManager.formatKeepAliveScriptFailure("Root 状态读取失败", 126, "stdout detail\n", ""),
        )

        val cwd = File(System.getProperty("user.dir") ?: ".")
        val repo = if (File(cwd, "runtime/chroot-keepalive.sh").isFile) cwd else cwd.parentFile ?: cwd
        val managerSrc = File(repo, "app/src/main/java/com/galiais/agent/RuntimeKeepAliveManager.kt").readText()
        assertTrue(managerSrc.contains("--migrate-boot-entries >/dev/null 2>&1 || true"))
        assertTrue(managerSrc.contains("export TMPDIR="))
        assertTrue(managerSrc.contains("宿主脚本校验失败"))
        assertTrue(managerSrc.contains("不可信的 /data/local 组权限"))

        val cardSrc = File(repo, "app/src/main/java/com/galiais/agent/ui/RuntimeKeepAliveCard.kt").readText()
        assertTrue(cardSrc.contains("Root 状态异常"))
        assertTrue(cardSrc.contains("diag.error.isNullOrBlank()"))
    }

    @Test
    fun muxReloadProbeHandlesLegacyTryAgainAndSeparatesReplayFromActiveWork() {
        // Android LocalSocket SO_RCVTIMEO against pre-reloadState guest-mux (v1.0.7) throws IOException("Try again").
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Try again")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Resource temporarily unavailable")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("EAGAIN")))
        assertTrue(isRecoverableMuxProbeIoError(java.net.SocketTimeoutException("Read timed out")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Connection refused")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Permission denied")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Broken pipe")))
        assertTrue(isRecoverableMuxProbeIoError(java.io.IOException("Connection reset by peer")))
        assertFalse(isRecoverableMuxProbeIoError(java.io.IOException("corrupt framing")))

        assertEquals(
            MuxReloadProbeStatus.IDLE,
            classifyMuxReloadReply(
                org.json.JSONObject("""{"pid":42,"channel":"agent-hub","busy":false,"activeWork":false,"hasReplay":false,"hasClient":false}"""),
                peerPid = 42,
                expectedChannel = "agent-hub",
            ),
        )
        assertEquals(
            MuxReloadProbeStatus.REPLAY_ONLY,
            classifyMuxReloadReply(
                org.json.JSONObject("""{"pid":42,"channel":"agent-hub","busy":true,"activeWork":false,"hasReplay":true,"hasClient":false}"""),
                peerPid = 42,
                expectedChannel = "agent-hub",
            ),
        )
        assertEquals(
            MuxReloadProbeStatus.CLIENT_ONLY,
            classifyMuxReloadReply(
                org.json.JSONObject("""{"pid":42,"channel":"codex:cx_1","busy":true,"activeWork":false,"hasReplay":false,"hasClient":true}"""),
                peerPid = 42,
                expectedChannel = "codex:cx_1",
            ),
        )
        assertEquals(
            MuxReloadProbeStatus.ACTIVE_WORK,
            classifyMuxReloadReply(
                org.json.JSONObject("""{"pid":42,"channel":"claude","busy":true,"activeWork":true,"hasReplay":true,"hasClient":false}"""),
                peerPid = 42,
                expectedChannel = "claude",
            ),
        )
        // Older bad75c4 daemon without activeWork stays conservative.
        assertEquals(
            MuxReloadProbeStatus.ACTIVE_WORK,
            classifyMuxReloadReply(
                org.json.JSONObject("""{"pid":42,"channel":"gateway","busy":true}"""),
                peerPid = 42,
                expectedChannel = "gateway",
            ),
        )
        assertTrue(
            runCatching {
                classifyMuxReloadReply(
                    org.json.JSONObject("""{"pid":99,"channel":"gateway","busy":false}"""),
                    peerPid = 42,
                    expectedChannel = "gateway",
                )
            }.exceptionOrNull()?.message?.contains("身份不匹配") == true,
        )

        for (error in listOf(java.net.SocketTimeoutException(), java.io.EOFException(),
            java.io.IOException("EAGAIN"), java.io.IOException("Permission denied"), java.io.IOException("Broken pipe"))) {
            val status = classifyMuxProbeFailure(error, connected = false)
            assertEquals(MuxReloadProbeStatus.UNKNOWN, status)
            assertTrue(isProtectedMuxStatus(status, upgrading = true))
            assertTrue(isProtectedMuxStatus(status, upgrading = false))
        }
        for (reason in listOf("ENOENT", "Connection refused")) {
            assertEquals(MuxReloadProbeStatus.UNAVAILABLE, classifyMuxProbeFailure(java.io.IOException(reason), false))
            assertEquals(MuxReloadProbeStatus.UNKNOWN, classifyMuxProbeFailure(java.io.IOException(reason), true))
        }

        assertFalse(isProtectedMuxStatus(MuxReloadProbeStatus.UNAVAILABLE, upgrading = false))
        assertFalse(isProtectedMuxStatus(MuxReloadProbeStatus.UNAVAILABLE, upgrading = true))
        assertFalse(isProtectedMuxStatus(MuxReloadProbeStatus.IDLE, upgrading = false))
        assertFalse(isProtectedMuxStatus(MuxReloadProbeStatus.IDLE, upgrading = true))
        // Same-version restart reattaches to drain replay; cross-version APK upgrade must not deadlock on stale replay.
        assertTrue(isProtectedMuxStatus(MuxReloadProbeStatus.REPLAY_ONLY, upgrading = false))
        assertFalse(isProtectedMuxStatus(MuxReloadProbeStatus.REPLAY_ONLY, upgrading = true))
        assertTrue(isProtectedMuxStatus(MuxReloadProbeStatus.CLIENT_ONLY, upgrading = false))
        assertTrue(isProtectedMuxStatus(MuxReloadProbeStatus.CLIENT_ONLY, upgrading = true))
        assertTrue(isProtectedMuxStatus(MuxReloadProbeStatus.ACTIVE_WORK, upgrading = false))
        assertTrue(isProtectedMuxStatus(MuxReloadProbeStatus.ACTIVE_WORK, upgrading = true))
    }

    @Test
    fun fastReattachDecisionAndGenerationValidationContracts() {
        assertTrue(
            shouldFastReattachRuntime(
                checkpointChanged = false,
                hasHealthyBaseline = true,
                recovered = false,
                linuxReady = true,
                vmProvisioned = true,
                daemonPresent = true,
                generationMatched = true,
                runtimeScriptPresent = true,
            ),
        )
        assertFalse(shouldFastReattachRuntime(true, true, false, true, true, true, true, true))
        assertFalse(shouldFastReattachRuntime(false, false, false, true, true, true, true, true))
        assertFalse(shouldFastReattachRuntime(false, true, true, true, true, true, true, true))
        assertFalse(shouldFastReattachRuntime(false, true, false, false, true, true, true, true))
        assertFalse(shouldFastReattachRuntime(false, true, false, true, false, true, true, true))
        assertFalse(shouldFastReattachRuntime(false, true, false, true, true, false, true, true))
        assertFalse(shouldFastReattachRuntime(false, true, false, true, true, true, false, true))
        assertFalse(shouldFastReattachRuntime(false, true, false, true, true, true, true, false))

        assertEquals(
            "0.42.0",
            resolveFastReattachCodexVersion(org.json.JSONObject("""{"userAgent":"codex_cli_rs/0.42.0 (Linux)"}"""), "fallback"),
        )
        assertEquals(
            "fallback",
            resolveFastReattachCodexVersion(org.json.JSONObject("""{"userAgent":"no-slash"}"""), "fallback"),
        )
        assertEquals("fallback", resolveFastReattachCodexVersion(null, "fallback"))

        val tmpDir = java.nio.file.Files.createTempDirectory("galiais-reattach-gen").toFile()
        try {
            val sock = File(tmpDir, "gateway.sock")
            val gen = File(tmpDir, "gateway.generation")
            gen.writeText("native-v1:abc", Charsets.UTF_8)
            assertTrue(isDirectMuxGenerationValid(sock, "native-v1:abc"))
            assertTrue(isDirectMuxGenerationValid(sock, null))
            assertTrue(isDirectMuxGenerationValid(sock, ""))
            assertFalse(isDirectMuxGenerationValid(sock, "native-v2:abc"))
            assertFalse(isDirectMuxGenerationValid(File(tmpDir, "missing.sock"), "native-v1:abc"))
            val symGen = File(tmpDir, "sym.generation")
            java.nio.file.Files.createSymbolicLink(symGen.toPath(), gen.toPath())
            assertFalse(isDirectMuxGenerationValid(File(tmpDir, "sym.sock"), "native-v1:abc"))
        } finally {
            tmpDir.deleteRecursively()
        }

        val bothRunning = java.util.concurrent.CountDownLatch(2)
        val optionalFailures = java.util.Collections.synchronizedList(mutableListOf<String>())
        val parallel = connectChannelsInParallel(
            startGateway = {
                bothRunning.countDown()
                assertTrue(bothRunning.await(3, java.util.concurrent.TimeUnit.SECONDS))
                org.json.JSONObject().put("ch", "gateway")
            },
            startHub = {
                bothRunning.countDown()
                assertTrue(bothRunning.await(3, java.util.concurrent.TimeUnit.SECONDS))
                org.json.JSONObject().put("ch", "agent-hub")
            },
            startCodex = { org.json.JSONObject().put("ch", "codex") },
            startClaude = { throw IllegalStateException("claude offline") },
            onOptionalFailure = { id, _ -> optionalFailures.add(id) },
        )
        assertEquals("gateway", parallel.gatewayInfo.getString("ch"))
        assertEquals("agent-hub", parallel.hubInfo.getString("ch"))
        assertEquals("codex", parallel.codexInfo?.getString("ch"))
        assertNull(parallel.claudeInfo)
        assertEquals(listOf("claude"), optionalFailures)

        val requiredFailure = runCatching {
            connectChannelsInParallel(
                startGateway = { org.json.JSONObject().put("ok", true) },
                startHub = { throw IllegalStateException("hub boom") },
                startCodex = null,
                startClaude = null,
                onOptionalFailure = { _, _ -> },
            )
        }.exceptionOrNull()
        assertTrue(requiredFailure?.message?.contains("Agent 服务：hub boom") == true)
    }

    @Test
    fun transientRuntimeCardDeferralSuppressesFastReconnectFlashWithoutHidingActionableStates() {
        assertTrue(shouldDeferTransientRuntimeCard("connecting", reattached = false, firstTimeSetup = false, installed = true))
        assertTrue(shouldDeferTransientRuntimeCard("connecting", reattached = false, firstTimeSetup = false, installed = false))
        assertTrue(shouldDeferTransientRuntimeCard("preparing", reattached = false, firstTimeSetup = false, installed = true))
        assertFalse(shouldDeferTransientRuntimeCard("preparing", reattached = false, firstTimeSetup = false, installed = false))
        assertTrue(shouldDeferTransientRuntimeCard("starting-engine", reattached = true, firstTimeSetup = false, installed = true))
        assertTrue(shouldDeferTransientRuntimeCard("starting-engine", reattached = false, firstTimeSetup = false, installed = true))
        assertFalse(shouldDeferTransientRuntimeCard("starting-engine", reattached = false, firstTimeSetup = false, installed = false))
        assertFalse(shouldDeferTransientRuntimeCard("connecting", reattached = true, firstTimeSetup = true, installed = true))
        assertFalse(shouldDeferTransientRuntimeCard("preparing", reattached = false, firstTimeSetup = true, installed = true))
        for (immediateState in listOf("stopped", "standby", "error", "maintenance", "stopping", "ready")) {
            assertFalse(
                "State $immediateState must never be deferred",
                shouldDeferTransientRuntimeCard(immediateState, reattached = true, firstTimeSetup = false, installed = true),
            )
        }
    }

    @Test
    fun upgradeDeadlockRecoveryContractsAndUiEscapeHatch() {
        val tmpDir = java.nio.file.Files.createTempDirectory("galiais-mux-pid-").toFile()
        try {
            val fakeProc = File(tmpDir, "proc").apply { mkdirs() }
            val liveDir = File(fakeProc, "12345").apply { mkdirs() }
            File(liveDir, "cmdline").writeBytes("/opt/node\u0000/opt/galiais-codex/android/guest-mux.mjs\u0000--daemon\u0000agent-hub\u0000".toByteArray())
            val profileDir = File(fakeProc, "23456").apply { mkdirs() }
            File(profileDir, "cmdline").writeBytes("/opt/node\u0000/opt/galiais-codex/android/guest-mux.mjs\u0000--daemon\u0000codex:cx_1\u0000".toByteArray())
            val reusedDir = File(fakeProc, "34567").apply { mkdirs() }
            File(reusedDir, "cmdline").writeBytes("/system/bin/sh\u0000-c\u0000sleep 99\u0000".toByteArray())

            val livePid = File(tmpDir, "agent-hub.pid").apply { writeText("12345\n") }
            val profilePid = File(tmpDir, "codex-cx_1.pid").apply { writeText("23456\n") }
            val reusedPid = File(tmpDir, "reused.pid").apply { writeText("34567\n") }
            val deadPid = File(tmpDir, "dead.pid").apply { writeText("99999\n") }
            val invalidPid = File(tmpDir, "invalid.pid").apply { writeText("1\n") }

            assertEquals(true, isMuxPidAlive(livePid, "agent-hub", fakeProc))
            assertEquals(false, isMuxPidAlive(livePid, "codex", fakeProc))
            assertEquals(true, isMuxPidAlive(profilePid, canonicalMuxChannelName("codex-cx_1"), fakeProc))
            assertEquals(false, isMuxPidAlive(reusedPid, "agent-hub", fakeProc))
            assertEquals(false, isMuxPidAlive(deadPid, "agent-hub", fakeProc))
            assertEquals(false, isMuxPidAlive(invalidPid, "agent-hub", fakeProc))
            assertNull(isMuxPidAlive(File(tmpDir, "missing.pid"), "agent-hub", fakeProc))
        } finally {
            tmpDir.deleteRecursively()
        }

        assertEquals(MuxReloadProbeStatus.UNAVAILABLE, parsePrivilegedMuxProbeStatus("""{"channel":"agent-hub","status":"unavailable"}""", "agent-hub"))
        assertEquals(MuxReloadProbeStatus.IDLE, parsePrivilegedMuxProbeStatus("noise\n{\"channel\":\"agent-hub\",\"status\":\"idle\"}\n", "agent-hub"))
        assertEquals(MuxReloadProbeStatus.REPLAY_ONLY, parsePrivilegedMuxProbeStatus("""{"channel":"codex","status":"replay_only"}""", "codex"))
        assertEquals(MuxReloadProbeStatus.CLIENT_ONLY, parsePrivilegedMuxProbeStatus("""{"channel":"codex","status":"client_only"}""", "codex"))
        assertEquals(MuxReloadProbeStatus.ACTIVE_WORK, parsePrivilegedMuxProbeStatus("""{"channel":"claude","status":"active_work"}""", "claude"))
        assertEquals(MuxReloadProbeStatus.UNKNOWN, parsePrivilegedMuxProbeStatus("""{"channel":"other","status":"idle"}""", "claude"))
        assertEquals(MuxReloadProbeStatus.UNKNOWN, parsePrivilegedMuxProbeStatus("not-json", "claude"))

        val activeMsg = ProtectedWorkReport(listOf(MuxChannelIssue("agent-hub", MuxReloadProbeStatus.ACTIVE_WORK))).formatUpgradeBlockedMessage()
        assertTrue(activeMsg.contains("Agent 服务") && activeMsg.contains("强制重启"))
        assertTrue(isUpgradeBlockedRuntimeError(activeMsg))

        val clientMsg = ProtectedWorkReport(listOf(MuxChannelIssue("codex", MuxReloadProbeStatus.CLIENT_ONLY))).formatUpgradeBlockedMessage()
        assertTrue(clientMsg.contains("Codex") && clientMsg.contains("连接未断开") && clientMsg.contains("强制重启"))
        assertTrue(isUpgradeBlockedRuntimeError(clientMsg))

        val unknownMsg = ProtectedWorkReport(listOf(MuxChannelIssue("gateway", MuxReloadProbeStatus.UNKNOWN))).formatUpgradeBlockedMessage()
        assertTrue(unknownMsg.contains("协议网关") && unknownMsg.contains("强制重启"))
        assertTrue(isUpgradeBlockedRuntimeError(unknownMsg))
        assertTrue(isUpgradeBlockedRuntimeError("旧版引擎仍有任务或状态未知，已保留运行环境，请稍后重连"))
        assertFalse(isUpgradeBlockedRuntimeError("系统当前限制在后台启动前台服务，请打开应用后重试"))

        // 强制重启必须无条件停止目标模式旧守护进程（即使 daemonPresent/hasArtifacts 漏检），但未安装环境跳过。
        assertTrue(shouldStopModeOnRestart(linuxReady = true, vmProvisioned = true, daemonPresent = false, hasArtifacts = false, forceStop = true))
        assertTrue(shouldStopModeOnRestart(linuxReady = true, vmProvisioned = true, daemonPresent = false, hasArtifacts = true, forceStop = false))
        assertFalse(shouldStopModeOnRestart(linuxReady = true, vmProvisioned = true, daemonPresent = false, hasArtifacts = false, forceStop = false))
        assertFalse(shouldStopModeOnRestart(linuxReady = false, vmProvisioned = true, daemonPresent = true, hasArtifacts = true, forceStop = true))

        // RuntimeCard 错误态逃生舱：升级阻塞主按钮为「强制重启」+ 副按钮「重试重连」；一般已安装错误亦提供「强制重启」。
        val blockedPlan = com.galiais.agent.ui.resolveRuntimeErrorActionPlan(activeMsg, installed = true, hasRestart = true)
        assertEquals("强制重启", blockedPlan.primaryLabel)
        assertTrue(blockedPlan.primaryForcesRestart)
        assertEquals("重试重连", blockedPlan.secondaryLabel)
        assertFalse(blockedPlan.secondaryForcesRestart)

        val generalPlan = com.galiais.agent.ui.resolveRuntimeErrorActionPlan("网络超时", installed = true, hasRestart = true)
        assertEquals("重新启动", generalPlan.primaryLabel)
        assertFalse(generalPlan.primaryForcesRestart)
        assertEquals("强制重启", generalPlan.secondaryLabel)
        assertTrue(generalPlan.secondaryForcesRestart)

        val uninstalledPlan = com.galiais.agent.ui.resolveRuntimeErrorActionPlan("下载失败", installed = false, hasRestart = true)
        assertEquals("重新启动", uninstalledPlan.primaryLabel)
        assertNull(uninstalledPlan.secondaryLabel)

        val cwd = File(System.getProperty("user.dir") ?: ".")
        val repo = if (File(cwd, "app/src/main/java").isDirectory) cwd else cwd.parentFile ?: cwd
        val convListSrc = File(repo, "app/src/main/java/com/galiais/agent/ui/ConversationListScreen.kt").readText()
        assertTrue(convListSrc.contains("onRestart = app.runtime::restart"))
        val clientSrc = File(repo, "app/src/main/java/com/galiais/agent/engine/RuntimeClient.kt").readText()
        assertTrue(clientSrc.contains("VmRuntimeService.EXTRA_FORCE_STOP"))
        val serviceSrc = File(repo, "app/src/main/java/com/galiais/agent/VmRuntimeService.kt").readText()
        assertTrue(serviceSrc.contains("closeStartupConnections(mode, upgrading = checkpoint.changed)"))
        assertTrue(serviceSrc.contains("shouldStopModeOnRestart("))
    }
}
