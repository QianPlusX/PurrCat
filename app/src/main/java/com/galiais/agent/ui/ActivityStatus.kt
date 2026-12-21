package com.galiais.agent.ui

import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem

private val statusWhitespace = Regex("\\s+")
private val statusLink = Regex("\\[([^]\\n]+)]\\([^)]*\\)")
private val privateArgument = Regex("""(?i)authorization|bearer\s|api[_-]?key|password|passwd|secret|token(?!s\b)|cookie|sk-[a-z0-9_-]{8,}|://[^/\s]+@|(?:^|\s)\w+=\S+|[?&]\w+=|(?:^|\s)(?:-u|--user|-H|--header|--data[^\s]*)(?:\s|=)""")

internal fun activityDetail(raw: String?): String? {
    val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    if (privateArgument.containsMatchIn(text) || '\n' in text || '\r' in text) return "参数已省略"
    return compactActivityText(text)?.let { if (it.length > 88) it.take(87) + "…" else it }
}

private fun withSubject(verb: String, raw: String?): String {
    val subject = activityDetail(raw) ?: return verb
    return "$verb · $subject"
}

private fun commandSubject(item: TimelineItem.CommandRun): String {
    val cmd = unwrapActivityCommand(item.command)
    return item.actionSummary?.trim()?.takeIf { it.isNotEmpty() }
        ?.removePrefix("读取 ")?.removePrefix("搜索 ")?.removePrefix("列出目录 ")
        ?: cmd.removePrefix("cat ")
}

internal fun unwrapActivityCommand(command: String): String = command.trim()
    .removePrefix("/usr/bin/").removePrefix("/bin/")
    .removePrefix("bash -lc ").removePrefix("bash -c ").removePrefix("sh -lc ").removePrefix("sh -c ")
    .trim('\'', '"').trim()

internal fun commandActivityLabel(item: TimelineItem.CommandRun): String =
    withSubject(activityVerb(classifyCommandRun(item)) ?: "正在运行命令", commandSubject(item))

internal fun waitingActivityLabel(trace: List<TimelineItem>, focusText: String?): String {
    val focus = focusText?.let(::compactActivityText)
    val generic = focus?.trimEnd('…', '.') in setOf("正在处理", "等待模型响应", "正在运行命令", "正在思考")
    val progress = focus?.startsWith("工具进度 · ") == true || focus?.startsWith("任务进度 · ") == true
    if (focus != null && !generic && !progress) return activityDetail(focus) ?: "等待响应"
    val last = trace.asReversed().firstNotNullOfOrNull(::previousStep)
    if (last != null) return "等待响应 · $last"
    return if (progress) activityDetail(focus) ?: "等待响应" else "已发送 · 等待首个事件"
}

private fun previousStep(item: TimelineItem): String? {
    val state = when (item) {
        is TimelineItem.CommandRun -> item.status
        is TimelineItem.ToolCall -> item.status
        is TimelineItem.FileEdit -> item.status
        is TimelineItem.Reasoning -> return activityDetail(reasoningActivityLabel(item.summaryText))?.let { "摘要 · $it" }
        else -> return null
    }
    val verb = when (state) {
        ItemStatus.COMPLETED -> "已完成"
        ItemStatus.FAILED -> "执行失败"
        ItemStatus.DECLINED -> "已拒绝"
        else -> return null
    }
    return when (item) {
        is TimelineItem.CommandRun -> withSubject(verb, commandSubject(item)) +
            (item.exitCode?.let { " · 退出码 $it" } ?: "")
        is TimelineItem.ToolCall -> withSubject(verb, describeToolCall(item.name, item.input, item.kind).summary.ifBlank { item.name })
        is TimelineItem.FileEdit -> withSubject(verb, item.changes.firstOrNull()?.path?.substringAfterLast('/'))
    }
}

/** Use real summary text, including providers that send plain text instead of Markdown headings. */
internal fun reasoningActivityLabel(summary: String, title: String? = reasoningPreview(summary, true).title): String? {
    if (!title.isNullOrBlank()) return compactActivityText(title)
    var end = summary.length
    while (end > 0 && summary[end - 1].isWhitespace()) end--
    if (end == 0) return null
    val start = summary.lastIndexOf('\n', end - 1) + 1
    val line = summary.substring(start, minOf(end, start + 180)).trim()
    // A heading still arriving must not expose its Markdown delimiters.
    if (line.startsWith("**") && !line.drop(2).contains("**")) return null
    return compactActivityText(line)
}

private val completedTitleBreak = Regex("[。！？；\\n]|[.!?;](?=\\s|$)")

/**
 * 为已完成的思考块提取简洁可读的标题：
 * - 优先使用显式 Markdown 标题 / 加粗标题（Antigravity / Gemini 风格）；
 * - 若模型输出自然段纯文本思考（Claude / Codex 常见），提取首句关键摘要，避免全部退化为生硬的「推理摘要」。
 */
internal fun reasoningCompletedTitle(
    summary: String,
    explicitTitle: String? = reasoningPreview(summary, false).title,
): String? {
    if (!explicitTitle.isNullOrBlank()) return compactActivityText(explicitTitle)
    val firstLine = summary.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?.removePrefix("- ")
        ?.removePrefix("* ")
        ?.removePrefix("> ")
        ?: return null
    val cleaned = compactActivityText(firstLine) ?: return null
    val breakMatch = completedTitleBreak.find(cleaned)
    val sentence = if (breakMatch != null && breakMatch.range.first in 6..56) {
        cleaned.substring(0, breakMatch.range.first).trim()
    } else {
        cleaned
    }
    if (sentence.isEmpty()) return null
    return if (sentence.length <= 56) sentence else sentence.take(55).trimEnd() + "…"
}

private fun compactActivityText(text: String): String? = text.take(180)
    .replace(statusLink, "$1")
    .replace("**", "").replace("`", "").trimStart('#', ' ', '\t')
    .replace(statusWhitespace, " ").trim().takeIf { it.isNotEmpty() }

private val ACTIVITY_VISUAL_TOOL_NAMES = setOf("show_widget", "visualize", "render_artifact", "create_artifact")

private fun TimelineItem.isActiveActivity(): Boolean = when (this) {
    is TimelineItem.CommandRun -> status == ItemStatus.RUNNING
    is TimelineItem.FileEdit -> status == ItemStatus.RUNNING
    is TimelineItem.ToolCall -> status == ItemStatus.RUNNING
    is TimelineItem.Delegation -> status == ItemStatus.RUNNING
    is TimelineItem.Plan -> streaming
    is TimelineItem.Reasoning -> streaming
    is TimelineItem.AgentMessage -> streaming
    else -> false
}

/** Completed trailing items and old plan focus must not hide an operation that is still running. */
internal fun turnActivityLabel(block: TurnBlock, focusText: String?, awaitingApproval: Boolean): String? {
    if (!block.inProgress) return null
    if (awaitingApproval) return "等待确认"
    if (block.finalMessage?.streaming == true) return "正在回复"
    if (block.visualToolCalls.any { it.status == ItemStatus.RUNNING }) return "正在生成可视化内容"
    if (block.planItems.any { it.streaming }) return "正在制定计划"
    return traceActivityLabel(block.traceItems, focusText)
}

internal fun traceActivityLabel(items: List<TimelineItem>, focusText: String?): String {
    return when (val item = items.lastOrNull { it.isActiveActivity() }) {
        is TimelineItem.CommandRun -> commandActivityLabel(item)
        is TimelineItem.FileEdit -> withSubject("正在编辑文件", item.changes.firstOrNull()?.path?.substringAfterLast('/'))
        is TimelineItem.ToolCall -> {
            if (item.name in ACTIVITY_VISUAL_TOOL_NAMES) return "正在生成可视化内容"
            val meta = describeToolCall(item.name, item.input, item.kind)
            meta.runningLabel?.let { return it }
            val verb = activityVerb(meta.kind) ?: "正在调用 ${item.name}"
            val detail = meta.summary.takeUnless { it == item.name || it == meta.badge }
            val progress = focusText?.takeIf { it.startsWith("工具进度 · ") || it.startsWith("任务进度 · ") }?.substringAfter(" · ")
            withSubject(verb, if (meta.kind == ToolCallKind.SUBAGENT) progress ?: detail else detail ?: progress)
        }
        is TimelineItem.Delegation -> {
            val runningDelegations = items
                .filterIsInstance<TimelineItem.Delegation>()
                .filter { it.status == ItemStatus.RUNNING }
            val waitingApproval = runningDelegations.firstOrNull { it.awaitingApproval }
            when {
                waitingApproval != null -> "子代理等待审批 · ${waitingApproval.target.label}"
                runningDelegations.size > 1 -> "${runningDelegations.size} 个子代理并行执行中"
                !item.liveActivity.isNullOrBlank() -> "子代理 ${item.target.label} · ${item.liveActivity}"
                else -> "正在等待 ${item.target.label}"
            }
        }
        is TimelineItem.Reasoning -> activityDetail(reasoningActivityLabel(item.summaryText))
            ?: items.asReversed().firstNotNullOfOrNull(::previousStep)?.let { "思考中 · $it" } ?: "正在思考"
        is TimelineItem.Plan -> "正在制定计划"
        is TimelineItem.AgentMessage -> "正在回复"
        else -> waitingActivityLabel(items, focusText)
    }
}

private fun activityVerb(kind: ToolCallKind): String? = when (kind) {
    ToolCallKind.READ_FILE -> "正在读取文件"
    ToolCallKind.LIST_DIR -> "正在浏览目录"
    ToolCallKind.SEARCH_CODE -> "正在搜索代码"
    ToolCallKind.FIND_FILES -> "正在查找文件"
    ToolCallKind.EDIT_FILE -> "正在编辑文件"
    ToolCallKind.DELETE_FILE -> "正在删除文件"
    ToolCallKind.WEB_SEARCH -> "正在搜索网页"
    ToolCallKind.WEB_FETCH -> "正在读取网页"
    ToolCallKind.TERMINAL -> "正在运行命令"
    ToolCallKind.SUBAGENT -> "正在执行子任务"
    ToolCallKind.SKILL -> "正在使用技能"
    ToolCallKind.PLAN_TODO -> "正在更新计划"
    ToolCallKind.IMAGE -> "正在查看图片"
    ToolCallKind.MOBILE -> "正在操控手机"
    else -> null
}
