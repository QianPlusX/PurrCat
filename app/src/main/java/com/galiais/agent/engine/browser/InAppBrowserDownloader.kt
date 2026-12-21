package com.galiais.agent.engine.browser

import android.webkit.CookieManager
import android.webkit.URLUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 受管内置浏览器下载器：
 * - 强制仅允许 http/https，手动校验最多 5 跳重定向并阻断外部源重定向至本机回环地址；
 * - Cookie 仅在同源（scheme + host + port）时附带，防止跨源重定向泄露登录凭据；
 * - 限制最大并发数与单文件 100 MiB 上限，失败自动清理残留分片文件。
 */
internal class InAppBrowserDownloader(
    private val downloadsDir: File,
    private val scope: CoroutineScope,
    private val onAddDownload: (BrowserDownloadItem) -> Unit,
    private val onUpdateDownload: (String, (BrowserDownloadItem) -> BrowserDownloadItem) -> Unit,
    private val onNotify: (String) -> Unit,
    private val onPersist: () -> Unit,
) {
    companion object {
        const val MAX_DOWNLOAD_BYTES = 100L * 1024L * 1024L
        const val MAX_CONCURRENT_DOWNLOADS = 4
        private const val MAX_REDIRECT_HOPS = 5
    }

    private val activeDownloads = AtomicInteger(0)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun cancel(id: String) {
        activeJobs.remove(id)?.cancel()
    }

    fun isInsideDownloadsDir(path: String): Boolean {
        if (path.isBlank()) return false
        return runCatching {
            val base = downloadsDir.canonicalPath
            val target = File(path).canonicalPath
            target.startsWith(base + File.separator)
        }.getOrDefault(false)
    }

    fun start(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        contentLength: Long,
        allowedTunnelPort: Int? = null,
    ) {
        if (!InAppBrowserPromptFormatter.isHttpOrHttps(url)) {
            onNotify("已阻止非 HTTP(S) 协议下载：$url")
            return
        }
        val initialUri = runCatching { URI(url) }.getOrNull()
        val initialOrigin = initialUri?.let { "${it.scheme?.lowercase()}://${it.host?.lowercase()}:${it.port}" }
        if (initialUri != null && InAppBrowserPromptFormatter.isLoopbackHost(initialUri.host)) {
            val matchesTunnel = allowedTunnelPort != null && initialUri.port == allowedTunnelPort
            if (!matchesTunnel) {
                onNotify("已阻止外部页面下载本机回环地址")
                return
            }
        }
        if (activeDownloads.incrementAndGet() > MAX_CONCURRENT_DOWNLOADS) {
            activeDownloads.decrementAndGet()
            onNotify("同时下载任务已达上限（$MAX_CONCURRENT_DOWNLOADS），请稍后再试")
            return
        }

        val id = "dl-${UUID.randomUUID().toString().take(8)}"
        val guessed = runCatching { URLUtil.guessFileName(url, contentDisposition, mimetype) }
            .getOrDefault("download-${System.currentTimeMillis()}.bin")
            .replace(Regex("""[^a-zA-Z0-9._\-\u4e00-\u9fa5]"""), "_")
            .ifBlank { "download-${System.currentTimeMillis()}.bin" }
        downloadsDir.mkdirs()
        val outFile = File(downloadsDir, "${System.currentTimeMillis()}_$guessed")
        onAddDownload(
            BrowserDownloadItem(
                id = id,
                filename = guessed,
                url = url,
                mimeType = mimetype.orEmpty(),
                localPath = outFile.absolutePath,
                bytesTotal = contentLength,
                bytesDownloaded = 0L,
                status = "downloading",
            ),
        )
        onNotify("开始下载：$guessed")
        onPersist()

        val job = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                var currentUrl = url
                var hops = 0
                while (true) {
                    if (!InAppBrowserPromptFormatter.isHttpOrHttps(currentUrl)) {
                        throw IllegalArgumentException("已阻止跳转到不安全协议：$currentUrl")
                    }
                    val curUri = URI(currentUrl)
                    val curHostIsLoopbackOrLocal = InAppBrowserPromptFormatter.isResolvedLoopbackOrLocal(curUri.host)
                    val matchesTunnel = allowedTunnelPort != null &&
                        curUri.port == allowedTunnelPort &&
                        InAppBrowserPromptFormatter.isLoopbackHost(curUri.host)
                    if (curHostIsLoopbackOrLocal && !matchesTunnel) {
                        throw IllegalArgumentException("已阻止下载访问或重定向至本机回环/链路本地地址")
                    }
                    val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        instanceFollowRedirects = false
                        if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                        val curOrigin = "${curUri.scheme?.lowercase()}://${curUri.host?.lowercase()}:${curUri.port}"
                        if (curOrigin == initialOrigin) {
                            val cookie = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                        }
                    }
                    conn?.disconnect()
                    conn = nextConn
                    val code = nextConn.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        if (++hops > MAX_REDIRECT_HOPS) throw IllegalStateException("下载重定向次数过多")
                        val loc = nextConn.getHeaderField("Location")
                            ?: throw IllegalStateException("重定向缺少 Location 头")
                        currentUrl = curUri.resolve(loc).toString()
                        continue
                    }
                    if (code !in 200..299) throw IllegalStateException("HTTP $code")
                    break
                }
                val activeConn = conn
                val total = activeConn.contentLengthLong.takeIf { it > 0 } ?: contentLength
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw IllegalStateException("文件超过内置下载上限（${MAX_DOWNLOAD_BYTES / (1024 * 1024)} MiB）")
                }
                var downloaded = 0L
                var lastReport = 0L
                activeConn.inputStream.use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            downloaded += n
                            if (downloaded > MAX_DOWNLOAD_BYTES) {
                                throw IllegalStateException("下载体积超过 ${MAX_DOWNLOAD_BYTES / (1024 * 1024)} MiB 上限")
                            }
                            output.write(buf, 0, n)
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 250L) {
                                lastReport = now
                                onUpdateDownload(id) { it.copy(bytesTotal = total, bytesDownloaded = downloaded) }
                            }
                        }
                    }
                }
                onUpdateDownload(id) {
                    it.copy(bytesTotal = if (total > 0) total else downloaded, bytesDownloaded = downloaded, status = "completed")
                }
                onNotify("下载完成：$guessed")
            } catch (e: CancellationException) {
                runCatching { if (outFile.exists()) outFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { if (outFile.exists()) outFile.delete() }
                onUpdateDownload(id) { it.copy(status = "failed", error = e.message ?: "下载失败") }
                onNotify("下载失败：${e.message}")
            } finally {
                activeJobs.remove(id)
                runCatching { conn?.disconnect() }
                activeDownloads.decrementAndGet()
                onPersist()
            }
        }
        activeJobs[id] = job
    }
}
