package com.galiais.agent.engine.browser

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 内置浏览器有界原子持久化存储（书签、浏览历史、下载记录、浏览器偏好）：
 * - 单项字段与列表总数双侧有界，防止长时间使用导致存储膨胀；
 * - 写入采用同目录 `.tmp` 原子替换，读取损坏时自动保底不阻断启动。
 */
class InAppBrowserStore(private val baseDir: File) {
    companion object {
        const val MAX_BOOKMARKS = 300
        const val MAX_HISTORY = 500
        const val MAX_DOWNLOADS = 200
        private const val MAX_TITLE_LEN = 240
        private const val MAX_URL_LEN = 2048
        private const val MAX_FOLDER_LEN = 64
        private const val STATE_FILE = "browser-store-v1.json"
    }

    data class Snapshot(
        val bookmarks: List<BrowserBookmark> = emptyList(),
        val history: List<BrowserHistoryEntry> = emptyList(),
        val downloads: List<BrowserDownloadItem> = emptyList(),
        val preferences: BrowserPreferences = BrowserPreferences(),
    )

    private val lock = Any()
    private val file: File get() = File(baseDir, STATE_FILE)

    fun load(): Snapshot = synchronized(lock) {
        if (!file.isFile) return Snapshot()
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val bookmarks = parseBookmarks(root.optJSONArray("bookmarks"))
            val history = parseHistory(root.optJSONArray("history"))
            val downloads = parseDownloads(root.optJSONArray("downloads"))
            val prefsObj = root.optJSONObject("preferences")
            val prefs = if (prefsObj != null) {
                BrowserPreferences(
                    showBookmarksBar = prefsObj.optBoolean("showBookmarksBar", false),
                    showDeviceToolbarInNewTabs = prefsObj.optBoolean("showDeviceToolbarInNewTabs", false),
                    showMarkers = prefsObj.optBoolean("showMarkers", true),
                    defaultDesktopUa = prefsObj.optBoolean("defaultDesktopUa", false),
                    followAppDarkTheme = prefsObj.optBoolean("followAppDarkTheme", true),
                )
            } else BrowserPreferences()
            Snapshot(bookmarks, history, downloads, prefs)
        }.getOrElse { Snapshot() }
    }

    fun save(snapshot: Snapshot) = synchronized(lock) {
        runCatching {
            baseDir.mkdirs()
            val root = JSONObject()
            val bmArr = JSONArray()
            snapshot.bookmarks.take(MAX_BOOKMARKS).forEach { b ->
                bmArr.put(JSONObject().apply {
                    put("id", b.id)
                    put("title", b.title.take(MAX_TITLE_LEN))
                    put("url", b.url.take(MAX_URL_LEN))
                    put("folder", b.folder.take(MAX_FOLDER_LEN))
                    put("createdAt", b.createdAt)
                })
            }
            val histArr = JSONArray()
            snapshot.history.take(MAX_HISTORY).forEach { h ->
                histArr.put(JSONObject().apply {
                    put("id", h.id)
                    put("url", h.url.take(MAX_URL_LEN))
                    put("title", h.title.take(MAX_TITLE_LEN))
                    put("visitedAt", h.visitedAt)
                })
            }
            val dlArr = JSONArray()
            snapshot.downloads.take(MAX_DOWNLOADS).forEach { d ->
                dlArr.put(JSONObject().apply {
                    put("id", d.id)
                    put("filename", d.filename.take(MAX_TITLE_LEN))
                    put("url", d.url.take(MAX_URL_LEN))
                    put("mimeType", d.mimeType.take(128))
                    put("localPath", d.localPath.take(512))
                    put("bytesTotal", d.bytesTotal)
                    put("bytesDownloaded", d.bytesDownloaded)
                    put("status", d.status)
                    put("error", d.error.take(240))
                    put("createdAt", d.createdAt)
                })
            }
            root.put("version", 1)
            root.put("bookmarks", bmArr)
            root.put("history", histArr)
            root.put("downloads", dlArr)
            root.put("preferences", JSONObject().apply {
                put("showBookmarksBar", snapshot.preferences.showBookmarksBar)
                put("showDeviceToolbarInNewTabs", snapshot.preferences.showDeviceToolbarInNewTabs)
                put("showMarkers", snapshot.preferences.showMarkers)
                put("defaultDesktopUa", snapshot.preferences.defaultDesktopUa)
                put("followAppDarkTheme", snapshot.preferences.followAppDarkTheme)
            })
            val tmp = File(baseDir, "$STATE_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun parseBookmarks(arr: JSONArray?): List<BrowserBookmark> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until minOf(arr.length(), MAX_BOOKMARKS)) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty() || !InAppBrowserPromptFormatter.isSafeNavigationUrl(url)) continue
                add(BrowserBookmark(
                    id = o.optString("id").ifBlank { "bm-$i" },
                    title = o.optString("title").ifBlank { url }.take(MAX_TITLE_LEN),
                    url = url.take(MAX_URL_LEN),
                    folder = o.optString("folder").ifBlank { "默认书签" }.take(MAX_FOLDER_LEN),
                    createdAt = o.optLong("createdAt", 0L),
                ))
            }
        }
    }

    private fun parseHistory(arr: JSONArray?): List<BrowserHistoryEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until minOf(arr.length(), MAX_HISTORY)) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty() || !InAppBrowserPromptFormatter.isSafeNavigationUrl(url)) continue
                add(BrowserHistoryEntry(
                    id = o.optString("id").ifBlank { "hist-$i" },
                    url = url.take(MAX_URL_LEN),
                    title = o.optString("title").ifBlank { url }.take(MAX_TITLE_LEN),
                    visitedAt = o.optLong("visitedAt", 0L),
                ))
            }
        }
    }

    private fun isInsideDownloadsDir(rawPath: String): Boolean {
        if (rawPath.isBlank()) return true
        return runCatching {
            val dlDir = File(baseDir, "downloads").canonicalPath
            val target = File(rawPath).canonicalPath
            target.startsWith(dlDir + File.separator)
        }.getOrDefault(false)
    }

    private fun parseDownloads(arr: JSONArray?): List<BrowserDownloadItem> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until minOf(arr.length(), MAX_DOWNLOADS)) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("filename").trim()
                if (name.isEmpty()) continue
                val rawLocalPath = o.optString("localPath").take(512)
                val safeLocalPath = if (isInsideDownloadsDir(rawLocalPath)) rawLocalPath else ""
                add(BrowserDownloadItem(
                    id = o.optString("id").ifBlank { "dl-$i" },
                    filename = name.take(MAX_TITLE_LEN),
                    url = o.optString("url").take(MAX_URL_LEN),
                    mimeType = o.optString("mimeType").take(128),
                    localPath = safeLocalPath,
                    bytesTotal = o.optLong("bytesTotal", -1L),
                    bytesDownloaded = o.optLong("bytesDownloaded", 0L),
                    status = o.optString("status", "completed").let { if (it == "downloading") "failed" else it },
                    error = o.optString("error").take(240),
                    createdAt = o.optLong("createdAt", 0L),
                ))
            }
        }
    }
}
