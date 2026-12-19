package com.galiais.agent.engine.fs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 目录大小增量索引：首次按需统计子树，之后缓存命中 O(1)；
 * 删除/移动/上传后由调用方 invalidate，打开目录时按父链增量刷新，避免每次浏览都递归 stat。
 *
 * shortcut: 不监听文件系统事件（inotify），外部变化靠 TTL 过期与 invalidate 重算；
 * 需要全盘实时聚合时再升级为事件监听 + 持久化目录树。
 */
internal class FolderSizeIndex(
    private val storageFile: File,
    private val resolve: (FileRef) -> File?,
    private val ttlMs: Long = 30_000L,
    private val maxEntries: Int = 20_000,
) {
    private class Entry(var bytes: Long, var files: Long, var at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val loading = ConcurrentHashMap<String, CompletableDeferred<Long?>>()
    private val saver = Executors.newSingleThreadExecutor { r -> Thread(r, "FolderSizeIndex-save").apply { isDaemon = true } }
    private val saveDirty = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        runCatching { load() }
    }

    private fun key(ref: FileRef) = "${ref.scope.id}:${ref.normalizedPath}"

    /** 已统计的大小；过期或缺失返回 null（调用方再触发 [size]）。 */
    fun cached(ref: FileRef): Long? {
        val entry = entries[key(ref)] ?: return null
        if (System.currentTimeMillis() - entry.at > ttlMs) return null
        return entry.bytes
    }

    /** 统计目录子树大小（并发请求去重）；失败返回 null，不覆盖旧值。 */
    suspend fun size(ref: FileRef, force: Boolean = false): Long? {
        val k = key(ref)
        if (!force) cached(ref)?.let { return it }
        val pending = CompletableDeferred<Long?>()
        val existing = loading.putIfAbsent(k, pending)
        if (existing != null) return existing.await()
        try {
            val result = withContext(Dispatchers.IO) { walk(ref) }
            if (result != null) {
                val previous = entries[k]?.bytes
                entries[k] = Entry(result.first, result.second, System.currentTimeMillis())
                if (previous != null && previous != result.first) propagateDelta(ref, result.first - previous)
                pruneIfNeeded()
                scheduleSave()
            }
            return result?.first
        } finally {
            loading.remove(k, pending)
            pending.complete(entries[k]?.bytes)
        }
    }

    /** 子树内容变了：丢弃该目录及所有下级缓存。 */
    fun invalidate(ref: FileRef) {
        val prefix = key(ref).trimEnd('/') + "/"
        val self = key(ref)
        entries.keys.removeIf { it == self || it.startsWith(prefix) }
    }

    /** 文件级变更后丢弃直接父目录缓存。 */
    fun invalidateParentOf(ref: FileRef) {
        val parent = ref.normalizedPath.substringBeforeLast('/', "").ifEmpty { "/" }
        entries.remove("${ref.scope.id}:$parent")
    }

    private fun propagateDelta(ref: FileRef, delta: Long) {
        if (delta == 0L) return
        var path = ref.normalizedPath
        while (path != "/" && path.isNotEmpty()) {
            path = path.substringBeforeLast('/', "").ifEmpty { "/" }
            val e = entries["${ref.scope.id}:$path"] ?: break
            e.bytes = (e.bytes + delta).coerceAtLeast(0L)
            e.at = System.currentTimeMillis()
        }
    }

    private fun walk(ref: FileRef): Pair<Long, Long>? {
        val root = resolve(ref) ?: return null
        if (!root.isDirectory) return null
        var bytes = 0L
        var files = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (++visited > MAX_SCAN_ENTRIES) return bytes to files
                val isLink = runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                if (isLink) continue
                if (child.isDirectory) stack.addLast(child)
                else {
                    files++
                    bytes += runCatching { child.length() }.getOrDefault(0L)
                }
            }
        }
        return bytes to files
    }

    private fun pruneIfNeeded() {
        if (entries.size <= maxEntries) return
        entries.entries.sortedBy { it.value.at }.take(entries.size - maxEntries)
            .forEach { entries.remove(it.key, it.value) }
    }

    private fun scheduleSave() {
        if (!saveDirty.compareAndSet(false, true)) return
        runCatching {
            saver.execute {
                saveDirty.set(false)
                runCatching { persist() }
            }
        }
    }

    private fun persist() {
        val arr = JSONArray()
        for ((k, e) in entries.entries.take(maxEntries)) {
            arr.put(JSONArray().put(k).put(e.bytes).put(e.files).put(e.at))
        }
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(storageFile)) throw java.io.IOException("无法保存目录大小索引")
    }

    private fun load() {
        if (!storageFile.isFile) return
        val arr = runCatching { JSONArray(storageFile.readText()) }.getOrElse {
            runCatching { storageFile.renameTo(File(storageFile.parentFile, "${storageFile.name}.corrupt-${System.currentTimeMillis()}")) }
            return
        }
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            val k = row.optString(0).takeIf { it.isNotEmpty() } ?: continue
            entries[k] = Entry(row.optLong(1), row.optLong(2), row.optLong(3))
        }
    }

    private companion object {
        const val MAX_SCAN_ENTRIES = 500_000
    }
}
