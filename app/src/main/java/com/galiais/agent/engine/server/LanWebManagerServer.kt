package com.galiais.agent.engine.server

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.engine.fs.TextCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLConnection
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

typealias AssetLoader = (String) -> ByteArray
data class WebMount(val id: String, val label: String, val root: File, val defaultRoot: String = "/")
data class PairedWebDevice(val id: String, val name: String, val remoteIp: String, val createdAtMs: Long, val lastSeenAtMs: Long)
data class QuickTransferItem(
    val token: String,
    val kind: String,
    val name: String,
    val size: Long,
    val sha256: String,
    val url: String,
    val expiresAtMs: Long,
    val shareUrl: String = url,
    val mimeType: String = "application/octet-stream",
    val protected: Boolean = false,
    val accessCodeHint: String = "",
    val maxDownloads: Int = 0,
    val downloadCount: Int = 0,
    val note: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val itemCount: Int = 1,
)
data class QuickTransferResult(val file: File, val size: Long, val sha256: String)

private fun PairedWebDevice.json() = obj("id" to id, "name" to name, "remoteIp" to remoteIp,
    "createdAtMs" to createdAtMs, "lastSeenAtMs" to lastSeenAtMs)
private fun QuickTransferItem.json() = obj(
    "token" to token,
    "kind" to kind,
    "name" to name,
    "size" to size,
    "sha256" to sha256,
    "url" to url,
    "shareUrl" to shareUrl,
    "expiresAtMs" to expiresAtMs,
    "mimeType" to mimeType,
    "protected" to protected,
    "maxDownloads" to maxDownloads,
    "downloadCount" to downloadCount,
    "note" to note,
    "createdAtMs" to createdAtMs,
    "itemCount" to itemCount,
)

private fun checkedName(name: String): String {
    require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.code < 32 })
    return name
}
private fun child(dir: String, name: String) = dir.trimEnd('/') + "/" + checkedName(name)

private class WebFiles(mounts: List<WebMount>) {
    val mounts = mounts.associateBy { it.id }
    fun resolve(scope: String, path: String, modify: Boolean = false, entry: Boolean = false): File {
        val mount = mounts[scope] ?: throw HttpError(400, "Unknown scope")
        val prefix = mount.defaultRoot.trimEnd('/')
        require(path.startsWith('/') && path.split('/').none { it == ".." } && '\u0000' !in path)
        if (prefix.isNotEmpty() && path != prefix && !path.startsWith("$prefix/")) refuse()
        val root = mount.root.canonicalFile
        val raw = File(root, path.removePrefix(prefix).trimStart('/'))
        // Unlink and rename operate on directory entries, including dangling links.
        val file = if (entry) {
            if (raw == root) refuse()
            File(requireNotNull(raw.parentFile).canonicalFile, checkedName(raw.name))
        } else raw.canonicalFile
        if (!file.inside(root) || isProtected(file) || (modify && file == root)) refuse()
        return file
    }
    fun entries(scope: String, raw: String): List<JSONObject> {
        val dir = resolve(scope, raw)
        return requireNotNull(dir.listFiles()) { "Directory required" }.mapNotNull { f ->
            val path = child(raw, f.name)
            val file = runCatching { resolve(scope, path) }.getOrNull() ?: return@mapNotNull null
            obj("scope" to scope, "path" to path, "name" to f.name, "isDirectory" to file.isDirectory,
                "isSymlink" to Files.isSymbolicLink(f.toPath()), "size" to file.length(), "lastModifiedMs" to file.lastModified())
        }
    }
    fun search(scope: String, raw: String, q: String): JSONArray {
        val found = JSONArray()
        val dirs = ArrayDeque<String>()
        dirs.add(raw)
        var visited = 0
        while (dirs.isNotEmpty() && visited < 20_000 && found.length() < 500) {
            for (entry in entries(scope, dirs.removeFirst())) {
                if (++visited > 20_000 || found.length() == 500) break
                if (entry.getString("name").contains(q, true)) found.put(entry)
                if (entry.getBoolean("isDirectory") && !entry.getBoolean("isSymlink")) dirs.add(entry.getString("path"))
            }
        }
        return found
    }
    fun zip(scope: String, paths: List<String>): Reply {
        require(paths.isNotEmpty())
        val names = HashSet<String>()
        val files = mutableListOf<Pair<String, File>>()
        fun collect(path: String, name: String, depth: Int) {
            require(depth < 128 && files.size < 20_000)
            if (!names.add(name)) return
            val file = resolve(scope, path)
            files.add((if (file.isDirectory) "$name/" else name) to file)
            if (file.isDirectory) {
                for (entry in entries(scope, path)) {
                    if (!entry.getBoolean("isSymlink")) collect(entry.getString("path"), child(name, entry.getString("name")), depth + 1)
                }
            } else regular(file)
        }
        for (p in paths.distinct()) collect(p, checkedName(p.trimEnd('/').substringAfterLast('/').ifEmpty { "root" }), 0)
        return Reply(200, "application/zip", null, mapOf("Content-Disposition" to "attachment; filename=\"$APP_NAME-bundle.zip\"")) { output ->
            val zip = ZipOutputStream(object : java.io.FilterOutputStream(output) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() = flush()
            })
            zip.use {
                files.forEach { (name, file) ->
                    zip.putNextEntry(ZipEntry(name))
                    if (!name.endsWith('/')) file.inputStream().use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }
}

private data class Ticket(val device: String, val scope: String, val path: String, val expires: Long,
                          val playbackIp: String? = null)
private class Share(
    @Volatile var item: QuickTransferItem,
    val open: () -> InputStream,
    val scope: String = "",
    val rootPath: String = "",
    val textContent: String? = null,
    val accessCodeHash: String? = null,
) {
    val unlockedTokens = mutableMapOf<String, Long>()
}
private class Upload(val file: File, val total: Int, val dir: File) {
    val parts = mutableSetOf<Int>()
    var completed = false
    var lastUse = System.currentTimeMillis()
}

class LanWebManagerServer(
    mounts: List<WebMount>, private val assetLoader: AssetLoader, private val tempDir: File,
    private val bookmarks: () -> JSONArray = { JSONArray() },
    private val clipboardRead: () -> String? = { null }, private val clipboardWrite: (String) -> Unit = {},
    private val lanAddress: () -> String = { MobileServerCoordinator.lanAddresses().firstOrNull() ?: "127.0.0.1" },
    private val deviceLabel: () -> String = { APP_NAME },
    private val mcpStatus: () -> Pair<Boolean, Int> = { false to 0 },
    private val onDropReceived: (DropReceivedItem) -> Unit = {},
) {
    constructor(root: File, assetLoader: AssetLoader) : this(listOf(WebMount("workspace", "工作区", root)),
        assetLoader, File(requireNotNull(System.getProperty("java.io.tmpdir"))))
    private val files = WebFiles(mounts)
    private val sessions = mutableMapOf<String, PairedWebDevice>()
    private val tickets = mutableMapOf<String, Ticket>()
    private val attempts = mutableMapOf<String, Pair<Long, Int>>()
    private val shareAttempts = mutableMapOf<String, Pair<Long, Int>>()
    private val uploads = mutableMapOf<Pair<String, String>, Upload>()
    private val shares = mutableMapOf<String, Share>()
    private val clipboard = ArrayDeque<String>()
    private val listener = HttpListener(::route)
    val boundPort = listener.port
    val port get() = boundPort.value
    private val codes = MutableStateFlow("")
    val pairingCodes = codes.asStateFlow()
    val pairingCode get() = codes.value
    private val paired = MutableStateFlow<List<PairedWebDevice>>(emptyList())
    val devices = paired.asStateFlow()
    private val items = MutableStateFlow<List<QuickTransferItem>>(emptyList())
    val quickTransfers = items.asStateFlow()
    private val dropped = MutableStateFlow<List<DropReceivedItem>>(emptyList())
    val droppedItems = dropped.asStateFlow()
    private val readOnlyState = MutableStateFlow(false)
    val readOnly = readOnlyState.asStateFlow()
    private var customPin: String? = null
    @Volatile private var bindLanMode = false
    @Volatile private var address = "127.0.0.1"

    private fun currentHostAddress(): String {
        if (!bindLanMode) return "127.0.0.1"
        return runCatching { lanAddress() }.getOrNull()?.takeIf { it.isNotBlank() } ?: address
    }

    @Synchronized fun start(port: Int = 18766, bindLan: Boolean = false): Int {
        if (this.port != 0) return this.port
        bindLanMode = bindLan
        refreshPairingCode(customPin)
        address = currentHostAddress()
        return listener.start(if (bindLan) "0.0.0.0" else "127.0.0.1", port)
    }
    @Synchronized fun setReadOnly(enabled: Boolean) {
        readOnlyState.value = enabled
    }
    @Synchronized fun refreshPairingCode(pin: String? = customPin): String {
        require(pin == null || pin.matches(Regex("[0-9]{4,12}")))
        customPin = pin
        var next: String
        do { next = pin ?: serverRandom.nextInt(1_000_000).toString().padStart(6, '0') } while (pin == null && next == codes.value)
        codes.value = next
        attempts.clear()
        return next
    }
    @Synchronized fun stop() {
        listener.stop()
        codes.value = ""
        sessions.clear()
        tickets.clear()
        attempts.clear()
        shareAttempts.clear()
        paired.value = emptyList()
        shares.clear()
        items.value = emptyList()
        dropped.value = emptyList()
        clipboard.clear()
        uploads.values.forEach { it.dir.deleteRecursively() }
        uploads.clear()
    }
    @Synchronized fun revokeDevice(id: String) {
        sessions.entries.removeIf { it.value.id == id }
        tickets.entries.removeIf { it.value.device == id }
        paired.value = sessions.values.toList()
    }
    @Synchronized fun revokeAllDevices() {
        sessions.clear()
        tickets.clear()
        paired.value = emptyList()
    }
    @Synchronized fun revokeQuickShare(token: String) {
        if (shares.remove(token) != null) {
            items.value = shares.values.map { it.item }.sortedByDescending { it.createdAtMs }
        }
    }
    @Synchronized fun revokeAllQuickShares() {
        shares.clear()
        items.value = emptyList()
    }
    @Synchronized fun clearDroppedItems() {
        dropped.value = emptyList()
    }
    private fun validateSameOriginIfPresent(req: Request) {
        if (req.method !in setOf("POST", "PUT", "DELETE", "PATCH")) return
        val origin = req.headers["origin"]?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (origin.equals("null", ignoreCase = true)) {
            throw HttpError(403, "Cross-origin request rejected")
        }
        val hostHeader = req.headers["host"]?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val matches = runCatching {
            val u = java.net.URI(origin)
            val scheme = u.scheme?.lowercase() ?: return@runCatching false
            val defaultPort = if (scheme == "https") 443 else 80
            val originHost = u.host?.lowercase() ?: return@runCatching false
            val originPort = if (u.port > 0) u.port else defaultPort
            val parsedHost = java.net.URI("$scheme://$hostHeader")
            val reqHost = parsedHost.host?.lowercase() ?: return@runCatching false
            val reqPort = if (parsedHost.port > 0) parsedHost.port else defaultPort
            originHost == reqHost && originPort == reqPort
        }.getOrDefault(false)
        if (!matches) {
            throw HttpError(403, "Cross-origin request rejected")
        }
    }

    private fun route(req: Request): Reply {
        validateSameOriginIfPresent(req)
        if (req.path == "/" && req.method == "GET") return bytesReply(assetLoader("web-workbench/index.html"), "text/html; charset=utf-8")
        if ((req.path.startsWith("/share/") || req.path.startsWith("/s/") || req.path.startsWith("/drop/")) && req.method == "GET") {
            val html = runCatching { assetLoader("web-workbench/share.html") }.getOrElse { fallbackSharePageHtml() }
            return bytesReply(html, "text/html; charset=utf-8")
        }
        if (req.path == "/api/auth/pair" && req.method == "POST") return pair(req.remoteIp, req.json())
        if (req.path.startsWith("/api/quick-transfer/")) return handleQuickTransferApi(req)
        if (req.path.startsWith("/api/drop/")) return handleDropApi(req)
        val device = authorize(req)
        return when {
            req.path.startsWith("/api/auth/") -> authRoute(req, device)
            req.path == "/api/server/info" && req.method == "GET" -> serverInfoReply()
            req.path == "/api/shares" || req.path.startsWith("/api/shares/") -> sharesRoute(req)
            req.path == "/api/scopes" && req.method == "GET" -> jsonReply(obj("scopes" to JSONArray(files.mounts.values.map {
                obj("id" to it.id, "label" to it.label, "defaultRoot" to it.defaultRoot)
            })))
            req.path == "/api/bookmarks" && req.method == "GET" -> jsonReply(obj("bookmarks" to bookmarks()))
            req.path == "/api/clipboard" -> clip(req)
            req.path == "/api/fs/upload" && req.method == "POST" -> {
                if (readOnlyState.value) refuse()
                upload(req, device.id)
            }
            req.path.startsWith("/api/fs/") -> fsRoute(req)
            else -> missing()
        }
    }
    @Synchronized private fun pair(ip: String, data: JSONObject): Reply {
        val now = System.currentTimeMillis()
        attempts.entries.removeIf { it.value.first + 60_000 <= now }
        val (start, count) = attempts[ip] ?: (now to 0)
        if (count >= 8) throw HttpError(429, "Try again later")
        if (codes.value.isEmpty() || !MessageDigest.isEqual(data.getString("code").toByteArray(), codes.value.toByteArray())) {
            attempts[ip] = start to count + 1
            throw HttpError(401, "Invalid pairing code")
        }
        require(sessions.size < 128)
        attempts.remove(ip)
        val token = secret()
        val device = PairedWebDevice(UUID.randomUUID().toString(), data.optString("deviceName", "Browser").take(128), ip, now, now)
        sessions[digest(token).hex()] = device
        paired.value = sessions.values.toList()
        return jsonReply(obj("deviceId" to device.id, "token" to token))
    }
    @Synchronized private fun authorize(req: Request): PairedWebDevice {
        val now = System.currentTimeMillis()
        val key = req.headers["x-galiais-token"]?.let { digest(it).hex() } ?: run {
            if (req.method !in setOf("GET", "HEAD") || req.path !in setOf("/api/fs/download", "/api/fs/read")) null else {
                val ticket = tickets[req.query["ticket"]]
                if (ticket == null || ticket.expires <= now || ticket.scope != req.query["scope"] || ticket.path != req.query["path"]) null
                else {
                    if (ticket.playbackIp == null) tickets.remove(req.query["ticket"])
                    else if (req.remoteIp != ticket.playbackIp || req.path != "/api/fs/download" || req.query["download"] == "1") {
                        throw HttpError(401, "Invalid playback ticket")
                    }
                    sessions.entries.firstOrNull { it.value.id == ticket.device }?.key
                }
            }
        }
        val device = sessions[key] ?: throw HttpError(401, "Pairing required")
        val seen = device.copy(lastSeenAtMs = now)
        sessions[requireNotNull(key)] = seen
        paired.value = sessions.values.toList()
        return seen
    }
    private fun authRoute(req: Request, device: PairedWebDevice): Reply = when {
        req.path == "/api/auth/status" && req.method == "GET" -> jsonReply(obj("authenticated" to true, "device" to device.json()))
        req.path == "/api/auth/devices" && req.method == "GET" -> jsonReply(obj("devices" to JSONArray(devices.value.map { it.json() })))
        req.path.startsWith("/api/auth/devices/") && req.method == "DELETE" -> {
            revokeDevice(req.path.substringAfterLast('/'))
            jsonReply(obj("ok" to true))
        }
        req.path == "/api/auth/content-ticket" && req.method == "POST" -> issueTicket(device, req.json())
        else -> missing()
    }
    @Synchronized private fun issueTicket(device: PairedWebDevice, data: JSONObject): Reply {
        val scope = data.getString("scope")
        val path = data.getString("path")
        regular(files.resolve(scope, path))
        val now = System.currentTimeMillis()
        tickets.entries.removeIf { it.value.expires <= now }
        require(tickets.size < 1024)
        val key = secret()
        val playback = data.optBoolean("playback")
        val expires = now + if (playback) 30 * 60_000L else 30_000L
        tickets[key] = Ticket(device.id, scope, path, expires, if (playback) device.remoteIp else null)
        return jsonReply(obj("ticket" to key, "expiresAtMs" to expires))
    }
    private fun clip(req: Request): Reply {
        val value = when (req.method) {
            "POST" -> req.json().getString("text").also(clipboardWrite)
            "GET" -> clipboardRead()
            else -> throw HttpError(405, "GET or POST required")
        }
        synchronized(clipboard) {
            if (value != null && value != clipboard.firstOrNull()) {
                clipboard.addFirst(value)
                if (clipboard.size > 30) clipboard.removeLast()
            }
            return jsonReply(obj("text" to clipboard.firstOrNull().orEmpty(), "history" to JSONArray(clipboard.toList())))
        }
    }
    private fun fsRoute(req: Request): Reply {
        if (req.method !in setOf("GET", "HEAD")) return fsMutation(req)
        val scope = req.query.getValue("scope")
        val path = req.query.getValue("path")
        val file = files.resolve(scope, path)
        return when (req.path) {
            "/api/fs/list" -> jsonReply(obj("scope" to scope, "path" to path, "entries" to JSONArray(files.entries(scope, path))))
            "/api/fs/read" -> {
                val bytes = regular(file).inputStream().use { it.inlineBytes() }
                val content = decodeWebText(bytes)
                if (content == null) jsonReply(obj("binary" to true, "hexPreview" to bytes.take(256).toByteArray().hex()))
                else jsonReply(obj("binary" to false, "content" to content, "version" to digest(content).hex()))
            }
            "/api/fs/search" -> jsonReply(obj("entries" to files.search(scope, path, req.query.getValue("q"))))
            "/api/fs/download" -> {
                val reply = rangeReply(req, regular(file).length(), guessWebMimeType(file.name)) { offset, _ ->
                    regular(files.resolve(scope, path)).openAt(offset)
                }
                if (req.query["download"] == "1") reply.copy(headers = reply.headers +
                    ("Content-Disposition" to "attachment; filename*=UTF-8''${encode(file.name)}")) else reply
            }
            else -> missing()
        }
    }
    private val mutationLock = Any()

    private fun decodeWebText(bytes: ByteArray): String? = try {
        if (0.toByte() in bytes) null else Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { null }

    private fun fsMutation(req: Request): Reply {
        val data = req.json()
        val scope = data.getString("scope")
        if (req.path == "/api/fs/download-zip" && req.method == "POST") return files.zip(scope, data.getJSONArray("paths").strings())
        if (readOnlyState.value) refuse()
        return synchronized(mutationLock) { mutate(req, data, scope) }
    }

    private fun mutate(req: Request, data: JSONObject, scope: String): Reply {
        fun entry(path: String) = files.resolve(scope, path, modify = true, entry = true)
        when ("${req.method} ${req.path}") {
            "POST /api/fs/create" -> {
                try {
                    Files.createFile(entry(data.getString("path")).toPath())
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    throw HttpError(409, "同名文件已存在")
                }
            }
            "PUT /api/fs/write" -> {
                val target = files.resolve(scope, data.getString("path"), true)
                val content = data.getString("content")
                if (target.exists()) {
                    val old = regular(target).inputStream().use { decodeWebText(it.inlineBytes()) }
                        ?: throw HttpError(415, "仅支持编辑 UTF-8 文本")
                    if (data.optString("version") != digest(old).hex()) throw HttpError(409, "文件已更改，请重新打开")
                } else if (data.has("version")) throw HttpError(409, "文件已被移动或删除")
                atomicFile(target) { it.writeText(content) }
                return jsonReply(obj("ok" to true, "version" to digest(content).hex()))
            }
            "POST /api/fs/mkdir" -> {
                val path = if (data.has("name")) child(data.getString("dirPath"), data.getString("name")) else data.getString("path")
                Files.createDirectory(files.resolve(scope, path, true).toPath())
            }
            "POST /api/fs/rename" -> {
                val path = data.getString("path")
                val to = child(path.substringBeforeLast('/'), data.getString("newName"))
                Files.move(entry(path).toPath(), entry(to).toPath())
            }
            "POST /api/fs/delete" -> {
                val paths = data.optJSONArray("paths")?.strings() ?: listOf(data.getString("path"))
                paths.map(::entry).distinct().forEach { deleteTree(it) }
            }
            else -> missing()
        }
        return jsonReply(obj("ok" to true))
    }
    private fun deleteTree(file: File) {
        Files.walk(file.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }


    private fun upload(req: Request, deviceId: String): Reply {
        fun param(key: String): String? {
            val dashed = key.replace(Regex("[A-Z]")) { "-" + it.value.lowercase() }
            return req.query[key] ?: req.headers["x-galiais-$dashed"] ?: req.headers["x-$dashed"] ?: req.headers[key.lowercase()]
        }
        val scope = requireNotNull(param("scope"))
        val path = child(param("dirPath") ?: "/", requireNotNull(param("fileName")))
        val file = files.resolve(scope, path, true)
        val id = param("uploadId")
        if (id == null) {
            require(param("chunkIndex") == null && param("chunkTotal") == null)
            atomicFile(file) { tmp -> tmp.outputStream().use { req.body.copyTo(it) }; files.resolve(scope, path, true) }
            return jsonReply(obj("complete" to true, "size" to file.length()))
        }
        require(id.length in 1..128)
        val total = requireNotNull(param("chunkTotal")).toInt()
        val index = requireNotNull(param("chunkIndex")).toInt()
        require(total in 1..100_000 && index in 0 until total)
        val upload = synchronized(this) {
            val now = System.currentTimeMillis()
            uploads.entries.removeIf { (_, u) ->
                if (now - u.lastUse > 600_000) { u.dir.deleteRecursively(); true } else false
            }
            uploads.getOrPut(deviceId to id) {
                require(uploads.size < 128)
                tempDir.mkdirs()
                Upload(file, total, Files.createTempDirectory(tempDir.toPath(), ".galiais-stage-").toFile())
            }.also { it.lastUse = now }
        }
        synchronized(upload) {
            require(upload.file == file && upload.total == total) { "Upload target changed" }
            if (!upload.completed) {
                val part = File(upload.dir, index.toString())
                atomicFile(part) { tmp -> tmp.outputStream().use { req.body.copyTo(it) } }
                upload.parts.add(index)
                if (upload.parts.size == total) {
                    atomicFile(files.resolve(scope, path, true)) { tmp ->
                        tmp.outputStream().buffered().use { out ->
                            repeat(total) { i -> File(upload.dir, i.toString()).inputStream().use { it.copyTo(out) } }
                        }
                    }
                    upload.completed = true
                    upload.dir.deleteRecursively()
                }
            }
            return jsonReply(obj("complete" to upload.completed, "received" to upload.parts.size))
        }
    }

    private fun serverInfoReply(): Reply {
        val (mcpUp, mcpPortNum) = runCatching { mcpStatus() }.getOrDefault(false to 0)
        val storage = JSONArray(files.mounts.values.map { m ->
            val root = m.root
            obj(
                "id" to m.id,
                "label" to m.label,
                "defaultRoot" to m.defaultRoot,
                "totalBytes" to runCatching { root.totalSpace }.getOrDefault(0L),
                "freeBytes" to runCatching { root.usableSpace }.getOrDefault(0L),
            )
        })
        return jsonReply(obj(
            "appName" to APP_NAME,
            "deviceName" to deviceLabel(),
            "readOnly" to readOnlyState.value,
            "port" to port,
            "host" to currentHostAddress(),
            "pairedCount" to devices.value.size,
            "shareCount" to quickTransfers.value.size,
            "dropCount" to dropped.value.size,
            "mcpRunning" to mcpUp,
            "mcpPort" to mcpPortNum,
            "storage" to storage,
        ))
    }

    private fun sharesRoute(req: Request): Reply {
        if (req.path == "/api/shares" && req.method == "GET") {
            synchronized(this) { pruneShares() }
            return jsonReply(obj(
                "shares" to JSONArray(quickTransfers.value.map { it.json().put("accessCodeHint", it.accessCodeHint) }),
                "dropped" to JSONArray(dropped.value.map { it.json() }),
            ))
        }
        if (req.path == "/api/shares" && req.method == "POST") {
            val d = req.json()
            val kind = d.optString("kind", "file").lowercase()
            val opts = QuickShareOptions(
                ttlMs = d.optLong("ttlMs", 600_000L),
                accessCode = d.optString("accessCode").trim(),
                maxDownloads = d.optInt("maxDownloads", 0),
                note = d.optString("note").trim(),
            )
            val created = when (kind) {
                "text" -> createQuickShareText(d.getString("text"), d.optString("title", "text.txt"), opts)
                "folder" -> createQuickShareFolder(d.getString("scope"), d.getString("path"), opts)
                "drop" -> createDropBox(d.getString("scope"), d.optString("path", "/"), opts)
                else -> createQuickShareFile(d.getString("scope"), d.getString("path"), opts)
            }
            return jsonReply(obj("share" to created.json().put("accessCodeHint", created.accessCodeHint)))
        }
        if (req.path.startsWith("/api/shares/") && req.method == "DELETE") {
            revokeQuickShare(req.path.removePrefix("/api/shares/"))
            return jsonReply(obj("ok" to true))
        }
        missing()
    }

    fun createQuickShareFile(scope: String, path: String, options: QuickShareOptions = QuickShareOptions()): QuickTransferItem {
        val file = regular(files.resolve(scope, path))
        return share(
            kind = "file",
            name = file.name,
            size = file.length(),
            hash = TextCodec.sha256File(file),
            mimeType = guessWebMimeType(file.name),
            options = options,
            scope = scope,
            rootPath = path,
        ) {
            regular(files.resolve(scope, path)).inputStream()
        }
    }

    fun createQuickShareFolder(scope: String, path: String, options: QuickShareOptions = QuickShareOptions()): QuickTransferItem {
        val dir = files.resolve(scope, path)
        require(dir.isDirectory) { "目标不是文件夹" }
        var count = 0
        var totalSize = 0L
        val stack = ArrayDeque<String>().apply { add(path) }
        while (stack.isNotEmpty() && count < 2_000) {
            for (e in files.entries(scope, stack.removeFirst())) {
                count++
                if (e.getBoolean("isDirectory")) {
                    if (!e.getBoolean("isSymlink")) stack.add(e.getString("path"))
                } else {
                    totalSize += e.optLong("size", 0L)
                }
                if (count >= 2_000) break
            }
        }
        val label = dir.name.ifBlank { files.mounts[scope]?.label ?: "folder" }
        return share(
            kind = "folder",
            name = label,
            size = totalSize,
            hash = digest("folder:$scope:$path:${dir.lastModified()}").hex(),
            mimeType = "inode/directory",
            options = options,
            scope = scope,
            rootPath = path,
            itemCount = count,
        ) { byteArrayOf().inputStream() }
    }

    fun createQuickShareText(
        text: String,
        title: String = "text.txt",
        options: QuickShareOptions = QuickShareOptions(),
    ): QuickTransferItem {
        val safeTitle = sanitizeReceivedFileName(title, "text.txt")
        val bytes = text.toByteArray(Charsets.UTF_8)
        return share(
            kind = "text",
            name = safeTitle,
            size = bytes.size.toLong(),
            hash = digest(text).hex(),
            mimeType = guessWebMimeType(safeTitle).takeIf { it.startsWith("text/") || it.contains("json") || it.contains("xml") }
                ?: "text/plain; charset=utf-8",
            options = options,
            textContent = text,
        ) { bytes.inputStream() }
    }

    fun createDropBox(
        scope: String,
        dirPath: String,
        options: QuickShareOptions = QuickShareOptions(ttlMs = 3_600_000L),
    ): QuickTransferItem {
        val dir = files.resolve(scope, dirPath)
        if (!dir.exists()) Files.createDirectories(dir.toPath())
        require(dir.isDirectory) { "投递目标必须是目录" }
        val label = dir.name.ifBlank { "投递箱" }
        return share(
            kind = "drop",
            name = label,
            size = 0L,
            hash = digest("drop:$scope:$dirPath:${System.currentTimeMillis()}").hex(),
            mimeType = "application/x-purrcat-dropbox",
            options = options,
            scope = scope,
            rootPath = dirPath,
            itemCount = 0,
        ) { byteArrayOf().inputStream() }
    }

    @Synchronized private fun share(
        kind: String,
        name: String,
        size: Long,
        hash: String,
        mimeType: String = "application/octet-stream",
        options: QuickShareOptions = QuickShareOptions(),
        scope: String = "",
        rootPath: String = "",
        textContent: String? = null,
        itemCount: Int = 1,
        open: () -> InputStream,
    ): QuickTransferItem {
        check(port > 0) { "Web server is stopped" }
        pruneShares()
        require(shares.size < 128)
        val cleanCode = options.accessCode.trim()
        require(cleanCode.isEmpty() || cleanCode.length in 4..16) { "提取码长度需为 4 至 16 位" }
        require(options.maxDownloads in 0..10_000) { "最大下载次数无效" }
        val now = System.currentTimeMillis()
        val effectiveTtl = when {
            options.ttlMs <= 0L -> 365L * 86_400_000L
            else -> options.ttlMs.coerceIn(60_000L, 365L * 86_400_000L)
        }
        val token = secret()
        val hostAddr = currentHostAddress()
        val apiUrl = "http://$hostAddr:$port/api/quick-transfer/$token"
        val pagePrefix = if (kind == "drop") "drop" else "share"
        val pageUrl = "http://$hostAddr:$port/$pagePrefix/$token"
        val item = QuickTransferItem(
            token = token,
            kind = kind,
            name = name,
            size = size,
            sha256 = hash,
            url = apiUrl,
            expiresAtMs = now + effectiveTtl,
            shareUrl = pageUrl,
            mimeType = mimeType,
            protected = cleanCode.isNotEmpty(),
            accessCodeHint = cleanCode,
            maxDownloads = options.maxDownloads,
            downloadCount = 0,
            note = options.note.trim().take(240),
            createdAtMs = now,
            itemCount = itemCount,
        )
        val hashCode = if (cleanCode.isNotEmpty()) digest(cleanCode).hex() else null
        shares[token] = Share(item, open, scope, rootPath, textContent, hashCode)
        items.value = shares.values.map { it.item }.sortedByDescending { it.createdAtMs }
        return item
    }

    @Synchronized internal fun pruneShares() {
        val now = System.currentTimeMillis()
        if (shares.entries.removeIf { it.value.item.expiresAtMs <= now }) {
            items.value = shares.values.map { it.item }.sortedByDescending { it.createdAtMs }
        }
    }

    private fun lookupShare(token: String): Share = synchronized(this) {
        pruneShares()
        shares[token] ?: missing()
    }

    private fun isShareUnlocked(share: Share, req: Request): Boolean {
        val codeHash = share.accessCodeHash ?: return true
        val now = System.currentTimeMillis()
        val providedToken = req.headers["x-share-token"] ?: req.query["access"]
        if (!providedToken.isNullOrBlank()) {
            synchronized(share) {
                share.unlockedTokens.entries.removeIf { it.value <= now }
                if (share.unlockedTokens.containsKey(providedToken)) return true
            }
        }
        val providedCode = (req.headers["x-share-code"] ?: req.query["code"])?.trim()
        if (!providedCode.isNullOrEmpty()) {
            val rateKey = "${req.remoteIp}:${share.item.token}"
            synchronized(this) {
                shareAttempts.entries.removeIf { it.value.first + 60_000 <= now }
                if (shareAttempts.size >= 4096 && !shareAttempts.containsKey(rateKey)) shareAttempts.clear()
                val (_, count) = shareAttempts[rateKey] ?: (now to 0)
                if (count >= 8) throw HttpError(429, "尝试次数过多，请稍后再试")
            }
            val matched = MessageDigest.isEqual(digest(providedCode).hex().toByteArray(), codeHash.toByteArray())
            synchronized(this) {
                if (matched) shareAttempts.remove(rateKey)
                else {
                    val (start, count) = shareAttempts[rateKey] ?: (now to 0)
                    shareAttempts[rateKey] = start to count + 1
                }
            }
            return matched
        }
        return false
    }

    private fun unlockShare(token: String, req: Request): Reply {
        val share = lookupShare(token)
        val codeHash = share.accessCodeHash
        if (codeHash == null) return jsonReply(obj("ok" to true, "accessToken" to "", "expiresAtMs" to share.item.expiresAtMs))
        val key = "${req.remoteIp}:$token"
        val now = System.currentTimeMillis()
        synchronized(this) {
            shareAttempts.entries.removeIf { it.value.first + 60_000 <= now }
            if (shareAttempts.size >= 4096 && !shareAttempts.containsKey(key)) shareAttempts.clear()
            val (_, count) = shareAttempts[key] ?: (now to 0)
            if (count >= 8) throw HttpError(429, "尝试次数过多，请稍后再试")
        }
        val supplied = req.json().optString("code").trim()
        if (!MessageDigest.isEqual(digest(supplied).hex().toByteArray(), codeHash.toByteArray())) {
            synchronized(this) {
                val (start, count) = shareAttempts[key] ?: (now to 0)
                shareAttempts[key] = start to count + 1
            }
            throw HttpError(401, "提取码错误")
        }
        synchronized(this) { shareAttempts.remove(key) }
        val accessToken = secret()
        val exp = minOf(share.item.expiresAtMs, now + 30 * 60_000L)
        synchronized(share) {
            share.unlockedTokens.entries.removeIf { it.value <= now }
            if (share.unlockedTokens.size > 256) share.unlockedTokens.clear()
            share.unlockedTokens[accessToken] = exp
        }
        return jsonReply(obj("ok" to true, "accessToken" to accessToken, "expiresAtMs" to exp))
    }

    @Synchronized private fun incrementShareDownload(share: Share) {
        val current = share.item
        if (current.maxDownloads > 0 && current.downloadCount >= current.maxDownloads) {
            throw HttpError(410, "已达到最大下载次数上限")
        }
        share.item = current.copy(downloadCount = current.downloadCount + 1)
        items.value = shares.values.map { it.item }.sortedByDescending { it.createdAtMs }
    }

    private fun resolveShareFolderEntry(share: Share, rel: String): Pair<String, File> {
        require(share.item.kind == "folder" && share.scope.isNotBlank() && share.rootPath.isNotBlank())
        val base = share.rootPath.trimEnd('/')
        val cleanRel = rel.trim().trimStart('/')
        require(cleanRel.split('/').none { it == ".." } && '\u0000' !in cleanRel)
        val fullPath = if (cleanRel.isEmpty()) base.ifEmpty { "/" } else "$base/$cleanRel"
        val rootFile = files.resolve(share.scope, share.rootPath)
        val resolved = files.resolve(share.scope, fullPath)
        if (!resolved.inside(rootFile)) refuse()
        return fullPath to resolved
    }

    private fun handleQuickTransferApi(req: Request): Reply {
        val rest = req.path.removePrefix("/api/quick-transfer/")
        if (rest.endsWith("/unlock") && req.method == "POST") {
            return unlockShare(rest.removeSuffix("/unlock"), req)
        }
        if (rest.endsWith("/entries") && req.method == "GET") {
            val token = rest.removeSuffix("/entries")
            val share = lookupShare(token)
            if (!isShareUnlocked(share, req)) throw HttpError(401, "Access code required")
            val rel = req.query["path"].orEmpty()
            val (fullPath, dir) = resolveShareFolderEntry(share, rel)
            require(dir.isDirectory) { "目录不存在" }
            val basePrefix = share.rootPath.trimEnd('/')
            val list = files.entries(share.scope, fullPath).map { e ->
                val p = e.getString("path")
                val entryRel = p.removePrefix(basePrefix).trimStart('/')
                e.put("relPath", entryRel).put("mimeType", if (e.getBoolean("isDirectory")) "inode/directory" else guessWebMimeType(e.getString("name")))
            }
            return jsonReply(obj("path" to rel.trimStart('/'), "entries" to JSONArray(list)))
        }
        if (req.method !in setOf("GET", "HEAD") || '/' in rest) missing()
        val share = lookupShare(rest)
        val item = share.item
        val unlocked = isShareUnlocked(share, req)
        val headers = mapOf("X-Galiais-Sha256" to item.sha256)
        val wantsDownload = req.query["download"] == "1"
        val wantsInline = req.query["inline"] == "1"
        val wantsZip = req.query["zip"] == "1"
        val entryParam = req.query["entry"]

        if (!unlocked) {
            if (wantsDownload || wantsInline || wantsZip || entryParam != null) {
                throw HttpError(401, "Access code required")
            }
            return jsonReply(obj(
                "token" to item.token,
                "kind" to item.kind,
                "name" to item.name,
                "size" to item.size,
                "url" to item.url,
                "shareUrl" to item.shareUrl,
                "expiresAtMs" to item.expiresAtMs,
                "mimeType" to item.mimeType,
                "protected" to true,
                "locked" to true,
                "maxDownloads" to item.maxDownloads,
                "downloadCount" to item.downloadCount,
                "note" to item.note,
                "createdAtMs" to item.createdAtMs,
                "itemCount" to item.itemCount,
                "deviceName" to deviceLabel(),
            ))
        }

        if (wantsZip && item.kind == "folder") {
            incrementShareDownload(share)
            return files.zip(share.scope, listOf(share.rootPath))
        }

        if (entryParam != null && item.kind == "folder") {
            val (fullPath, target) = resolveShareFolderEntry(share, entryParam)
            val regularFile = regular(target)
            if (wantsDownload) {
                incrementShareDownload(share)
                val sha = TextCodec.sha256File(regularFile)
                val reply = rangeReply(req, regularFile.length(), guessWebMimeType(regularFile.name)) { offset, _ ->
                    regular(files.resolve(share.scope, fullPath)).openAt(offset)
                }
                return reply.copy(headers = reply.headers + mapOf(
                    "X-Galiais-Sha256" to sha,
                    "Content-Disposition" to "attachment; filename*=UTF-8''${encode(regularFile.name)}",
                ))
            }
            return rangeReply(req, regularFile.length(), guessWebMimeType(regularFile.name)) { offset, _ ->
                regular(files.resolve(share.scope, fullPath)).openAt(offset)
            }
        }

        if (wantsInline) {
            if (item.kind == "text") {
                val bytes = (share.textContent ?: "").toByteArray(Charsets.UTF_8)
                return bytesReply(bytes, item.mimeType)
            }
            if (item.kind == "file" && share.scope.isNotBlank() && share.rootPath.isNotBlank()) {
                val file = regular(files.resolve(share.scope, share.rootPath))
                return rangeReply(req, file.length(), item.mimeType) { offset, _ ->
                    regular(files.resolve(share.scope, share.rootPath)).openAt(offset)
                }
            }
        }

        if (wantsDownload) {
            if (item.kind == "folder") {
                incrementShareDownload(share)
                return files.zip(share.scope, listOf(share.rootPath))
            }
            if (item.kind == "drop") throw HttpError(400, "Drop box is upload-only")
            incrementShareDownload(share)
            return Reply(200, "application/octet-stream", item.size, headers + ("Content-Disposition" to
                "attachment; filename*=UTF-8''${encode(item.name)}")) { out -> share.open().use { copyExactly(it, out, item.size) } }
        }

        val payload = item.json()
            .put("locked", false)
            .put("deviceName", deviceLabel())
            .put("remainingDownloads", if (item.maxDownloads > 0) (item.maxDownloads - item.downloadCount).coerceAtLeast(0) else -1)
        if (item.kind == "text" && share.textContent != null) {
            payload.put("textPreview", share.textContent.take(262_144))
            payload.put("textTruncated", share.textContent.length > 262_144)
        } else if (item.kind == "file" && share.scope.isNotBlank() && share.rootPath.isNotBlank() && item.size <= 512 * 1024 &&
            (item.mimeType.startsWith("text/") || item.mimeType.contains("json") || item.mimeType.contains("xml"))) {
            runCatching {
                val bytes = regular(files.resolve(share.scope, share.rootPath)).inputStream().use { it.inlineBytes() }
                decodeWebText(bytes)?.let { payload.put("textPreview", it.take(262_144)) }
            }
        }
        return jsonReply(payload).copy(headers = headers)
    }

    private fun handleDropApi(req: Request): Reply {
        val rest = req.path.removePrefix("/api/drop/")
        val slash = rest.indexOf('/')
        if (slash <= 0 || req.method != "POST") missing()
        val token = rest.substring(0, slash)
        val action = rest.substring(slash + 1)
        val share = lookupShare(token)
        if (share.item.kind != "drop" || share.scope.isBlank() || share.rootPath.isBlank()) missing()
        if (!isShareUnlocked(share, req)) throw HttpError(401, "Access code required")
        val destDir = files.resolve(share.scope, share.rootPath)
        if (!destDir.exists()) Files.createDirectories(destDir.toPath())
        if (action == "text") {
            val d = req.json()
            val text = d.getString("text")
            require(text.isNotBlank() && text.length <= 512_000) { "文本内容无效或超出长度上限" }
            val title = sanitizeReceivedFileName(d.optString("title", "drop-note-${System.currentTimeMillis()}.txt"), "drop-note.txt")
            val target = uniqueChildFile(destDir, if ('.' in title) title else "$title.txt")
            atomicFile(target) { it.writeText(text, Charsets.UTF_8) }
            val sha = digest(text).hex()
            val rec = DropReceivedItem(
                id = UUID.randomUUID().toString(),
                kind = "text",
                name = target.name,
                path = target.absolutePath,
                size = target.length(),
                sha256 = sha,
                remoteIp = req.remoteIp,
                receivedAtMs = System.currentTimeMillis(),
                textPreview = text.take(200),
            )
            recordDropItem(share, rec)
            return jsonReply(obj("ok" to true, "item" to rec.json()))
        }
        if (action == "upload") {
            val rawName = req.query["fileName"] ?: req.headers["x-file-name"] ?: "drop_${System.currentTimeMillis()}.bin"
            val target = uniqueChildFile(destDir, rawName)
            var size = 0L
            var sha = ""
            atomicFile(target) { tmp ->
                val md = MessageDigest.getInstance("SHA-256")
                tmp.outputStream().buffered().use { out ->
                    size = DigestInputStream(req.body, md).copyLimited(out, 512L * 1024 * 1024)
                }
                sha = md.digest().hex()
            }
            val rec = DropReceivedItem(
                id = UUID.randomUUID().toString(),
                kind = "file",
                name = target.name,
                path = target.absolutePath,
                size = size,
                sha256 = sha,
                remoteIp = req.remoteIp,
                receivedAtMs = System.currentTimeMillis(),
            )
            recordDropItem(share, rec)
            return jsonReply(obj("ok" to true, "item" to rec.json()))
        }
        missing()
    }

    private fun recordDropItem(share: Share, rec: DropReceivedItem) {
        synchronized(this) {
            share.item = share.item.copy(
                downloadCount = share.item.downloadCount + 1,
                itemCount = share.item.itemCount + 1,
                size = share.item.size + rec.size,
            )
            items.value = shares.values.map { it.item }.sortedByDescending { it.createdAtMs }
            dropped.value = (listOf(rec) + dropped.value).take(100)
        }
        runCatching { onDropReceived(rec) }
    }

    fun receiveQuickTransferFromUrl(url: String, destFile: File, accessCode: String = ""): QuickTransferResult {
        val parsed = parseQuickTransferLink(url)
        val apiPath = "/api/quick-transfer/${parsed.token}"
        val queryStr = if (accessCode.isNotBlank()) "download=1&code=${encode(accessCode.trim())}" else "download=1"
        if (parsed.uri.scheme == "http") {
            return receiveQuickTransferOverHttpSocket(parsed.uri, parsed.host, apiPath, queryStr, destFile, null)
        }
        return receiveQuickTransferOverHttps(parsed.uri, parsed.host, apiPath, queryStr, destFile, null)
    }

    /** 接收局域网快传并自动还原源文件名到目标目录（支持 /share/{token}、/s/{token} 与 /api/quick-transfer/{token}）。 */
    fun receiveQuickTransferToDirectory(url: String, destDir: File, accessCode: String = ""): QuickTransferResult {
        val parsed = parseQuickTransferLink(url)
        val apiPath = "/api/quick-transfer/${parsed.token}"
        val queryStr = if (accessCode.isNotBlank()) "download=1&code=${encode(accessCode.trim())}" else "download=1"
        destDir.mkdirs()
        return if (parsed.uri.scheme == "http") {
            receiveQuickTransferOverHttpSocket(parsed.uri, parsed.host, apiPath, queryStr, null, destDir)
        } else {
            receiveQuickTransferOverHttps(parsed.uri, parsed.host, apiPath, queryStr, null, destDir)
        }
    }

    private fun receiveQuickTransferOverHttps(
        uri: URI,
        host: String,
        apiPath: String,
        queryStr: String,
        explicitDest: File?,
        destDir: File?,
    ): QuickTransferResult {
        val remote = URI(uri.scheme, null, host, uri.port, apiPath, queryStr, null).toURL().openConnection() as HttpURLConnection
        try {
            remote.instanceFollowRedirects = false
            remote.connectTimeout = 10_000
            remote.readTimeout = 30_000
            require(remote.responseCode == 200) { "Quick transfer returned HTTP ${remote.responseCode}" }
            val hash = remote.getHeaderField("X-Galiais-Sha256")?.lowercase()
            require(hash != null && hash.matches(Regex("[0-9a-f]{64}"))) { "Missing SHA-256" }
            val destFile = explicitDest ?: uniqueChildFile(
                requireNotNull(destDir),
                parseContentDispositionFileName(remote.getHeaderField("Content-Disposition")) ?: "transfer_${System.currentTimeMillis()}.bin",
            )
            var size = 0L
            atomicFile(destFile) { tmp ->
                val digest = MessageDigest.getInstance("SHA-256")
                size = DigestInputStream(remote.inputStream, digest).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                require((remote.contentLengthLong < 0 || remote.contentLengthLong == size) && digest.digest().hex() == hash) {
                    "Quick transfer integrity check failed"
                }
            }
            return QuickTransferResult(destFile, size, hash)
        } finally { remote.disconnect() }
    }

    /** 局域网纯 HTTP 直连读取（绕过 Android 全局 cleartextTrafficPermitted=false 对内网 IP 的拦截，同时不放松外网 HTTPS 策略）。 */
    private fun receiveQuickTransferOverHttpSocket(
        uri: URI,
        host: String,
        apiPath: String,
        queryStr: String,
        explicitDest: File?,
        destDir: File?,
    ): QuickTransferResult {
        val targetPort = if (uri.port > 0) uri.port else 80
        val socket = java.net.Socket()
        socket.connect(java.net.InetSocketAddress(host, targetPort), 10_000)
        socket.soTimeout = 30_000
        return socket.use { conn ->
            val req = "GET $apiPath?$queryStr HTTP/1.1\r\nHost: $host:$targetPort\r\nConnection: close\r\n\r\n"
            conn.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
            val input = conn.getInputStream().buffered()
            fun readAsciiLine(): String {
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = input.read()
                    if (b == -1 || b == '\n'.code) break
                    if (b != '\r'.code) out.write(b)
                }
                return out.toString("ISO-8859-1")
            }
            val statusLine = readAsciiLine()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            require(statusCode == 200) { "Quick transfer returned HTTP $statusCode" }
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine()
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val hash = headers["x-galiais-sha256"]?.lowercase()
            require(hash != null && hash.matches(Regex("[0-9a-f]{64}"))) { "Missing SHA-256" }
            val destFile = explicitDest ?: uniqueChildFile(
                requireNotNull(destDir),
                parseContentDispositionFileName(headers["content-disposition"]) ?: "transfer_${System.currentTimeMillis()}.bin",
            )
            val expectedLength = headers["content-length"]?.toLongOrNull() ?: -1L
            var size = 0L
            atomicFile(destFile) { tmp ->
                val digest = MessageDigest.getInstance("SHA-256")
                tmp.outputStream().buffered().use { out ->
                    val digIn = DigestInputStream(input, digest)
                    if (expectedLength >= 0L) {
                        copyExactly(digIn, out, expectedLength)
                        size = expectedLength
                    } else {
                        size = digIn.copyTo(out)
                    }
                }
                require((expectedLength < 0L || expectedLength == size) && digest.digest().hex() == hash) {
                    "Quick transfer integrity check failed"
                }
            }
            QuickTransferResult(destFile, size, hash)
        }
    }
}
