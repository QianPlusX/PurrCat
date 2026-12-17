package com.galiais.agent.ui.files

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.galiais.agent.engine.computeMyersLineDiff

private val PAIR_OPEN_TO_CLOSE = mapOf(
    "(" to ")",
    "[" to "]",
    "{" to "}",
    "\"" to "\"",
    "'" to "'",
    "`" to "`",
    "<" to ">",
)

/**
 * 计算当前缓冲区相对已保存版本的行级 Gutter 修改标记：
 * - `'+'`：新增行（绿色边条）
 * - `'~'`：修改行（蓝色边条，由相邻 '-' 与 '+' 折叠识别）
 * - `'-'`：删除锚点（红色标记，锚定在删除块紧邻的当前行）
 */
internal fun computeGutterDiffMarkers(savedText: String, currentText: String, maxDiffLines: Int = 4000): Map<Int, Char> {
    if (savedText == currentText) return emptyMap()
    val ops = computeMyersLineDiff(savedText, currentText, maxLines = maxDiffLines)
    val markers = HashMap<Int, Char>()
    var newLine = 1
    var i = 0
    while (i < ops.size) {
        val (kind, _) = ops[i]
        when (kind) {
            ' ' -> {
                newLine++
                i++
            }
            '-' -> {
                var delCount = 0
                while (i < ops.size && ops[i].first == '-') {
                    delCount++
                    i++
                }
                var addCount = 0
                while (i < ops.size && ops[i].first == '+') {
                    val mark = if (addCount < delCount) '~' else '+'
                    markers[newLine] = mark
                    newLine++
                    addCount++
                    i++
                }
                if (addCount == 0) {
                    val anchor = (newLine - 1).coerceAtLeast(1)
                    if (markers[anchor] == null) markers[anchor] = '-'
                }
            }
            '+' -> {
                markers[newLine] = '+'
                newLine++
                i++
            }
            else -> i++
        }
    }
    return markers
}

/**
 * 回车自动延续缩进：
 * 当用户输入单个换行符时，自动沿用上一行缩进；若上一行去除尾空白后以 `{`、`:`、`(`、`[` 结尾，则额外缩进一层。
 */
internal fun applySmartEnterIndent(prev: TextFieldValue, next: TextFieldValue, tabSize: Int): TextFieldValue {
    if (next.text.length != prev.text.length + 1) return next
    if (!next.selection.collapsed) return next
    val cursor = next.selection.start
    if (cursor <= 0 || cursor > next.text.length) return next
    if (next.text[cursor - 1] != '\n') return next
    // 验证确实是在 prev 的同一位置单插了一个 '\n'
    val prefixOk = next.text.regionMatches(0, prev.text, 0, cursor - 1)
    val suffixOk = next.text.regionMatches(cursor, prev.text, cursor - 1, next.text.length - cursor)
    if (!prefixOk || !suffixOk) return next

    val prevLineStart = next.text.lastIndexOf('\n', (cursor - 2).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
    val prevLine = next.text.substring(prevLineStart, (cursor - 1).coerceAtLeast(prevLineStart))
    val baseIndent = prevLine.takeWhile { it == ' ' || it == '\t' }
    val trimmedPrev = prevLine.trimEnd()
    val extraIndent = if (trimmedPrev.endsWith("{") || trimmedPrev.endsWith(":") || trimmedPrev.endsWith("(") || trimmedPrev.endsWith("[")) {
        if (baseIndent.contains('\t')) "\t" else " ".repeat(tabSize.coerceIn(2, 8))
    } else ""
    val indent = baseIndent + extraIndent
    if (indent.isEmpty()) return next
    val updated = next.text.substring(0, cursor) + indent + next.text.substring(cursor)
    return next.copy(text = updated, selection = TextRange(cursor + indent.length))
}

/**
 * 辅助符号条点击：
 * - 若当前有非空选区且点击了开括号/引号（`(`, `[`, `{`, `"`, `'`, `` ` ``, `<`），自动用成对符号包裹选区而非覆写删除；
 * - 否则在光标处直接插入符号。
 */
internal fun applySymbolOrWrap(current: TextFieldValue, sym: String): TextFieldValue {
    val t = current.text
    val s = current.selection.min.coerceIn(0, t.length)
    val e = current.selection.max.coerceIn(s, t.length)
    val closing = PAIR_OPEN_TO_CLOSE[sym]
    if (s < e && closing != null) {
        val selected = t.substring(s, e)
        val wrapped = sym + selected + closing
        val next = t.substring(0, s) + wrapped + t.substring(e)
        return TextFieldValue(next, TextRange(s + sym.length, s + sym.length + selected.length))
    }
    val next = t.substring(0, s) + sym + t.substring(e)
    return TextFieldValue(next, TextRange(s + sym.length))
}

/** 去除每行末尾多余空格与制表符，无损保留文件尾换行状态。 */
internal fun trimTrailingWhitespace(text: String): String {
    if (text.isEmpty()) return text
    val hadTrailing = text.endsWith("\n")
    val body = if (hadTrailing) text.dropLast(1) else text
    val cleaned = body.split('\n').joinToString("\n") { it.trimEnd(' ', '\t') }
    return if (hadTrailing) "$cleaned\n" else cleaned
}

/** 轻量 XML / HTML 缩进整理（零第三方依赖，仅在标签闭合合法时返回格式化文本）。 */
internal fun formatXmlBasic(raw: String, indentSpaces: Int = 2): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("<") || !trimmed.endsWith(">")) return null
    val compact = trimmed.replace(Regex(">\\s*<"), ">\n<")
    val padUnit = " ".repeat(indentSpaces.coerceIn(2, 4))
    var depth = 0
    val out = StringBuilder()
    for (line in compact.lineSequence()) {
        val s = line.trim()
        if (s.isEmpty()) continue
        val isClosing = s.startsWith("</")
        val isSelfClosing = s.endsWith("/>") || s.startsWith("<?") || s.startsWith("<!") ||
            (s.startsWith("<") && s.contains("</"))
        if (isClosing) depth = (depth - 1).coerceAtLeast(0)
        if (out.isNotEmpty()) out.append('\n')
        out.append(padUnit.repeat(depth)).append(s)
        if (!isClosing && !isSelfClosing && s.startsWith("<") && s.endsWith(">")) {
            depth++
        }
    }
    return out.toString()
}

internal fun formatDraftAge(updatedAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val diffSec = ((nowMs - updatedAtMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3600L -> "${diffSec / 60L} 分钟前"
        diffSec < 86_400L -> "${diffSec / 3600L} 小时前"
        else -> "${diffSec / 86_400L} 天前"
    }
}

/** 常见不可见 Unicode 特殊字符映射（排查隐形零宽字符、不换行空格与方向控制符）。 */
internal val INVISIBLE_UNICODE_LABELS: Map<Char, String> = mapOf(
    '\u200B' to "ZWSP",
    '\u200C' to "ZWNJ",
    '\u200D' to "ZWJ",
    '\u00A0' to "NBSP",
    '\u200E' to "LRM",
    '\u200F' to "RLM",
    '\uFEFF' to "BOM",
    '\u00AD' to "SHY",
    '\u202A' to "LRE",
    '\u202B' to "RLE",
    '\u202C' to "PDF",
    '\u202D' to "LRO",
    '\u202E' to "RLO",
    '\u2060' to "WJ",
)

internal fun detectInvisibleUnicodeCounts(text: String): Map<String, Int> {
    if (text.isEmpty()) return emptyMap()
    val counts = LinkedHashMap<String, Int>()
    for (ch in text) {
        val label = INVISIBLE_UNICODE_LABELS[ch] ?: continue
        counts[label] = (counts[label] ?: 0) + 1
    }
    return counts
}

internal fun stripInvisibleUnicodeChars(text: String): String {
    if (text.isEmpty()) return text
    val sb = StringBuilder(text.length)
    for (ch in text) {
        if (ch == '\u00A0') sb.append(' ')
        else if (!INVISIBLE_UNICODE_LABELS.containsKey(ch)) sb.append(ch)
    }
    return sb.toString()
}

private fun currentLineBounds(text: String, cursor: Int): Pair<Int, Int> {
    val pos = cursor.coerceIn(0, text.length)
    val start = text.lastIndexOf('\n', (pos - 1).coerceAtLeast(0)).let { if (it < 0 || pos == 0) 0 else it + 1 }
    val end = text.indexOf('\n', pos).let { if (it < 0) text.length else it }
    return start to end
}

/** 复制当前行到下一行。 */
internal fun duplicateCurrentLine(current: TextFieldValue): TextFieldValue {
    val t = current.text
    val (start, end) = currentLineBounds(t, current.selection.start)
    val line = t.substring(start, end)
    val next = t.substring(0, end) + "\n" + line + t.substring(end)
    val newCursor = (end + 1 + (current.selection.start - start)).coerceIn(0, next.length)
    return TextFieldValue(next, TextRange(newCursor))
}

/** 删除当前整行。 */
internal fun deleteCurrentLine(current: TextFieldValue): TextFieldValue {
    val t = current.text
    if (t.isEmpty()) return current
    val (start, end) = currentLineBounds(t, current.selection.start)
    val removeStart = if (end < t.length) start else (start - 1).coerceAtLeast(0)
    val removeEnd = if (end < t.length) end + 1 else end
    val next = t.removeRange(removeStart, removeEnd)
    return TextFieldValue(next, TextRange(removeStart.coerceIn(0, next.length)))
}

/** 清空当前行内容但保留该行。 */
internal fun clearCurrentLine(current: TextFieldValue): TextFieldValue {
    val t = current.text
    val (start, end) = currentLineBounds(t, current.selection.start)
    if (start == end) return current
    val next = t.removeRange(start, end)
    return TextFieldValue(next, TextRange(start.coerceIn(0, next.length)))
}

/** 将当前选区（无选区时为当前行）转为大写或小写。 */
internal fun transformSelectionCase(current: TextFieldValue, upper: Boolean): TextFieldValue {
    val t = current.text
    val s = current.selection.min.coerceIn(0, t.length)
    val e = current.selection.max.coerceIn(s, t.length)
    val (from, to) = if (s < e) s to e else currentLineBounds(t, s)
    if (from >= to) return current
    val sub = t.substring(from, to)
    val transformed = if (upper) sub.uppercase() else sub.lowercase()
    if (transformed == sub) return current
    val next = t.substring(0, from) + transformed + t.substring(to)
    return TextFieldValue(next, TextRange(from, from + transformed.length))
}

/** 查找光标处或紧邻字符的配对括号索引。 */
internal fun findMatchingBracketIndex(text: String, cursor: Int): Int? {
    if (text.isEmpty()) return null
    val openToClose = mapOf('(' to ')', '[' to ']', '{' to '}', '<' to '>')
    val closeToOpen = mapOf(')' to '(', ']' to '[', '}' to '{', '>' to '<')
    val candidates = listOf(cursor, cursor - 1).filter { it in text.indices }
    for (idx in candidates) {
        val ch = text[idx]
        val close = openToClose[ch]
        if (close != null) {
            var depth = 0
            for (i in idx until text.length) {
                if (text[i] == ch) depth++
                else if (text[i] == close) {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        val open = closeToOpen[ch]
        if (open != null) {
            var depth = 0
            for (i in idx downTo 0) {
                if (text[i] == ch) depth++
                else if (text[i] == open) {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
    }
    return null
}

/** 按正则模板提取所有匹配项（支持 $0 / $1..$9 / \n / \t）。 */
internal fun extractRegexMatches(
    text: String,
    pattern: String,
    template: String = "\$0\n",
    caseSensitive: Boolean = false,
    maxMatches: Int = 5_000,
): Pair<Int, String> {
    if (pattern.isEmpty()) return 0 to ""
    val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
    val regex = Regex(pattern, options)
    val expandedTemplate = template.replace("\\n", "\n").replace("\\t", "\t")
    val sb = StringBuilder()
    var count = 0
    for (m in regex.findAll(text)) {
        if (count >= maxMatches) break
        var piece = expandedTemplate
        for (g in m.groupValues.indices.reversed()) {
            piece = piece.replace("\$$g", m.groupValues[g])
        }
        sb.append(piece)
        count++
    }
    return count to sb.toString()
}

/** 轻量压缩 JSON 或 XML 代码。 */
internal fun minifyJsonOrXml(raw: String, lang: String?): String? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    return when (lang) {
        "json" -> runCatching {
            if (t.startsWith("[")) org.json.JSONArray(t).toString() else org.json.JSONObject(t).toString()
        }.getOrNull()
        "xml" -> if (t.startsWith("<") && t.endsWith(">")) {
            t.replace(Regex(">\\s+<"), "><")
        } else null
        else -> null
    }
}

/** 持久化「保留在编辑器」的多文件快速切换池。 */
internal object KeptEditorFilesPool {
    private val _files = kotlinx.coroutines.flow.MutableStateFlow<List<com.galiais.agent.engine.fs.FileRef>>(emptyList())
    val files: kotlinx.coroutines.flow.StateFlow<List<com.galiais.agent.engine.fs.FileRef>> = _files

    fun pin(ref: com.galiais.agent.engine.fs.FileRef) {
        val cur = _files.value
        if (cur.any { it == ref }) return
        _files.value = (listOf(ref) + cur).take(16)
    }

    fun unpin(ref: com.galiais.agent.engine.fs.FileRef) {
        _files.value = _files.value.filterNot { it == ref }
    }

    fun isPinned(ref: com.galiais.agent.engine.fs.FileRef): Boolean = _files.value.any { it == ref }
}
