package com.galiais.agent.engine.mobile

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * 吸收 Codex Skydive `ComputerUseCore.UIElementTreeTransformation` 的 9 道移动端无障碍 UI 树语义裁剪与焦点提取器：
 * 1. 剔除不可见/零尺寸且无语义包装容器；
 * 2. 剔除无描述的禁用装饰节点（保留带文案的禁用按钮，让模型感知不可点状态）；
 * 3. 关联相邻标题与无文案交互控件（如开关/输入框）；
 * 4. 将单一子文案折叠进可点击父容器，去重嵌套节点；
 * 5. 合并高度重合边界框（<= 6px）的冗余层级；
 * 6. 折叠连续重复静态装饰文案；
 * 7. 合并同行相邻纯文本片段；
 * 8. 缩短超长 URL（保留域名与主路径，避免单条链接吞噬大量 Token）；
 * 9. 提取焦点元素、选中/编辑状态及隐私密码框摘要（对齐 `FocusedUIElementContext`）。
 */
internal object SkydiveUiPruner {

    private val URL_RE = Regex("""https?://[^\s"'<>()]{49,}""", RegexOption.IGNORE_CASE)

    private val INCOGNITO_TITLE_PATTERNS = listOf(
        "incognito", "inprivate", "private browsing", "private tab",
        "无痕", "隐私浏览", "隐私模式", "秘密模式", "シークレット",
        "navigation privée", "navegación privada", "inkognito", "инкогнито",
    )

    data class PruneResult(
        val nodes: List<UiTreeNode>,
        val rawCount: Int,
        val prunedCount: Int,
        val focusedSummary: JSONObject?,
        val passwordNodesDetected: Int,
        val privateContextDetected: Boolean,
        val privateContextReason: String?,
    ) {
        fun toMetadataJson(): JSONObject = JSONObject()
            .put("rawCount", rawCount)
            .put("prunedCount", prunedCount)
            .put("keptCount", nodes.size)
            .put("reductionRatio", if (rawCount > 0) ((prunedCount * 1000) / rawCount) / 1000.0 else 0.0)
            .put("passwordNodesDetected", passwordNodesDetected)
            .put("privateContextDetected", privateContextDetected)
            .apply {
                if (!privateContextReason.isNullOrBlank()) put("privateContextReason", privateContextReason)
                if (focusedSummary != null) put("focused", focusedSummary)
            }
    }

    fun shortenUrls(text: String, individualLimit: Int = 48, totalBudget: Int = 240): String {
        if (text.length <= individualLimit || !text.contains("://")) return text
        var used = 0
        return URL_RE.replace(text) { m ->
            val raw = m.value
            val withoutScheme = raw.substringAfter("://")
            val host = withoutScheme.substringBefore('/').substringBefore('?')
            val pathPart = withoutScheme.substringAfter('/', "").substringBefore('?').substringBefore('#')
            val compact = if (pathPart.isEmpty()) {
                "https://$host/…"
            } else {
                val room = (individualLimit - host.length - 12).coerceAtLeast(6)
                val trimmedPath = if (pathPart.length > room) pathPart.take(room) + "…" else pathPart
                "https://$host/$trimmedPath"
            }
            val finalUrl = if (used + compact.length > totalBudget) "https://$host/…" else compact
            used += finalUrl.length
            finalUrl
        }
    }

    fun detectPrivateScreen(packageName: String, nodes: List<UiTreeNode>): String? {
        val pkgLow = packageName.lowercase()
        if (pkgLow.contains("incognito") || pkgLow.contains("private")) {
            return "检测到隐私浏览包名：$packageName"
        }
        var passwordEditable = false
        for (n in nodes) {
            if (n.isPassword && (n.focused || n.editable)) {
                passwordEditable = true
            }
            val combined = "${n.text} ${n.contentDesc}".lowercase()
            if (combined.length in 2..120) {
                for (kw in INCOGNITO_TITLE_PATTERNS) {
                    if (combined.contains(kw)) {
                        return "检测到隐私/无痕浏览界面特征（$kw）"
                    }
                }
            }
        }
        if (passwordEditable) {
            return "检测到焦点密码输入框，已触发隐私保护"
        }
        return null
    }

    fun prune(
        rawNodes: List<UiTreeNode>,
        packageName: String = "",
        maxNodes: Int = 120,
    ): PruneResult {
        if (rawNodes.isEmpty()) {
            return PruneResult(
                nodes = emptyList(),
                rawCount = 0,
                prunedCount = 0,
                focusedSummary = null,
                passwordNodesDetected = 0,
                privateContextDetected = false,
                privateContextReason = null,
            )
        }
        val passwordCount = rawNodes.count { it.isPassword }
        val privateReason = detectPrivateScreen(packageName, rawNodes)
        val focusedNode = rawNodes.firstOrNull { it.focused }
        val focusedSummary = focusedNode?.let { f ->
            JSONObject()
                .put("index", f.index)
                .put("className", f.className.substringAfterLast('.'))
                .put("resourceId", f.resourceId)
                .put("editable", f.editable)
                .put("isPassword", f.isPassword)
                .put("text", if (f.isPassword) "[REDACTED_PASSWORD]" else shortenUrls(f.text.take(120)))
                .put("hint", if (f.isPassword) "" else f.hintText.take(80))
                .put("bounds", JSONArray().put(f.left).put(f.top).put(f.right).put(f.bottom))
        }

        // Pass 1 & 2: 过滤零尺寸/无语义包装节点与无文案禁用装饰节点
        val stage1 = ArrayList<UiTreeNode>(rawNodes.size)
        for (n in rawNodes) {
            if (n.width <= 1 || n.height <= 1) continue
            val hasLabel = n.text.isNotBlank() || n.contentDesc.isNotBlank() || n.hintText.isNotBlank() || n.stateDescription.isNotBlank()
            val interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.focused
            if (!hasLabel && !interactive && !n.isPassword) continue
            if (!n.enabled && !hasLabel && !n.isPassword) continue
            stage1 += n.copy(
                text = if (n.isPassword) "[REDACTED_PASSWORD]" else shortenUrls(n.text.trim()),
                contentDesc = if (n.isPassword) "[REDACTED_PASSWORD]" else shortenUrls(n.contentDesc.trim()),
                hintText = if (n.isPassword) "" else shortenUrls(n.hintText.trim()),
            )
        }

        // Pass 3 & 4: 将内部纯文本子节点折叠到可点击/可选中父容器，并关联同行相邻标题
        val consumed = BooleanArray(stage1.size)
        val stage2 = ArrayList<UiTreeNode>(stage1.size)
        for (i in stage1.indices) {
            if (consumed[i]) continue
            var cur = stage1[i]
            val curInteractive = cur.clickable || cur.longClickable || cur.editable
            if (curInteractive) {
                val childTexts = LinkedHashSet<String>()
                if (cur.text.isNotBlank()) childTexts += cur.text
                for (j in stage1.indices) {
                    if (i == j || consumed[j]) continue
                    val cand = stage1[j]
                    val candInteractive = cand.clickable || cand.longClickable || cand.editable || cand.scrollable
                    if (candInteractive) continue
                    val contained = cand.left >= cur.left - 8 && cand.top >= cur.top - 8 &&
                        cand.right <= cur.right + 8 && cand.bottom <= cur.bottom + 8
                    if (contained) {
                        val t = cand.text.ifBlank { cand.contentDesc }
                        if (t.isNotBlank()) childTexts += t
                        consumed[j] = true
                    }
                }
                // Pass 3: 若交互控件仍无标签（如 Switch/CheckBox），尝试关联左侧同行静态标题
                if (childTexts.isEmpty() && cur.contentDesc.isBlank() && cur.hintText.isBlank()) {
                    var bestIdx = -1
                    var bestDist = Int.MAX_VALUE
                    for (j in stage1.indices) {
                        if (i == j || consumed[j]) continue
                        val cand = stage1[j]
                        if (cand.clickable || cand.editable || cand.scrollable) continue
                        val label = cand.text.ifBlank { cand.contentDesc }
                        if (label.isBlank()) continue
                        val sameRow = abs(cand.centerY - cur.centerY) <= maxOf(cur.height, cand.height, 44)
                        val leftOf = cand.right <= cur.left + 48 && cand.left < cur.left
                        if (sameRow && leftOf) {
                            val dist = abs(cur.left - cand.right)
                            if (dist < bestDist) {
                                bestDist = dist
                                bestIdx = j
                            }
                        }
                    }
                    if (bestIdx >= 0) {
                        val title = stage1[bestIdx].text.ifBlank { stage1[bestIdx].contentDesc }
                        cur = cur.copy(contentDesc = title.take(120))
                    }
                } else if (childTexts.isNotEmpty()) {
                    val merged = childTexts.joinToString(" · ").take(180)
                    if (merged != cur.text) cur = cur.copy(text = merged)
                }
            }
            stage2 += cur
        }

        // Pass 5, 6 & 7: 去重重合冗余层级、折叠连续重复装饰静态文本、合并同行纯文本兄弟
        val stage3 = ArrayList<UiTreeNode>(stage2.size)
        var lastStaticText = ""
        var repeatedStaticCount = 0
        for (n in stage2) {
            if (stage3.size >= maxNodes) break
            val label = n.text.ifBlank { n.contentDesc }
            val interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.focused
            val duplicate = stage3.any { prev ->
                abs(prev.left - n.left) <= 6 &&
                    abs(prev.top - n.top) <= 6 &&
                    abs(prev.right - n.right) <= 6 &&
                    abs(prev.bottom - n.bottom) <= 6 &&
                    prev.text == n.text &&
                    prev.contentDesc == n.contentDesc &&
                    (prev.clickable || !n.clickable) &&
                    (prev.editable || !n.editable)
            }
            if (duplicate) continue

            if (!interactive && label.isNotBlank()) {
                if (label == lastStaticText) {
                    repeatedStaticCount++
                    if (repeatedStaticCount >= 1) continue
                } else {
                    lastStaticText = label
                    repeatedStaticCount = 0
                }
                val prev = stage3.lastOrNull()
                if (prev != null &&
                    !prev.clickable && !prev.longClickable && !prev.editable && !prev.scrollable && !prev.focused &&
                    prev.text.isNotBlank() && n.text.isNotBlank() &&
                    abs(prev.centerY - n.centerY) <= 18 &&
                    n.left >= prev.right - 8 && (n.left - prev.right) <= 64 &&
                    prev.text.length + n.text.length <= 160
                ) {
                    stage3[stage3.lastIndex] = prev.copy(
                        text = "${prev.text} ${n.text}",
                        right = maxOf(prev.right, n.right),
                        top = minOf(prev.top, n.top),
                        bottom = maxOf(prev.bottom, n.bottom),
                    )
                    continue
                }
            } else {
                lastStaticText = ""
                repeatedStaticCount = 0
            }
            stage3 += n
        }

        // 保留原始 index（供 nodeIndex 精确点击与 lastUiNodes 对齐！）
        val prunedCount = (rawNodes.size - stage3.size).coerceAtLeast(0)
        return PruneResult(
            nodes = stage3,
            rawCount = rawNodes.size,
            prunedCount = prunedCount,
            focusedSummary = focusedSummary,
            passwordNodesDetected = passwordCount,
            privateContextDetected = privateReason != null,
            privateContextReason = privateReason,
        )
    }
}
