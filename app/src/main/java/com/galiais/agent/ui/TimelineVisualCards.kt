package com.galiais.agent.ui

import com.galiais.agent.engine.terminal.TerminalAnsiUtils
import com.galiais.agent.ui.ds.LocalSolCodeActions
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.files.flattenJsonTree
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class TestBuildReport(
    val framework: String,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
    val durationLabel: String = "",
    val failedCases: List<String> = emptyList(),
)

private val PYTEST_COUNTS = Regex("""(\d{1,8}) (passed|failed|errors?|skipped|xfailed|xpassed|deselected|warnings?|rerun)""")
private val PYTEST_DURATION = Regex(""" in (\d+(?:\.\d+)?s)(?: \([\d:]+\))?$""")
private val UNITTEST_RE = Regex(
    """(?m)^Ran (\d{1,8}) tests? in (\d+(?:\.\d+)?s)\s+(OK|FAILED)(?: \(([^)\r\n]{1,180})\))?[ \t]*$""",
)
private val GRADLE_TEST_RE = Regex("""(?m)^[ \t]*(\d{1,8}) tests? completed(?:, (\d{1,8}) failed)?(?:, (\d{1,8}) skipped)?[ \t]*$""")
private val GRADLE_BUILD_RE = Regex("""(?m)^BUILD (SUCCESSFUL|FAILED)(?: in [\d.hms ]+)?$""")
private val NODE_PASS_RE = Regex("""(?m)^[#ℹ][ \t]*pass[ \t]+(\d{1,8})[ \t]*$""")
private val NODE_FAIL_RE = Regex("""(?m)^[#ℹ][ \t]*fail[ \t]+(\d{1,8})[ \t]*$""")
private val NODE_SKIP_RE = Regex("""(?m)^[#ℹ][ \t]*(?:skipped|cancelled)[ \t]+(\d{1,8})[ \t]*$""")
private val JEST_TESTS_RE = Regex("""(?m)^[ \t]*Tests:\s*(?:(\d+)\s+failed,\s*)?(?:(\d+)\s+skipped,\s*)?(\d+)\s+passed(?:, \d+ total)?[ \t]*$""")
private val CARGO_RE = Regex("""(?m)^test result:\s*(?:ok|FAILED)\.\s*(\d+)\s+passed;\s*(\d+)\s+failed;\s*(\d+)\s+ignored\b""")
private val GO_PASS_RE = Regex("""(?m)^---\s+PASS:\s+""")
private val GO_FAIL_RE = Regex("""(?m)^---\s+FAIL:\s+([^\s(]+)""")
private val FAILED_CASE_RE = Regex("""(?m)^(?:FAILED|ERROR|FAIL|✖|×)[ \t]+(?!\()([^\r\n]{3,140})""")
private val GRADLE_FAIL_LINE_RE = Regex("""(?m)^([A-Za-z0-9_$.]+ > [^\n]{2,120}) FAILED$""")

private fun pytestSummary(line: String, explicitPytest: Boolean): TestBuildReport? {
    if (line.length !in 8..512) return null
    val summary = line.trim(' ', '\t', '=')
    if (summary.firstOrNull()?.isDigit() != true) return null
    val duration = PYTEST_DURATION.find(summary)
    if (duration == null && !explicitPytest) return null
    var passed = 0
    var failed = 0
    var skipped = 0
    val counts = summary.take(duration?.range?.first ?: summary.length)
    for (part in counts.split(", ")) {
        val match = PYTEST_COUNTS.matchEntire(part) ?: return null
        val n = match.groupValues[1].toInt()
        when (match.groupValues[2]) {
            "passed", "xpassed" -> passed += n
            "failed", "error", "errors" -> failed += n
            "skipped", "xfailed" -> skipped += n
        }
    }
    if (passed == 0 && failed == 0 && skipped == 0) return null
    return TestBuildReport("pytest", passed, failed, skipped, duration?.groupValues?.get(1).orEmpty())
}

private fun unittestSummary(match: MatchResult): TestBuildReport? {
    val (count, duration, status, detail) = match.destructured
    var failed = 0
    var skipped = 0
    for (entry in detail.split(", ").filter { it.isNotBlank() }) {
        val n = entry.substringAfter('=').toIntOrNull()?.takeIf { it in 0..99_999_999 } ?: return null
        when (entry.substringBefore('=')) {
            "errors", "failures", "unexpected successes" -> failed += n
            "skipped", "expected failures" -> skipped += n
            else -> return null
        }
    }
    val passed = count.toInt() - failed - skipped
    if (passed < 0 || (status == "FAILED") != (failed > 0)) return null
    return TestBuildReport("unittest", passed, failed, skipped, duration)
}

/** Parse complete summaries only. Shell output can include diffs and earlier test runs. */
internal fun parseTestBuildReport(command: String, output: String, exitCode: Int?): TestBuildReport? {
    val tail = if (output.length <= 96_000) output else output.takeLast(96_000).substringAfter('\n', "")
    val text = TerminalAnsiUtils.stripAnsi(tail)
    val cmdLow = command.take(4096).lowercase()
    val explicitPytest = cmdLow.contains("pytest")
    val looksLikeTest = cmdLow.contains("test") || cmdLow.contains("jest") || cmdLow.contains("gradle") ||
        cmdLow.contains("cargo") || text.contains("test result:") || text.contains("Tests:") ||
        text.contains("# pass ") || text.contains("ℹ pass ") || text.contains("tests completed") ||
        text.contains("Ran ") || text.contains("passed in ") || text.contains("failed in ")
    if (!looksLikeTest) return null
    val report = parseTestSummary(text, explicitPytest, cmdLow.contains("gradle"), exitCode) ?: return null
    if (report.failed == 0) return report.takeIf { exitCode == null || exitCode == 0 }

    val failedCases = buildList {
        GRADLE_FAIL_LINE_RE.findAll(text).take(12).forEach { add(it.groupValues[1].trim()) }
        if (isEmpty()) {
            FAILED_CASE_RE.findAll(text).take(12).forEach { add(it.groupValues[1].trim()) }
        }
        if (isEmpty()) {
            GO_FAIL_RE.findAll(text).take(12).forEach { add(it.groupValues[1].trim()) }
        }
    }.distinct()

    return report.copy(failedCases = failedCases)
}

private fun parseTestSummary(output: String, explicitPytest: Boolean, gradle: Boolean, exitCode: Int?): TestBuildReport? {
    CARGO_RE.find(output)?.let { m ->
        return TestBuildReport("Cargo Test", m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0, m.groupValues[3].toIntOrNull() ?: 0)
    }
    JEST_TESTS_RE.find(output)?.let { m ->
        return TestBuildReport("Jest / Vitest", m.groupValues[3].toIntOrNull() ?: 0, m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
    }
    val nPass = NODE_PASS_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    val nFail = NODE_FAIL_RE.find(output)?.groupValues?.get(1)?.toIntOrNull()
    if (nPass != null || nFail != null) {
        val nSkip = NODE_SKIP_RE.findAll(output).take(2).sumOf { it.groupValues[1].toInt() }
        return TestBuildReport("Node Test", nPass ?: 0, nFail ?: 0, nSkip)
    }
    GRADLE_TEST_RE.findAll(output).lastOrNull()?.let { m ->
        val total = m.groupValues[1].toInt()
        val failed = m.groupValues[2].toIntOrNull() ?: 0
        val skipped = m.groupValues[3].toIntOrNull() ?: 0
        if (failed + skipped > total) return null
        return TestBuildReport("Gradle / JUnit", total - failed - skipped, failed, skipped)
    }
    UNITTEST_RE.findAll(output).lastOrNull()?.let { return unittestSummary(it) }
    output.lineSequence().mapNotNull { pytestSummary(it, explicitPytest) }.lastOrNull()?.let { return it }
    val goPass = GO_PASS_RE.findAll(output).count()
    val goFail = GO_FAIL_RE.findAll(output).count()
    if (goPass > 0 || goFail > 0) {
        return TestBuildReport("Go Test", goPass, goFail, 0)
    }
    if (gradle) {
        val build = GRADLE_BUILD_RE.findAll(output).lastOrNull() ?: return null
        val ok = build.groupValues[1] == "SUCCESSFUL"
        if (ok && exitCode != null && exitCode != 0) return null
        return TestBuildReport("Gradle Build", if (ok) 1 else 0, if (ok) 0 else 1, 0)
    }
    return null
}

@Immutable
data class GrepHit(val path: String, val line: Int?, val text: String)

private val GREP_LINE_RE = Regex("""^([A-Za-z0-9_./\\-]+\.[A-Za-z0-9_]+):(\d+)(?::\d+)?:(.*)$""")

internal fun parseGrepHits(toolName: String, result: String): List<GrepHit> {
    val nameLow = toolName.lowercase()
    val likelyGrep = nameLow.contains("grep") || nameLow.contains("search") || nameLow.contains("find_in") || nameLow.contains("rg")
    if (!likelyGrep || result.isBlank()) return emptyList()
    val hits = mutableListOf<GrepHit>()
    for (line in result.lineSequence().take(120)) {
        val m = GREP_LINE_RE.matchEntire(line.trim()) ?: continue
        hits += GrepHit(m.groupValues[1], m.groupValues[2].toIntOrNull(), m.groupValues[3].trim())
        if (hits.size >= 40) break
    }
    return if (hits.size >= 2) hits else emptyList()
}

@Immutable
data class WebCitation(val title: String, val url: String, val domain: String, val snippet: String = "")

private val URL_RE = Regex("""https?://[^\s)\]"'<>]+""")

internal fun parseWebCitations(toolName: String, result: String): List<WebCitation> {
    val nameLow = toolName.lowercase()
    val likelyWeb = nameLow.contains("web") || nameLow.contains("search") || nameLow.contains("fetch") || nameLow.contains("url") || nameLow.contains("browse")
    if (!likelyWeb || result.isBlank()) return emptyList()
    val out = mutableListOf<WebCitation>()
    val seen = HashSet<String>()
    // Try JSON array/object first
    runCatching {
        val arr = when (val value = toolJson(result, 96_000)) {
            is JSONArray -> value
            is JSONObject -> value.optJSONArray("results") ?: value.optJSONArray("items") ?: value.optJSONArray("citations")
            else -> null
        }
        if (arr != null) {
            for (i in 0 until minOf(arr.length(), 16)) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").ifBlank { obj.optString("link") }.trim()
                if (!url.startsWith("http") || !seen.add(url)) continue
                val domain = url.substringAfter("://").substringBefore('/').removePrefix("www.")
                out += WebCitation(
                    title = obj.optString("title").ifBlank { domain },
                    url = url,
                    domain = domain,
                    snippet = obj.optString("snippet").ifBlank { obj.optString("description") },
                )
            }
        }
    }
    if (out.isEmpty()) {
        URL_RE.findAll(result).take(12).forEach { m ->
            val url = m.value.trimEnd('.', ',', ';')
            if (seen.add(url)) {
                val domain = url.substringAfter("://").substringBefore('/').removePrefix("www.")
                out += WebCitation(title = domain, url = url, domain = domain)
            }
        }
    }
    return out
}

@Immutable
data class DirectoryTreeEntry(val path: String, val isDir: Boolean)

internal fun parseDirectoryTree(toolName: String, result: String): List<DirectoryTreeEntry> {
    val nameLow = toolName.lowercase()
    val likelyDir = nameLow.contains("list_dir") || nameLow.contains("find_by_name") || nameLow.contains("glob") || nameLow == "ls" || nameLow == "find_files"
    if (!likelyDir || result.isBlank()) return emptyList()
    val entries = result.lineSequence()
        .map { it.trim().removePrefix("- ").removePrefix("* ") }
        .filter { it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("[") && it.length <= 180 && ' ' !in it }
        .take(50)
        .map { raw -> DirectoryTreeEntry(raw.trimEnd('/'), raw.endsWith("/") || '.' !in raw.substringAfterLast('/')) }
        .toList()
    return if (entries.size >= 3) entries else emptyList()
}


@Composable
internal fun TestBuildReportCard(
    report: TestBuildReport,
    modifier: Modifier = Modifier,
    onCode: Boolean = false,
) {
    val promptSender = LocalChatPromptSender.current
    var showFailed by remember(report) { mutableStateOf(report.failed > 0) }
    val ink = if (onCode) G.codeInk else G.ink
    val muted = if (onCode) G.codeMuted else G.inkMuted
    val success = if (onCode) G.codeSuccess else G.success
    val danger = if (onCode) G.codeDanger else G.danger
    val skipped = if (onCode) G.codeAccent else G.warning
    val label = SolTheme.typography.labelSmall
    Surface(
        modifier = modifier.fillMaxWidth().testTag("test-build-report"),
        shape = D.shape(8.dp),
        color = if (onCode) G.codeHeader else G.surface,
        border = BorderStroke(D.hairline, if (onCode) G.codeBorder else G.border),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    when {
                        report.failed > 0 -> StatusGlyph(StatusVisual.DANGER, danger)
                        report.passed > 0 -> StatusGlyph(StatusVisual.SUCCESS, success)
                        else -> StatusGlyph(StatusVisual.SKIPPED, muted)
                    }
                    Text(report.framework, style = label, fontWeight = FontWeight.SemiBold, color = ink)
                }
                if (report.passed > 0) Text("通过 ${report.passed}", style = label, color = success)
                if (report.failed > 0) Text("失败 ${report.failed}", style = label, color = danger)
                if (report.skipped > 0) Text("跳过 ${report.skipped}", style = label, color = skipped)
                if (report.durationLabel.isNotEmpty()) Text(report.durationLabel, style = label, color = muted)
            }
            if (report.failed > 0 && report.passed + report.skipped > 0) {
                Row(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape)) {
                    if (report.passed > 0) Box(Modifier.weight(report.passed.toFloat()).fillMaxHeight().background(success))
                    Box(Modifier.weight(report.failed.toFloat()).fillMaxHeight().background(danger))
                    if (report.skipped > 0) Box(Modifier.weight(report.skipped.toFloat()).fillMaxHeight().background(skipped))
                }
            }
            if (report.failedCases.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.clip(D.shape(6.dp))
                            .clickable(role = Role.Button) { showFailed = !showFailed }
                            .semantics { stateDescription = if (showFailed) "已展开" else "已折叠" }
                            .heightIn(min = 36.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AnimatedChevron(expanded = showFailed, tint = danger, size = 14.dp)
                        Text("失败用例 · ${report.failedCases.size}", style = label, color = danger)
                    }
                    if (promptSender != null) {
                        CompositionLocalProvider(LocalSolCodeActions provides onCode) {
                            CompactActionButton("让 Agent 修复", onClick = {
                                val listText = report.failedCases.joinToString("\n") { "- $it" }
                                promptSender("请定位并修复以下 ${report.framework} 失败用例：\n$listText")
                            })
                        }
                    }
                }
                AnimatedExpandable(expanded = showFailed) {
                    report.failedCases.forEach { tc ->
                        Text(tc, style = SolTextRole.CodeCaption.style(), color = danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
internal fun GrepHitsVisualCard(
    hits: List<GrepHit>,
    modifier: Modifier = Modifier,
) {
    val fileLink = LocalFileLinkHandler.current
    val grouped = remember(hits) { hits.groupBy { it.path } }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("命中 ${hits.size} 处 · ${grouped.size} 个文件", style = SolTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
            }
            grouped.entries.take(12).forEach { (path, fileHits) ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(D.shape(6.dp))
                            .clickable(enabled = fileLink != null) { fileLink?.invoke(path, fileHits.firstOrNull()?.line?.toString()) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        SolIcon(GaliaisIcons.FileLines, null, tint = G.accent, modifier = Modifier.size(13.dp))
                        Text(path.substringAfterLast('/'), style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        TagPill("${fileHits.size}", fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                    fileHits.take(5).forEach { hit ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(D.shape(5.dp))
                                .background(G.surfaceSubtle.copy(alpha = 0.6f))
                                .clickable(enabled = fileLink != null) { fileLink?.invoke(hit.path, hit.line?.toString()) }
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            hit.line?.let { ln ->
                                Text(":$ln", style = SolTextRole.CodeCaption.style(), color = G.accent)
                            }
                            Text(hit.text, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WebCitationVisualCard(
    citations: List<WebCitation>,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("参考来源 · ${citations.size}", style = SolTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            citations.take(10).forEach { c ->
                Surface(
                    shape = D.shape(9.dp),
                    color = G.surface,
                    border = BorderStroke(D.borderWidth, G.border),
                    modifier = Modifier.clip(D.shape(9.dp)).clickable {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(c.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                ) {
                    Row(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SolIcon(GaliaisIcons.Globe, null, tint = G.accent, modifier = Modifier.size(13.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(c.title, style = SolTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(c.domain, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DirectoryTreeVisualCard(
    entries: List<DirectoryTreeEntry>,
    modifier: Modifier = Modifier,
) {
    val fileLink = LocalFileLinkHandler.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(10.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            entries.take(30).forEach { e ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(6.dp))
                        .clickable(enabled = !e.isDir && fileLink != null) { fileLink?.invoke(e.path, null) }
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SolIcon(
                        if (e.isDir) GaliaisIcons.Folder else GaliaisIcons.FileLines,
                        contentDescription = null,
                        tint = if (e.isDir) G.warning else G.inkMuted,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(e.path, style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun InlineJsonTreeCard(
    rawJson: String,
    modifier: Modifier = Modifier,
) {
    val parsed = rememberBackgroundValue<Any?>(null, rawJson) {
        toolJson(rawJson, 96_000) ?: false
    }.value ?: return
    if (parsed == false) {
        Text("内容过长或结构无效，请切换到源码查看", style = SolTheme.typography.labelSmall, color = G.inkMuted)
        return
    }
    val collapsed = remember(rawJson) { mutableStateMapOf<String, Boolean>() }
    val rows = remember(parsed, collapsed.toMap()) { flattenJsonTree(parsed, collapsed, query = "", limit = 160) }
    val clipboard = LocalClipboard.current
    val notifier = LocalChatNotifier.current
    val scope = rememberCoroutineScope()

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = D.shape(9.dp),
        color = G.codeBg,
        border = BorderStroke(D.borderWidth, G.codeBorder),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEach { row ->
                val isCollapsed = collapsed[row.path] == true
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(5.dp))
                        .clickable {
                            if (row.expandable) {
                                collapsed[row.path] = !isCollapsed
                            } else {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText(row.keyLabel, row.valuePreview).toClipEntry())
                                    notifier?.invoke("已复制 ${row.keyLabel}")
                                }
                            }
                        }
                        .padding(start = (row.depth * 12).dp, top = 2.dp, bottom = 2.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (row.expandable) {
                        SolIcon(
                            if (isCollapsed) GaliaisIcons.ChevronRight else GaliaisIcons.ChevronDown,
                            contentDescription = null,
                            tint = G.codeMuted,
                            modifier = Modifier.size(12.dp),
                        )
                    } else {
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(row.keyLabel, style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.codeAccent)
                    Text(":", style = SolTextRole.CodeCaption.style(), color = G.codeMuted)
                    Text(row.valuePreview, style = SolTextRole.CodeCaption.style(), color = G.codeInk, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

internal data class ToolVisuals(
    val report: TestBuildReport?,
    val citations: List<WebCitation>,
    val hits: List<GrepHit>,
    val entries: List<DirectoryTreeEntry>,
)

internal fun toolVisuals(name: String, text: String) = ToolVisuals(
    parseTestBuildReport(name, text, null),
    parseWebCitations(name, text),
    parseGrepHits(name, text),
    parseDirectoryTree(name, text),
)
