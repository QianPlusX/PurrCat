package com.galiais.agent.ui.files

import com.galiais.agent.ui.HorizontalDivider
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.computeStringTableColumnWidthsDp
import com.galiais.agent.ui.expandTableColumnWidthsToFill
import com.galiais.agent.ui.GaliaisTextField
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import com.galiais.agent.ui.rememberBackgroundValue
import android.content.ClipData
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.SearchBar
import com.galiais.agent.ui.galiaisTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import java.io.File


/** 1. JSON 交互树状查看器（支持折叠展开、关键词过滤与一键复制 JSONPath）。 */
@Composable
internal fun JsonTreeViewer(app: GaliaisApplication, file: File) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    val parsedState by produceState<Pair<Boolean, Any?>>(initialValue = false to null, key1 = file) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val maxBytes = 1_500_000
                val raw = file.inputStream().use { inp ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(32_768)
                    var total = 0
                    while (total < maxBytes) {
                        val n = inp.read(buf, 0, minOf(buf.size, maxBytes - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toByteArray().toString(Charsets.UTF_8)
                }
                JSONTokener(raw).nextValue()
            }.getOrNull()
        }
        value = true to result
    }
    if (!parsedState.first) return
    val parsed = parsedState.second
    if (parsed == null) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            CrispCard { Text("JSON 解析失败，请点击上方「以代码编辑器打开」查看源码。", color = G.danger) }
        }
        return
    }
    val collapsedSnapshot = collapsed.toMap()
    val rows by rememberBackgroundValue(emptyList<JsonTreeRow>(), parsed, collapsedSnapshot, query) {
        val context = currentCoroutineContext()
        flattenJsonTree(parsed, collapsedSnapshot, query, checkCancelled = { context.ensureActive() })
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SearchBar(value = query, onValueChange = { query = it }, placeholder = "搜索 JSON 键或值…")
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(rows, key = { it.path }, contentType = { if (it.expandable) "json-node" else "json-leaf" }) { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (row.expandable) collapsed[row.path] = !(collapsed[row.path] == true)
                            else scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("json", "${row.path} = ${row.valuePreview}").toClipEntry())
                                app.conversations.notify("已复制 ${row.path}")
                            }
                        }
                        .padding(start = (minOf(row.depth, 8) * 14).dp, top = 4.dp, bottom = 4.dp, end = 6.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        if (row.expandable) (if (collapsed[row.path] == true) "▸" else "▾") else "·",
                        style = SolTextRole.Code.style(),
                        color = G.accent,
                    )
                    Text(row.keyLabel.take(120), maxLines = 1, overflow = TextOverflow.Ellipsis, style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.artifact)
                    Text(row.valuePreview, style = SolTextRole.Code.style(), color = if (row.expandable) G.inkMuted else G.ink, modifier = Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 2. CSV / TSV 冻结表头二维表格查看器。 */
@Composable
internal fun CsvTableViewer(file: File, isTsv: Boolean) {
    var query by remember { mutableStateOf("") }
    val tableState by produceState<List<List<String>>?>(initialValue = null, key1 = file, key2 = isTsv) {
        value = withContext(Dispatchers.IO) {
            val delim = if (isTsv) '\t' else ','
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    seq.take(1000).map { line -> parseCsvRow(line, delim) }.toList()
                }
            }.getOrDefault(emptyList())
        }
    }
    val table = tableState ?: return
    val headers = table.firstOrNull().orEmpty()
    val body = remember(table, query) {
        val q = query.trim().lowercase()
        val data = table.drop(1)
        if (q.isEmpty()) data else data.filter { row -> row.any { it.lowercase().contains(q) } }
    }
    val hScroll = rememberScrollState()
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.85f, 1.5f)
    val rawColWidthsDp = remember(headers, body, fontScale) {
        computeStringTableColumnWidthsDp(headers, body, minColDp = 88f, maxColDp = 240f, fontScale = fontScale)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SearchBar(value = query, onValueChange = { query = it }, placeholder = "筛选表格 · ${body.size} 行 × ${headers.size} 列")
        Surface(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            shape = D.shape(10.dp),
            color = G.surface,
            border = BorderStroke(D.borderWidth, G.border),
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val containerWidthDp = maxWidth.value
                val colWidths = remember(rawColWidthsDp, containerWidthDp) {
                    expandTableColumnWidthsToFill(rawColWidthsDp, containerWidthDp).map { it.dp }
                }
                val totalWidth = remember(colWidths, maxWidth) {
                    val sum = colWidths.fold(0.dp) { acc, w -> acc + w }
                    if (sum >= maxWidth) sum else maxWidth
                }
                Column(Modifier.fillMaxSize()) {
                    if (headers.isNotEmpty()) {
                        Box(Modifier.fillMaxWidth().horizontalScroll(hScroll)) {
                            Row(Modifier.width(totalWidth).background(G.surfaceSubtle).padding(vertical = 8.dp)) {
                                headers.forEachIndexed { cIdx, col ->
                                    val w = colWidths.getOrElse(cIdx) { 128.dp }
                                    Text(col, style = SolTextRole.Code.style(), fontWeight = FontWeight.Bold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(w).padding(horizontal = 10.dp))
                                }
                            }
                        }
                        HorizontalDivider(thickness = D.hairline, color = G.border)
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(body.size, key = { it }, contentType = { "csv-row" }) { idx ->
                            val row = body[idx]
                            Box(Modifier.fillMaxWidth().horizontalScroll(hScroll)) {
                                Column(Modifier.width(totalWidth)) {
                                    Row(
                                        Modifier
                                            .width(totalWidth)
                                            .background(if (idx % 2 == 0) G.surface else G.surfaceSubtle.copy(alpha = 0.5f))
                                            .padding(vertical = 7.dp),
                                    ) {
                                        for (c in 0 until maxOf(headers.size, row.size)) {
                                            val w = colWidths.getOrElse(c) { 128.dp }
                                            Text(row.getOrElse(c) { "" }, style = SolTextRole.Code.style(), color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(w).padding(horizontal = 10.dp))
                                        }
                                    }
                                    if (idx < body.lastIndex) {
                                        HorizontalDivider(Modifier.width(totalWidth), thickness = D.hairline, color = G.border)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun parseCsvRow(line: String, delim: Char): List<String> {
    val res = mutableListOf<String>()
    val cur = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            ch == '"' -> {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') { cur.append('"'); i++ }
                else inQuotes = !inQuotes
            }
            ch == delim && !inQuotes -> { res += cur.toString(); cur.clear() }
            else -> cur.append(ch)
        }
        i++
    }
    res += cur.toString()
    return res
}

/** 3. 字体样本预览器（TTF / OTF）。 */
@Composable
internal fun FontSpecimenViewer(file: File) {
    var sample by remember { mutableStateOf("$APP_NAME 文件管理器 · The quick brown fox jumps over 0123456789") }
    val fontState by produceState<Pair<Boolean, FontFamily?>>(initialValue = false to null, key1 = file) {
        val ff = withContext(Dispatchers.IO) {
            runCatching { FontFamily(Typeface.createFromFile(file)) }.getOrNull()
        }
        value = true to ff
    }
    if (!fontState.first) return
    val fontFamily = fontState.second
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GaliaisTextField(value = sample, onValueChange = { sample = it }, label = { Text("自定义预览文本") }, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
        if (fontFamily == null) {
            CrispCard { Text("无法加载该字体格式进行渲染预览。", color = G.danger) }
        } else {
            listOf(14, 20, 28, 40).forEach { spSize ->
                CrispCard {
                    Text("${spSize}sp", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    Text(sample, fontFamily = fontFamily, fontSize = spSize.sp, lineHeight = (spSize * 1.35f).sp, color = G.ink)
                }
            }
        }
    }
}
