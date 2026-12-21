package com.galiais.agent.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.galiais.agent.engine.DraftAttachmentStore
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.PendingClaudeDocument
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 附件文件视觉分类（驱动图标、色彩徽标与预览模式）。 */
internal enum class FileAttachmentCategory {
    PDF,
    CODE,
    DOCUMENT,
    SPREADSHEET,
    ARCHIVE,
    AUDIO,
    VIDEO,
    DATA,
    GENERIC,
}

private val RASTER_IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")

private val CODE_EXTS = setOf(
    "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx",
    "rs", "go", "c", "cc", "cpp", "cxx", "h", "hpp", "cs", "rb", "php",
    "swift", "m", "mm", "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd",
    "sql", "json", "jsonl", "json5", "yaml", "yml", "toml", "xml", "html",
    "htm", "css", "scss", "sass", "less", "vue", "svelte", "graphql", "gql",
    "proto", "gradle", "properties", "ini", "cfg", "conf", "env", "svg",
    "dockerfile", "makefile", "cmake", "nix", "lua", "r", "dart", "scala",
    "groovy", "diff", "patch", "tex", "bib",
)

private val DOC_TEXT_EXTS = setOf("txt", "md", "markdown", "rst", "adoc", "org", "log", "rtf")
private val DOC_OFFICE_EXTS = setOf("doc", "docx", "odt", "ppt", "pptx", "odp", "epub")
private val SPREADSHEET_EXTS = setOf("csv", "tsv", "xls", "xlsx", "ods")
private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "war", "apk", "aab", "deb", "rpm")
private val AUDIO_EXTS = setOf("mp3", "wav", "m4a", "aac", "ogg", "opus", "flac", "wma", "amr")
private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp", "flv", "ts")
private val DATA_BINARY_EXTS = setOf("db", "sqlite", "sqlite3", "parquet", "avro", "wasm", "so", "dll", "exe", "bin", "dat", "class", "dex", "o", "a")

private val KNOWN_BINARY_EXTS = buildSet {
    add("pdf")
    addAll(DOC_OFFICE_EXTS)
    addAll(setOf("xls", "xlsx", "ods"))
    addAll(ARCHIVE_EXTS)
    addAll(AUDIO_EXTS)
    addAll(VIDEO_EXTS)
    addAll(DATA_BINARY_EXTS)
}

private val KNOWN_TEXT_EXTS = buildSet {
    addAll(CODE_EXTS)
    addAll(DOC_TEXT_EXTS)
    addAll(setOf("csv", "tsv"))
}

private val MIME_BY_EXT = mapOf(
    "pdf" to "application/pdf",
    "txt" to "text/plain",
    "log" to "text/plain",
    "md" to "text/markdown",
    "markdown" to "text/markdown",
    "json" to "application/json",
    "jsonl" to "application/x-ndjson",
    "yaml" to "application/yaml",
    "yml" to "application/yaml",
    "toml" to "application/toml",
    "xml" to "application/xml",
    "svg" to "image/svg+xml",
    "html" to "text/html",
    "htm" to "text/html",
    "css" to "text/css",
    "csv" to "text/csv",
    "tsv" to "text/tab-separated-values",
    "js" to "text/javascript",
    "mjs" to "text/javascript",
    "cjs" to "text/javascript",
    "ts" to "text/typescript",
    "tsx" to "text/tsx",
    "jsx" to "text/jsx",
    "kt" to "text/x-kotlin",
    "kts" to "text/x-kotlin",
    "java" to "text/x-java-source",
    "py" to "text/x-python",
    "rs" to "text/x-rust",
    "go" to "text/x-go",
    "c" to "text/x-c",
    "cpp" to "text/x-c++",
    "h" to "text/x-c",
    "hpp" to "text/x-c++",
    "sh" to "text/x-shellscript",
    "bash" to "text/x-shellscript",
    "zsh" to "text/x-shellscript",
    "sql" to "application/sql",
    "diff" to "text/x-diff",
    "patch" to "text/x-diff",
    "tex" to "application/x-tex",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "zip" to "application/zip",
    "tar" to "application/x-tar",
    "gz" to "application/gzip",
    "tgz" to "application/gzip",
    "7z" to "application/x-7z-compressed",
    "rar" to "application/vnd.rar",
    "apk" to "application/vnd.android.package-archive",
    "mp3" to "audio/mpeg",
    "wav" to "audio/wav",
    "m4a" to "audio/mp4",
    "ogg" to "audio/ogg",
    "opus" to "audio/opus",
    "flac" to "audio/flac",
    "mp4" to "video/mp4",
    "webm" to "video/webm",
    "mov" to "video/quicktime",
    "mkv" to "video/x-matroska",
    "sqlite" to "application/vnd.sqlite3",
    "sqlite3" to "application/vnd.sqlite3",
    "db" to "application/octet-stream",
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "webp" to "image/webp",
    "gif" to "image/gif",
)

internal fun extractFileExtension(name: String): String {
    val clean = name.substringAfterLast('/').substringAfterLast('\\').trim()
    val lower = clean.lowercase(Locale.ROOT)
    if (lower == "dockerfile" || lower == "makefile") return lower
    val dot = lower.lastIndexOf('.')
    return if (dot in 1 until lower.length - 1) lower.substring(dot + 1) else ""
}

/** 光栅图片通过“添加文件”选取时自动分流至图片视觉链路；SVG 等矢量源码保留为文本文件附件。 */
internal fun isRasterImageCandidate(name: String, rawMime: String?): Boolean {
    val mime = rawMime?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (mime == "image/svg+xml") return false
    val ext = extractFileExtension(name)
    if (ext == "svg") return false
    if (mime.startsWith("image/")) return true
    return ext in RASTER_IMAGE_EXTS
}

internal fun resolveEffectiveMimeType(name: String, rawMime: String?): String {
    val ext = extractFileExtension(name)
    val cleanMime = rawMime?.trim()?.substringBefore(';')?.lowercase(Locale.ROOT).orEmpty()
    if (cleanMime.isNotEmpty() && cleanMime != "application/octet-stream" && cleanMime != "binary/octet-stream") {
        return cleanMime
    }
    return MIME_BY_EXT[ext] ?: cleanMime.ifEmpty { "application/octet-stream" }
}

internal fun classifyFileCategory(name: String, mimeType: String?): FileAttachmentCategory {
    val ext = extractFileExtension(name)
    val mime = mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        mime == "application/pdf" || ext == "pdf" -> FileAttachmentCategory.PDF
        ext in SPREADSHEET_EXTS || mime.contains("spreadsheet") || mime.contains("excel") || mime == "text/csv" ->
            FileAttachmentCategory.SPREADSHEET
        ext in ARCHIVE_EXTS || mime.contains("zip") || mime.contains("tar") || mime.contains("gzip") ||
            mime.contains("compressed") || mime == "application/vnd.android.package-archive" ->
            FileAttachmentCategory.ARCHIVE
        mime.startsWith("audio/") || ext in AUDIO_EXTS -> FileAttachmentCategory.AUDIO
        (mime.startsWith("video/") || ext in VIDEO_EXTS) && ext != "ts" -> FileAttachmentCategory.VIDEO
        ext in CODE_EXTS || mime.contains("json") || mime.contains("xml") || mime.contains("javascript") ||
            mime.contains("typescript") || mime.contains("yaml") || mime.contains("sql") || mime == "image/svg+xml" ->
            FileAttachmentCategory.CODE
        ext in DOC_TEXT_EXTS || ext in DOC_OFFICE_EXTS || mime.startsWith("text/") ||
            mime.contains("word") || mime.contains("presentation") || mime.contains("powerpoint") ->
            FileAttachmentCategory.DOCUMENT
        ext in DATA_BINARY_EXTS || mime.contains("sqlite") -> FileAttachmentCategory.DATA
        else -> FileAttachmentCategory.GENERIC
    }
}

internal fun fileBadgeLabel(name: String, mimeType: String?): String {
    val ext = extractFileExtension(name)
    if (ext.isNotEmpty()) {
        return when (ext) {
            "markdown" -> "MD"
            "dockerfile" -> "DOCK"
            "makefile" -> "MAKE"
            "sqlite3" -> "SQLITE"
            else -> ext.uppercase(Locale.ROOT).take(5)
        }
    }
    return when (classifyFileCategory(name, mimeType)) {
        FileAttachmentCategory.PDF -> "PDF"
        FileAttachmentCategory.CODE -> "CODE"
        FileAttachmentCategory.DOCUMENT -> "DOC"
        FileAttachmentCategory.SPREADSHEET -> "SHEET"
        FileAttachmentCategory.ARCHIVE -> "ZIP"
        FileAttachmentCategory.AUDIO -> "AUDIO"
        FileAttachmentCategory.VIDEO -> "VIDEO"
        FileAttachmentCategory.DATA -> "DATA"
        FileAttachmentCategory.GENERIC -> "FILE"
    }
}

internal fun looksLikeUtf8Text(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val sampleLen = minOf(bytes.size, 8192)
    var controlCount = 0
    for (i in 0 until sampleLen) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return false
        if (b < 0x09 || (b in 0x0E..0x1F)) controlCount++
    }
    if (controlCount * 50 > sampleLen) return false
    return runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    }.getOrDefault(false)
}

/**
 * 纯函数分类与封装：
 * - PDF <= 5 MB 标记 `isPdf=true, isBinary=true`（供 Claude 原生 PDF 文档块 + 其余引擎工作区同步）；
 * - 文本/源码 <= 512 KB 标记 `isPdf=false, isBinary=false`（UTF-8 原文，支持预览/Claude 原生文本块/内联）；
 * - 其余任意文件（Office/压缩包/音视频/数据库/超大文本或 >5MB PDF，最高 8 MB）标记 `isPdf=false, isBinary=true`，
 *   自动同步至运行环境工作区供所有 Agent 直接工具读取。
 */
internal fun classifyFileBytes(
    name: String,
    rawMime: String?,
    raw: ByteArray,
): PendingClaudeDocument {
    val cleanName = name.trim().ifBlank { "attachment" }
    val ext = extractFileExtension(cleanName)
    val mime = resolveEffectiveMimeType(cleanName, rawMime)
    val isPdf = mime == "application/pdf" || ext == "pdf"
    if (isPdf) {
        val nativePdf = raw.size <= DraftAttachmentStore.MAX_PDF_NATIVE_BYTES
        return PendingClaudeDocument(
            name = cleanName,
            mimeType = "application/pdf",
            data = Base64.getEncoder().encodeToString(raw),
            isPdf = nativePdf,
            isBinary = true,
        )
    }
    val mimeSuggestsText = mime.startsWith("text/") ||
        mime in setOf("application/json", "application/x-ndjson", "application/yaml", "application/toml", "application/xml", "application/sql", "application/x-tex", "image/svg+xml")
    val candidateText = ext !in KNOWN_BINARY_EXTS && (ext in KNOWN_TEXT_EXTS || mimeSuggestsText || looksLikeUtf8Text(raw))
    if (candidateText && raw.size <= DraftAttachmentStore.MAX_TEXT_RAW_BYTES && looksLikeUtf8Text(raw)) {
        val textMime = if (mime == "application/octet-stream") "text/plain" else mime
        return PendingClaudeDocument(
            name = cleanName,
            mimeType = textMime,
            data = String(raw, Charsets.UTF_8),
            isPdf = false,
            isBinary = false,
        )
    }
    return PendingClaudeDocument(
        name = cleanName,
        mimeType = mime,
        data = Base64.getEncoder().encodeToString(raw),
        isPdf = false,
        isBinary = true,
    )
}

internal sealed interface FileLoadResult {
    data class Loaded(val document: PendingClaudeDocument) : FileLoadResult
    data class RouteAsImage(val uri: Uri) : FileLoadResult
    data class TooLarge(val name: String, val sizeBytes: Long?, val maxBytes: Int) : FileLoadResult
    data class Empty(val name: String) : FileLoadResult
    data class ReadError(val name: String, val reason: String) : FileLoadResult
}

internal suspend fun loadFileAttachment(
    context: Context,
    uri: Uri,
    maxBytes: Int = DraftAttachmentStore.MAX_BINARY_RAW_BYTES,
): FileLoadResult = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    var displayName = "file"
    var reportedSize: Long? = null
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                    c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    val s = c.getLong(sizeIdx)
                    if (s >= 0L) reportedSize = s
                }
            }
        }
    }
    val rawMime = runCatching { resolver.getType(uri) }.getOrNull()
    if (isRasterImageCandidate(displayName, rawMime)) {
        return@withContext FileLoadResult.RouteAsImage(uri)
    }
    if (reportedSize != null && reportedSize > maxBytes.toLong()) {
        return@withContext FileLoadResult.TooLarge(displayName, reportedSize, maxBytes)
    }
    val raw = try {
        resolver.openInputStream(uri)?.use { stream -> readFileStreamBounded(stream, maxBytes) }
            ?: return@withContext FileLoadResult.ReadError(displayName, "无法打开文件流")
    } catch (tooBig: FileTooLargeException) {
        return@withContext FileLoadResult.TooLarge(displayName, tooBig.actualAtLeast, maxBytes)
    } catch (err: Exception) {
        return@withContext FileLoadResult.ReadError(displayName, err.message ?: "读取失败")
    }
    if (raw.isEmpty()) {
        return@withContext FileLoadResult.Empty(displayName)
    }
    FileLoadResult.Loaded(classifyFileBytes(displayName, rawMime, raw))
}

private class FileTooLargeException(val actualAtLeast: Long) : Exception()

private fun readFileStreamBounded(input: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buf)
        if (count < 0) break
        total += count
        if (total > maxBytes.toLong()) throw FileTooLargeException(total)
        out.write(buf, 0, count)
    }
    return out.toByteArray()
}

internal fun estimateDraftPayloadSizeBytes(
    images: List<ImageAttachment>,
    documents: List<PendingClaudeDocument>,
): Long {
    var total = 0L
    images.forEach { total += it.base64.length }
    documents.forEach { doc ->
        total += if (doc.isPdf || doc.isBinary) doc.data.length else doc.data.toByteArray(Charsets.UTF_8).size
    }
    return total
}

internal fun formatMultiFileImportNotice(
    addedCount: Int,
    routedImageCount: Int = 0,
    overflowCount: Int = 0,
    tooLargeCount: Int = 0,
    budgetSkippedCount: Int = 0,
    emptyCount: Int = 0,
    failedCount: Int = 0,
    maxFiles: Int = DraftAttachmentStore.MAX_FILES,
): String? {
    val problems = overflowCount + tooLargeCount + budgetSkippedCount + emptyCount + failedCount
    if (problems == 0) return null
    val parts = buildList {
        if (addedCount > 0) add("已添加 $addedCount 个文件")
        if (routedImageCount > 0) add("$routedImageCount 张图片已按图片导入")
        if (overflowCount > 0) add("超出 $maxFiles 个上限忽略 $overflowCount 个")
        if (tooLargeCount > 0) add("$tooLargeCount 个超过 8 MB 跳过")
        if (budgetSkippedCount > 0) add("$budgetSkippedCount 个因单条总附件超 16 MB 跳过")
        if (emptyCount > 0) add("$emptyCount 个空文件已跳过")
        if (failedCount > 0) add("$failedCount 个读取失败")
    }
    return parts.joinToString("，")
}

/** 合并并发磁盘快照与本地刚添加/移除的文件草稿，避免 IO 挂起期间的选文件操作被旧快照覆盖。 */
internal fun mergeDraftAttachmentDocuments(
    localDocs: List<PendingClaudeDocument>,
    savedDocs: List<PendingClaudeDocument>,
    baselineDocs: List<PendingClaudeDocument>,
    maxFiles: Int = DraftAttachmentStore.MAX_FILES,
): List<PendingClaudeDocument> {
    if (localDocs == baselineDocs) return savedDocs.take(maxFiles)
    val removedFromBaseline = baselineDocs.filter { it !in localDocs }.toSet()
    val addedLocally = localDocs.filter { it !in baselineDocs }
    val keptFromSaved = savedDocs.filter { it !in removedFromBaseline }
    return (keptFromSaved + addedLocally).distinct().take(maxFiles)
}

/** 批量导入用户通过系统文件选择器挑选的任意文件（光栅图自动分流到图片链路，其余分类封装并实时更新导入占位）。 */
internal suspend fun importComposerFileUris(
    context: Context,
    uris: List<Uri>,
    images: List<ImageAttachment>,
    documents: MutableList<PendingClaudeDocument>,
    visionUnsupported: Boolean,
    onImportingDelta: (Int) -> Unit,
    onRouteImages: (List<Uri>) -> Unit,
    onNotify: (String) -> Unit,
) {
    if (uris.isEmpty()) return
    val maxFiles = DraftAttachmentStore.MAX_FILES
    val imageUris = mutableListOf<Uri>()
    var addedCount = 0
    var overflowCount = 0
    var tooLargeCount = 0
    var budgetSkippedCount = 0
    var emptyCount = 0
    var failedCount = 0
    var remainingPending = uris.size
    onImportingDelta(remainingPending)
    try {
        for (uri in uris) {
            val result = try {
                loadFileAttachment(context, uri)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (err: Exception) {
                FileLoadResult.ReadError("file", err.message ?: "读取失败")
            } finally {
                remainingPending--
                onImportingDelta(-1)
            }
            when (result) {
                is FileLoadResult.RouteAsImage -> imageUris += result.uri
                is FileLoadResult.TooLarge -> tooLargeCount++
                is FileLoadResult.Empty -> emptyCount++
                is FileLoadResult.ReadError -> failedCount++
                is FileLoadResult.Loaded -> {
                    if (documents.size >= maxFiles) {
                        overflowCount++
                        continue
                    }
                    val projected = estimateDraftPayloadSizeBytes(images, documents + result.document)
                    if (projected > DraftAttachmentStore.MAX_ROUTE_BYTES) {
                        budgetSkippedCount++
                        continue
                    }
                    documents.add(result.document)
                    addedCount++
                }
            }
        }
    } finally {
        if (remainingPending > 0) onImportingDelta(-remainingPending)
    }
    if (imageUris.isNotEmpty()) {
        if (visionUnsupported) {
            onNotify("当前模型不支持图片输入，已跳过 ${imageUris.size} 张图片")
        } else {
            onRouteImages(imageUris)
        }
    }
    formatMultiFileImportNotice(
        addedCount = addedCount,
        routedImageCount = if (visionUnsupported) 0 else imageUris.size,
        overflowCount = overflowCount,
        tooLargeCount = tooLargeCount,
        budgetSkippedCount = budgetSkippedCount,
        emptyCount = emptyCount,
        failedCount = failedCount,
        maxFiles = maxFiles,
    )?.let(onNotify)
}
