package com.galiais.agent.engine.terminal

/** Warp 风格敏感信息视觉脱敏模式（源自 `safe_mode_settings.rs`）。 */
enum class SecretRedactionMode(val id: String, val label: String) {
    OFF("off", "关闭"),
    ASTERISKS("asterisks", "星号遮罩"),
    STRIKETHROUGH("strikethrough", "删除线");

    companion object {
        fun fromId(id: String?): SecretRedactionMode = entries.firstOrNull { it.id == id } ?: OFF
    }
}

/** 单行内命中的敏感凭据物理列区间。 */
data class TerminalSecretSpan(
    val startCol: Int,
    val endCol: Int,
    val ruleName: String,
    val key: String,
)

/**
 * 完整移植 Warp `crates/secret_redaction/src/lib.rs` 并对齐 runtime `credential-redactor.mjs`：
 * - 单次快速门控 `mightContainSecret`（在运行多条正则前 0 分配短路无凭据文本）；
 * - 覆盖 OpenAI / Anthropic / Generic sk- / AWS（含 300 字符配对 Secret 与 KV）/ GitHub / GitLab /
 *   Google / Stripe / Slack / Telegram / Discord / npm / PyPI / SendGrid / DigitalOcean / HuggingFace /
 *   Docker Hub / PEM 私钥（完整与截断含 RFC 1421 头）/ Bearer & Authorization / URI 凭据 / JWS & JWE /
 *   Fireworks / Warp / Firebase / IPv4 / IPv6 / MAC / Phone；
 * - 支持 `redactAndClip` 强制先全文脱敏再截断，与可选 `preserveSafeIdentifiers` 保留孤立 AKIA/ASIA/AROA/AIDA 与 Git SHA。
 */
object TerminalSecretRedactor {
    private data class Rule(
        val name: String,
        val regex: Regex,
        val valueGroup: Int = 0,
        val isSafeIdentifier: Boolean = false,
    )

    private const val MIN_SCAN_LEN = 7
    private const val AWS_PAIR_WINDOW = 300

    private val FAST_GATE_REGEX = Regex(
        listOf(
            "sk-",
            "AIza",
            "GOCSPX-",
            "AKIA|A3T|AGPA|AIDA|AROA|AIPA|ANPA|ANVA|ASIA",
            "AccessKey|aws_secret_access_key|AWS_SECRET_ACCESS_KEY|aws_session_token|AWS_SESSION_TOKEN|SessionToken|sessionToken",
            "PRIVATE KEY-----",
            "github_pat_|gh[pousr]_",
            "glpat-",
            "k_(?:test|live)_",
            "xox[baprs]-|xapp-",
            "SG\\.",
            "npm_",
            "pypi-",
            "_v1_",
            "hf_",
            "dckr_pat_",
            "fw_",
            "wk-",
            "\\.firebaseapp\\.com",
            "ey[A-Za-z0-9_\\-=]{10,}\\.",
            "[0-9]{6,}:[A-Za-z0-9_\\-]{30}",
            "[MNO][A-Za-z0-9_\\-]{22,30}\\.",
            "://[^\\s:/@]*:[^\\s/]+@",
            "[Aa][Uu][Tt][Hh][Oo][Rr][Ii\\u0130\\u0131][Zz][Aa][Tt][Ii\\u0130\\u0131][Oo][Nn]",
            "[Bb][Ee][Aa][Rr][Ee][Rr]\\s",
            "(?:\\d{1,3}\\.){3}\\d{1,3}",
            "[0-9A-Fa-f]{1,4}:[0-9A-Fa-f:]*:",
            "(?:[0-9A-Fa-f]{2}[:-]){2}",
            "\\d{3}\\)?[\\s.\\-]\\d{3}[\\s.\\-]\\d{4}",
        ).joinToString("|"),
    )

    private val AWS_KEY_ID_REGEX = Regex("""(?<![A-Za-z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Za-z0-9])""")
    private val AWS_SECRET_CANDIDATE_REGEX = Regex("""(?<![A-Za-z0-9/+])[A-Za-z0-9/+]{38,40}={0,2}(?![A-Za-z0-9/+=])""")
    private val HEX_40_OR_64_REGEX = Regex("""^(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})\z""")

    private val RULES: List<Rule> = listOf(
        Rule(
            "PEM Private Key",
            Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[ \t]*(?:\r?\n)(?:(?:Proc-Type|DEK-Info):[^\r\n]*(?:\r?\n))*(?:\r?\n)?(?:[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----|[A-Za-z0-9+/=]{16,}[ \t]*(?=\r?\n|\z|["'…]|\.\.\.)(?:(?:\r?\n)[A-Za-z0-9+/=]{1,}[ \t]*(?=\r?\n|\z|["'…]|\.\.\.))*)"""),
        ),
        Rule(
            "AWS Secret KV",
            Regex("""\b(?:aws_secret_access_key|AWS_SECRET_ACCESS_KEY|aws_session_token|AWS_SESSION_TOKEN|[A-Za-z0-9_]*SecretAccessKey|secretAccessKey|[A-Za-z0-9_]*SessionToken|sessionToken)["']?\s*[:=]\s*["']?([^\s"',;}\]\r\n]{16,})"""),
            valueGroup = 1,
        ),
        Rule(
            "Authorization Token",
            Regex("""(?:(?:[Pp][Rr][Oo][Xx][Yy]-)?[Aa][Uu][Tt][Hh][Oo][Rr][Ii\u0130\u0131][Zz][Aa][Tt][Ii\u0130\u0131][Oo][Nn]["']?\s*[:=]\s*["']?(?:(?:Bearer|Basic|Token|Digest|ApiKey|Bot|OAuth)\s+)?|\b[Bb][Ee][Aa][Rr][Ee][Rr]\s+)([A-Za-z0-9._\-~+/=]{8,})"""),
            valueGroup = 1,
        ),
        Rule(
            "URI Credential",
            Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s:/@"'<>]*:([^\s/"'<>]+)@"""),
            valueGroup = 1,
        ),
        Rule("Anthropic API Key", Regex("""\bsk-ant-[a-zA-Z0-9_\-]{20,120}\b""")),
        Rule("OpenAI Project Key", Regex("""\bsk-(?:proj|svcacct|admin)-[a-zA-Z0-9_\-]{20,160}\b""")),
        Rule("OpenAI API Key", Regex("""\bsk-[a-zA-Z0-9]{48}\b""")),
        Rule("Generic SK API Key", Regex("""\bsk-[a-zA-Z0-9\-]{10,100}\b""")),
        Rule("Google API Key", Regex("""\bAIza[0-9A-Za-z\-_]{35}\b""")),
        Rule("Google OAuth Secret", Regex("""\bGOCSPX-[0-9A-Za-z_\-]{20,}\b""")),
        Rule(
            "AWS Access ID",
            Regex("""\b(AKIA|A3T|AGPA|AIDA|AROA|AIPA|ANPA|ANVA|ASIA)[A-Z0-9]{12,}\b"""),
            isSafeIdentifier = true,
        ),
        Rule("GitHub Fine-Grained PAT", Regex("""\bgithub_pat_[A-Za-z0-9_]{22,255}\b""")),
        Rule("GitHub Classic PAT", Regex("""\bghp_[A-Za-z0-9_]{36,}\b""")),
        Rule("GitHub OAuth Token", Regex("""\bgho_[A-Za-z0-9_]{36,}\b""")),
        Rule("GitHub User Token", Regex("""\bghu_[A-Za-z0-9_]{36,}\b""")),
        Rule("GitHub Server Token", Regex("""\bghs_[A-Za-z0-9_]{36,}\b""")),
        Rule("GitHub Refresh Token", Regex("""\bghr_[A-Za-z0-9_]{36,}\b""")),
        Rule("GitLab PAT", Regex("""\bglpat-[A-Za-z0-9_\-]{20,}\b""")),
        Rule("Stripe Key", Regex("""\b(?:r|s)k_(test|live)_[0-9a-zA-Z]{16,}\b""")),
        Rule("Slack Token", Regex("""\bxox[baprs]-[A-Za-z0-9\-]{10,}\b""")),
        Rule("Slack App Token", Regex("""\bxapp-[0-9]+-[A-Za-z0-9_]+-[0-9]+-[a-fA-F0-9]+\b""")),
        Rule("Telegram Bot Token", Regex("""\b[0-9]{6,12}:[A-Za-z0-9_\-]{30,50}\b""")),
        Rule("Discord Token", Regex("""\b[MNO][A-Za-z0-9_\-]{22,30}\.[A-Za-z0-9_\-]{6}\.[A-Za-z0-9_\-]{27,40}\b""")),
        Rule("SendGrid API Key", Regex("""\bSG\.[A-Za-z0-9_\-]{16,}\.[A-Za-z0-9_\-]{16,}\b""")),
        Rule("npm Token", Regex("""\bnpm_[A-Za-z0-9]{30,}\b""")),
        Rule("PyPI Token", Regex("""\bpypi-[A-Za-z0-9_\-]{30,}\b""")),
        Rule("DigitalOcean Token", Regex("""\bdo[por]_v1_[A-Za-z0-9]{40,}\b""")),
        Rule("HuggingFace Token", Regex("""\bhf_[A-Za-z0-9]{20,}\b""")),
        Rule("Docker Hub PAT", Regex("""\bdckr_pat_[A-Za-z0-9_\-]{20,}\b""")),
        Rule("Fireworks API Key", Regex("""\bfw_[a-zA-Z0-9]{24}\b""")),
        Rule("Warp API Key", Regex("""\bwk-[0-9]+\.[A-Fa-f0-9.\-]+\b""")),
        Rule("Firebase Auth Domain", Regex("""\b[a-z0-9\-]{1,30}\.firebaseapp\.com\b""")),
        Rule("JWE", Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]*\.[A-Za-z0-9_\-]{4,}\.[A-Za-z0-9_\-]{4,}\.[A-Za-z0-9_\-]{4,}\b""")),
        Rule("JWT", Regex("""\b(ey[a-zA-Z0-9_\-=]{10,}\.){2}[a-zA-Z0-9_\-=]{10,}\b""")),
        Rule("IPv4 Address", Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b""")),
        Rule("IPv6 Address", Regex("""\b(?:(?:[0-9A-Fa-f]{1,4}:){1,6}:|(?:[0-9A-Fa-f]{1,4}:){7})[0-9A-Fa-f]{1,4}\b""")),
        Rule("MAC Address", Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")),
        Rule("Phone Number", Regex("""\b(?:\+\d{1,2}\s)?\(?\d{3}\)?[\s.\-]\d{3}[\s.\-]\d{4}\b""")),
    )

    /** 单次快速预过滤门控：返回 false 时可保证不会命中任何脱敏规则。 */
    fun mightContainSecret(input: String): Boolean {
        if (input.length < MIN_SCAN_LEN) return false
        return FAST_GATE_REGEX.containsMatchIn(input)
    }

    private fun looksLikeAwsSecret(candidate: String): Boolean {
        if (candidate.length != 40 || HEX_40_OR_64_REGEX.matches(candidate)) return false
        if (candidate.startsWith("/") && candidate.count { it == '/' } >= 2 && candidate.none { it.isUpperCase() }) return false
        val hasUpper = candidate.any { it in 'A'..'Z' }
        val hasLower = candidate.any { it in 'a'..'z' }
        val hasDigit = candidate.any { it in '0'..'9' }
        val hasSym = candidate.any { it == '+' || it == '/' || it == '=' }
        val classes = (if (hasUpper) 1 else 0) + (if (hasLower) 1 else 0) + (if (hasDigit) 1 else 0) + (if (hasSym) 1 else 0)
        return classes >= 3 || (classes == 2 && (hasDigit || hasSym))
    }

    private fun findPairedAwsSecretRanges(input: String): List<IntRange> {
        if (!input.contains("AKIA") && !input.contains("ASIA")) return emptyList()
        val keyRanges = AWS_KEY_ID_REGEX.findAll(input).map { it.range }.toList()
        if (keyRanges.isEmpty()) return emptyList()
        val hits = ArrayList<IntRange>()
        for (m in AWS_SECRET_CANDIDATE_REGEX.findAll(input)) {
            if (!looksLikeAwsSecret(m.value)) continue
            val r = m.range
            if (keyRanges.any { k -> r.first <= k.last + AWS_PAIR_WINDOW && r.last >= k.first - AWS_PAIR_WINDOW }) {
                hits += r
            }
        }
        return hits
    }

    fun findInRow(absRow: Int, row: TerminalRow): List<TerminalSecretSpan> =
        findLogicalLine(absRow, listOf(row))[absRow].orEmpty()

    /** Each match is scanned once, then split only at physical row boundaries. */
    internal fun findLogicalLine(firstRow: Int, rows: List<TerminalRow>): Map<Int, List<TerminalSecretSpan>> {
        val parts = rows.map { it.toStringWithColMap() }
        val offsets = IntArray(parts.size + 1)
        val text = buildString {
            for ((i, part) in parts.withIndex()) {
                append(part.first)
                offsets[i + 1] = length
            }
        }
        if (!mightContainSecret(text)) return emptyMap()
        val rawHits = ArrayList<Pair<IntRange, String>>()
        for (rule in RULES) {
            for (m in rule.regex.findAll(text)) {
                val range = if (rule.valueGroup > 0) m.groups[rule.valueGroup]?.range else m.range
                if (range != null && !range.isEmpty()) rawHits += range to rule.name
            }
        }
        for (r in findPairedAwsSecretRanges(text)) {
            rawHits += r to "AWS Secret Access Key"
        }
        if (rawHits.isEmpty()) return emptyMap()
        val hits = rawHits.sortedBy { it.first.first }
        val result = mutableMapOf<Int, MutableList<TerminalSecretSpan>>()
        var i = 0
        var row = 0
        while (i < hits.size) {
            val (range, name) = hits[i++]
            var last = range.last
            while (i < hits.size && hits[i].first.first <= last) last = maxOf(last, hits[i++].first.last)
            while (offsets[row + 1] <= range.first) row++
            val key = "$firstRow:${range.first}:$last"
            var r = row
            while (r < parts.size && offsets[r] <= last) {
                val begin = maxOf(0, range.first - offsets[r])
                val end = minOf(parts[r].first.lastIndex, last - offsets[r])
                if (begin <= end) result.getOrPut(firstRow + r) { mutableListOf() }.add(
                    TerminalSecretSpan(parts[r].second[begin], parts[r].third[end], name, key)
                )
                r++
            }
        }
        return result
    }

    fun redactPlainText(input: String, preserveSafeIdentifiers: Boolean = false): String {
        if (!mightContainSecret(input)) return input
        val ranges = ArrayList<IntRange>()
        for (rule in RULES) {
            if (preserveSafeIdentifiers && rule.isSafeIdentifier) continue
            for (m in rule.regex.findAll(input)) {
                val range = if (rule.valueGroup > 0) m.groups[rule.valueGroup]?.range else m.range
                if (range != null && !range.isEmpty()) ranges += range
            }
        }
        ranges.addAll(findPairedAwsSecretRanges(input))
        if (ranges.isEmpty()) return input
        ranges.sortBy { it.first }
        val merged = ArrayList<IntRange>(ranges.size)
        var cur = ranges[0]
        for (i in 1 until ranges.size) {
            val nxt = ranges[i]
            if (nxt.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, nxt.last)
            } else {
                merged += cur
                cur = nxt
            }
        }
        merged += cur
        val sb = StringBuilder(input.length)
        var pos = 0
        for (r in merged) {
            if (r.first > pos) sb.append(input, pos, r.first)
            repeat(r.last - r.first + 1) { sb.append('*') }
            pos = r.last + 1
        }
        if (pos < input.length) sb.append(input, pos, input.length)
        return sb.toString()
    }

    /** 强制先对完整文本脱敏再裁剪，杜绝截断边界泄露半截凭据。 */
    fun redactAndClip(input: String, maxLen: Int, preserveSafeIdentifiers: Boolean = true): String {
        val redacted = redactPlainText(input, preserveSafeIdentifiers)
        if (maxLen <= 0 || redacted.length <= maxLen) return redacted
        return if (maxLen == 1) redacted.substring(0, 1) else redacted.substring(0, maxLen - 1) + "…"
    }
}
