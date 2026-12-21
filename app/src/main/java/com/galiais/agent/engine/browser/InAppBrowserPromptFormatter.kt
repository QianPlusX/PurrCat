package com.galiais.agent.engine.browser

import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder

/**
 * 纯 JVM 可测的内置浏览器协议格式化与安全策略工具：
 * - 视觉批注、标签页显式引用与 Design Editor CSS/文本调整的提示词序列化；
 * - 统一 URL 归一化、本机 Linux VM 端口识别（`localhost:<port>` / `127.0.0.1:<port>`）与危险 Scheme 拦截；
 * - 统一先脱敏后截断的网络头与敏感凭据净化规则。
 */
object InAppBrowserPromptFormatter {
    private val AMBIENT_BLOCK_RE = Regex(
        """(?is)\s*<in-app-browser-context(?:\s[^>]*)?>.*?</in-app-browser-context>\s*""",
    )
    private val AMBIENT_TRUNCATED_TAIL_RE = Regex(
        """(?is)\s*<in-app-browser-context(?:\s[^>]*)?>[\s\S]*$""",
    )
    private val ALLOWED_SCHEMES = setOf("http", "https")
    private val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "intent", "blob", "vbscript", "about")
    private val LOCALHOST_PORT_RE = Regex("""^(?:(https?)://)?(?:localhost|127\.0\.0\.1|\[::1\]):(\d{2,5})([/?#].*)?$""", RegexOption.IGNORE_CASE)
    private val BARE_PORT_RE = Regex("""^:?(\d{4,5})([/?#].*)?$""")
    private val DOMAIN_LIKE_RE = Regex("""^[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?::\d{1,5})?(?:[/?#].*)?$""")
    private val SECRET_HEADER_RE = Regex("""^(authorization|proxy-authorization|cookie|set-cookie|x-api-key|api-key|x-auth-token|x-access-token|x-csrf-token|x-xsrf-token)$""", RegexOption.IGNORE_CASE)
    private val SECRET_TOKEN_RE = Regex("""(Bearer\s+[A-Za-z0-9._~+/=-]{8,}|Basic\s+[A-Za-z0-9+/=]{8,}|sk-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{6,})""")

    data class NormalizedTarget(
        val url: String,
        val displayUrl: String,
        val vmPort: Int? = null,
        val vmPath: String = "/",
        val scheme: String = "http",
        val error: String? = null,
    )

    private val IPV6_LITERAL_RE = Regex("""^[0-9a-f:.]+$""")

    private fun parseNumericIpv4(host: String): Long? {
        if (host.isEmpty()) return null
        val parts = host.split('.')
        if (parts.size !in 1..4) return null
        val values = LongArray(parts.size)
        for (i in parts.indices) {
            val p = parts[i]
            if (p.isEmpty()) return null
            val v = when {
                p.startsWith("0x") && p.length > 2 -> p.substring(2).toLongOrNull(16)
                p.startsWith("0") && p.length > 1 && p.all { it in '0'..'7' } -> p.substring(1).toLongOrNull(8)
                p.all { it in '0'..'9' } -> p.toLongOrNull(10)
                else -> null
            } ?: return null
            if (v < 0L) return null
            values[i] = v
        }
        return when (values.size) {
            1 -> if (values[0] <= 0xFFFF_FFFFL) values[0] else null
            2 -> if (values[0] <= 0xFFL && values[1] <= 0xFF_FFFFL) (values[0] shl 24) or values[1] else null
            3 -> if (values[0] <= 0xFFL && values[1] <= 0xFFL && values[2] <= 0xFFFFL) {
                (values[0] shl 24) or (values[1] shl 16) or values[2]
            } else null
            4 -> if (values.all { it <= 0xFFL }) {
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            } else null
            else -> null
        }
    }

    fun isLoopbackHost(host: String?): Boolean {
        val raw = host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]").orEmpty()
        val h = raw.substringBefore('%').trimEnd('.')
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h == "127.0.0.1" || h == "::1" || h == "::" || h == "0.0.0.0" || h.startsWith("127.")) return true
        parseNumericIpv4(h)?.let { ip ->
            val firstOctet = (ip ushr 24) and 0xFFL
            if (firstOctet == 127L || ip == 0L || ((ip ushr 16) and 0xFFFFL) == 0xA9FEL) return true
        }
        if (':' in h && IPV6_LITERAL_RE.matches(h)) {
            val addr = runCatching { InetAddress.getByName("[$h]") }.getOrNull() ?: return true
            if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress) return true
            val bytes = addr.address
            if (bytes.size == 16 &&
                bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            ) {
                val b0 = bytes[12].toInt() and 0xFF
                val b1 = bytes[13].toInt() and 0xFF
                val b2 = bytes[14].toInt() and 0xFF
                val b3 = bytes[15].toInt() and 0xFF
                if (b0 == 127 || (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 0) || (b0 == 169 && b1 == 254)) return true
            }
        }
        return false
    }

    fun isResolvedLoopbackOrLocal(host: String?): Boolean {
        if (isLoopbackHost(host)) return true
        val h = host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.substringBefore('%')?.trimEnd('.').orEmpty()
        if (h.isEmpty()) return true
        return runCatching {
            InetAddress.getAllByName(h).any { addr ->
                addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress
            }
        }.getOrDefault(false)
    }

    fun isHttpOrHttps(url: String?): Boolean {
        val s = url?.trim().orEmpty()
        val scheme = s.substringBefore(':', "").lowercase()
        return scheme == "http" || scheme == "https"
    }

    fun normalizeInput(rawInput: String, allowSearchFallback: Boolean = true): NormalizedTarget {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() || trimmed.equals("about:blank", ignoreCase = true)) {
            return NormalizedTarget(url = "about:blank", displayUrl = "")
        }

        // Bare VM port shorthand like "5173" or ":3000/dashboard" (user omnibox only)
        if (allowSearchFallback) {
            BARE_PORT_RE.matchEntire(trimmed)?.let { m ->
                val port = m.groupValues[1].toIntOrNull()
                val rawSuffix = m.groupValues[2]
                val path = if (rawSuffix.isEmpty()) "/" else if (rawSuffix.startsWith("/")) rawSuffix else "/$rawSuffix"
                if (port != null && port in 1024..65535) {
                    val display = "http://localhost:$port$path"
                    return NormalizedTarget(url = display, displayUrl = display, vmPort = port, vmPath = path, scheme = "http")
                }
            }
        }

        // Localhost / 127.0.0.1 with port -> candidate for VM tunnel forwarding
        LOCALHOST_PORT_RE.matchEntire(trimmed)?.let { m ->
            val proto = m.groupValues[1].lowercase().ifEmpty { "http" }
            val port = m.groupValues[2].toIntOrNull()
            val rawSuffix = m.groupValues[3]
            val path = if (rawSuffix.isEmpty()) "/" else if (rawSuffix.startsWith("/")) rawSuffix else "/$rawSuffix"
            if (port != null && port in 1..65535) {
                val display = "$proto://localhost:$port$path"
                return NormalizedTarget(url = display, displayUrl = display, vmPort = port, vmPath = path, scheme = proto)
            }
        }

        val schemeMatch = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):""").find(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase()
            if (scheme in BLOCKED_SCHEMES || scheme !in ALLOWED_SCHEMES) {
                return NormalizedTarget(
                    url = "about:blank",
                    displayUrl = trimmed,
                    error = "内置浏览器已阻止不安全协议：$scheme:",
                )
            }
            return try {
                val uri = URI(trimmed)
                val host = uri.host?.lowercase().orEmpty()
                if (host.isEmpty()) {
                    NormalizedTarget("about:blank", trimmed, error = "请输入有效的 HTTP 或 HTTPS 地址")
                } else {
                    NormalizedTarget(url = trimmed, displayUrl = trimmed, scheme = scheme)
                }
            } catch (_: Exception) {
                NormalizedTarget("about:blank", trimmed, error = "网址格式无效：$trimmed")
            }
        }

        if (!trimmed.contains(' ') && DOMAIN_LIKE_RE.matches(trimmed)) {
            val https = "https://$trimmed"
            return NormalizedTarget(url = https, displayUrl = https, scheme = "https")
        }

        if (!allowSearchFallback) {
            return NormalizedTarget("about:blank", trimmed, error = "请输入有效的 HTTP 或 HTTPS 地址")
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val searchUrl = "https://www.bing.com/search?q=$encoded"
        return NormalizedTarget(url = searchUrl, displayUrl = searchUrl, scheme = "https")
    }

    fun isSafeNavigationUrl(url: String?): Boolean {
        val s = url?.trim().orEmpty()
        if (s.isEmpty() || s.equals("about:blank", ignoreCase = true)) return true
        val scheme = s.substringBefore(':', "").lowercase()
        return scheme in ALLOWED_SCHEMES
    }

    fun redactSecretText(raw: String, maxLen: Int = 2000): String {
        val redacted = SECRET_TOKEN_RE.replace(raw, "[REDACTED]")
        return if (redacted.length > maxLen) redacted.take(maxLen) + "…" else redacted
    }

    fun redactHeaders(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (k, v) ->
            if (SECRET_HEADER_RE.matches(k.trim())) "[REDACTED]" else redactSecretText(v, 240)
        }

    /**
     * 清理历史会话中残留的 `<in-app-browser-context ...>...</in-app-browser-context>` 包装块（只读展示/复制/编辑兼容），
     * 新发送的对话不再向用户提示词中自动注入任何浏览器环境块。
     */
    fun stripAmbientContext(text: String): String {
        val withoutAttachments = com.galiais.agent.engine.stripAttachedFilesBlock(text)
        if (withoutAttachments.isEmpty() || !withoutAttachments.contains("<in-app-browser-context", ignoreCase = true)) {
            return withoutAttachments
        }
        val withoutClosed = AMBIENT_BLOCK_RE.replace(withoutAttachments, "\n\n")
        val withoutTail = if (withoutClosed.contains("<in-app-browser-context", ignoreCase = true)) {
            AMBIENT_TRUNCATED_TAIL_RE.replace(withoutClosed, "")
        } else {
            withoutClosed
        }
        return withoutTail.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    /** 显式引用标签页到对话输入框（对标 Codex Tab Mention）。 */
    fun formatTabMention(tab: BrowserTab): String {
        val url = tab.displayUrl.ifBlank { tab.url }
        return buildString {
            appendLine("[内置浏览器标签页]")
            appendLine("- Tab ID: ${tab.id}")
            appendLine("- 标题: ${tab.title}")
            appendLine("- 地址: $url")
            if (tab.vmPort != null) appendLine("- 本地 VM 端口: ${tab.vmPort}")
            if (tab.webMcpTools.isNotEmpty()) {
                appendLine("- WebMCP 工具: ${tab.webMcpTools.joinToString(", ") { it.name }}")
            }
            val recentErrors = tab.consoleLogs.filter { it.level.equals("error", true) }.takeLast(3)
            if (recentErrors.isNotEmpty()) {
                appendLine("- 最近控制台错误:")
                recentErrors.forEach { appendLine("  - ${redactSecretText(it.message, 240)}") }
            }
        }.trim()
    }

    /**
     * 将当前标签页上的可视化评论（元素/区域/选区文本）与 Design Editor CSS/文本修改
     * 序列化为结构化 Agent 提示词（对标 Codex `add-annotations-to-composer`）。
     */
    fun formatAnnotationsPrompt(
        tab: BrowserTab,
        extraInstruction: String = "",
    ): String {
        val activeDesignChanges = tab.designChanges.filter { it.adjustmentCount > 0 || it.note.isNotBlank() }
        if (tab.annotations.isEmpty() && activeDesignChanges.isEmpty()) {
            return extraInstruction.trim()
        }
        val url = tab.displayUrl.ifBlank { tab.url }
        return buildString {
            if (extraInstruction.isNotBlank()) {
                appendLine(extraInstruction.trim())
                appendLine()
            }
            appendLine("""<browser-annotations tabId="${tab.id}" url="$url" title="${tab.title.replace("\"", "'")}">""")
            if (tab.annotations.isNotEmpty()) {
                appendLine("## Visual Comments (${tab.annotations.size})")
                tab.annotations.forEach { ann ->
                    appendLine("### #${ann.number} [${ann.kind.wire}] ${ann.tag.ifBlank { ann.kind.label }}")
                    if (ann.selector.isNotBlank()) appendLine("- Selector: `${ann.selector}`")
                    if (ann.elementPath.isNotBlank()) appendLine("- DOM Path: `${ann.elementPath}`")
                    if (ann.role.isNotBlank() || ann.name.isNotBlank()) {
                        appendLine("- Accessibility: role=${ann.role.ifBlank { "none" }}, name=\"${ann.name}\"")
                    }
                    if (ann.frameworkHint.isNotBlank()) appendLine("- Component: `${ann.frameworkHint}`")
                    appendLine("- Bounds: x=${ann.rect.x}, y=${ann.rect.y}, w=${ann.rect.width}, h=${ann.rect.height} (point ${ann.xPercent}%, ${ann.yPercent}%)")
                    if (ann.selectedText.isNotBlank()) appendLine("- Selected Text: \"${redactSecretText(ann.selectedText, 600)}\"")
                    if (ann.nearbyText.isNotBlank() && ann.selectedText.isBlank()) {
                        appendLine("- Context Text: \"${redactSecretText(ann.nearbyText, 240)}\"")
                    }
                    appendLine("- Comment: ${ann.comment.trim()}")
                }
            }
            if (activeDesignChanges.isNotEmpty()) {
                appendLine("## Design Editor Adjustments (${activeDesignChanges.size})")
                activeDesignChanges.forEachIndexed { i, dc ->
                    appendLine("### Design #${i + 1} <${dc.tag}> `${dc.selector}`")
                    if (dc.elementPath.isNotBlank()) appendLine("- DOM Path: `${dc.elementPath}`")
                    if (dc.frameworkHint.isNotBlank()) appendLine("- Component: `${dc.frameworkHint}`")
                    val diffs = dc.effectiveStyleDiffs()
                    if (diffs.isNotEmpty()) {
                        appendLine("- CSS Changes:")
                        diffs.forEach { (prop, pair) ->
                            appendLine("  - `$prop`: `${pair.first.ifBlank { "(unset)" }}` -> `${pair.second}`")
                        }
                    }
                    if (dc.hasTextDiff) {
                        appendLine("- Text Change: \"${dc.originalText.orEmpty()}\" -> \"${dc.editedText.orEmpty()}\"")
                    }
                    if (dc.note.isNotBlank()) {
                        appendLine("- Note: ${dc.note.trim()}")
                    }
                }
            }
            append("</browser-annotations>")
        }.trim()
    }
}
