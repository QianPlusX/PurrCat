package com.galiais.agent.engine.fs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 目录大小聚合索引（全盘一次扫描 + 文件系统事件增量 + 周期对账）：
 * - 首次对根目录做一次全量遍历，目录聚合值放进内存 Map，按 scope:path O(1) 查询；
 * - WatchService（inotify）递归监听已索引目录，事件合并后只重算受影响目录并沿父链传播；
 * - 事件溢出、监听预算不足或进程重启后标记 stale，后台重建一次；重启时先用磁盘快照秒出旧值；
 * - 扫描只在宿主 App 进程进行，绝不进 proot（ptrace 会放大每次 stat 开销）。
 *
 * shortcut: WatchService 每个目录一个 watch（受 fd 预算限制），超出预算的目录靠周期对账；
 * 需要更大规模时再换 fanotify/JNI inotify。
 */
internal class FolderSizeIndex(
    private val storageFile: File,
    private val resolve: (FileRef) -> File?,
    private val ttlMs: Long = 30_000L,
    private val watchBudget: Int = 3_000,
) {
    private class Entry(var bytes: Long, var files: Long, var at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val loading = ConcurrentHashMap<String, CompletableDeferred<Long?>>()
    private val saver = Executors.newSingleThreadExecutor { r -> Thread(r, "FolderSizeIndex-save").apply { isDaemon = true } }
    private val saveDirty = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val indexing = AtomicBoolean(false)
    // 列表滚动会一次请求多行目录大小；限制并行遍历，避免多个大子树同时扫盘卡住主流程。
    private val walkSlots = kotlinx.coroutines.sync.Semaphore(2)

    init {
        runCatching { load() }
    }

    private fun key(ref: FileRef) = "${ref.scope.id}:${ref.normalizedPath}"

    fun cached(ref: FileRef): Long? {
        val entry = entries[key(ref)] ?: return null
        // 全盘索引条目用 FRESH_UNTIL 标记（由事件增量维护），按需统计的条目才按 TTL 过期。
        if (entry.at != FRESH_UNTIL && System.currentTimeMillis() - entry.at > ttlMs) return null
        return entry.bytes
    }

    /** 单目录聚合（未建全盘索引时按需统计子树）。 */
    suspend fun size(ref: FileRef, force: Boolean = false): Long? {
        val k = key(ref)
        if (!force) cached(ref)?.let { return it }
        val pending = CompletableDeferred<Long?>()
        val existing = loading.putIfAbsent(k, pending)
        if (existing != null) return existing.await()
        try {
            val result = withContext(Dispatchers.IO) { walkSlots.withPermit { walk(ref) } }
            if (result != null) {
                val previous = entries[k]?.bytes
                entries[k] = Entry(result.first, result.second, System.currentTimeMillis())
                if (previous != null && previous != result.first) propagateDelta(ref, result.first - previous)
                scheduleSave()
            }
            return result?.first
        } finally {
            loading.remove(k, pending)
            pending.complete(entries[k]?.bytes)
        }
    }

    /** 全盘重建一个 scope 的索引：一次遍历、聚合写入内存与磁盘、随后递归挂监听。 */
    suspend fun rebuild(ref: FileRef, watch: Boolean = true): Boolean {
        if (!indexing.compareAndSet(false, true)) return false
        try {
            return withContext(Dispatchers.IO) {
                val root = resolve(ref) ?: return@withContext false
                if (!root.isDirectory) return@withContext false
                val fresh = HashMap<String, Entry>()
                val dirs = ArrayList<Path>()
                var visited = 0
                val stack = ArrayDeque<Pair<File, String>>()
                stack.addLast(root to ref.normalizedPath.trimEnd('/').ifEmpty { "" })
                while (stack.isNotEmpty()) {
                    val (dir, rel) = stack.removeLast()
                    val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
                    var bytes = 0L
                    var files = 0L
                    for (child in children) {
                        if (++visited > MAX_SCAN_ENTRIES) break
                        val isLink = runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                        if (isLink) continue
                        if (child.isDirectory) {
                            val childRel = "$rel/${child.name}"
                            dirs.add(child.toPath())
                            stack.addLast(child to childRel)
                        } else {
                            files++
                            bytes += runCatching { child.length() }.getOrDefault(0L)
                        }
                    }
                    fresh["${ref.scope.id}:$rel"] = Entry(bytes, files, FRESH_UNTIL)
                    if (visited > MAX_SCAN_ENTRIES) break
                }
                // 子树聚合：按路径深度倒序累加到父目录。
                val keys = fresh.keys.sortedByDescending { it.count { c -> c == '/' } }
                for (k in keys) {
                    val e = fresh[k] ?: continue
                    val sep = k.indexOf(':')
                    if (sep < 0) continue
                    val pathPart = k.substring(sep + 1)
                    if (pathPart == "/" || pathPart.isEmpty()) continue
                    val parent = pathPart.substringBeforeLast('/', "").ifEmpty { "/" }
                    val p = fresh[k.substring(0, sep + 1) + parent] ?: continue
                    p.bytes += e.bytes
                    p.files += e.files
                }
                entries.putAll(fresh)
                scheduleSave()
                if (watch) startWatching(ref, dirs)
                true
            }
        } finally { indexing.set(false) }
    }

    private var watchService: WatchService? = null
    private var watchJob: Job? = null
    private val watchDirs = AtomicInteger(0)

    private fun startWatching(ref: FileRef, dirs: List<Path>) {
        stopWatching()
        val service = runCatching { FileSystems.getDefault().newWatchService() }.getOrNull() ?: return
        watchService = service
        watchDirs.set(0)
        for (p in dirs) {
            if (watchDirs.get() >= watchBudget) break
            runCatching {
                p.register(service, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE,
                    StandardWatchEventKinds.ENTRY_MODIFY)
                watchDirs.incrementAndGet()
            }
        }
        watchJob = scope.launch {
            while (true) {
                val keyResult = runCatching { service.take() }
                val key = keyResult.getOrNull() ?: break
                val dirty = LinkedHashSet<String>()
                var overflow = false
                fun drain(k: java.nio.file.WatchKey) {
                    for (ev in k.pollEvents()) {
                        if (ev.kind() == StandardWatchEventKinds.OVERFLOW) { overflow = true; continue }
                        val dirPath = (k.watchable() as? Path)?.toString() ?: continue
                        dirty += dirPath
                    }
                    k.reset()
                }
                drain(key)
                // 合并一小段窗口内的后续事件，避免逐事件重算。
                delay(120L)
                runCatching { service.poll() }.getOrNull()?.let { drain(it) }
                if (overflow || dirty.isEmpty()) {
                    if (overflow) scheduleRebuild(ref)
                    continue
                }
                for (dirPath in dirty) {
                    val rel = relativeVfs(ref, dirPath) ?: continue
                    val dirRef = FileRef(ref.scope, rel)
                    val sum = walk(dirRef) ?: continue
                    val k = key(dirRef)
                    val previous = entries[k]?.bytes
                    entries[k] = Entry(sum.first, sum.second, FRESH_UNTIL)
                    if (previous != null && previous != sum.first) propagateDelta(dirRef, sum.first - previous)
                }
                scheduleSave()
            }
        }
    }

    private fun relativeVfs(ref: FileRef, dirPath: String): String? {
        val root = resolve(FileRef(ref.scope, ref.normalizedPath))?.path ?: return null
        if (!dirPath.startsWith(root)) return null
        val sub = dirPath.removePrefix(root).replace('\\', '/').trimEnd('/')
        return (ref.normalizedPath.trimEnd('/') + sub).ifEmpty { "/" }
    }

    private fun scheduleRebuild(ref: FileRef) {
        scope.launch { delay(2_000L); rebuild(ref) }
    }

    fun stopWatching() {
        watchJob?.cancel(); watchJob = null
        runCatching { watchService?.close() }
        watchService = null
    }

    fun invalidate(ref: FileRef) {
        val prefix = key(ref).trimEnd('/') + "/"
        val self = key(ref)
        entries.keys.removeIf { it == self || it.startsWith(prefix) }
    }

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
                if (child.isDirectory) stack.addLast(child) else {
                    files++
                    bytes += runCatching { child.length() }.getOrDefault(0L)
                }
            }
        }
        return bytes to files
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
        for ((k, e) in entries.entries.take(MAX_PERSISTED_DIRS)) {
            arr.put(JSONArray().put(k).put(e.bytes).put(e.files).put(e.at))
        }
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        arr.toString().let { tmp.writeText(it) }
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
        const val MAX_SCAN_ENTRIES = 1_000_000
        const val MAX_PERSISTED_DIRS = 120_000
        const val FRESH_UNTIL = Long.MAX_VALUE
    }
}
