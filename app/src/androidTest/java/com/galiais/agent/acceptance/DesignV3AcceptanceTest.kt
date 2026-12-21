package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.*
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesignV3AcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = true) {
                Column(Modifier.fillMaxSize().background(G.canvas).systemBarsPadding().padding(12.dp)) {
                    content()
                }
            }
        }
    }

    @Test fun copyWaitsForTheWriteAndCanRetryFailureWithoutDoubleSubmission() {
        val finish = CompletableDeferred<Unit>()
        var writes = 0
        show {
            SolCopyAction("复制命令") {
                writes++
                if (writes == 1) {
                    finish.await()
                    error("test write failure")
                }
            }
        }
        compose.onNodeWithText("复制命令").performClick()
        compose.onNodeWithText("正在复制").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, writes); finish.complete(Unit) }
        compose.onNodeWithText("复制失败，重试").assertIsEnabled().performTouchInput { click() }
        compose.onNodeWithText("已复制").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(SolFeedbackSpec.CopyConfirmationMs + 100)
        compose.onNodeWithText("复制命令").assertIsEnabled()
        compose.runOnIdle { assertEquals(2, writes) }
    }

    @Test fun adjacentCompactActionsKeepSeparateTargetsAtTheirSharedEdge() {
        val events = mutableListOf<Int>()
        show {
            Row {
                SolIconButton(GaliaisIcons.Add, "左侧", { events += 1 }, size = SolSize.Xs)
                SolIconButton(GaliaisIcons.Close, "右侧", { events += 2 }, size = SolSize.Sm)
                SolButton("存", { events += 3 }, size = SolSize.Xs)
            }
            SolCheckbox(false, { events += 4 }, Modifier.testTag("box"))
            SolRadio(false, { events += 5 }, Modifier.testTag("radio"))
            SolSwitch(false, { events += 6 }, Modifier.testTag("switch"))
        }
        val first = compose.onNodeWithContentDescription("左侧")
        val next = compose.onNodeWithContentDescription("右侧")
        val last = compose.onNodeWithText("存")
        first.assertWidthIsAtLeast(SolTouchTargets.MicroIconButtonSize).assertHeightIsAtLeast(SolTouchTargets.MicroIconButtonSize)
        next.assertWidthIsAtLeast(SolTouchTargets.SmallIconButtonSize).assertHeightIsAtLeast(SolTouchTargets.SmallIconButtonSize)
        last.assertHeightIsAtLeast(SolSize.Xs.minHeight)
        compose.onNodeWithTag("box").assertWidthIsAtLeast(SolControlSpec.ChoiceTouchSize).assertHeightIsAtLeast(SolControlSpec.ChoiceTouchSize)
        compose.onNodeWithTag("radio").assertWidthIsAtLeast(SolControlSpec.ChoiceTouchSize).assertHeightIsAtLeast(SolControlSpec.ChoiceTouchSize)
        compose.onNodeWithTag("switch").assertWidthIsAtLeast(SolControlSpec.SwitchWidth).assertHeightIsAtLeast(SolControlSpec.SwitchTouchHeight)
        assertTrue(first.fetchSemanticsNode().boundsInRoot.right <= next.fetchSemanticsNode().boundsInRoot.left)
        first.performTouchInput { click(Offset(width - 2f, centerY)) }
        next.performTouchInput { click(Offset(2f, centerY)) }
        last.performTouchInput { click(Offset(centerX, 2f)) }
        compose.runOnIdle { assertEquals(listOf(1, 2, 3), events) }
    }

    @Test fun searchIconFocusAndClearLeaveHeightAndNextRowUnchanged() {
        var value by mutableStateOf("")
        show {
            SolSearchField(value, { value = it }, "搜索文件", Modifier.testTag("search"))
            SolText("搜索结果", SolTextRole.Title)
        }
        val field = compose.onNode(hasSetTextAction())
        val search = compose.onNodeWithTag("search")
        fun bounds() = search.fetchSemanticsNode().boundsInRoot to compose.onNodeWithText("搜索结果").fetchSemanticsNode().boundsInRoot
        val initial = bounds()
        search.assertHeightIsAtLeast(SolControlSpec.SearchMinHeight).performTouchInput { click(Offset(12f, centerY)) }
        field.assertIsFocused().performTextInput("文件")
        assertEquals(initial, bounds())
        compose.onNodeWithContentDescription("清除搜索").assertWidthIsAtLeast(SolTouchTargets.MicroIconButtonSize).performTouchInput { click() }
        field.assertIsFocused()
        assertEquals(initial, bounds())
        compose.runOnIdle { assertEquals("", value) }
    }

    @Test fun menuReachesLastCategoryAndPreviewResetRestoresTheOriginalWidth() {
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = true) {
                SolComponentGallery(ThemeConfig(), {})
            }
        }
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onNodeWithContentDescription("全部分类").performClick()
        compose.onNode(hasText("智能体") and button).performScrollTo().performClick()
        compose.onNode(hasText("智能体") and isSelectable()).assertIsSelected().assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("审批卡片")
        compose.onNode(hasText("审批卡片") and button).performClick()
        val sample = compose.onNodeWithTag("sample:sol-approval-frame")
        val original = sample.fetchSemanticsNode().boundsInRoot.width
        compose.onNodeWithText("窄屏预览").performClick().assertIsOn()
        assertTrue(original > sample.fetchSemanticsNode().boundsInRoot.width)
        compose.onNodeWithText("大字").performClick()
        compose.onNodeWithText("2.0 倍").performClick().assertIsSelected()
        for (label in listOf("允许", "拒绝")) {
            compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed().assertWidthIsAtLeast(24.dp)
        }
        compose.onNodeWithText("重置预览").performClick()
        compose.onNodeWithText("大字").assertIsOff()
        compose.onNodeWithText("窄屏预览").assertIsOff()
        assertEquals(original, sample.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @Test fun metersAndLinearProgressDistinguishUnknownValuesAndRespectRtl() {
        show {
            SolMeter(Float.NaN, label = "请求用量")
            SolMeter(Float.POSITIVE_INFINITY, style = SolMeterStyle.Ring)
            SolMeter(0f, label = "实际零值")
            SolMeter(1f, valueText = "100%", style = SolMeterStyle.Ring)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                SolLinearProgress(0.25f, Modifier.testTag("rtl"), color = Color.Black, trackColor = Color.White, height = 12.dp)
            }
        }
        val key = SemanticsProperties.ProgressBarRangeInfo
        compose.onAllNodes(SemanticsMatcher.expectValue(key, ProgressBarRangeInfo.Indeterminate), true).assertCountEquals(2)
        for (v in listOf(0f, 1f)) compose.onNode(SemanticsMatcher.expectValue(key, ProgressBarRangeInfo(v, 0f..1f)), true).assertIsDisplayed()
        val image = compose.onNodeWithTag("rtl").captureToImage().asAndroidBitmap()
        assertEquals(android.graphics.Color.WHITE, image.getPixel(image.width / 8, image.height / 2))
        assertEquals(android.graphics.Color.BLACK, image.getPixel(image.width * 7 / 8, image.height / 2))
    }

    @Test fun logicalNavigationMirrorsButPhysicalKeysAndExpandedChevronsDoNot() {
        show {
            for (direction in LayoutDirection.entries) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Row(Modifier.background(Color.White)) {
                        Icon(GaliaisIcons.ChevronRight, null, Modifier.testTag("next:$direction").size(40.dp), tint = Color.Black)
                        Icon(GaliaisIcons.ArrowBack, null, Modifier.testTag("back:$direction").size(40.dp), tint = Color.Black)
                        Icon(GaliaisIcons.ArrowRight, null, Modifier.testTag("key:$direction").size(40.dp), tint = Color.Black)
                        AnimatedChevron(true, tint = Color.Black, size = 40.dp, modifier = Modifier.testTag("open:$direction"))
                    }
                }
            }
        }
        fun image(id: String, dir: LayoutDirection): Bitmap =
            compose.onNodeWithTag("$id:$dir").captureToImage().asAndroidBitmap()
        for (name in listOf("next", "back", "key", "open")) {
            val left = image(name, LayoutDirection.Ltr)
            val right = image(name, LayoutDirection.Rtl)
            val mirror = name == "next" || name == "back"
            var different = 0
            var dark = 0
            for (y in 0 until left.height) for (x in 0 until left.width) {
                val a = android.graphics.Color.red(left.getPixel(x, y)) < 128
                val b = android.graphics.Color.red(right.getPixel(if (mirror) right.width - x - 1 else x, y)) < 128
                if (a) dark++
                if (a != b) different++
            }
            assertTrue("$name dark=$dark difference=$different", dark > 100 && different < dark / 12)
        }
    }

    @Test fun pluginReadoutsNeverInventZeroForMissingValuesOrInvalidLimits() {
        var node by mutableStateOf(JSONObject().put("type", "progress"))
        show { PluginSduiNode(node, remember { mutableStateMapOf() }, {}) }
        val key = SemanticsProperties.ProgressBarRangeInfo
        for (type in listOf("progress", "meter")) {
            val missing = JSONObject().put("type", type)
            val invalid = JSONObject().put("type", type).put("value", "unknown")
            val cases = mutableListOf(missing, invalid)
            if (type == "meter") cases += JSONObject().put("type", type).put("value", 5).put("max", 0)
            for (sample in cases) {
                compose.runOnUiThread { node = sample }
                compose.onNodeWithText("未知").assertIsDisplayed()
                compose.onNode(SemanticsMatcher.expectValue(key, ProgressBarRangeInfo.Indeterminate), true).assertIsDisplayed()
            }
            compose.runOnUiThread { node = JSONObject().put("type", type).put("value", 0) }
            compose.onNodeWithText("0%").assertIsDisplayed()
            compose.onNode(SemanticsMatcher.expectValue(key, ProgressBarRangeInfo(0f, 0f..1f)), true).assertIsDisplayed()
        }
    }

    @Test fun labelsCardActionsKeyboardHintsAvatarsAndNoticesRetainTheirMeaning() {
        var id by mutableStateOf("sol-tokens")
        show { SolComponentSample(id) }
        fun sample(next: String) = compose.runOnUiThread { id = next }
        for (label in listOf("常规", "强调", "成功", "警告", "危险", "信息")) {
            compose.onNodeWithText(label).assertIsDisplayed().assertHasNoClickAction()
        }
        sample("sol-card")
        compose.onNodeWithText("已同步").assertIsDisplayed()
        compose.onNodeWithText("查看详情").performClick()
        compose.onNodeWithText("共更新 12 行").assertIsDisplayed()
        sample("sol-kbd")
        compose.onNodeWithText("Ctrl + K").assertIsDisplayed().assertHasNoClickAction()
        sample("sol-callout")
        compose.onNodeWithText("存储空间不足").assertIsDisplayed()
        compose.onNodeWithText("请清理临时文件后重试。").assertIsDisplayed()
        sample("sol-single-line-text")
        compose.onNodeWithText("12,468", substring = true).assertIsDisplayed().assertWidthIsAtLeast(120.dp)
        sample("sol-avatar")
        compose.onNodeWithContentDescription("设计").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "在线"))
        compose.onNodeWithContentDescription("发布").assertDoesNotExist()
        compose.onNodeWithText("+1").assertIsDisplayed()
        sample("sol-scroll-edge-fade")
        compose.onNodeWithText("第 8 条记录").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("第 1 条记录").performScrollTo().assertIsDisplayed()
    }

    @Test fun taskAndWaterfallSelectionDeliverTheRightObjectAndStatus() {
        val events = mutableListOf<String>()
        show {
            SolTaskRow("检查依赖", SolStatusKind.Running, progress = 0.6f, meta = "3 / 5", onClick = { events += "task" })
            SolTraceWaterfall(listOf(
                SolTraceSpan("root", "构建", 0, 1200),
                SolTraceSpan("step", "编译", 300, 500, depth = 1, status = SolStatusKind.Failed),
            ), onSelectSpan = { events += it.id })
        }
        val key = SemanticsProperties.StateDescription
        compose.onNodeWithText("检查依赖").assert(SemanticsMatcher.expectValue(key, "进行中")).performClick()
        compose.onNodeWithText("编译").assert(SemanticsMatcher.expectValue(key, "失败")).performClick()
        compose.onNodeWithText("构建").performClick()
        compose.runOnIdle { assertEquals(listOf("task", "step", "root"), events) }
    }

    @Test fun voiceOrbGridAndPaginationExposeStateChangesWithoutMotion() {
        var listening by mutableStateOf(true)
        show {
            Row {
                SolFluidOrb(if (listening) SolOrbPhase.Thinking else SolOrbPhase.Idle, Modifier.testTag("orb"))
                SolVoiceRing(if (listening) SolOrbPhase.Listening else SolOrbPhase.Speaking, 0.5f, Modifier.testTag("voice"))
            }
            SolGridReveal(if (listening) 0.5f else 1f, Modifier.testTag("grid")) {
                Box(Modifier.size(64.dp).background(Color.Blue))
            }
            SolGooeyIndicator(5, if (listening) 1f else 4f, Modifier.testTag("page"))
        }
        fun checkStates(orb: String, voice: String, page: Int, progress: Float) {
            for ((id, state) in listOf("orb" to orb, "voice" to voice, "page" to "第 $page 页，共 5 页")) {
                compose.onNodeWithTag(id).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state))
            }
            compose.onNodeWithTag("grid").assert(SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(progress, 0f..1f),
            ))
        }
        checkStates("思考中", "聆听中", 2, 0.5f)
        compose.runOnUiThread { listening = false }
        checkStates("待机", "说话中", 5, 1f)
    }

    @Test fun reducedMotionFreezesEffectsAndSoundRequiresAnExplicitChoice() {
        var enabled by mutableStateOf(false)
        var soundChecks = 0
        show {
            assertFalse(LocalSolSoundEnabled.current)
            val sound = remember { SolSoundKit { soundChecks++; false } }
            SolButton("检查静音", { sound.play(SolSoundCue.Confirm) })
            Column(Modifier.testTag("effects").fillMaxWidth().background(Color.White)) {
                Box(Modifier.fillMaxWidth().height(50.dp).solBorderBeam(enabled, color = Color.Red))
                Box(Modifier.fillMaxWidth().height(50.dp).solLiquidSheen(enabled, color = Color.Blue))
                SolSkeleton(Modifier.fillMaxWidth().height(24.dp))
            }
            SolComponentSample("sol-ai-effect-policy")
        }
        compose.onNodeWithText("检查静音").performClick()
        compose.runOnIdle { assertEquals(1, soundChecks) }
        compose.onNodeWithText("等待响应 · 2 秒").assertIsDisplayed()
        fun pixels(): Bitmap = compose.onNodeWithTag("effects").captureToImage().asAndroidBitmap()
        val before = pixels()
        compose.runOnUiThread { enabled = true }
        val active = pixels()
        val h = active.height * 50 / 124
        for (row in listOf(0, h)) {
            val bounds = listOf(before, active).map { Bitmap.createBitmap(it, 0, row, it.width, h) }
            assertFalse(bounds.first().sameAs(bounds.last()))
        }
        assertNotEquals(android.graphics.Color.WHITE, active.getPixel(active.width / 2, active.height - 12))
        compose.mainClock.advanceTimeBy(700)
        assertTrue(active.sameAs(pixels()))
    }
}
