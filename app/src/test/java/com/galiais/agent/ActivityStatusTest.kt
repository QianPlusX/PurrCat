package com.galiais.agent

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.classifyCommandRun
import com.galiais.agent.ui.formatTurnTraceStaticLabel
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.reasoningActivityLabel
import com.galiais.agent.ui.reasoningCompletedTitle
import com.galiais.agent.ui.turnActivityLabel
import org.junit.Assert.*
import org.junit.Test

class ActivityStatusTest {
    @Test fun hostActionsAreReadableInRestoredAndLiveActivity() {
        val old = com.galiais.agent.engine.PREVIOUS_NAMESPACE
        for (name in listOf("galiais_ctl", "${old}_ctl", "${old}_plugin_ctl.${old}_ctl", "galiais_plugin_ctl.galiais_ctl")) {
            val call = TimelineItem.ToolCall("host", name, """{"action":"mobileStatus"}""", null, ItemStatus.RUNNING)
            assertEquals("正在检查手机权限", label(call))
            assertEquals("正在检查控制服务", label(call.copy(input = """{"action":"hostHealth"}""")))
            val command = call.copy(input = """{"action":"mobileHost","params":{"operation":"shell","command":"private text"}}""")
            assertEquals("正在执行 Android 系统命令", label(command))
            assertFalse(label(command.copy(status = ItemStatus.FAILED))!!.contains("private text"))
        }
        val direct = TimelineItem.ToolCall("shell", "${old}_plugin_ctl.${old}_mobile_host",
            """{"operation":"logcat"}""", null, ItemStatus.RUNNING)
        assertEquals("正在读取系统日志", label(direct))
    }

    private fun label(vararg items: TimelineItem, running: Boolean = true, paused: Boolean = false, focus: String? = null): String? {
        val block = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("user", "Task")) + items, emptyMap(), running).last()
        return turnActivityLabel(block, focus, paused)
    }

    @Test fun summariesFollowTheLatestHeadingOrPlainParagraph() {
        assertEquals("Checking results", reasoningActivityLabel("**Inspecting files**\nFirst part\n\n## Checking results\nSecond part"))
        assertEquals("Reviewing the result", reasoningActivityLabel("Reading the input\n\nReviewing the result"))
        assertEquals("Reviewing README.md", reasoningActivityLabel("Reviewing `README.md`"))
        assertNull(reasoningActivityLabel("**Incomplete heading"))
        assertNull(reasoningActivityLabel(" \n "))
    }

    @Test fun aFinishedTrailingItemAndOldFocusDoNotHideAnActiveCommand() {
        val command = TimelineItem.CommandRun("command", "cat README.md", null, "", null, ItemStatus.RUNNING)
        val finished = TimelineItem.ToolCall("tool", "search", "{}", "Done", ItemStatus.COMPLETED)
        assertEquals("正在读取文件 · README.md", label(command, finished, focus = "Old plan focus"))
        assertEquals("正在运行命令 · npm test", label(command.copy(command = "npm test"), finished))
        assertEquals("正在读取文件 · README.md", label(command.copy(command = "/bin/bash -lc 'cat README.md'")))
        assertEquals("已发送 · 等待首个事件", label(focus = "正在处理…"))
        assertEquals("正在思考 · 42 tokens", label(focus = "正在思考 · 42 tokens"))
        assertEquals("正在运行命令 · 参数已省略", label(command.copy(command = "curl -u example:demo https://example.invalid")))
        assertEquals("等待响应 · 已完成 · README.md · 退出码 0",
            label(command.copy(status = ItemStatus.COMPLETED, exitCode = 0), focus = "工具进度 · 读取中"))
        assertTrue(label(command.copy(status = ItemStatus.COMPLETED), finished)!!.startsWith("等待响应 · 已完成"))
        assertEquals("等待响应 · 执行失败 · npm test · 退出码 1", label(command.copy(command = "npm test", status = ItemStatus.FAILED, exitCode = 1), focus = "等待模型响应…"))
        assertEquals("正在运行命令 · 参数已省略", label(command.copy(command = "curl -H 'Authorization: Bearer demo'")))
    }

    @Test fun currentActivitySupersedesReasoning() {
        val reasoning = TimelineItem.Reasoning("reason", "**Inspecting files**", streaming = true)
        assertEquals("Inspecting files", label(reasoning))
        assertEquals("正在编辑文件", label(reasoning, TimelineItem.FileEdit("edit", emptyList(), ItemStatus.RUNNING)))
        assertEquals("正在查看图片", label(reasoning, TimelineItem.ToolCall("image", "view_image", "{}", null, ItemStatus.RUNNING)))
        assertEquals("正在回复", label(reasoning, TimelineItem.AgentMessage("answer", "Reply", streaming = true, phase = "final_answer")))
    }

    @Test fun waitingAndCompletionOverrideStaleRunningItems() {
        val reasoning = TimelineItem.Reasoning("reason", "Checking files", streaming = true)
        assertEquals("等待确认", label(reasoning, paused = true))
        assertNull(label(reasoning, running = false))
        assertNull(label(reasoning, running = false, paused = true))
    }

    @Test fun completedPlainTextReasoningAndTraceHeadersShowMeaningfulSummaries() {
        assertEquals("Inspecting files", reasoningCompletedTitle("**Inspecting files**\nDetails"))
        assertEquals("先检查配置文件的默认参数", reasoningCompletedTitle("先检查配置文件的默认参数。然后比对线上返回值。"))
        assertEquals("Inspecting config.json", reasoningCompletedTitle("- Inspecting `config.json`\nMore lines"))
        assertNull(reasoningCompletedTitle("   "))

        val traceItems = listOf(
            TimelineItem.Reasoning("r1", "思考 1"),
            TimelineItem.CommandRun("c1", "grep -rnE foo src/ 2>/dev/null", null, "", 0, ItemStatus.COMPLETED),
            TimelineItem.Reasoning("r2", "思考 2"),
            TimelineItem.ToolCall("t1", "Read", "{}", "ok", ItemStatus.COMPLETED),
        )
        assertEquals("执行记录 · 思考 2 次 · 2 步操作 · 3分钟 31秒", formatTurnTraceStaticLabel(traceItems, 211_000L))
        assertEquals("执行记录 · 思考 · 12秒", formatTurnTraceStaticLabel(listOf(TimelineItem.Reasoning("r1", "ok")), 12_000L))
        assertEquals(ToolCallKind.SEARCH_CODE, classifyCommandRun(traceItems[1] as TimelineItem.CommandRun))
    }

    @Test fun streamingPlanAndRunningVisualToolInTraceStillReportLiveActivity() {
        val streamingPlan = TimelineItem.Plan("p1", "# Plan", streaming = true, status = ItemStatus.RUNNING)
        assertEquals("正在制定计划", label(streamingPlan))
        val visual = TimelineItem.ToolCall("v1", "show_widget", """{"title":"Chart","html":"<svg/>"}""", null, ItemStatus.RUNNING)
        assertEquals("正在生成可视化内容", label(visual))
    }
}
