package com.galiais.agent.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection

private val repoName = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
private val docName = Regex("[\\p{L}\\p{N}_./-]{1,512}")
private val oid = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
internal fun validIssueRepo(value: String) = repoName.matches(value) && value.substringAfter('/') !in setOf(".", "..")
internal fun validDocsPath(value: String) = docName.matches(value) &&
    value.split('/').all { it.isNotEmpty() && !it.startsWith('.') } &&
    value != "docs/releases" && !value.startsWith("docs/releases/")

internal data class LinkFailure(val file: String, val line: Int, val target: String, val reason: String, val replacement: String?)
internal data class LinkNotice(val source: String, val ref: String, val revision: Long, val targets: Set<String>)
internal data class IssueCursor(val since: Long, val page: Int = 1)
internal data class IssuePage(val from: IssueCursor, val next: IssueCursor, val notices: List<LinkNotice>, val more: Boolean)
internal class IssueLimited(val until: Long) : IllegalStateException("GitHub 请求已限流")

private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it) }

/** Only frozen audit data is exported. Never apply a patch to the user's checkout. */
class LinkAudit private constructor(
    internal val head: String, internal val input: String, internal val checks: Int, internal val ignored: Int,
    internal val failures: List<LinkFailure>, internal val patch: String?, internal val digest: String?,
    internal val json: JSONObject,
) {
    internal val targets = failures.map { it.target }.toSet()

    companion object {
        internal fun parse(plan: MaintenancePlan, raw: JSONObject): LinkAudit {
            val head = raw.getString("head")
            val input = raw.getString("input")
            check(oid.matches(head) && input.matches(Regex("[a-f0-9]{64}")) && plan.kind == CheckKind.LINKS &&
                raw.getString("branch") == plan.branch && raw.getString("identity") == plan.identity)
            val r = raw.getJSONObject("report")
            val checks = r.getInt("checks")
            val ignored = r.getInt("ignored")
            val patch = r.str("patch")
            val digest = r.str("digest")
            val issues = r.getJSONArray("issues")
            fun inScope(path: String) = validDocsPath(path) && path.startsWith(plan.file + "/")
            val failures = (0 until issues.length()).map { i ->
                val item = issues.getJSONObject(i)
                LinkFailure(item.getString("file"), item.getInt("line"), item.getString("target"),
                    item.getString("reason"), item.str("replacement"))
            }
            check(checks in 0..12000 && ignored >= 0 && failures.size <= minOf(checks, 256))
            check(raw.getBoolean("ok") == (raw.getString("code") == "pass"))
            check(when (raw.getString("code")) {
                "pass" -> checks > 0 && failures.isEmpty()
                "broken-links" -> failures.isNotEmpty()
                "unsupported" -> checks == 0 && failures.isEmpty()
                else -> false
            })
            check(r.getBoolean("verified") == (patch != null))
            if (patch != null) {
                check(ignored == 0 && failures.isNotEmpty() && oid.matches(r.getString("parent")) &&
                    patch.isNotEmpty() && patch.toByteArray().size <= 256 * 1024 && sha256(patch) == digest)
                check(failures.all { it.line > 0 && it.reason == "missing" && inScope(it.file) &&
                    inScope(it.target) && it.replacement != null && inScope(it.replacement) })
                val files = failures.map { it.file }.distinct()
                val headers = patch.lineSequence().filter { it.startsWith("diff --git ") }.toList()
                check(headers == files.map { "diff --git a/$it b/$it" })
            } else check(digest == null)
            return LinkAudit(head, input, checks, ignored, failures, patch, digest, raw)
        }
    }
}

internal data class LinkResult(val audit: LinkAudit, val notices: List<LinkNotice>, val sync: String) {
    fun drafts(): String = notices.joinToString("\n\n") { n ->
        val origin = if (n.source == "github") "GitHub #" + n.ref else "本地反馈 " + n.ref
        val conclusion = if (audit.patch != null) "已生成候选补丁并复验，尚未合入或发布。" else "目标仍需核对。"
        "$origin\n本地检查发现相关文档链接异常。$conclusion"
    }

    fun zip(): ByteArray {
        val patch = checkNotNull(audit.patch)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            entry("fix.patch", patch)
            val evidence = JSONObject(audit.json.toString())
            evidence.getJSONObject("report").remove("patch")
            evidence.put("feedback", sync)
            entry("evidence.json", evidence.toString(2))
            if (notices.isNotEmpty()) entry("drafts.txt", drafts())
        }
        return output.toByteArray()
    }
}

/** A public issues feed. Store references and paths only. */
internal object MaintenanceIssues {
    private const val PAGE = 30
    private val token = Regex("[\\p{L}\\p{N}_./-]+")
    fun backoff(now: Long, code: Int, remaining: String?, reset: String?, retry: String?): Long? {
        if (code != 429 && !(code == 403 && (remaining == "0" || retry != null))) return null
        val seconds = retry?.toLongOrNull()?.takeIf { it in 1..(Long.MAX_VALUE - now) / 1000 }
        val epoch = reset?.toLongOrNull()?.takeIf { remaining == "0" && it in 1..Long.MAX_VALUE / 1000 }
        return maxOf(seconds?.let { now + it * 1000 } ?: 0L, epoch?.times(1000) ?: 0L)
            .takeIf { it > now } ?: (now + 60_000L)
    }
    fun initial(plan: MaintenancePlan, now: Long) = IssueCursor(
        if (plan.options.unlimitedLookback) 0L else (now - plan.lookbackDays * DAY).coerceAtLeast(0) / 1000,
    )
    fun parse(plan: MaintenancePlan, cursor: IssueCursor, items: JSONArray): IssuePage {
        require(validIssueRepo(plan.github) && cursor.page > 0 && items.length() <= PAGE)
        var latest = cursor.since
        val notices = buildList {
            for (index in 0 until items.length()) {
                val issue = items.getJSONObject(index)
                val at = Instant.parse(issue.getString("updated_at")).epochSecond
                require(at >= latest)
                latest = at
                if (issue.has("pull_request")) continue
                val number = issue.getLong("number")
                require(number > 0 && issue.getString("state") in setOf("open", "closed"))
                val targets = if (issue.getString("state") == "closed") emptySet() else {
                    val text = issue.optString("title") + "\n" + issue.str("body").orEmpty()
                    token.findAll(text).map { it.value.removePrefix("./").trimEnd('.') }
                        .filter { it.startsWith(plan.file + "/") && validDocsPath(it) }.toSet()
                }
                check(targets.size <= 128)
                add(LinkNotice("github", number.toString(), at, targets))
            }
        }
        // Overlap the last second. Only advance a page number while the timestamp is unchanged.
        val since = maxOf(cursor.since, latest - 1)
        val more = items.length() == PAGE
        val next = IssueCursor(since, if (more && since == cursor.since) Math.addExact(cursor.page, 1) else 1)
        return IssuePage(cursor, next, notices, more)
    }

    suspend fun pull(plan: MaintenancePlan, cursor: IssueCursor): IssuePage = withContext(Dispatchers.IO) {
        require(validIssueRepo(plan.github) && cursor.page > 0)
        val url = URL("https://api.github.com/repos/" + plan.github + "/issues?state=all&sort=updated&direction=asc" +
            "&since=" + Instant.ofEpochSecond(cursor.since) + "&page=" + cursor.page + "&per_page=$PAGE")
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "PurrCat-Maintenance")
            val code = connection.responseCode
            backoff(System.currentTimeMillis(), code, connection.getHeaderField("X-RateLimit-Remaining"),
                connection.getHeaderField("X-RateLimit-Reset"), connection.getHeaderField("Retry-After"))
                ?.let { throw IssueLimited(it) }
            check(code == 200) { "GitHub 返回 HTTP $code" }
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(bytes.size() + n <= 4 * 1024 * 1024)
                    bytes.write(buffer, 0, n)
                }
            }
            parse(plan, cursor, JSONArray(bytes.toString("UTF-8")))
        } finally { connection.disconnect() }
    }
}
