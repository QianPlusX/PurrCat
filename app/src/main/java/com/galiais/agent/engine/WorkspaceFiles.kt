package com.galiais.agent.engine

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.runtime.Immutable

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.LineEnding
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.TextEncoding
import com.galiais.agent.engine.fs.UnifiedFileRepository
import org.json.JSONArray
import java.io.File

@Immutable
data class FileEntry(val name: String, val path: String, val directory: Boolean)

sealed interface FilePreview {
    @Immutable
    data class Text(val content: String, val truncated: Boolean) : FilePreview
    data class Image(val bytes: ByteArray, val mime: String) : FilePreview
    data class Binary(val bytes: Int) : FilePreview
}

@Immutable
data class GitCommit(
    val hash: String,
    val subject: String,
    val author: String,
    val relTime: String,
    val parents: List<String> = emptyList(),
    val refs: List<String> = emptyList(),
)

data class GitOverview(val isRepo: Boolean, val statusText: String, val diffs: List<FileDiff>)

/** Linux 文件通过统一文件服务读写。命令、搜索和 Git 由独立的工作区服务执行。 */
class WorkspaceFiles(private val runtime: RuntimeClient, private val environment: EnvSshRepository) {
    private fun check(path: String) = require(path.startsWith("/") && !path.contains('\u0000') && path.split('/').none { it == ".." }) { "路径无效" }

    private val fm: UnifiedFileRepository get() = (runtime.app as GaliaisApplication).fileManager

    private fun refFor(path: String): FileRef = FileRef(FileScope.LINUX_WORKSPACE, path)

    suspend fun list(path: String): List<FileEntry> = withContext(Dispatchers.IO) {
        check(path)
        fm.list(FileScope.LINUX_WORKSPACE, path, includeHidden = true)
            .map { FileEntry(it.name, it.path, it.isDirectory) }
            .sortedWith(compareBy<FileEntry> { !it.directory }.thenBy { it.name.lowercase() })
    }

    suspend fun isSymbolicLink(path: String): Boolean {
        check(path)
        return fm.stat(refFor(path)).isSymlink
    }

    suspend fun read(path: String, limit: Int = 256 * 1024): FilePreview {
        check(path)
        val ext = path.substringAfterLast('.', "").lowercase()
        val imgMime = when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            else -> null
        }
        val ref = refFor(path)
        val node = fm.stat(ref)
        require(!node.isDirectory) { "无法按文件读取目录" }
        if (imgMime != null && node.size in 1L..(8L * 1024 * 1024)) {
            return FilePreview.Image(readBytes(path), imgMime)
        }
        if (TextCodec.looksBinary(fm.readHeaderBytes(ref, 8192))) {
            return FilePreview.Binary(node.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        val (doc, _) = fm.readTextDocument(ref, maxBytes = limit.toLong())
        return FilePreview.Text(doc.text, doc.truncated || node.size > limit.toLong())
    }

    suspend fun readBytes(path: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray {
        check(path)
        require(maxBytes > 0) { "读取上限无效" }
        return fm.withViewerDescriptor(refFor(path), maxBytes.toLong()) { fd ->
            val length = android.system.Os.fstat(fd).st_size.coerceAtMost(maxBytes.toLong()).toInt()
            val bytes = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = android.system.Os.read(fd, bytes, offset, length - offset)
                if (count <= 0) break
                offset += count
            }
            if (offset == length) bytes else bytes.copyOf(offset)
        }
    }

    suspend fun writeBytes(path: String, bytes: ByteArray, maxBytes: Int = 8 * 1024 * 1024) = withContext(Dispatchers.IO) {
        check(path)
        require(bytes.size <= maxBytes) { "文件超过 ${maxBytes / (1024 * 1024)} MB，无法直接传入工作区" }
        val tmp = File.createTempFile("ws-write-", ".tmp", runtime.app.cacheDir)
        try {
            tmp.writeBytes(bytes)
            fm.writeLocalFileTo(refFor(path), tmp)
            Unit
        } finally { tmp.delete() }
    }

    suspend fun writePreviewToOriginal(path: String, content: String) {
        check(path)
        val cap = 4L * 1024 * 1024
        require(content.toByteArray(Charsets.UTF_8).size <= cap) { "文件超过 4 MiB，无法原位保存" }
        val ref = refFor(path)
        val (original, _) = fm.readTextDocument(ref, maxBytes = cap)
        check(!original.truncated) { "原文件超过 4 MiB，请使用分页代码编辑器" }
        fm.writeTextDocument(ref, content, original.encoding, original.lineEnding)
    }

    suspend fun write(path: String, content: String) {
        check(path)
        require(content.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "文件超过 4 MB，不支持在线保存" }
        val ref = refFor(path)
        val existing = try { fm.readTextDocument(ref, maxBytes = 256 * 1024).first }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        fm.writeTextDocument(ref, content, existing?.encoding ?: TextEncoding.UTF_8, existing?.lineEnding ?: LineEnding.LF)
    }

    suspend fun createDirectory(path: String) {
        check(path)
        val result = exec(listOf("mkdir", "-p", "--", path), "/")
        check(result.exitCode == 0) { result.stderr.ifBlank { "无法创建目录" } }
    }

    suspend fun remove(path: String, recursive: Boolean = true) = withContext(Dispatchers.IO) {
        check(path)
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        require(normalized !in setOf("/", "/home", "/home/agent", DEFAULT_WORKSPACE)) { "不允许删除系统或默认工作区根目录" }
        val ref = refFor(normalized)
        fm.assertWriteAllowed(ref.scope, normalized)
        if (!recursive && fm.stat(ref).isDirectory) {
            val result = exec(listOf("rmdir", "--", normalized), "/")
            check(result.exitCode == 0) { result.stderr.ifBlank { "无法删除目录" } }
        } else fm.delete(ref)
    }

    suspend fun rename(oldPath: String, newPath: String) {
        check(oldPath)
        check(newPath)
        val src = oldPath.trimEnd('/').ifEmpty { "/" }
        val dst = newPath.trimEnd('/').ifEmpty { "/" }
        require(src !in setOf("/", "/home", "/home/agent", DEFAULT_WORKSPACE)) { "不允许重命名系统或默认工作区根目录" }
        if (src == dst) return
        withContext(Dispatchers.IO) {
            fm.assertWriteAllowed(FileScope.LINUX_WORKSPACE, src)
            fm.assertWriteAllowed(FileScope.LINUX_WORKSPACE, dst)
        }
        val parent = src.substringBeforeLast('/', "").ifEmpty { "/" }
        val checkExists = exec(listOf("test", "-e", dst), parent, timeoutMs = 8_000)
        require(checkExists.exitCode != 0) { "目标名称已存在：${dst.substringAfterLast('/')}" }
        val res = exec(listOf("mv", "--", src, dst), parent, timeoutMs = 15_000)
        require(res.exitCode == 0) { res.stderr.ifBlank { res.stdout }.trim().ifBlank { "重命名失败" } }
    }

    /** 在工作区内跨目录模糊搜索文件。 */
    suspend fun fuzzySearch(query: String, root: String): List<FuzzyMatch> {
        check(root)
        val result = runtime.hubRequest("workspace/search", jsonOf("query" to query, "cwd" to root))
        return result.arr("files").objects().map {
            FuzzyMatch(path = it.optString("path"), fileName = it.optString("file_name"))
        }.filter { it.path.isNotBlank() }
    }

    /** 在本地 Linux 环境中执行用户发起的单次命令。 */
    suspend fun exec(command: List<String>, cwd: String, timeoutMs: Int = 30_000): CommandResult {
        check(cwd)
        require(command.isNotEmpty()) { "命令不能为空" }
        val result = runtime.hubRequest(
            "workspace/exec",
            jsonOf(
                "command" to JSONArray(command),
                "cwd" to cwd,
                "env" to environment.effectiveEnvironment(cwd),
                "timeoutMs" to timeoutMs,
                "outputBytesCap" to 256 * 1024,
            ), timeoutMs = timeoutMs.toLong() + 5000,
        )
        return CommandResult(
            exitCode = result.optInt("exitCode", -1),
            stdout = result.optString("stdout"),
            stderr = result.optString("stderr"),
        )
    }

    /** 在当前目录查询 Git 状态与未提交 Diff（包含未跟踪的新增文本文件预览，正确支持中文/非 ASCII 文件名）。 */
    suspend fun gitOverview(cwd: String): GitOverview {
        val status = exec(listOf("git", "-c", "core.quotepath=false", "status", "--short", "-b"), cwd, timeoutMs = 15_000)
        if (status.exitCode != 0) {
            return GitOverview(false, status.stderr.ifBlank { "当前目录不是 Git 仓库" }.trim(), emptyList())
        }
        val diff = exec(listOf("git", "-c", "core.quotepath=false", "diff", "HEAD"), cwd, timeoutMs = 20_000)
        val raw = if (diff.exitCode == 0) diff.stdout else exec(listOf("git", "-c", "core.quotepath=false", "diff"), cwd, timeoutMs = 20_000).stdout
        val diffs = withContext(Dispatchers.Default) { splitMultiFileDiff(raw).toMutableList() }
        val trackedPaths = diffs.map { it.path }.toSet()
        val untrackedRes = exec(listOf("git", "-c", "core.quotepath=false", "ls-files", "--others", "--exclude-standard"), cwd, timeoutMs = 10_000)
        if (untrackedRes.exitCode == 0 && untrackedRes.stdout.isNotBlank()) {
            val base = cwd.trimEnd('/')
            for (rel in untrackedRes.stdout.lineSequence().map { it.trim() }.filter { it.isNotBlank() && it !in trackedPaths }.take(10)) {
                val preview = runCatching { read("$base/$rel", limit = 64 * 1024) }.getOrNull()
                if (preview is FilePreview.Text) {
                    val lines = preview.content.lines()
                    val body = buildString {
                        append("@@ -0,0 +1,${lines.size} @@\n")
                        lines.take(200).forEach { append('+').append(it).append('\n') }
                        if (lines.size > 200) append("已省略 ${lines.size - 200} 行\n")
                    }
                    diffs += FileDiff(path = rel, kind = "add", diff = body)
                }
            }
        }
        return GitOverview(true, status.stdout.trim(), diffs)
    }

    suspend fun gitLog(cwd: String, limit: Int = 25): List<GitCommit> {
        val res = exec(listOf("git", "log", "-n", limit.toString(), "--format=%h%x1f%s%x1f%an%x1f%ar%x1f%p%x1f%D"), cwd, timeoutMs = 12_000)
        if (res.exitCode != 0 || res.stdout.isBlank()) return emptyList()
        return res.stdout.lineSequence().mapNotNull { line ->
            val parts = line.split('\u001F')
            if (parts.size < 4) null
            else {
                val parents = parts.getOrNull(4)?.trim()?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
                val refs = parts.getOrNull(5)?.trim()?.split(',')?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
                GitCommit(
                    hash = parts[0].trim(),
                    subject = parts[1].trim(),
                    author = parts[2].trim(),
                    relTime = parts[3].trim(),
                    parents = parents,
                    refs = refs,
                )
            }
        }.toList()
    }

    suspend fun gitInit(cwd: String): CommandResult =
        exec(listOf("git", "init", "-b", "main"), cwd, timeoutMs = 15_000)

    suspend fun gitBranches(cwd: String): Pair<String, List<String>> {
        val res = exec(listOf("git", "branch", "--format=%(HEAD)|%(refname:short)"), cwd, timeoutMs = 10_000)
        if (res.exitCode != 0) return "" to emptyList()
        var current = ""
        val all = mutableListOf<String>()
        for (line in res.stdout.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.contains('|')) continue
            val isHead = trimmed.startsWith("*|")
            val name = trimmed.substringAfter('|').trim()
            if (name.isNotBlank()) {
                all += name
                if (isHead) current = name
            }
        }
        if (current.isBlank()) {
            val head = exec(listOf("git", "symbolic-ref", "--short", "HEAD"), cwd, timeoutMs = 8_000)
            if (head.exitCode == 0) current = head.stdout.trim()
        }
        return current to all
    }

    suspend fun gitCheckout(cwd: String, branch: String, createNew: Boolean = false): CommandResult {
        val clean = branch.trim()
        require(clean.isNotBlank() && !clean.startsWith("-")) { "分支名无效" }
        val cmd = if (createNew) listOf("git", "checkout", "-b", clean) else listOf("git", "checkout", clean)
        return exec(cmd, cwd, timeoutMs = 20_000)
    }

    suspend fun gitStageAndCommit(cwd: String, message: String): CommandResult {
        val msg = message.trim()
        require(msg.isNotBlank()) { "提交说明不能为空" }
        val checkEmail = exec(listOf("git", "config", "user.email"), cwd, timeoutMs = 8_000)
        if (checkEmail.exitCode != 0 || checkEmail.stdout.isBlank()) {
            exec(listOf("git", "config", "user.name", "$APP_NAME Developer"), cwd, timeoutMs = 8_000)
            exec(listOf("git", "config", "user.email", "agent@galiais.local"), cwd, timeoutMs = 8_000)
        }
        val addRes = exec(listOf("git", "add", "-A"), cwd, timeoutMs = 20_000)
        if (addRes.exitCode != 0) return addRes
        return exec(listOf("git", "commit", "-m", msg), cwd, timeoutMs = 25_000)
    }

    suspend fun gitPull(cwd: String): CommandResult =
        exec(listOf("git", "pull", "--ff-only"), cwd, timeoutMs = 60_000)

    suspend fun gitPush(cwd: String): CommandResult =
        exec(listOf("git", "push", "-u", "origin", "HEAD"), cwd, timeoutMs = 60_000)
}

internal fun splitMultiFileDiff(raw: String): List<FileDiff> {
    if (raw.isBlank()) return emptyList()
    val result = mutableListOf<FileDiff>()
    val current = StringBuilder()
    var path = ""
    var kind = "update"
    fun flush() {
        if (path.isNotBlank() && current.isNotEmpty()) {
            result += FileDiff(path, kind, current.toString())
        }
        current.clear()
        path = ""
        kind = "update"
    }
    for (line in raw.lineSequence()) {
        if (line.startsWith("diff --git ")) {
            flush()
            path = when {
                line.contains(" \"b/") -> line.substringAfterLast(" \"b/").trim().removeSuffix("\"")
                line.contains(" b/") -> line.substringAfterLast(" b/").trim().removeSurrounding("\"")
                else -> line.removePrefix("diff --git ").substringBefore(' ').trim().removeSurrounding("\"").removePrefix("a/").removePrefix("b/")
            }
            current.append(line).append('\n')
        } else {
            if (line.startsWith("new file mode")) kind = "add"
            else if (line.startsWith("deleted file mode")) kind = "delete"
            current.append(line).append('\n')
        }
    }
    flush()
    return result
}
