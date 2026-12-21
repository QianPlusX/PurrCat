package com.galiais.agent

import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.PermissionOption
import com.galiais.agent.engine.PlanStep
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.computeStats
import com.galiais.agent.engine.isAcpMetaToolTitle
import com.galiais.agent.engine.normalizeAcpMetaToolName
import com.galiais.agent.engine.parseElicitationSchema
import com.galiais.agent.engine.parseRecommendedLabel
import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.approvalScopeOptions
import com.galiais.agent.ui.isFailedExecution
import com.galiais.agent.ui.describeToolCall
import com.galiais.agent.ui.extractTaskListMarker
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.hasPendingTracePlan
import com.galiais.agent.ui.isTracePlanActionable
import com.galiais.agent.ui.parseFileLinkTarget
import com.galiais.agent.ui.traceExpandedByDefault
import org.commonmark.node.BulletList
import org.commonmark.node.ListItem
import org.commonmark.parser.Parser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInteractionSuiteTest {

    @Test
    fun executionDetailsIdentifyFailedCommandsAndTools() {
        val success = TimelineItem.CommandRun("a", "cmd", null, "", 0, ItemStatus.COMPLETED)
        val nonZero = success.copy(id = "b", exitCode = 7)
        val failed = success.copy(id = "c", exitCode = null, status = ItemStatus.FAILED)
        val denied = nonZero.copy(id = "d", status = ItemStatus.DECLINED)
        val tool = TimelineItem.ToolCall("e", "read", "", null, ItemStatus.FAILED)
        assertFalse(success.isFailedExecution())
        assertFalse(denied.isFailedExecution())
        assertTrue(nonZero.isFailedExecution())
        assertTrue(failed.isFailedExecution())
        assertTrue(tool.isFailedExecution())
    }

    @Test
    fun approvalScopePreviewPreservesCompletePrefixAndHostname() {
        val prefix = listOf("git", "-C", "/workspace/a project with spaces", "status")
        val host = "preview-api.internal.example.org"
        val request = PendingRequest.CommandApproval(EngineKind.CODEX, "r", null, "git status", "/workspace", null,
            proposedExecPolicy = prefix, networkHost = host, allowNetworkAmendment = true)
        val options = approvalScopeOptions(request)
        assertEquals(Decision.AllowForSession, options.first().decision)
        val command = options.single { (it.decision as? Decision.AllowWithRule)?.execPolicy == prefix }
        assertTrue(command.detail.contains(org.json.JSONArray(prefix).toString()))
        val network = options.single { (it.decision as? Decision.AllowWithRule)?.networkHost == host }
        assertTrue(network.detail.endsWith(host))
        assertEquals(1, approvalScopeOptions(request.copy(proposedExecPolicy = emptyList(), allowNetworkAmendment = false)).size)
    }

    @Test
    fun persistentToolOptionsKeepTheEngineDecisionIntact() {
        val options = listOf(PermissionOption("once", "仅此操作", "allow_once"), PermissionOption("always", "允许读取此目录", "allow_always"))
        val request = PendingRequest.ToolApproval(EngineKind.of("antigravity"), "r", null, "read", JSONObject(), null, emptyList(),
            permissionOptions = options)
        val scope = approvalScopeOptions(request).single()
        assertTrue(scope.detail.contains(options.last().name))
        assertEquals(Decision.Answers(mapOf("optionId" to listOf("always"))), scope.decision)
        val rules = """[{"type":"addRules","destination":"session","rules":[{"toolName":"Read","ruleContent":"src/**"}]}]"""
        val claude = request.copy(engine = EngineKind.CLAUDE, permissionOptions = emptyList(), claudeSuggestionsJson = rules)
        val suggested = approvalScopeOptions(claude).single()
        assertTrue(suggested.detail.contains("src/**"))
        assertEquals(Decision.AllowWithRule(claudePermissionsJson = rules), suggested.decision)
        assertTrue(approvalScopeOptions(claude.copy(suppressAlwaysAllowRule = true)).isEmpty())
    }

    @Test
    fun `plan step stats treats skipped as settled terminal state`() {
        val steps = listOf(
            PlanStep("分析现状", "done"),
            PlanStep("编写计划", "completed"),
            PlanStep("执行测试", "skipped"),
            PlanStep("清理环境", "completed"),
        )
        val stats = steps.computeStats()
        assertEquals(4, stats.total)
        assertEquals(3, stats.completed)
        assertEquals(1, stats.skipped)
        assertEquals(4, stats.settled)
        assertTrue(stats.allSettled)
        assertEquals(1.0f, stats.progress, 0.001f)

        val withFailure = steps + PlanStep("发布版本", "failed")
        val failStats = withFailure.computeStats()
        assertFalse(failStats.allSettled)
        assertEquals(1, failStats.failed)
    }

    @Test
    fun `parseRecommendedLabel strips tag cleanly while flagging recommendation`() {
        val (label1, rec1) = parseRecommendedLabel("(Recommended) Markdown 优先方案")
        assertTrue(rec1)
        assertEquals("Markdown 优先方案", label1)

        val (label2, rec2) = parseRecommendedLabel("标准模式 (Recommended)")
        assertTrue(rec2)
        assertEquals("标准模式", label2)

        val (label3, rec3) = parseRecommendedLabel("纯文本模式")
        assertFalse(rec3)
        assertEquals("纯文本模式", label3)
    }

    @Test
    fun `parseElicitationSchema supports nullable multi_enum oneOf descriptions and string_array`() {
        val raw = JSONObject(
            """
            {
              "requestedSchema": {
                "type": "object",
                "required": ["features", "mode"],
                "properties": {
                  "features": {
                    "title": "启用哪些能力",
                    "anyOf": [
                      {
                        "type": "array",
                        "items": {
                          "oneOf": [
                            {"const": "plan", "title": "(Recommended) 计划卡片", "description": "展示实施计划与审批按钮"},
                            {"const": "steps", "title": "实时步骤清单", "description": "跟踪任务进度"}
                          ]
                        }
                      },
                      {"type": "null"}
                    ],
                    "default": ["plan"]
                  },
                  "mode": {
                    "title": "部署策略",
                    "type": ["string", "null"],
                    "oneOf": [
                      {"const": "canary", "title": "灰度发布 (Recommended)", "description": "先放量 10%"},
                      {"const": "full", "title": "全量发布"}
                    ]
                  },
                  "tags": {
                    "title": "附加标签",
                    "type": "array",
                    "items": {"type": "string"}
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val fields = parseElicitationSchema(raw)
        assertEquals(3, fields.size)

        val features = fields.first { it.name == "features" }
        assertEquals("multi_enum", features.type)
        assertTrue(features.required)
        assertEquals(listOf("plan", "steps"), features.enumValues)
        assertEquals(listOf("(Recommended) 计划卡片", "实时步骤清单"), features.enumNames)
        assertEquals(listOf("展示实施计划与审批按钮", "跟踪任务进度"), features.enumDescriptions)
        assertEquals(listOf("plan"), features.defaultMultiValues)

        val mode = fields.first { it.name == "mode" }
        assertEquals("enum", mode.type)
        assertEquals(listOf("canary", "full"), mode.enumValues)
        assertEquals(listOf("先放量 10%", ""), mode.enumDescriptions)

        val tags = fields.first { it.name == "tags" }
        assertEquals("string_array", tags.type)
        assertFalse(tags.required)
    }

    @Test
    fun `parseFileLinkTarget decodes utf8 path and line fragment`() {
        val parsed = parseFileLinkTarget("file:///home/agent/workspace/%E6%96%87%E6%A1%A3.md#L10-L24")
        assertNotNull(parsed)
        assertEquals("/home/agent/workspace/文档.md", parsed!!.first)
        assertEquals("L10-L24", parsed.second)

        assertNull(parseFileLinkTarget("https://example.com/test.md"))
    }

    @Test
    fun `extractTaskListMarker detects unchecked and checked gfm task items`() {
        val parser = Parser.builder().build()
        val doc = parser.parse("- [x] 已完成步骤\n- [ ] 待完成步骤\n- 普通列表项")
        val list = doc.firstChild as BulletList
        val items = generateSequence(list.firstChild) { it.next }.filterIsInstance<ListItem>().toList()
        assertEquals(3, items.size)
        assertEquals(true to 4, extractTaskListMarker(items[0]))
        assertEquals(false to 4, extractTaskListMarker(items[1]))
        assertNull(extractTaskListMarker(items[2]))
    }

    @Test
    fun `groupIntoTurnBlocks surfaces interaction receipts and plans outside collapsed trace`() {
        val items = listOf(
            TimelineItem.UserMessage("u1", "请先制定计划"),
            TimelineItem.Reasoning("r1", "思考中"),
            TimelineItem.InteractionReceipt("rc1", "question", "已回答 2 项问题", listOf("格式" to "Markdown")),
            TimelineItem.Plan("p1", "# 实施计划\n- [ ] 步骤 1", title = "实施计划", requestFeedback = true, status = ItemStatus.RUNNING),
            TimelineItem.AgentMessage("a1", "请审阅计划"),
        )
        val blocks = groupIntoTurnBlocks(items, emptyMap(), running = false)
        assertEquals(1, blocks.size)
        assertEquals(1, blocks[0].receipts.size)
        assertEquals(1, blocks[0].planItems.size)
        assertEquals(1, blocks[0].traceItems.size)
        assertEquals("a1", blocks[0].finalMessage?.id)
    }

    @Test
    fun `groupIntoTurnBlocks keeps mid-turn and in-progress form receipts in chronological trace position`() {
        val items = listOf(
            TimelineItem.UserMessage("u1", "开发 ComfyUI Android 客户端"),
            TimelineItem.Reasoning("r1", "分析需求"),
            TimelineItem.InteractionReceipt("rc-form", "elicitation", "已提交补充信息", listOf("架构方案" to "1", "界面布局" to "1")),
            TimelineItem.Reasoning("r2", "开始编写界面"),
            TimelineItem.FileEdit("fe1", listOf(com.galiais.agent.engine.FileDiff("StudioScreen.kt", "update", "+code")), ItemStatus.COMPLETED),
            TimelineItem.CommandRun("cmd1", "./gradlew assembleDebug", null, "", null, ItemStatus.RUNNING),
        )
        // 运行中：表单回执必须留在 traceItems 原位置（r1 之后、r2/fe1/cmd1 之前），不得浮到底部 receipts
        val runningBlocks = groupIntoTurnBlocks(items, emptyMap(), running = true)
        assertEquals(1, runningBlocks.size)
        assertTrue(runningBlocks[0].receipts.isEmpty())
        assertEquals(
            listOf("r1", "rc-form", "r2", "fe1", "cmd1"),
            runningBlocks[0].traceItems.map { it.id },
        )

        // 即使尚未产生后续步骤，运行中刚提交的表单回执也保持在 traceItems 内避免跳动
        val justSubmitted = groupIntoTurnBlocks(items.take(3), emptyMap(), running = true)
        assertTrue(justSubmitted[0].receipts.isEmpty())
        assertEquals(listOf("r1", "rc-form"), justSubmitted[0].traceItems.map { it.id })

        // 轮次结束后，因表单回执后仍有工具与文件修改，展开执行记录时仍严格保持在原始时间顺序位
        val completedItems = items.dropLast(1) + listOf(
            TimelineItem.CommandRun("cmd1", "./gradlew assembleDebug", null, "OK", 0, ItemStatus.COMPLETED),
            TimelineItem.AgentMessage("a-final", "构建完成"),
        )
        val finishedBlocks = groupIntoTurnBlocks(completedItems, emptyMap(), running = false)
        assertEquals(1, finishedBlocks.size)
        assertTrue(finishedBlocks[0].receipts.isEmpty())
        assertEquals(
            listOf("r1", "rc-form", "r2", "fe1", "cmd1"),
            finishedBlocks[0].traceItems.map { it.id },
        )
        assertEquals("a-final", finishedBlocks[0].finalMessage?.id)
    }

    @Test
    fun `groupIntoTurnBlocks keeps mid-turn plans visual widgets answered questions and superseded replies in chronological trace order`() {
        val midPlan = TimelineItem.Plan("p-mid", "# 移植蓝图\n1. 模块划分", title = "移植蓝图", requestFeedback = false, status = ItemStatus.COMPLETED)
        val visualWidget = TimelineItem.ToolCall(
            "tc-vis",
            "show_widget",
            """{"title":"架构图","html":"<div>chart</div>"}""",
            "ok",
            ItemStatus.COMPLETED,
        )
        val answeredQuestion = TimelineItem.AgentMessage(
            id = "q-ans",
            text = "请选择方案",
            questions = listOf(com.galiais.agent.engine.Question("q_0", "", "请选择方案", listOf("A", "B"), allowOther = true, secret = false)),
            questionAnswers = mapOf("q_0" to listOf("A")),
        )
        val supersededFinal = TimelineItem.AgentMessage("a-old", "阶段性结论", streaming = false, phase = "final_answer")
        val laterEdit = TimelineItem.FileEdit("fe-after", listOf(com.galiais.agent.engine.FileDiff("hub-extensions.mjs", "update", "+code")), ItemStatus.COMPLETED)
        val laterThought = TimelineItem.Reasoning("r-after", "继续验证回归", streaming = true)

        val runningItems = listOf(
            TimelineItem.UserMessage("u1", "多子 agent 落地"),
            TimelineItem.Reasoning("r1", "整理蓝图"),
            midPlan,
            visualWidget,
            answeredQuestion,
            supersededFinal,
            laterEdit,
            laterThought,
        )
        // 运行中：中途计划产物、可视化组件、已回答异步提问、被后续步骤接管的旧 final_answer 全部留在 traceItems 原始时间位，绝不挂在底部
        val runningBlock = groupIntoTurnBlocks(runningItems, emptyMap(), running = true).single()
        assertTrue(runningBlock.planItems.isEmpty())
        assertTrue(runningBlock.visualToolCalls.isEmpty())
        assertTrue(runningBlock.questionMessages.isEmpty())
        assertNull(runningBlock.finalMessage)
        assertEquals(
            listOf("r1", "p-mid", "tc-vis", "q-ans", "a-old", "fe-after", "r-after"),
            runningBlock.traceItems.map { it.id },
        )

        // 运行中即使刚生成完计划产物（尚无后续步骤），非等待审批的普通产物也留在 traceItems 防止后续步骤到来时底部跳动
        val justWrittenPlan = groupIntoTurnBlocks(runningItems.take(3), emptyMap(), running = true).single()
        assertTrue(justWrittenPlan.planItems.isEmpty())
        assertEquals(listOf("r1", "p-mid"), justWrittenPlan.traceItems.map { it.id })

        // 运行中若是明确 requestFeedback=true 且末尾无后续步骤的待审批计划，仍应浮出供用户点击审批
        val pendingApprovalPlan = midPlan.copy(id = "p-wait", requestFeedback = true, status = ItemStatus.RUNNING)
        val awaitingBlock = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("u1", "先出方案"), pendingApprovalPlan), emptyMap(), running = true).single()
        assertEquals(listOf("p-wait"), awaitingBlock.planItems.map { it.id })

        // 轮次结束后：因中途计划/可视化/已答提问后都有编辑与思考，仍严格保持在 traceItems 原始顺序位
        val completedItems = runningItems.dropLast(1) + listOf(
            laterThought.copy(streaming = false),
            TimelineItem.AgentMessage("a-final", "全部落地完成", streaming = false, phase = "final_answer"),
        )
        val doneBlock = groupIntoTurnBlocks(completedItems, emptyMap(), running = false).single()
        assertTrue(doneBlock.planItems.isEmpty())
        assertTrue(doneBlock.visualToolCalls.isEmpty())
        assertTrue(doneBlock.questionMessages.isEmpty())
        assertEquals("a-final", doneBlock.finalMessage?.id)
        assertEquals(
            listOf("r1", "p-mid", "tc-vis", "q-ans", "a-old", "fe-after", "r-after"),
            doneBlock.traceItems.map { it.id },
        )

        // 轮次结束后位于末尾的计划产物与可视化组件（其后仅有 finalMessage，无更多执行步骤）仍浮出到折叠轨迹外
        val trailingDone = groupIntoTurnBlocks(
            listOf(
                TimelineItem.UserMessage("u2", "输出报告"),
                TimelineItem.Reasoning("r2", "汇总"),
                midPlan,
                TimelineItem.AgentMessage("a2", "已输出报告"),
            ),
            emptyMap(),
            running = false,
        ).single()
        assertEquals(listOf("p-mid"), trailingDone.planItems.map { it.id })
        assertEquals(listOf("r2"), trailingDone.traceItems.map { it.id })
        assertEquals("a2", trailingDone.finalMessage?.id)
    }

    @Test
    fun `all built-in agents advertise revert capability for edit-and-resend`() {
        assertTrue(AgentCatalog.capabilitiesOf(EngineKind.CODEX).revert)
        assertTrue(AgentCatalog.capabilitiesOf(EngineKind.CLAUDE).revert)
        assertTrue(AgentCatalog.capabilitiesOf(EngineKind.of("antigravity")).revert)
        assertTrue(AgentCatalog.capabilitiesOf(EngineKind.of("custom-external")).revert)
    }

    @Test
    fun `groupIntoTurnBlocks preserves trailing error notice on failed turn for resend actions`() {
        val items = listOf(
            TimelineItem.UserMessage("u1", "第一轮问题"),
            TimelineItem.AgentMessage("a1", "第一轮答复"),
            TimelineItem.UserMessage("u2", "第二轮提问"),
            TimelineItem.Notice("err-u2", "网络连接超时", error = true),
        )
        val blocks = groupIntoTurnBlocks(items, emptyMap(), running = false)
        assertEquals(2, blocks.size)
        assertEquals("u2", blocks[1].userMessage?.id)
        assertNull(blocks[1].finalMessage)
        assertEquals(1, blocks[1].trailingNotices.size)
        assertTrue(blocks[1].trailingNotices[0].error)
    }

    @Test
    fun `describeToolCall does not misclassify Antigravity file reads as MCP`() {
        val readWithKind = describeToolCall("File Galiais/runtime/agent-hub.mjs", "", kindHint = "read")
        assertEquals(ToolCallKind.READ_FILE, readWithKind.kind)
        assertEquals("读取文件", readWithKind.badge)
        assertEquals("agent-hub.mjs", readWithKind.summary)

        val legacyReadWithoutKind = describeToolCall("File Galiais/app/src/main/java/com/galiais/agent/engine/AppSettings.kt", "")
        assertEquals(ToolCallKind.READ_FILE, legacyReadWithoutKind.kind)
        assertEquals("AppSettings.kt", legacyReadWithoutKind.summary)

        val editWithKind = describeToolCall("File Galiais/runtime/acp-driver.mjs", "", kindHint = "edit")
        assertEquals(ToolCallKind.EDIT_FILE, editWithKind.kind)
        assertEquals("编辑文件", editWithKind.badge)

        val trueAgyMcp = describeToolCall("Run mcp_galiais_plugin_ctl_galiais_self_build", """{"action":"status"}""", kindHint = "other")
        assertEquals(ToolCallKind.MCP, trueAgyMcp.kind)
        assertEquals("MCP", trueAgyMcp.badge)
        assertTrue(trueAgyMcp.summary.contains("galiais"))

        val trueClaudeMcp = describeToolCall("mcp__github__search_code", """{"query":"test"}""")
        assertEquals(ToolCallKind.MCP, trueClaudeMcp.kind)
        assertEquals("MCP", trueClaudeMcp.badge)
    }

    @Test
    fun `describeToolCall renders the host web-search proxy as a web search, not MCP`() {
        val proxied = describeToolCall("mcp__websearch__web_search", """{"query":"kotlin 2.2 release"}""")
        assertEquals(ToolCallKind.WEB_SEARCH, proxied.kind)
        assertEquals("网页搜索", proxied.badge)
        assertEquals("kotlin 2.2 release", proxied.summary)

        val fetched = describeToolCall("mcp__websearch__web_fetch", """{"url":"https://kotlinlang.org/docs/releases.html"}""")
        assertEquals(ToolCallKind.WEB_FETCH, fetched.kind)
        assertEquals("网页读取", fetched.badge)
        assertEquals("https://kotlinlang.org/docs/releases.html", fetched.summary)
    }

    @Test
    fun `normalizeAcpMetaToolName strips Run prefix for Antigravity steps and focus`() {
        assertEquals("update_steps", normalizeAcpMetaToolName("Run update_steps"))
        assertEquals("update_focus", normalizeAcpMetaToolName("Run update_focus"))
        assertEquals("task_boundary", normalizeAcpMetaToolName("Run task_boundary"))
        assertTrue(isAcpMetaToolTitle("Run update_steps"))
        assertTrue(isAcpMetaToolTitle("Run update_focus"))
        assertFalse(isAcpMetaToolTitle("File Galiais/runtime/agent-hub.mjs"))
        assertFalse(isAcpMetaToolTitle("Run mcp_galiais_plugin_ctl_galiais_self_build"))
    }

    @Test
    fun `unifiedDiff handles 4000-line files with minimal hunks instead of full-file replacement`() {
        val baseLines = (1..4000).map { "line_$it = value_$it" }
        val before = baseLines.joinToString("\n") + "\n"

        // 单处修改（靠近尾部 3950 行）：旧算法会因 4000*4000 > 4_000_000 直接退化为 -4000/+4000
        val singleMod = baseLines.toMutableList().apply { this[3949] = "line_3950 = UPDATED" }.joinToString("\n") + "\n"
        val diffSingle = com.galiais.agent.engine.unifiedDiff("big.kt", before, singleMod)
        val (add1, del1) = com.galiais.agent.ui.diffStats(diffSingle)
        assertEquals(1, add1)
        assertEquals(1, del1)
        assertTrue(diffSingle.contains("@@ -3947,7 +3947,7 @@"))

        // 首尾双处远距修改（第 15 行 + 第 3980 行）：验证 Myers / 锚点不会整文件误报
        val dualMod = baseLines.toMutableList().apply {
            this[14] = "line_15 = TOP_EDIT"
            this[3979] = "line_3980 = BOTTOM_EDIT"
        }.joinToString("\n") + "\n"
        val diffDual = com.galiais.agent.engine.unifiedDiff("big.kt", before, dualMod)
        val (add2, del2) = com.galiais.agent.ui.diffStats(diffDual)
        assertEquals(2, add2)
        assertEquals(2, del2)

        // CRLF 与 LF 混用不产生假性全文件差异
        val crlfCopy = baseLines.joinToString("\r\n") + "\r\n"
        val diffEol = com.galiais.agent.engine.unifiedDiff("big.kt", before, crlfCopy)
        assertEquals(0 to 0, com.galiais.agent.ui.diffStats(diffEol))
    }

    @Test
    fun `computeMyersLineDiff stays aligned across insertions larger than 6 lines`() {
        val beforeLines = (1..120).map { "row-$it" }
        val inserted = (1..15).map { "new-inserted-$it" }
        val afterLines = beforeLines.take(30) + inserted + beforeLines.drop(30)
        val ops = com.galiais.agent.engine.computeMyersLineDiff(
            beforeLines.joinToString("\n"),
            afterLines.joinToString("\n"),
            maxLines = 400,
        )
        assertEquals(15, ops.count { it.first == '+' })
        assertEquals(0, ops.count { it.first == '-' })
    }

    @Test
    fun `mid-turn pending plan followed by trailing thought or tool stays visible and actionable`() {
        val pendingPlan = TimelineItem.Plan(
            id = "p-review",
            text = "# 实施计划\n- [ ] 修改契约",
            title = "实施计划",
            requestFeedback = true,
            status = ItemStatus.RUNNING,
        )
        val trailingThought = TimelineItem.Reasoning("r-tail", "核对实现细节", streaming = false)
        val trailingTool = TimelineItem.ToolCall("tc-tail", "read_file", """{"path":"README.md"}""", "ok", ItemStatus.COMPLETED)
        val finalReply = TimelineItem.AgentMessage("a-tail", "请审阅以上实施计划", streaming = false, phase = "final_answer")

        val block = groupIntoTurnBlocks(
            listOf(
                TimelineItem.UserMessage("u-plan", "先规划再实施"),
                pendingPlan,
                trailingThought,
                trailingTool,
                finalReply,
            ),
            emptyMap(),
            running = false,
        ).single()

        // 计划因后续仍有思考/工具而保持在 traceItems 原始时间位，但默认展开执行记录且保持可审批
        assertTrue(block.planItems.isEmpty())
        assertTrue(block.traceItems.any { it.id == "p-review" })
        assertTrue(block.hasPendingTracePlan())
        assertTrue(block.traceExpandedByDefault(expandByDefault = false))
        assertTrue(block.isTracePlanActionable(pendingPlan, enablePlanActions = true))
        assertFalse(block.isTracePlanActionable(pendingPlan, enablePlanActions = false))

        // Plan Mode 下已完成但被后续工具尾随的最新计划仍可审批，较早的旧计划不重复暴露审批按钮
        val oldPlan = TimelineItem.Plan("p-old", "# 旧草案", title = "旧草案", requestFeedback = false, status = ItemStatus.COMPLETED)
        val latestPlan = TimelineItem.Plan("p-latest", "# 最终方案", title = "最终方案", requestFeedback = false, status = ItemStatus.COMPLETED)
        val planModeBlock = groupIntoTurnBlocks(
            listOf(
                TimelineItem.UserMessage("u-pm", "制定方案"),
                oldPlan,
                latestPlan,
                trailingTool,
                finalReply,
            ),
            emptyMap(),
            running = false,
        ).single()
        assertFalse(planModeBlock.hasPendingTracePlan())
        assertFalse(planModeBlock.traceExpandedByDefault(expandByDefault = false))
        assertFalse(planModeBlock.isTracePlanActionable(oldPlan, enablePlanActions = true))
        assertTrue(planModeBlock.isTracePlanActionable(latestPlan, enablePlanActions = true))
    }
}
