package com.galiais.agent

import com.galiais.agent.engine.GALIAIS_CTL_TOOL
import com.galiais.agent.engine.PREVIOUS_NAMESPACE
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.dynamicToolStatus
import com.galiais.agent.engine.hostControlRequest
import com.galiais.agent.engine.hostControlSucceeded
import com.galiais.agent.engine.isHostControlTool
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_UNRESTRICTED
import com.galiais.agent.ui.isHighRiskApprovalRequest
import org.json.JSONObject
import com.galiais.agent.engine.mobile.MobileUseStatus
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ACCESSIBILITY
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_AUTO
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_SHIZUKU
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_STRICT
import com.galiais.agent.engine.mobile.MainDisplayIme
import com.galiais.agent.engine.mobile.focusedPackageOnDisplay
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobileStopAnchor
import com.galiais.agent.engine.mobile.MobileStopArea
import com.galiais.agent.engine.mobile.MobileStopPoint
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.MobileUseSecurityPolicy
import com.galiais.agent.engine.mobile.MobileOperationGuard
import com.galiais.agent.engine.mobile.MobileBatchGuard
import com.galiais.agent.engine.mobile.MobileControlProtocol
import com.galiais.agent.engine.mobile.MobileOutcomeUnknown
import kotlinx.coroutines.launch
import com.galiais.agent.engine.mobile.MobileUseLogic
import com.galiais.agent.engine.mobile.UiTreeNode
import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.describeToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileUseAndParityTest {
    @Test
    fun restoredCodexToolKeepsArgumentsAndApprovalChecks() {
        val old = "${PREVIOUS_NAMESPACE}_ctl"
        for (name in listOf(old, GALIAIS_CTL_TOOL)) {
            assertTrue(isHostControlTool(name))
            val args = JSONObject("""{"action":" mobileHost ","params":{"operation":"shell","command":"id"},"engine":"other"}""")
            val request = hostControlRequest(args, "cx_sample")
            assertEquals("cx_sample", request.getString("engine"))
            assertEquals("mobileHost", request.getString("action"))
            assertEquals("id", request.getJSONObject("params").getString("command"))
            assertTrue(isHighRiskApprovalRequest(PendingRequest.ToolApproval(EngineKind.CODEX, "id", null, name, args, null, emptyList())))
            assertFalse(hostControlSucceeded("mobileHost", JSONObject("""{"ok":true,"data":{"ok":false}}""")))
            assertTrue(hostControlSucceeded("mobileHost", JSONObject("""{"ok":true,"data":{"ok":true}}""")))
        }
        val failed = JSONObject().put("success", false)
        assertEquals(ItemStatus.FAILED, dynamicToolStatus(failed, ItemStatus.COMPLETED))
        assertEquals(ItemStatus.DECLINED, dynamicToolStatus(failed, ItemStatus.DECLINED))
        assertEquals(ItemStatus.RUNNING, dynamicToolStatus(JSONObject(), ItemStatus.RUNNING))
        assertEquals(ItemStatus.COMPLETED, dynamicToolStatus(JSONObject().put("success", true), ItemStatus.RUNNING))
        for (name in listOf("other_ctl", " $old", old + "x", "mcp__$old", "")) assertFalse(isHostControlTool(name))
        for (bad in listOf("{}", """{"action":" "}""", """{"action":"mobileHost","params":[]}""")) {
            assertTrue(runCatching { hostControlRequest(JSONObject(bad), "codex") }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun hostShellIdentifiesTheAuthorizedDriverAndRechecksApproval() {
        val base = MobileUseStatus(foreground = true, allowHostShell = true, rootAvailable = true,
            activeBackend = MobileBackendKind.ROOT, runtimeMode = RUNTIME_MODE_PROOT)
        val root = base.hostShell.requireReady()
        assertTrue(root.approvalRequired)
        assertEquals(0, root.uid)
        assertTrue(root.toJson().getBoolean("root"))
        val shizuku = base.copy(activeBackend = MobileBackendKind.SHIZUKU, shizukuAlive = true,
            shizukuGranted = true, shizukuUid = 2000)
        val shell = shizuku.hostShell.requireReady()
        assertEquals(2000, shell.uid)
        assertFalse(shell.toJson().getBoolean("root"))
        assertTrue(shizuku.copy(shizukuUid = 0).hostShell.toJson().getBoolean("root"))
        assertTrue(shizuku.copy(shizukuUid = -1).hostShell.toJson().isNull("root"))
        val bgAllowed = base.copy(foreground = false, displaySupported = true)
        assertTrue(bgAllowed.hostShell.ready)
        assertEquals(0, bgAllowed.hostShell.requireReady().uid)
        root.verifyCurrent(bgAllowed.hostShell)
        for (blocked in listOf(base.copy(allowHostShell = false), base.copy(emergencyStopped = true),
            base.copy(enabled = false),
            base.copy(rootAvailable = false), shizuku.copy(shizukuGranted = false), shizuku.copy(shizukuAlive = false))) {
            assertFalse(blocked.hostShell.ready)
            assertTrue(blocked.hostShell.reason.orEmpty().isNotBlank())
            assertTrue(runCatching { root.verifyCurrent(blocked.hostShell) }.isFailure)
        }
        val unrestricted = base.copy(safetyMode = MOBILE_SAFETY_UNRESTRICTED).hostShell
        assertFalse(unrestricted.approvalRequired)
        assertTrue(runCatching { unrestricted.verifyCurrent(root) }.isFailure)
        assertTrue(runCatching { shell.verifyCurrent(shizuku.copy(shizukuUid = 0).hostShell) }.isFailure)
        root.verifyCurrent(base.hostShell)
    }

    @Test
    fun androidHostExecutorReportsActualExitCodeAndDoesNotRunWhenBlocked() = kotlinx.coroutines.runBlocking {
        val base = MobileUseStatus(foreground = true, allowHostShell = true, rootAvailable = true,
            activeBackend = MobileBackendKind.ROOT)
        val args = JSONObject("""{"operation":"shell","command":"id","timeoutSec":200}""")
        var calls = 0
        suspend fun run(status: MobileUseStatus) = com.galiais.agent.engine.mobile.MobileUseExtraOps.executeHost(
            status.hostShell, args,
        ) { command, seconds ->
            calls++
            assertEquals("id", command)
            assertEquals(90, seconds)
            com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput(1, "denied")
        }
        assertTrue(runCatching { run(base.copy(emergencyStopped = true)) }.isFailure)
        assertTrue(runCatching { run(base.copy(allowHostShell = false)) }.isFailure)
        assertEquals(0, calls)
        for (invalid in listOf("{}", """{"command":false}""", """{"command":" "}""")) {
            assertTrue(runCatching { MobileUseLogic.hostCommand(JSONObject(invalid)) }
                .exceptionOrNull()?.message.orEmpty().contains("params.command"))
        }
        val result = run(base)
        assertEquals(1, calls)
        assertFalse(result.getBoolean("ok"))
        assertEquals("android", result.getString("scope"))
        assertEquals(1, result.getInt("exitCode"))
        assertEquals("denied", result.getString("output"))
    }

    @Test
    fun hostShellDoesNotInheritLinuxRootOrGeneralUiReadiness() {
        val status = MobileUseStatus(foreground = true, activeBackend = MobileBackendKind.ACCESSIBILITY,
            runtimeMode = RUNTIME_MODE_ROOT, allowHostShell = true)
        assertTrue(status.toJson().getBoolean("ready"))
        val host = status.toJson().getJSONObject("hostShell")
        assertFalse(host.getBoolean("ready"))
        assertTrue(host.isNull("uid"))
        assertEquals("android", host.getString("scope"))
    }

    @Test
    fun oldAndNewControlsDescribeAndroidWithoutExposingCommandText() {
        for (name in listOf("galiais_ctl", "${PREVIOUS_NAMESPACE}_ctl", "mcp__${PREVIOUS_NAMESPACE}_plugin_ctl__${PREVIOUS_NAMESPACE}_ctl")) {
            val host = describeToolCall(name, """{"action":"mobileHost","params":{"command":"private text"}}""")
            assertEquals("Android 系统命令", host.badge)
            assertFalse(host.toString().contains("private text"))
            assertEquals("手机状态", describeToolCall(name, """{"action":"mobileStatus"}""").badge)
            assertEquals("长按屏幕", describeToolCall(name, """{"action":"mobileTap","params":{"longPress":true}}""").badge)
        }
    }


    @Test
    fun stopButtonClearsToolbarAndRespectsSafeEdgesAfterRotation() {
        val portrait = MobileStopArea(360, 800, 1f)
        val home = MobileStopAnchor()
        val pos = portrait.dock(home)
        assertEquals(64, portrait.width)
        assertEquals(44, portrait.height)
        assertFalse(portrait.blocks(pos, intArrayOf(336, 56, 336, 56)))
        assertTrue(pos.y > 112 && pos.x + portrait.width < 360)
        val dragged = portrait.anchor(MobileStopPoint(-80, 900))
        assertFalse(dragged.right)
        assertEquals(1f, dragged.fraction, 0f)
        val rotated = MobileStopArea(2400, 1080, 3f, left = 110, top = 72, right = 60, bottom = 96)
        val saved = rotated.dock(dragged)
        assertTrue(saved.x >= 110 && saved.x < 200)
        assertTrue(saved.y >= 72 && saved.y + rotated.height <= 1080 - 96)
        assertEquals(saved, rotated.clamp(MobileStopPoint(Int.MIN_VALUE, Int.MAX_VALUE)))
        val tiny = MobileStopArea(120, 140, 3f)
        val small = tiny.dock(home)
        assertTrue(small.x >= 0 && small.y >= 0)
        assertTrue(small.x + tiny.width <= 120 && small.y + tiny.height <= 140)
    }

    @Test
    fun stopButtonAvoidsTapsDragsAndBothFingersWithoutLosingUserDock() {
        val area = MobileStopArea(360, 800, 1f)
        val home = MobileStopAnchor()
        val pos = area.dock(home)
        val tap = intArrayOf(pos.x + 16, pos.y + 22, pos.x + 16, pos.y + 22)
        val drag = intArrayOf(348, 0, 348, 799)
        val across = intArrayOf(0, pos.y + 12, 359, pos.y + 12)
        val diagonal = intArrayOf(0, 0, 359, 799)
        assertEquals(pos, area.clearPosition(home, listOf(diagonal)))
        for (paths in listOf(listOf(tap), listOf(drag), listOf(across), listOf(drag, across))) {
            val shifted = checkNotNull(area.clearPosition(home, paths))
            assertTrue(shifted != pos)
            assertTrue(paths.none { area.blocks(shifted, it) })
            assertEquals(pos, area.dock(home))
        }
        val bothEdges = listOf(drag, intArrayOf(18, 799, 18, 0))
        val between = checkNotNull(area.clearPosition(home, bothEdges))
        assertTrue(bothEdges.none { area.blocks(between, it) })
        val covered = MobileStopArea(64, 44, 1f)
        assertNull(covered.clearPosition(home, listOf(intArrayOf(30, 20, 30, 20))))
    }

    @Test
    fun resolveBackendRoutesCorrectlyAcrossChrootAndProot() {
        // Root chroot 模式下优先 Root 原生驱动，无 Root 时平滑回退无障碍
        assertEquals(
            MobileBackendKind.ROOT,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_ROOT, rootAvailable = true, accessibilityReady = true),
        )
        assertEquals(
            MobileBackendKind.ACCESSIBILITY,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_ROOT, rootAvailable = false, accessibilityReady = true),
        )
        // 免 Root PRoot 模式下优先无障碍服务，未开无障碍但恰好有 Root 时仍可回退 Root
        assertEquals(
            MobileBackendKind.ACCESSIBILITY,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_PROOT, rootAvailable = true, accessibilityReady = true),
        )
        assertEquals(
            MobileBackendKind.ROOT,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_PROOT, rootAvailable = true, accessibilityReady = false),
        )
        assertEquals(
            MobileBackendKind.NONE,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_PROOT, rootAvailable = false, accessibilityReady = false),
        )
        // 显式强制后端选择与 Shizuku 三级路由
        assertEquals(
            MobileBackendKind.SHIZUKU,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_PROOT, rootAvailable = false, accessibilityReady = true, shizukuReady = true),
        )
        assertEquals(
            MobileBackendKind.ROOT,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_AUTO, RUNTIME_MODE_ROOT, rootAvailable = true, accessibilityReady = true, shizukuReady = true),
        )
        assertEquals(
            MobileBackendKind.SHIZUKU,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_SHIZUKU, RUNTIME_MODE_PROOT, rootAvailable = true, accessibilityReady = true, shizukuReady = true),
        )
        assertEquals(
            MobileBackendKind.NONE,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_ROOT, RUNTIME_MODE_ROOT, rootAvailable = false, accessibilityReady = true),
        )
        assertEquals(
            MobileBackendKind.ACCESSIBILITY,
            MobileUseLogic.resolveBackend(MOBILE_BACKEND_ACCESSIBILITY, RUNTIME_MODE_ROOT, rootAvailable = true, accessibilityReady = true),
        )
    }

    @Test
    fun parseUiAutomatorXmlAndFindMatchingNodes() {
        val sampleXml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.demo.app" content-desc="" clickable="false" enabled="true" focused="false" scrollable="false" bounds="[0,0][1080,2400]">
                <node index="0" text="搜索 &amp; 发现" resource-id="com.demo.app:id/search_box" class="android.widget.EditText" package="com.demo.app" content-desc="搜索栏" clickable="true" enabled="true" focused="true" scrollable="false" bounds="[40,120][1040,220]" />
                <node index="1" text="设置" resource-id="com.demo.app:id/tab_settings" class="android.widget.TextView" package="com.demo.app" content-desc="" clickable="true" enabled="true" focused="false" scrollable="false" bounds="[800,2200][1040,2360]" />
              </node>
            </hierarchy>
        """.trimIndent()
        val nodes = MobileUseLogic.parseUiAutomatorXml(sampleXml)
        assertEquals(2, nodes.size)
        assertEquals("搜索 & 发现", nodes[0].text)
        assertEquals("search_box", nodes[0].resourceId)
        assertTrue(nodes[0].editable)
        assertEquals(540, nodes[0].centerX)
        assertEquals(170, nodes[0].centerY)

        val settingsHits = MobileUseLogic.findMatchingNodes(nodes, text = "设置")
        assertEquals(1, settingsHits.size)
        assertEquals(920, settingsHits[0].centerX)
        assertEquals(2280, settingsHits[0].centerY)

        val byRes = MobileUseLogic.findMatchingNodes(nodes, resourceId = "search_box")
        assertEquals(1, byRes.size)
        assertEquals("搜索栏", byRes[0].contentDesc)
    }

    @Test
    fun sensitivePackageGuardProtectsPaymentsAndInstallers() {
        assertTrue(MobileUseLogic.isSensitivePackage("com.eg.android.alipaygphone"))
        assertTrue(MobileUseLogic.isSensitivePackage("com.android.packageinstaller"))
        assertTrue(MobileUseLogic.isSensitivePackage("com.google.android.permissioncontroller"))
        assertTrue(MobileUseLogic.isSensitivePackage("me.weishu.kernelsu"))
        assertTrue(MobileUseLogic.isSensitivePackage("com.my.custom.vault", listOf("com.my.custom.vault")))
        assertFalse(MobileUseLogic.isSensitivePackage("com.galiais.agent"))
        assertFalse(MobileUseLogic.isSensitivePackage("com.android.settings"))
    }

    @Test
    fun swipeCoordsAndKeyCodeMapping() {
        val up = MobileUseLogic.computeSwipeCoords("up", 1080, 2400, 0.5f)
        assertEquals(540, up[0])
        assertEquals(540, up[2])
        assertTrue("向上滑动起点 Y 应大于终点 Y", up[1] > up[3])

        assertEquals(4, MobileUseLogic.toAndroidKeyCode("BACK"))
        assertEquals(3, MobileUseLogic.toAndroidKeyCode("KEYCODE_HOME"))
        assertEquals(279, MobileUseLogic.toAndroidKeyCode("paste"))
        assertEquals(66, MobileUseLogic.toAndroidKeyCode("enter"))
    }

    @Test
    fun mobileUseConfigRoundTripsCleanly() {
        val cfg = MobileUseConfig(
            enabled = true,
            preferredBackend = MOBILE_BACKEND_ACCESSIBILITY,
            safetyMode = MOBILE_SAFETY_STRICT,
            showOverlayPill = false,
            screenshotMaxWidth = 1080,
            screenshotQuality = 85,
            customSensitivePackages = listOf("com.example.secret", "  COM.EXAMPLE.SECRET "),
        ).validated()
        assertEquals(listOf("com.example.secret"), cfg.customSensitivePackages)
        val restored = MobileUseConfig.fromJson(cfg.toJson().toString())
        assertEquals(cfg, restored)
    }

    @Test
    fun timelineDescribesMobileUseToolsNativelyNeverAsRawMcp() {
        val cases = listOf(
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_status", "{}", "手机状态"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_observe", """{"includeUiTree":true}""", "感知界面"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_batch", """{"steps":[{"action":"key","params":{"key":"home"}}]}""", "批量操作"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_screenshot", "{}", "手机截屏"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_ui_tree", """{"query":"设置"}""", "读取界面"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_tap", """{"text":"确认"}""", "点击屏幕"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_tap", """{"x":100,"y":200,"longPress":true}""", "长按屏幕"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_swipe", """{"direction":"up"}""", "滑动屏幕"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_type", """{"text":"你好世界"}""", "输入文本"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_key", """{"key":"back"}""", "系统按键"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_app", """{"operation":"launch","name":"设置"}""", "手机应用"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_clipboard", """{"operation":"read"}""", "剪贴板"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_device", """{"operation":"telemetry"}""", "设备控制"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_intent", """{"operation":"open_url","url":"https://example.com"}""", "跨应用直达"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_notification", """{"operation":"otp"}""", "手机通知"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_sms", """{"operation":"send","phone":"10086","body":"secret otp"}""", "手机短信"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_contacts", """{"operation":"search","query":"Alice"}""", "通讯录"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_phone", """{"operation":"call_log"}""", "手机通话"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_data", """{"operation":"calendar_events"}""", "手机数据"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_files", """{"operation":"list","hostPath":"/sdcard"}""", "手机文件"),
            Triple("mcp__galiais_plugin_ctl__galiais_mobile_host", """{"operation":"logcat"}""", "Android 系统命令"),
        )
        for ((toolName, input, expectedBadge) in cases) {
            val meta = describeToolCall(toolName, input)
            assertEquals("工具 $toolName 应渲染为原生卡片而非 MCP", expectedBadge, meta.badge)
            assertTrue(meta.kind == ToolCallKind.MOBILE || meta.kind == ToolCallKind.IMAGE || meta.kind == ToolCallKind.TERMINAL)
            assertFalse("时间线卡片不应泄露短信正文", meta.summary.contains("secret otp"))
        }
    }

    @Test
    fun otpExtractionSomFilterPinchAndHostCommandGuard() {
        assertEquals("482910", MobileUseLogic.extractOtpCode("【测试平台】您的登录验证码：482910，5分钟内有效"))
        assertEquals("7392", MobileUseLogic.extractOtpCode("Your verification code is 7392."))
        assertNull(MobileUseLogic.extractOtpCode("今天下午 1430 开会讨论架构方案"))

        val somNodes = MobileUseLogic.filterInteractiveNodesForSoM(
            listOf(
                UiTreeNode(index = 0, text = "确认", left = 100, top = 200, right = 300, bottom = 280, clickable = true),
                UiTreeNode(index = 1, text = "确认", left = 102, top = 202, right = 302, bottom = 282, clickable = true),
                UiTreeNode(index = 2, text = "取消", left = 500, top = 200, right = 700, bottom = 280, clickable = true),
            ),
        )
        assertEquals(2, somNodes.size)

        val pinch = MobileUseLogic.computePinchCoords(540, 1200, 200, 600, 1080, 2400)
        assertEquals(2, pinch.size)
        assertTrue(pinch[0][2] < pinch[0][0])
        assertTrue(pinch[1][2] > pinch[1][0])

        assertNotNull(MobileUseLogic.checkDangerousHostCommand("rm -rf /"))
        assertNotNull(MobileUseLogic.checkDangerousHostCommand("dd if=/dev/zero of=/dev/block/sda"))
        assertNotNull(MobileUseLogic.checkDangerousHostCommand("reboot bootloader"))
        assertNull(MobileUseLogic.checkDangerousHostCommand("dumpsys battery"))
    }

    @Test
    fun mainImeStillVisibleDuringInputMethodTransitions() {
        assertTrue(MobileUseLogic.parseInputMethodShown("mInputShown=false\nmImeWindowVis=0x3"))
        assertTrue(MobileUseLogic.parseInputMethodShown("mInputShown=false\nmInputShown=true"))
        assertTrue(MobileUseLogic.parseInputMethodShown("mImeWindowVis=0 mShowRequested=true"))
        assertTrue(MobileUseLogic.parseInputMethodShown("mImeWindowVis=10"))
    }

    @Test
    fun secondaryActionsCanOpenEditorsEvenWithoutInjectingTouch() = kotlinx.coroutines.runBlocking {
        for (action in listOf("tap", "type")) {
            assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary(action))
            val state = MainDisplayIme.read(accessibilityVisible = { false }) {
                "mInputShown=false\nDisplay: mDisplayId=0\nInsetsSource id=3 type=ime visible=true"
            }
            assertFalse(MobileUseLogic.waitUntilMainImeIdle(timeoutMs = 0, isImeVisible = { state }))
        }
    }

    @Test
    fun imeVisibilityIsScopedToTheMainWindowAndCannotBeInferredFromFailures() = kotlinx.coroutines.runBlocking {
        val main = "Display: mDisplayId=0 (organized)\n"
        val other = "Display: mDisplayId=12\n"
        val hidden = "type=ime frame=[0,0][0,0] visibleFrame=[0,1473][1080,2376] visible=false\nmImeShowing=false\n"
        val visible = "type=ime visible=true\nmImeShowing=true\n"
        assertEquals(false, MainDisplayIme.visible(other + visible + main + hidden + other + visible))
        assertEquals(true, MainDisplayIme.visible(main + visible + other + hidden))
        assertEquals(true, MainDisplayIme.visible(main + hidden + "mImeShowing=true"))
        assertEquals(true, MainDisplayIme.visible(main + hidden + "showImePostLayout scheduled"))
        assertEquals(true, MainDisplayIme.visible("mInputShown=true\n" + main + hidden))
        assertEquals(false, MainDisplayIme.visible("mCurTokenDisplayId=0 mImeWindowVis=0 mIsInputViewShown=true"))
        assertNull(MainDisplayIme.visible("mCurTokenDisplayId=12 mImeWindowVis=0"))
        assertNull(MainDisplayIme.visible(other + hidden))
        assertNull(MainDisplayIme.visible(main + "type=navigationBars visible=true"))
        assertNull(MainDisplayIme.visible("mImeWindowVis=bad mInputShown=unknown mShowRequested=false"))
        assertNull(MainDisplayIme.read { "" })
        assertNull(MainDisplayIme.read { error("permission denied") })
        assertEquals(true, MainDisplayIme.read({ error("disconnected") }) { main + visible })
        assertEquals(true, MainDisplayIme.read({ true }) { error("must not probe") })
        assertEquals(false, MainDisplayIme.read({ false }) { main + hidden })
    }

    @Test
    fun resumedInputChecksFocusFromTheSameDisplaySnapshot() {
        val before = """
            Display: mDisplayId=11
            mFocusedApp=ActivityRecord{1 u0 test.fallback/.Editor}
            mCurrentFocus=Window{2 u0 test.expected/.Editor}
            Display: mDisplayId=0
            mCurrentFocus=Window{3 u0 test.main/.Chat}
            type=ime visible=true
        """.trimIndent()
        assertEquals(true, MainDisplayIme.visible(before))
        val after = before.replace("visible=true", "visible=false").replace("test.expected", "test.changed")
        assertEquals(false, MainDisplayIme.visible(after))
        assertEquals("test.changed", focusedPackageOnDisplay(after, 11))
        assertEquals("test.main", focusedPackageOnDisplay(after, 0))
        assertEquals("", focusedPackageOnDisplay(after, 1))
        assertEquals("test.fallback", focusedPackageOnDisplay(after.replace("mCurrentFocus=", ""), 11))
    }

    @Test
    fun waitingForImeRejectsFlickerTimeoutAndCancellation() = kotlinx.coroutines.runBlocking {
        var clock = 0L
        var notices = 0
        val samples = listOf(true, false, true, false, null, false, false).iterator()
        assertTrue(MobileUseLogic.waitUntilMainImeIdle(
            timeoutMs = 800, pollIntervalMs = 100, nowMs = { clock },
            isImeVisible = { samples.next() }, sleep = { clock += it }, onWaiting = { notices++ },
        ))
        assertEquals(600L, clock)
        assertEquals(1, notices)
        assertFalse(samples.hasNext())
        assertFalse(MobileUseLogic.waitUntilMainImeIdle(
            timeoutMs = 300, pollIntervalMs = 100, nowMs = { clock },
            isImeVisible = { null }, sleep = { clock += it },
        ))
        assertEquals(900L, clock)
        assertFalse(MobileUseLogic.waitUntilMainImeIdle(
            timeoutMs = 200, nowMs = { clock }, isImeVisible = { clock += 201; false },
        ))
        var stopped = false
        val cancelled = runCatching {
            MobileUseLogic.waitUntilMainImeIdle(
                isImeVisible = { stopped = true; false },
                onCheckActive = { if (stopped) throw kotlinx.coroutines.CancellationException("stop") },
            )
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        val probe = runCatching { MainDisplayIme.read { throw kotlinx.coroutines.CancellationException("stop") } }
        assertTrue(probe.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun secondaryDisplayYieldsWhileMainDisplayImeIsVisibleAndAllowsNonDisruptiveOps() = kotlinx.coroutines.runBlocking {
        // 1. 解析 dumpsys input_method 状态
        assertTrue(MobileUseLogic.parseInputMethodShown("  mInputShown=true mIsInputViewShown=true"))
        assertFalse(MobileUseLogic.parseInputMethodShown("  mInputShown=false mIsInputViewShown=false"))
        assertTrue(MobileUseLogic.parseInputMethodShown("  mImeWindowVis=0x3"))
        assertFalse(MobileUseLogic.parseInputMethodShown("  mImeWindowVis=0x1"))
        assertFalse(MobileUseLogic.parseInputMethodShown(""))

        // 2. 区分会触发单实例 IMMS 隐藏主屏键盘的副屏操作与零干扰操作
        assertFalse(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("screenshot"))
        assertFalse(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("ui_tree"))
        assertFalse(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("app", operation = "foreground"))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("type"))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("tap"))

        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("app", operation = "launch"))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary(" TAP "))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("swipe"))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("key"))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary(" TYPE "))
        assertTrue(MobileUseLogic.mayDisruptMainDisplayImeOnSecondary("app", operation = "close_display"))

        // 3. 主屏键盘未展开时 0ms 直通
        var sleeps = 0
        assertTrue(
            MobileUseLogic.waitUntilMainImeIdle(
                timeoutMs = 1_000L,
                pollIntervalMs = 100L,
                isImeVisible = { false },
                sleep = { sleeps++ },
            ),
        )
        assertEquals(0, sleeps)

        // 4. 主屏键盘展开时礼让等待，连续两次确认收起后放行
        var clock = 0L
        var checks = 0
        assertTrue(
            MobileUseLogic.waitUntilMainImeIdle(
                timeoutMs = 1_000L,
                pollIntervalMs = 200L,
                nowMs = { clock },
                isImeVisible = { checks++ < 3 },
                sleep = { dt -> clock += dt },
            ),
        )
        assertEquals(800L, clock)

        // 5. 超时仍在使用输入法时返回 false，避免强行关闭用户键盘
        clock = 0L
        assertFalse(
            MobileUseLogic.waitUntilMainImeIdle(
                timeoutMs = 500L,
                pollIntervalMs = 200L,
                nowMs = { clock },
                isImeVisible = { true },
                sleep = { dt -> clock += dt },
            ),
        )
        assertEquals(500L, clock)
    }

    @Test
    fun fullPhoneDomainsSecurityGuardrailsAndPresetsEnforceUserControl() {
        // 1. 默认配置对高敏感域严格默认关闭
        val defaults = MobileUseConfig()
        assertFalse(defaults.allowSmsRead)
        assertFalse(defaults.allowSmsSend)
        assertFalse(defaults.allowContacts)
        assertFalse(defaults.allowPhoneCalls)
        assertFalse(defaults.allowCalendarAndMedia)
        assertFalse(defaults.allowLocation)
        assertFalse(defaults.allowAppManagement)
        assertFalse(defaults.allowAutoGrantPermissions)
        assertTrue(defaults.requireConfirmHighRisk)

        // 2. 全能力配置校验：显式逐项开启各能力域后，仍默认保持敏感写入与外发二次确认
        val full = defaults.copy(
            enabled = true,
            allowForeground = true,
            allowAutoLaunch = true,
            allowDeviceControl = true,
            allowAppManagement = true,
            allowNotifications = true,
            allowSmsRead = true,
            allowSmsSend = true,
            allowContacts = true,
            allowPhoneCalls = true,
            allowCalendarAndMedia = true,
            allowLocation = true,
            allowHostShell = true,
            allowAutoGrantPermissions = true,
        )
        assertTrue(full.allowForeground && full.allowAutoLaunch && full.allowSmsRead && full.allowSmsSend)
        assertTrue(full.allowContacts && full.allowPhoneCalls && full.allowCalendarAndMedia && full.allowLocation && full.allowHostShell)
        assertTrue("开启全能力域后仍须默认保持敏感写入与外发二次确认", full.requireConfirmHighRisk)

        // 3. 独立能力域开关拦截（SMS 读与发完全独立、定位/日历/应用管理/通用 content 各自受控）
        val readOnlySms = defaults.copy(allowSmsRead = true, allowSmsSend = false)
        assertNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(readOnlySms, "sms", "list"))
        assertNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(readOnlySms, "sms", "otp"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(readOnlySms, "sms", "send"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "contacts", "list"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "phone", "call_log"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "data", "calendar_events"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "data", "content_query"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "device", "get_location"))
        assertNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "device", "telemetry"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "app", "uninstall"))
        assertNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults, "app", "list"))
        assertNotNull(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.checkDomainAllowed(defaults.copy(allowAutoLaunch = false), "intent", "browser"))

        // 4. 高危二次确认在 unrestricted 模式下仍保护外发与破坏性操作，但宿主系统命令遵守 unrestricted 免重复弹窗
        val unrestrictedGuarded = full.copy(safetyMode = MOBILE_SAFETY_UNRESTRICTED, requireConfirmHighRisk = true)
        assertFalse("自由执行模式下 Android 宿主命令不应因 requireConfirmHighRisk 反复弹窗",
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedGuarded, "host", "shell", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedGuarded, "sms", "send", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedGuarded, "phone", "call", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedGuarded, "files", "delete", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedGuarded, "data", "calendar_add", true))
        val unrestrictedOpen = unrestrictedGuarded.copy(requireConfirmHighRisk = false)
        assertFalse(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(unrestrictedOpen, "sms", "send", true))

        // 5. 用户黑名单包与内置硬拒绝不可绕过
        val withBlocked = full.copy(blockedPackages = listOf("com.my.secret.bank")).validated()
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.my.secret.bank", withBlocked.blockedPackages))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.my.secret.bank.sub", withBlocked.blockedPackages))
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.assertNotHardDenied("com.my.secret.bank", userBlockedPackages = withBlocked.blockedPackages)
        }.exceptionOrNull() is SecurityException)

        // 6. 外发号码白名单与大陆手机号完整匹配 + 频控防死循环
        val whitelisted = full.copy(allowedSmsRecipients = listOf("+86 138-0013-8000", "10086")).validated()
        assertEquals(listOf("+8613800138000", "10086"), whitelisted.allowedSmsRecipients)
        assertEquals("13800138000", com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateOutboundRecipient(whitelisted, "138-0013-8000", "发短信"))
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateOutboundRecipient(whitelisted, "13900001111", "发短信")
        }.exceptionOrNull() is SecurityException)

        val limiter = com.galiais.agent.engine.mobile.MobileOutboundRateLimiter(maxPerWindow = 2, windowMs = 60_000L)
        limiter.checkAndRecord("sms", nowMs = 1_000L)
        limiter.checkAndRecord("sms", nowMs = 2_000L)
        assertTrue(runCatching { limiter.checkAndRecord("sms", nowMs = 3_000L) }.exceptionOrNull() is SecurityException)
        limiter.checkAndRecord("sms", nowMs = 62_000L) // 窗口滑过后放行

        // 7. 通用 ContentProvider URI 护栏与 content query 解析
        assertEquals("content://sms/inbox", com.galiais.agent.engine.mobile.MobileUsePhoneDataOps.validateContentUri("content://sms/inbox"))
        for (badUri in listOf(
            "content://com.x8bit.bitwarden/vault",
            "content://com.android.keystore/keys",
            "content://settings/locksettings",
            "content://com.my.secret.bank/data",
            "file:///etc/passwd",
        )) {
            assertTrue("应拦截危险 URI: $badUri", runCatching {
                com.galiais.agent.engine.mobile.MobileUsePhoneDataOps.validateContentUri(badUri, withBlocked.blockedPackages)
            }.isFailure)
        }
        val parsedRows = MobileUseLogic.parseContentQueryRows(
            "Row: 0 _id=12, address=10086, body=您好，余额=100元, 验证码 482910, date=1700000000000\nRow: 1 _id=11, address=NULL, body=测试, date=1699999000000\n",
            listOf("_id", "address", "body", "date"),
        )
        assertEquals(2, parsedRows.size)
        assertEquals("您好，余额=100元, 验证码 482910", parsedRows[0]["body"])
        assertEquals("", parsedRows[1]["address"])

        // 8. Chroot vs PRoot 能力矩阵自省
        val chrootStatus = MobileUseStatus(
            foreground = true, runtimeMode = RUNTIME_MODE_ROOT, rootAvailable = true,
            activeBackend = MobileBackendKind.ROOT, allowAutoLaunch = true, allowSmsRead = true,
            allowCalendarAndMedia = true, allowLocation = true,
        )
        val chrootCaps = chrootStatus.capabilitiesJson()
        assertEquals("root_am_start", chrootCaps.getJSONObject("autoLaunch").getString("mode"))
        assertTrue(chrootCaps.getJSONObject("smsRead").getBoolean("ready"))
        assertTrue(chrootCaps.getJSONObject("calendar").getBoolean("ready"))
        assertTrue(chrootCaps.getJSONObject("location").getBoolean("ready"))

        val prootNoPerm = MobileUseStatus(
            foreground = true, runtimeMode = RUNTIME_MODE_PROOT, accessibilityConnected = true,
            activeBackend = MobileBackendKind.ACCESSIBILITY, allowSmsRead = true, smsReadGranted = false,
        )
        assertFalse(prootNoPerm.capabilitiesJson().getJSONObject("smsRead").getBoolean("ready"))
        val prootWithPerm = prootNoPerm.copy(smsReadGranted = true)
        assertTrue(prootWithPerm.capabilitiesJson().getJSONObject("smsRead").getBoolean("ready"))
        assertEquals("content_resolver", prootWithPerm.capabilitiesJson().getJSONObject("smsRead").getString("mode"))

        // 9. 配置完整 JSON 往返
        val roundTripped = MobileUseConfig.fromJson(whitelisted.copy(blockedPackages = listOf("com.my.secret.bank")).toJson().toString())
        assertEquals(whitelisted.copy(blockedPackages = listOf("com.my.secret.bank")), roundTripped)
    }

    @Test
    fun outboundApprovalUsesExactRecipientAndEntireBody() {
        val allowed = listOf("+1 212 555 0100")
        assertTrue(MobileUseLogic.isRecipientAllowed("+1 (212) 555-0100", allowed))
        for (target in listOf("+44 2125550100", "2125550100", "*12125550100#", "+86 2125550100")) {
            assertFalse(MobileUseLogic.isRecipientAllowed(target, allowed))
        }
        for (invalid in listOf(listOf("abc"), allowed + "", allowed + "1", List(65) { "${11000 + it}" })) {
            assertTrue(runCatching { MobileUseConfig(allowedSmsRecipients = invalid).validated() }.isFailure)
        }
        assertFalse(MobileUseLogic.isRecipientAllowed("10086", listOf("10086", "bad")))
        val params = JSONObject().put("phone", "10086").put("simSlot", 1)
        fun preview(text: String) = MobileUseSecurityPolicy.formatHighRiskApprovalDetails("sms", "send", params.put("body", text))
        for (n in listOf(500, 501, 1000)) {
            val prefix = "甲\n" + "乙".repeat(n - 3)
            val text = preview(prefix + "丙")
            assertTrue(text.endsWith(prefix + "丙"))
            assertTrue(text.contains("卡 2") && text.contains("10086") && text.contains("$n 字"))
            assertFalse(text == preview(prefix + "丁"))
        }
        assertTrue(runCatching { preview("甲".repeat(1001)) }.isFailure)
    }

    @Test
    fun privateDisplayForbidsUiFallbackButAllowsBackgroundOperations() {
        for (main in listOf(false, true)) for (launch in listOf(false, true)) {
            var active = true
            val guard = MobileOperationGuard(MobileUseConfig(allowForeground = main, allowAutoLaunch = launch)) { check(active) }
            guard.checkActive()
            assertEquals(main && launch, runCatching { guard.requireMainScreen() }.isSuccess)
            active = false
            assertTrue(runCatching { guard.requireMainScreen() }.isFailure)
            assertTrue(runCatching { guard.checkActive() }.isFailure)
        }
    }

    @Test
    fun emergencyStopCancelsWaitingBatchAndRejectsOldGeneration() = kotlinx.coroutines.runBlocking {
        val guard = MobileBatchGuard()
        val generation = guard.get()
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val actions = mutableListOf<Int>()
        val job = launch {
            guard.run(generation) {
                actions.add(1)
                waiting.complete(Unit)
                kotlinx.coroutines.delay(5000)
                actions.add(2)
            }
        }
        waiting.await()
        guard.stop()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(runCatching { guard.run(generation) { actions.add(3) } }.isFailure)
        guard.run(guard.get()) { actions.add(4) }
        assertEquals(listOf(1, 4), actions)
    }

    @Test
    fun lostControlAcknowledgementNeverReplaysAMutation() {
        fun send(cmd: String, response: JSONObject?): Result<MobileControlProtocol.FrameResponse> {
            val wire = java.io.ByteArrayOutputStream()
            val reply = java.io.ByteArrayOutputStream()
            if (response != null) java.io.DataOutputStream(reply).use {
                MobileControlProtocol.writeRequest(it, response)
                it.writeInt(0)
            }
            val result = runCatching {
                MobileControlProtocol.exchange(java.io.DataInputStream(reply.toByteArray().inputStream()),
                    java.io.DataOutputStream(wire), JSONObject().put("cmd", cmd))
            }
            assertTrue(wire.size() > 4)
            return result
        }
        for (cmd in listOf("tap", "key", "swipe", "node_action", "text_ascii", "type_unicode", "clipboard_write")) {
            assertTrue(send(cmd, null).exceptionOrNull() is MobileOutcomeUnknown)
            assertTrue(send(cmd, JSONObject().put("ok", false).put("error", "提交失败")).exceptionOrNull() is MobileOutcomeUnknown)
            assertFalse(send(cmd, JSONObject().put("ok", false).put("notExecuted", true)).getOrThrow().meta.getBoolean("ok"))
            assertTrue(send(cmd, JSONObject().put("ok", true)).getOrThrow().meta.getBoolean("ok"))
        }
        assertTrue(send("ui_tree", null).exceptionOrNull() is java.io.EOFException)
    }

    @Test
    fun residentBinderControlProtocolAndKeepRulesAreIntact() {
        // 1. 帧协议往返（纯元数据 + 二进制截屏载荷）
        val baos = java.io.ByteArrayOutputStream()
        val dos = java.io.DataOutputStream(baos)
        val req = JSONObject().put("cmd", "tap").put("x", 540).put("y", 1200).put("displayId", 0)
        com.galiais.agent.engine.mobile.MobileControlProtocol.writeRequest(dos, req)
        val reqIn = java.io.DataInputStream(java.io.ByteArrayInputStream(baos.toByteArray()))
        val reqLen = reqIn.readInt()
        val reqBuf = ByteArray(reqLen)
        reqIn.readFully(reqBuf)
        assertEquals("tap", JSONObject(String(reqBuf, Charsets.UTF_8)).getString("cmd"))

        val respOut = java.io.ByteArrayOutputStream()
        val rdos = java.io.DataOutputStream(respOut)
        val metaBytes = JSONObject().put("ok", true).put("width", 720).toString().toByteArray(Charsets.UTF_8)
        val bin = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        rdos.writeInt(metaBytes.size)
        rdos.write(metaBytes)
        rdos.writeInt(bin.size)
        rdos.write(bin)
        rdos.flush()
        val decoded = com.galiais.agent.engine.mobile.MobileControlProtocol.readResponse(
            java.io.DataInputStream(java.io.ByteArrayInputStream(respOut.toByteArray())),
        )
        assertTrue(decoded.meta.getBoolean("ok"))
        assertEquals(720, decoded.meta.getInt("width"))
        assertEquals(4, decoded.binary?.size)

        // 2. 非法超大帧保护
        val badOut = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(badOut).writeInt(com.galiais.agent.engine.mobile.MobileControlProtocol.MAX_FRAME_BYTES + 1)
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileControlProtocol.readResponse(
                java.io.DataInputStream(java.io.ByteArrayInputStream(badOut.toByteArray())),
            )
        }.isFailure)

        // 3. 节点解析与密码脱敏保留
        val arr = org.json.JSONArray().put(
            JSONObject()
                .put("index", 0)
                .put("text", "[REDACTED_PASSWORD]")
                .put("packageName", "com.example.app")
                .put("left", 10).put("top", 20).put("right", 210).put("bottom", 120)
                .put("editable", true).put("isPassword", true),
        )
        val parsed = com.galiais.agent.engine.mobile.MobileControlProtocol.parseUiNodes(arr)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].isPassword)
        assertEquals(110, parsed[0].centerX)
        assertEquals(70, parsed[0].centerY)

        // 4. 状态序列化 + R8 Keep 规则与非破坏性 UiAutomation 标志检查
        val status = MobileUseStatus(
            foreground = true, rootAvailable = true, activeBackend = MobileBackendKind.ROOT,
            controlDaemonConnected = true, controlDaemonSummary = "Root · 输入 · 截屏",
        )
        val stJson = status.toJson()
        assertTrue(stJson.getBoolean("controlDaemonConnected"))
        assertTrue(stJson.getString("controlDaemonSummary").contains("输入"))

        val repo = generateSequence(java.io.File(".").canonicalFile) { it.parentFile }
            .first { java.io.File(it, "app/proguard-rules.pro").isFile }
        val proguard = java.io.File(repo, "app/proguard-rules.pro").readText()
        assertTrue("R8 规则必须保护 MobileControlHost", proguard.contains("com.galiais.agent.engine.mobile.MobileControlHost"))
        val hostJava = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileControlHost.java").readText()
        assertTrue("UiAutomation 必须携带 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES", hostJava.contains("FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES"))
        assertTrue("UiAutomation 必须启用 FLAG_RETRIEVE_INTERACTIVE_WINDOWS 以读取多窗口与副屏", hostJava.contains("FLAG_RETRIEVE_INTERACTIVE_WINDOWS"))
        assertTrue("UiAutomation 必须启用 FLAG_REPORT_VIEW_IDS 以读取完整 resourceId", hostJava.contains("FLAG_REPORT_VIEW_IDS"))

        // 5. hintText/stateDescription 语义匹配与 batch 步骤校验
        val hintNode = UiTreeNode(
            index = 3, text = "", hintText = "搜索商品或店铺", stateDescription = "未选中",
            resourceId = "search_input", editable = true, left = 20, top = 80, right = 800, bottom = 160,
        )
        assertEquals(1, MobileUseLogic.findMatchingNodes(listOf(hintNode), text = "搜索商品").size)
        assertEquals(1, MobileUseLogic.findMatchingNodes(listOf(hintNode), hintText = "搜索商品或店铺").size)
        assertEquals("搜索商品或店铺", hintNode.toJson().getString("hintText"))
        assertEquals("未选中", hintNode.toJson().getString("stateDescription"))

        val validBatch = org.json.JSONArray()
            .put(JSONObject().put("action", "app").put("params", JSONObject().put("operation", "launch").put("name", "设置")))
            .put(JSONObject().put("action", "tap").put("params", JSONObject().put("text", "网络").put("waitMs", 3000)))
        val parsedBatch = com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateBatchSteps(validBatch)
        assertEquals(2, parsedBatch.size)
        assertEquals("app", parsedBatch[0].first)
        // 禁止嵌套 batch 与超长 steps
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateBatchSteps(
                org.json.JSONArray().put(JSONObject().put("action", "batch")),
            )
        }.isFailure)
        val tooMany = org.json.JSONArray().apply { repeat(16) { put(JSONObject().put("action", "key")) } }
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateBatchSteps(tooMany)
        }.isFailure)

        // 6. 新增高危操作策略校验（wifi_connect / contacts.delete / calendar_delete）
        val fullCfg = MobileUseConfig(
            enabled = true,
            safetyMode = MOBILE_SAFETY_UNRESTRICTED,
            allowForeground = true,
            allowContacts = true,
            allowCalendarAndMedia = true,
            allowDeviceControl = true,
            requireConfirmHighRisk = true,
        )
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(fullCfg, "contacts", "delete", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.requiresHighRiskConfirmation(fullCfg, "data", "calendar_delete", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.isHighRiskAction("device", "wifi_connect", true))
        assertTrue(com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.isHighRiskAction("device", "hotspot", true))

        // 7. 冷启动防误报回归：host 命令必须在校验 hostShell 前按需探测 Root/Shizuku，Application 在 Root 模式下须冷启动预探测
        val engineSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileUseEngine.kt").readText()
        val probePos = engineSrc.indexOf("ensurePrivilegedChannelProbed(liveConfig, waitForShizukuOnColdStart = true)")
        val hostReqPos = engineSrc.indexOf("computeStatus().hostShell.requireReady()")
        assertTrue(
            "独立副屏模式下 host 系统命令必须归入非屏幕域，避免在 allowForeground=false 时被屏幕守卫拦截",
            engineSrc.contains("""val isNonScreenDomain = act in setOf("host","""),
        )
        assertTrue("host 动作执行前必须先探测 Root/Shizuku，防止冷启动首次轮询误报未授权", probePos in 1 until hostReqPos)
        val appSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/GaliaisApplication.kt").readText()
        assertTrue("Root 模式冷启动须预触发 runtime.probeRoot()", appSrc.contains("runtime.probeRoot()"))
    }

    @Test
    fun bypassBuiltinGuardsUnlocksBuiltinRestrictionsWhilePreservingUserBlacklistAndEmergencyStop() {
        val raw = MobileUseConfig(
            enabled = true,
            allowForeground = false,
            allowHostShell = true,
            allowAutoLaunch = true,
            safetyMode = MOBILE_SAFETY_UNRESTRICTED,
            bypassBuiltinGuards = true,
            blockedPackages = listOf("com.user.custom.blocked"),
        )
        val roundtrip = MobileUseConfig.fromJson(raw.toJson().toString())
        assertTrue(roundtrip.bypassBuiltinGuards)
        assertEquals(listOf("com.user.custom.blocked"), roundtrip.blockedPackages)

        // 1. 默认开启内置硬限制；开启 bypassBuiltinGuards 后内置 1Password/锁屏与宿主命令黑名单放行，但用户自定义黑名单仍拦截
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.x8bit.bitwarden"))
        assertFalse(MobileUseLogic.isHardDeniedPackage("com.x8bit.bitwarden", roundtrip.blockedPackages, bypassBuiltinGuards = true))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.user.custom.blocked", roundtrip.blockedPackages, bypassBuiltinGuards = true))

        assertTrue(runCatching { MobileUseLogic.hostCommand(JSONObject().put("command", "reboot recovery")) }.isFailure)
        assertEquals("reboot recovery", MobileUseLogic.hostCommand(JSONObject().put("command", "reboot recovery"), bypassBuiltinGuards = true))

        // 2. 未知前台、敏感窗口、ContentProvider 敏感关键词在 bypassBuiltinGuards=true 时放行，用户黑名单仍受保护
        assertEquals(
            com.galiais.agent.engine.mobile.SensitiveReadDecision.ALLOW,
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.evaluateSensitiveRead(
                foregroundPackage = "",
                safetyMode = com.galiais.agent.engine.mobile.MOBILE_SAFETY_BALANCED,
                bypassBuiltinGuards = true,
            ),
        )
        assertTrue(
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.isUiWindowPackageAuthorized(
                packageName = "com.x8bit.bitwarden",
                safetyMode = MOBILE_SAFETY_STRICT,
                userBlockedPackages = roundtrip.blockedPackages,
                bypassBuiltinGuards = true,
            ),
        )
        assertFalse(
            com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.isUiWindowPackageAuthorized(
                packageName = "com.user.custom.blocked",
                safetyMode = MOBILE_SAFETY_UNRESTRICTED,
                userBlockedPackages = roundtrip.blockedPackages,
                bypassBuiltinGuards = true,
            ),
        )
        assertEquals(
            "content://com.android.settings/locksettings",
            com.galiais.agent.engine.mobile.MobileUsePhoneDataOps.validateContentUri(
                "content://com.android.settings/locksettings",
                roundtrip.blockedPackages,
                bypassBuiltinGuards = true,
            ),
        )
        assertTrue(runCatching {
            com.galiais.agent.engine.mobile.MobileUsePhoneDataOps.validateContentUri(
                "content://com.user.custom.blocked/items",
                roundtrip.blockedPackages,
                bypassBuiltinGuards = true,
            )
        }.isFailure)

        // 3. 解除内置硬限制后支持更高批量步数上限，且 MobileOperationGuard 在副屏下不再强拦主屏校验（急停仍生效）
        val twentySteps = org.json.JSONArray().apply { repeat(20) { put(JSONObject().put("action", "key")) } }
        assertEquals(20, com.galiais.agent.engine.mobile.MobileUseSecurityPolicy.validateBatchSteps(twentySteps, maxSteps = 60).size)
        var active = true
        val guard = MobileOperationGuard(roundtrip) { check(active) }
        guard.requireMainScreen()
        active = false
        assertTrue(runCatching { guard.requireMainScreen() }.isFailure)
    }

    @Test
    fun privilegeStabilityHardeningAndErrorDiagnosticsContractsHold() = kotlinx.coroutines.runBlocking {
        // 1. executeHost 在非零退出且 stdout 为空时必须填充明确 error（防插件误报「手机桥接通道未就绪」）
        val rootStatus = MobileUseStatus(
            foreground = false,
            displaySupported = true,
            allowHostShell = true,
            rootAvailable = true,
            activeBackend = MobileBackendKind.ROOT,
        )
        val timeoutRes = com.galiais.agent.engine.mobile.MobileUseExtraOps.executeHost(
            rootStatus.hostShell,
            JSONObject("""{"operation":"shell","command":"sleep 99"}"""),
        ) { _, _ -> com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput(124, "") }
        assertFalse(timeoutRes.getBoolean("ok"))
        assertEquals(124, timeoutRes.getInt("exitCode"))
        assertTrue(timeoutRes.getString("error").contains("超时"))

        val silentFailRes = com.galiais.agent.engine.mobile.MobileUseExtraOps.executeHost(
            rootStatus.hostShell,
            JSONObject("""{"operation":"shell","command":"false"}"""),
        ) { _, _ -> com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput(1, "") }
        assertFalse(silentFailRes.getBoolean("ok"))
        assertTrue(silentFailRes.getString("error").contains("退出码 1"))

        val okRes = com.galiais.agent.engine.mobile.MobileUseExtraOps.executeHost(
            rootStatus.hostShell,
            JSONObject("""{"operation":"shell","command":"id"}"""),
        ) { _, _ -> com.galiais.agent.engine.fs.RootFsDaemon.ExecOutput(0, "uid=0(root)") }
        assertTrue(okRes.getBoolean("ok"))
        assertFalse(okRes.has("error"))

        // 2. 通知使用权在「系统已开启但尚未绑定」时必须区分 rebinding 状态，不误报「尚未开启」
        val notifRebinding = MobileUseStatus(
            enabled = true,
            allowNotifications = true,
            notificationListenerEnabled = true,
            notificationListenerConnected = false,
        ).capabilitiesJson().getJSONObject("notifications")
        assertFalse(notifRebinding.getBoolean("ready"))
        assertEquals("rebinding", notifRebinding.getString("mode"))
        assertTrue(notifRebinding.getString("reason").contains("重新绑定"))

        // 3. Manifest、Root 常驻可中断执行、冷启动反向 RPC 订阅门控、Binder 存活检测与悬浮护栏防竞态回归校验
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".")
        val repo = if (java.io.File(cwd, "app/src/main/AndroidManifest.xml").isFile) cwd else cwd.parentFile ?: cwd
        val manifest = java.io.File(repo, "app/src/main/AndroidManifest.xml").readText()
        val a11yBlock = manifest.substringAfter("GaliaisAccessibilityService").substringBefore("</service>")
        val notifBlock = manifest.substringAfter("GaliaisNotificationListenerService").substringBefore("</service>")
        assertTrue("无障碍服务必须 android:exported=\"true\"（受 BIND_ACCESSIBILITY_SERVICE 保护）",
            a11yBlock.contains("""android:exported="true"""") && a11yBlock.contains("BIND_ACCESSIBILITY_SERVICE"))
        assertTrue("通知监听服务必须 android:exported=\"true\"（受 BIND_NOTIFICATION_LISTENER_SERVICE 保护）",
            notifBlock.contains("""android:exported="true"""") && notifBlock.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))

        val rootFsSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/fs/RootFsDaemon.kt").readText()
        assertTrue(rootFsSrc.contains("HANDSHAKE_TIMEOUT_MS"))
        assertTrue(rootFsSrc.contains("handle: CommandHandle? = null"))

        val engineSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileUseEngine.kt").readText()
        assertTrue(engineSrc.contains("ACCESS_RESTRICTED_SETTINGS allow"))
        assertTrue(engineSrc.contains("GaliaisNotificationListenerService.requestRebindIfEnabled"))
        assertTrue(engineSrc.contains("shizuku.status.collect"))
        assertTrue(engineSrc.contains("GaliaisAccessibilityService.connected.collect"))
        assertTrue(engineSrc.contains("GaliaisNotificationListenerService.connected.collect"))
        assertTrue(engineSrc.contains("verifyScreenTarget = false"))

        val runtimeClientSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/RuntimeClient.kt").readText()
        assertTrue(runtimeClientSrc.contains("primaryHubControlReady.first { it }"))
        assertTrue(runtimeClientSrc.contains("suspend fun awaitRootProbe"))

        val universalSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/UniversalAgentEngine.kt").readText()
        assertTrue(universalSrc.contains("runtime.markPrimaryHubControlSubscribed()"))

        val daemonSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileControlDaemon.kt").readText()
        assertTrue(daemonSrc.contains("isSocketHealthyLocked"))

        val overlaySrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/mobile/MobileUseOverlay.kt").readText()
        assertTrue(overlaySrc.contains("uiGeneration"))
    }
}
