package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.newId
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.InWindowModalHost
import com.galiais.agent.ui.MaintenanceBoard
import com.galiais.agent.ui.MaintenanceEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MaintenanceEditorTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private fun field(tag: String) = compose.onNodeWithTag("maintenance-$tag")
    private fun toggleLimit(tag: String) = field("$tag-unlimited").performScrollTo().assertIsDisplayed().performClick()
    private fun click(label: String) = compose.onNodeWithText(label).assertIsDisplayed().performClick()
    private fun selectInForm(label: String) = compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()

    private fun editor(densityDpi: Int = 480, fontScale: Float = 1f, repairs: Int = 0, verify: () -> Unit) {
        check(app.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val plan = MaintenancePlan(target = "/repo", file = "config.json", repairs = repairs)
        IsolatedTestDisplay(densityDpi = densityDpi).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                        GaliaisTheme(dark = true, reducedMotion = true) {
                            InWindowModalHost { MaintenanceEditor(app, plan, "/repo") {} }
                        }
                    }
                }
            }
            awaitLabel("预览计划")
            verify()
        }
    }

    @Test fun documentLinksStayLocalUntilTheUserSpecifiesAPublicRepository() = editor {
        selectInForm("文档链接")
        compose.onAllNodesWithText("允许自动修复").assertCountEquals(0)
        click("预览计划")
        compose.onNodeWithText("仅本地运行", substring = true).assertExists()
        click("返回编辑")
        compose.onNodeWithText("GitHub 公开仓库，可留空").performTextReplacement("org/repo")
        field("lookback").performTextReplacement("0")
        compose.onNodeWithText("预览计划").assertIsNotEnabled()
        field("lookback").performTextReplacement("39")
        click("预览计划")
        compose.onNodeWithText("首次回看 39 天", substring = true).assertExists()
        click("返回编辑")
        selectInForm("项目文件")
        compose.onNodeWithText("允许自动修复").assertExists()
        field("lookback").assertDoesNotExist()
    }

    @Test fun testsAreOptInAndRequireAnIndependentFile() = editor {
        selectInForm("项目回归测试")
        compose.onNodeWithText("只读试跑").assertDoesNotExist()
        compose.onNodeWithText("测试文件相对路径").performScrollTo().performTextReplacement("../test.cjs")
        click("预览计划")
        awaitLabel("请指定独立的 .cjs 或 .mjs 测试文件")
        compose.onNodeWithText("运行一次测试").assertDoesNotExist()
        selectInForm("文档链接")
        compose.onNodeWithText("测试文件相对路径").assertDoesNotExist()
        selectInForm("项目文件")
        compose.onNodeWithText("测试文件相对路径").assertDoesNotExist()
        compose.onNodeWithText("只读试跑").assertExists()
    }

    @Test fun customValuesSurvivePreviewAndOnlyValidNumbersCanRun() = editor {
        field("interval").performTextReplacement("37")
        selectInForm("分钟")
        field("days").performTextReplacement("43")
        selectInForm("允许自动修复")
        field("rounds").performTextReplacement("8")
        field("timeout").performTextReplacement("137")
        click("预览计划")
        for (value in listOf("每 37 分钟", "有效期 43 天", "每天最多 8 轮", "限时 137 分钟")) {
            compose.onNodeWithText(value, substring = true).assertExists()
        }
        click("返回编辑")
        field("interval").assertTextContains("37")
        field("days").assertTextContains("43")
        selectInForm("允许自动修复")
        selectInForm("允许自动修复")
        field("rounds").assertTextContains("8")
        field("timeout").assertTextContains("137")
        for ((tag, bad) in listOf("interval" to "0", "days" to "", "rounds" to "-1", "timeout" to "2147483648")) {
            field(tag).performTextReplacement(bad)
            compose.onNodeWithText("预览计划").assertIsNotEnabled()
            compose.onNodeWithText("只读试跑").assertIsNotEnabled()
            field(tag).performTextReplacement("11")
        }
        compose.onNodeWithText("预览计划").assertIsEnabled()
    }

    private fun awaitLabel(label: String) {
        compose.waitUntil(8_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun board(verify: ProtocolFixture.() -> Unit) {
        check(app.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val before = snapshot.value
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                display.activity.setContent {
                    GaliaisTheme(dark = true, reducedMotion = true) {
                        InWindowModalHost { Column { MaintenanceBoard(app, "/repo", {}, {}) } }
                    }
                }
            }
            try {
                awaitLabel("新建计划")
                rpc.verify()
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    rpc.close()
                    snapshot.value = before
                }
            }
        }
    }

    private fun ProtocolFixture.answer(method: String, result: JSONObject, index: Int = 0) {
        compose.waitUntil(5_000) { sent(method).size > index }
        complete(sent(method)[index], result)
    }

    @Test fun usagePlanReopensWithItsUnitExpiryAndExactThreshold() = board {
        val manager = app.conversations.maintenance
        val existing = manager.plans.value.map { it.plan.id }.toSet()
        fun added() = manager.plans.value.singleOrNull { it.plan.id !in existing }
        try {
            click("新建计划")
            selectInForm("用量账本")
            field("interval").performTextReplacement("37")
            selectInForm("分钟")
            field("days").performTextReplacement("43")
            field("amount").performTextReplacement("0.0000001")
            compose.onNodeWithText("预览计划").assertIsNotEnabled()
            field("amount").performTextReplacement("0.000001")
            click("预览计划")
            compose.onNodeWithText("超过 0.000001 美元", substring = true).assertExists()
            click("确认启用")
            answer("maintenance/usage", jsonOf("micros" to 0, "unknown" to 0, "requests" to 1))
            awaitLabel("暂停并撤权")
            val saved = checkNotNull(added()).plan
            assertEquals(1L, saved.dailyLimitMicros)
            assertEquals(37 * 60_000L, saved.intervalMillis)
            assertEquals(43, saved.validityDays)
            click("暂停并撤权")
            awaitLabel("编辑并启用")
            click("编辑并启用")
            field("interval").assertTextContains("37")
            field("interval").assertTextContains("分钟")
            field("days").assertTextContains("43")
            field("amount").assertTextContains("0.000001")
            selectInForm("项目文件")
            selectInForm("允许自动修复")
            field("amount").assertTextContains("").assertIsNotEnabled()
            field("amount-unlimited").assertIsOn()
            toggleLimit("amount")
            field("amount").performTextReplacement("1.02")
            selectInForm("用量账本")
            field("amount").assertTextContains("0.000001")
            selectInForm("项目文件")
            selectInForm("允许自动修复")
            field("amount").assertTextContains("1.02")
        } finally {
            added()?.let { state ->
                inst.runOnMainSync { manager.pause(state.plan.id) }
                compose.waitUntil(8_000) { added()?.enabled == false && state.plan.id !in manager.running.value }
                runBlocking(Dispatchers.Main) { manager.erase(state.plan.id) }
            }
        }
    }

    @Test fun projectBudgetReopensAndDistinguishesZeroFromNoLimit() = board {
        val project = newId()
        val response = jsonOf("project" to project)
        val repo = app.conversations
        fun policy() = runBlocking { repo.agentStore.spending(repo.orchestrationEnv, project).policy }
        fun open(index: Int) {
            click("预算")
            answer("maintenance/resources", response, index)
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("maintenance-budget-rounds-unlimited") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            if (index == 0) {
                field("budget-rounds-unlimited").assertIsOn()
                field("budget-amount-unlimited").assertIsOn()
                field("budget-rounds").assertIsNotEnabled()
                toggleLimit("budget-rounds")
                toggleLimit("budget-amount")
            }
            field("budget-rounds").assertIsEnabled()
        }
        fun save(index: Int) {
            click("保存")
            answer("maintenance/resources", response, index)
            compose.waitUntil(5_000) { compose.onAllNodesWithText("项目预算").fetchSemanticsNodes().isEmpty() }
        }
        open(0)
        field("budget-rounds").performTextReplacement("12123")
        field("budget-amount").performTextReplacement("1e999")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        field("budget-amount").performTextReplacement("0.000001")
        save(1)
        assertEquals(ProjectBudget(12123, 1L), policy())
        open(2)
        field("budget-rounds").assertTextContains("12123")
        field("budget-amount").assertTextContains("0.000001")
        field("budget-rounds").performTextReplacement("0")
        field("budget-amount").performTextClearance()
        save(3)
        assertEquals(ProjectBudget(0), policy())
        open(4)
        field("budget-rounds").performTextClearance()
        save(5)
        assertEquals(ProjectBudget(), policy())
        click("预算")
        answer("maintenance/resources", response, 6)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("maintenance-budget-rounds-unlimited") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        toggleLimit("budget-rounds")
        field("budget-rounds").performTextReplacement("0")
        toggleLimit("budget-rounds")
        field("budget-rounds").assertIsNotEnabled()
        toggleLimit("budget-amount")
        field("budget-amount").performTextReplacement("1")
        toggleLimit("budget-amount")
        save(7)
        assertEquals(ProjectBudget(), policy())
    }

    @Test fun advancedLimitsRestoreDraftValuesAndPreviewTheActualPolicy() = editor(densityDpi = 576, fontScale = 1.3f, repairs = 2) {
        for ((tag, value) in listOf("days" to "77", "rounds" to "18", "timeout" to "234")) {
            field(tag).performScrollTo().performTextReplacement(value)
            toggleLimit(tag)
            field(tag).assertIsNotEnabled()
            toggleLimit(tag)
            field(tag).assertIsEnabled().assertTextContains(value)
            toggleLimit(tag)
        }
        selectInForm("高级设置")
        selectInForm("限定自动巡检时段")
        field("start").performScrollTo().performTextReplacement("2230")
        field("end").performTextReplacement("2230")
        compose.onNodeWithText("预览计划").assertIsNotEnabled()
        field("end").performTextReplacement("0600")
        field("retry").performScrollTo().performTextReplacement("11")
        field("retries-unlimited").assertIsOn()
        toggleLimit("retries")
        field("retries").performTextReplacement("4")
        toggleLimit("recheck")
        selectInForm("恢复时提醒")
        click("预览计划")
        for (text in listOf("有效期不限", "每日修复轮次不限", "单次修复时限不限", "22:30 至次日 06:00",
            "每周期最多 4 次", "首次 11 分钟", "恢复时提醒", "期限不限")) {
            compose.onNodeWithText(text, substring = true).assertExists()
        }
        click("返回编辑")
        toggleLimit("days")
        field("days").assertTextContains("77")
        field("rounds-unlimited").assertIsOn()
        field("timeout-unlimited").assertIsOn()
    }

    @Test fun unlimitedAlertAndIssueHistoryStayIndependent() = editor {
        selectInForm("用量账本")
        toggleLimit("amount")
        click("预览计划")
        compose.onNodeWithText("告警金额不限", substring = true).assertExists()
        click("返回编辑")
        selectInForm("文档链接")
        compose.onNodeWithText("GitHub 公开仓库，可留空").performTextReplacement("org/project")
        field("lookback-unlimited").assertIsOff()
        toggleLimit("lookback")
        click("预览计划")
        compose.onNodeWithText("首次回看不限", substring = true).assertExists()
        compose.onNodeWithText("告警金额不限", substring = true).assertDoesNotExist()
    }

    private fun capture(name: String) {
        val node = compose.onNode(isRoot() and hasAnyDescendant(hasText("预览计划")))
        val bitmap = node.captureToImage().asAndroidBitmap()
        val buffer = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
        DeviceEvidence.write("maintenance-$name.png", buffer.toByteArray(), "image/png")
    }

    @Test fun largeTextKeepsRepairInputsAndActionsReachable() = editor(densityDpi = 576, fontScale = 1.3f, repairs = 1) {
        field("interval").performScrollTo().assertIsDisplayed()
        capture("editor")
        field("rounds").performScrollTo().assertIsDisplayed()
        field("timeout").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("只读试跑").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("预览计划").assertIsDisplayed().assertIsEnabled()
        capture("repair")
    }
}
