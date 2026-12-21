package com.galiais.agent.engine.server

import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLConnection

/** 创建文件/目录/文本分享或来宾投递箱时的可选配置。 */
data class QuickShareOptions(
    val ttlMs: Long = 600_000L,
    val accessCode: String = "",
    val maxDownloads: Int = 0,
    val note: String = "",
)

/** 通过来宾投递箱收到的一条文件或文本记录。 */
data class DropReceivedItem(
    val id: String,
    val kind: String, // "file" | "text"
    val name: String,
    val path: String,
    val size: Long,
    val sha256: String,
    val remoteIp: String,
    val receivedAtMs: Long,
    val textPreview: String = "",
) {
    fun json(): JSONObject = obj(
        "id" to id,
        "kind" to kind,
        "name" to name,
        "path" to path,
        "size" to size,
        "sha256" to sha256,
        "remoteIp" to remoteIp,
        "receivedAtMs" to receivedAtMs,
        "textPreview" to textPreview,
    )
}

internal fun guessWebMimeType(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "bmp" -> "image/bmp"
        "ico" -> "image/x-icon"
        "avif" -> "image/avif"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "pdf" -> "application/pdf"
        "md", "markdown" -> "text/markdown; charset=utf-8"
        "txt", "log", "csv", "tsv", "env", "gitignore", "properties", "ini", "toml" -> "text/plain; charset=utf-8"
        "json", "jsonl" -> "application/json; charset=utf-8"
        "xml", "plist" -> "application/xml; charset=utf-8"
        "html", "htm" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js", "mjs", "cjs" -> "text/javascript; charset=utf-8"
        "ts", "tsx", "jsx", "kt", "kts", "java", "py", "go", "rs", "c", "h", "cpp", "hpp",
        "sh", "bash", "zsh", "ps1", "yaml", "yml", "gradle", "sql", "swift", "dart", "rb", "php" -> "text/plain; charset=utf-8"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        "gz", "tgz" -> "application/gzip"
        "tar" -> "application/x-tar"
        "7z" -> "application/x-7z-compressed"
        else -> URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
    }
}

internal fun sanitizeReceivedFileName(raw: String, fallback: String = "received.bin"): String {
    val cleaned = raw
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filter { it.code >= 32 && it != '/' && it != '\\' && it != ':' && it != '*' && it != '?' && it != '"' && it != '<' && it != '>' && it != '|' }
        .trim()
        .trim('.')
        .take(160)
    return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
}

internal fun uniqueChildFile(dir: File, rawName: String): File {
    dir.mkdirs()
    val safe = sanitizeReceivedFileName(rawName)
    var candidate = File(dir, safe)
    if (!candidate.exists()) return candidate
    val dot = safe.lastIndexOf('.')
    val stem = if (dot > 0) safe.substring(0, dot) else safe
    val ext = if (dot > 0) safe.substring(dot) else ""
    var idx = 1
    while (candidate.exists() && idx < 10_000) {
        candidate = File(dir, "$stem ($idx)$ext")
        idx++
    }
    return candidate
}

internal data class ParsedShareLink(val uri: URI, val host: String, val token: String)

internal fun parseQuickTransferLink(rawUrl: String): ParsedShareLink {
    val uri = URI(rawUrl.trim())
    val host = uri.host
    require(uri.scheme in setOf("http", "https") && host != null && uri.userInfo == null) {
        "无效的局域网快传链接"
    }
    val rawPath = uri.rawPath.orEmpty()
    val apiMatch = Regex("^/api/quick-transfer/([a-zA-Z0-9_-]+)$").matchEntire(rawPath)
    val pageMatch = Regex("^/(?:share|s)/([a-zA-Z0-9_-]+)$").matchEntire(rawPath)
    val token = apiMatch?.groupValues?.get(1) ?: pageMatch?.groupValues?.get(1)
        ?: throw IllegalArgumentException("链接不是有效的 PurrCat 分享地址")
    return ParsedShareLink(uri, host, token)
}

internal fun parseContentDispositionFileName(header: String?): String? {
    if (header.isNullOrBlank()) return null
    Regex("""filename\*\s*=\s*UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)?.let { encoded ->
        return runCatching { decode(encoded.trim().trim('"')) }.getOrNull()
    }
    Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)?.let {
        return it
    }
    Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)?.let {
        return it.trim().trim('"')
    }
    return null
}

internal fun fallbackSharePageHtml(): ByteArray =
    "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"/><title>PurrCat 分享</title></head><body><h1>PurrCat 文件分享</h1><p>请使用浏览器访问完整分享页面。</p></body></html>"
        .toByteArray(Charsets.UTF_8)
