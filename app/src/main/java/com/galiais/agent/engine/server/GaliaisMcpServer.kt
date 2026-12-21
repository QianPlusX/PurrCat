package com.galiais.agent.engine.server

import com.galiais.agent.BuildConfig.APP_NAME
import android.os.Build
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.ArchiveEngine
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.TextCodec
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

interface McpHostBridge {
    /** Map an absolute MCP path to the backing file and its symlink-resolved ACL path. */
    fun resolve(path: String): Pair<File, String> = File(path).canonicalFile.let { it to it.path }
    fun hostTool(name: String, arguments: JSONObject): JSONObject
    fun inspectApk(file: File): JSONObject = ZipFile(file).use {
        require(it.getEntry("AndroidManifest.xml") != null) { "Missing AndroidManifest.xml" }
        obj("entries" to it.size(), "abis" to JSONArray(it.entries().asSequence().map { e -> e.name }
            .filter { n -> n.startsWith("lib/") }.map { n -> n.substringAfter('/').substringBefore('/') }.distinct().toList()))
    }
}

class AndroidMcpHostBridge(private val app: GaliaisApplication) : McpHostBridge {
    override fun resolve(path: String): Pair<File, String> {
        if (!File(path).inside(File("/home/agent"))) return super.resolve(path)
        val repo = app.fileManager
        val scope = FileScope.LINUX_WORKSPACE
        val root = File(repo.physicalPathFor(scope, "/")).canonicalFile
        val file = File(repo.physicalPathFor(scope, path)).canonicalFile
        if (!file.inside(root)) refuse()
        return file to "/" + file.relativeTo(root).invariantSeparatorsPath
    }
    override fun inspectApk(file: File): JSONObject = ArchiveEngine.inspectApk(app, file).run {
        obj("packageName" to packageName, "label" to appLabel, "versionName" to versionName, "versionCode" to versionCode,
            "minSdk" to minSdk, "targetSdk" to targetSdk, "abis" to JSONArray(abis), "permissions" to JSONArray(permissions),
            "signingSha256" to signingSha256)
    }
    override fun hostTool(name: String, arguments: JSONObject): JSONObject {
        if (name == "device_info") return obj("model" to Build.MODEL, "manufacturer" to Build.MANUFACTURER,
            "sdk" to Build.VERSION.SDK_INT, "abis" to JSONArray(Build.SUPPORTED_ABIS.toList()))
        val action = when (name) {
            "app_list" -> "app"
            "shell_exec" -> "host"
            "mobile_status", "mobile_ui_tree", "mobile_screenshot", "mobile_tap", "mobile_type" -> name.removePrefix("mobile_")
            else -> throw IllegalArgumentException("Unknown host tool")
        }
        val params = when (name) {
            "app_list" -> obj("operation" to "list")
            "shell_exec" -> obj("operation" to "shell", "command" to arguments.getString("command"))
            else -> arguments
        }
        return runBlocking { app.mobileUse.execute(action, params) }
    }
}

private val toolInputs = mapOf(
    "fs_acl_info" to "?path ?requireWrite", "fs_list" to "path", "fs_stat" to "path", "fs_read_text" to "path",
    "fs_write_text" to "path content", "fs_replace_text" to "path oldText newText", "fs_search" to "path q",
    "fs_mkdir" to "path", "fs_copy" to "source destination", "fs_move" to "source destination",
    "fs_delete" to "path ?recursive", "fs_hash" to "path", "zip_list" to "path", "zip_read_text" to "path entry",
    "zip_verify" to "path", "apk_inspect" to "path", "file_prepare_download" to "path ?multiRead",
    "file_prepare_upload" to "path sha256 ?size", "file_query_transfer" to "transferId", "file_cancel_transfer" to "transferId",
    "fs_read_bytes" to "path", "fs_write_bytes" to "path base64", "zip_extract" to "path destination",
    "zip_create" to "source destination", "mobile_tap" to "x y", "mobile_type" to "text", "shell_exec" to "command",
)
private fun toolSpec(name: String): JSONObject {
    val fields = toolInputs[name].orEmpty().split(' ').filter { it.isNotEmpty() }
    val props = JSONObject()
    for (field in fields) {
        val key = field.removePrefix("?")
        val type = when (key) {
            "requireWrite", "recursive", "multiRead" -> "boolean"
            "size", "x", "y" -> "integer"
            else -> "string"
        }
        props.put(key, obj("type" to type))
    }
    return obj("name" to name, "description" to if (name == "shell_exec") "Run a device diagnostic: id, uname -a, date or uptime."
        else name.replace('_', ' '), "inputSchema" to obj("type" to "object", "properties" to props,
        "required" to JSONArray(fields.filterNot { it.startsWith("?") })))
}

internal fun regular(file: File): File {
    if (!Files.isRegularFile(file.toPath())) throw HttpError(404, "Regular file required")
    return file
}
private class FileTools(val store: McpAclStore, val host: McpHostBridge) {
    fun path(raw: String, write: Boolean = false): File {
        require(raw.isNotBlank() && '\u0000' !in raw)
        val absolute = if (File(raw).isAbsolute) File(raw) else File(store.config.homeDir, raw)
        val (file, resolved) = host.resolve(absolute.path)
        if (store.protected(file) || !store.evaluatePath(resolved, write).allowed) refuse()
        return file
    }

    private fun describe(file: File, raw: String) = obj("name" to file.name, "path" to raw,
        "size" to file.length(), "isDirectory" to file.isDirectory, "lastModifiedMs" to file.lastModified())

    private fun list(raw: String): List<File> = path(raw).listFiles()?.asSequence()?.filter {
        runCatching { path(File(raw, it.name).path) }.isSuccess
    }?.toList() ?: throw IllegalArgumentException("Directory required")

    private fun search(root: String, query: String): JSONArray {
        val results = JSONArray()
        val dirs = ArrayDeque<String>()
        dirs.add(root)
        var visited = 0
        while (dirs.isNotEmpty() && visited < 20_000 && results.length() < 500) {
            val dir = dirs.removeFirst()
            for (file in list(dir)) {
                if (++visited > 20_000 || results.length() == 500) break
                val child = File(dir, file.name).path
                if (file.name.contains(query, true)) results.put(describe(file, child))
                if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) dirs.add(child)
            }
        }
        return results
    }

    fun run(name: String, a: JSONObject): JSONObject {
        val raw = a.optString("path", store.config.homeDir)
        return when (name) {
            "fs_acl_info" -> {
                val decision = runCatching { path(raw, a.optBoolean("requireWrite")) }.isSuccess
                obj("homeDir" to store.config.homeDir, "allowed" to decision, "corrupted" to store.configCorrupted)
            }
            "fs_list" -> obj("entries" to JSONArray(list(raw).map { describe(it, File(raw, it.name).path) }))
            "fs_stat" -> obj("stat" to describe(path(raw).also { if (!it.exists()) missing() }, raw))
            "fs_search" -> obj("entries" to search(raw, a.getString("q")))
            "fs_hash" -> obj("sha256" to TextCodec.sha256File(regular(path(raw))))
            "fs_read_text", "fs_read_bytes" -> {
                val bytes = regular(path(raw)).inputStream().use { it.inlineBytes() }
                if (name == "fs_read_text") obj("content" to bytes.toString(Charsets.UTF_8))
                else obj("base64" to Base64.getEncoder().encodeToString(bytes))
            }
            "fs_write_text", "fs_write_bytes", "fs_replace_text" -> edit(name, raw, a)
            "fs_mkdir" -> { Files.createDirectory(path(raw, true).toPath()); obj("ok" to true) }
            "fs_copy", "fs_move", "fs_delete" -> mutate(name, a)
            "zip_create", "zip_extract", "zip_verify", "zip_read_text", "zip_list" -> archive(name, a)
            "apk_inspect" -> host.inspectApk(regular(path(raw)))
            else -> {
                if (name == "shell_exec" && a.getString("command") !in setOf("id", "uname -a", "date", "uptime")) refuse()
                host.hostTool(name, a)
            }
        }
    }
    @Synchronized private fun edit(name: String, raw: String, a: JSONObject): JSONObject {
        val file = path(raw, true)
        val bytes = when (name) {
            "fs_write_text" -> a.getString("content").toByteArray()
            "fs_write_bytes" -> Base64.getDecoder().decode(a.getString("base64"))
            else -> {
                val old = a.getString("oldText")
                val text = regular(file).inputStream().use { it.inlineBytes() }.toString(Charsets.UTF_8)
                require(old.isNotEmpty() && old in text) { "Text not found" }
                text.replaceFirst(old, a.getString("newText")).toByteArray()
            }
        }
        atomicFile(file) { it.writeBytes(bytes) }
        return obj("size" to bytes.size)
    }

    // Check every descendant at its source and destination before changing a directory entry.
    private fun tree(raw: String, write: Boolean, dest: String? = null): List<File> {
        val root = path(raw, write)
        require(root.exists())
        val result = mutableListOf<File>()
        fun visit(file: File, depth: Int) {
            require(depth < 128 && result.size < 20_000 && !Files.isSymbolicLink(file.toPath()))
            val relative = file.relativeTo(root).path
            path(File(raw, relative).path, write)
            dest?.let { path(File(it, relative).path, true) }
            result.add(file)
            if (file.isDirectory) requireNotNull(file.listFiles()).forEach { visit(it, depth + 1) } else regular(file)
        }
        visit(root, 0)
        return result
    }
    private fun mutate(name: String, a: JSONObject): JSONObject {
        if (name == "fs_delete") {
            val raw = a.getString("path")
            val file = path(raw, true)
            if (a.optBoolean("recursive")) tree(raw, true).asReversed().forEach { Files.delete(it.toPath()) }
            else Files.delete(file.toPath())
            return obj("ok" to true)
        }
        val raw = a.getString("source")
        val destination = a.getString("destination")
        val source = path(raw, name == "fs_move")
        val target = path(destination, true)
        require(!target.exists() && !target.inside(source))
        val files = tree(raw, name == "fs_move", destination)
        if (name == "fs_move") Files.move(source.toPath(), target.toPath()) else {
            stagedTree(target, source.isDirectory) { stage ->
                files.forEach { f ->
                    val copy = if (f == source) stage else File(stage, f.relativeTo(source).path)
                    if (f.isDirectory) Files.createDirectories(copy.toPath()) else f.copyTo(copy, overwrite = true)
                }
            }
        }
        return obj("ok" to true)
    }
    private fun stagedTree(target: File, directory: Boolean, populate: (File) -> Unit) {
        val parent = requireNotNull(target.parentFile).toPath()
        val stage = (if (directory) Files.createTempDirectory(parent, ".galiais-stage-")
            else Files.createTempFile(parent, ".galiais-stage-", ".tmp")).toFile()
        try {
            populate(stage)
            Files.move(stage.toPath(), target.toPath())
        } finally { stage.deleteRecursively() }
    }
    private fun archive(name: String, a: JSONObject): JSONObject {
        if (name == "zip_create") {
            val src = a.getString("source")
            val root = path(src)
            val files = tree(src, false)
            val target = path(a.getString("destination"), true)
            require(target != root)
            atomicFile(target) { tmp -> ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                files.filterNot { it == root && root.isDirectory }.forEach { file ->
                    val entry = if (file == root) file.name else file.relativeTo(root).invariantSeparatorsPath
                    zip.putNextEntry(ZipEntry(if (file.isDirectory) "$entry/" else entry))
                    if (!file.isDirectory) file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            } }
            return obj("size" to target.length())
        }
        return ZipFile(regular(path(a.getString("path")))).use { zip ->
            require(zip.size() <= 50_000) { "Too many entries" }
            when (name) {
                "zip_list" -> obj("entries" to JSONArray(zip.entries().asSequence().map { obj("name" to it.name, "size" to it.size) }.toList()))
                "zip_read_text" -> {
                    val entry = zip.getEntry(a.getString("entry")) ?: missing()
                    obj("content" to zip.getInputStream(entry).use { it.inlineBytes() }.toString(Charsets.UTF_8))
                }
                "zip_extract" -> extract(zip, a.getString("destination"))
                else -> {
                    var remaining = 2L shl 30
                    zip.entries().asSequence().forEach { e ->
                        val crc = CRC32()
                        val sink = java.util.zip.CheckedOutputStream(DiscardOutput, crc)
                        val count = zip.getInputStream(e).use { it.copyLimited(sink, remaining) }
                        require(count == e.size && crc.value == e.crc) { "Invalid ZIP checksum" }
                        remaining -= count
                    }
                    obj("valid" to true)
                }
            }
        }
    }
    private fun extract(zip: ZipFile, raw: String): JSONObject {
        val target = path(raw, true)
        require(!target.exists()) { "Destination already exists" }
        stagedTree(target, true) { stage ->
            var remaining = 2L shl 30
            zip.entries().asSequence().forEach { e ->
                val name = e.name.removeSuffix("/")
                require(name.isNotEmpty() && '\\' !in name && name.split('/').none { it.isEmpty() || it == "." || it == ".." })
                path(File(raw, name).path, true)
                val out = File(stage, name)
                if (e.isDirectory) Files.createDirectories(out.toPath()) else {
                    Files.createDirectories(requireNotNull(out.parentFile).toPath())
                    require(out.createNewFile())
                    val crc = CRC32()
                    val count = out.outputStream().use { stream -> zip.getInputStream(e).use {
                        it.copyLimited(java.util.zip.CheckedOutputStream(stream, crc), remaining)
                    } }
                    require(count == e.size && crc.value == e.crc)
                    remaining -= count
                }
            }
        }
        return obj("entries" to zip.size())
    }
}

private object DiscardOutput : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

private class Transfer(
    val owner: String, val tool: String, val rawPath: String, val size: Long, val sha256: String, val multiRead: Boolean,
) {
    val id = secret()
    val expires = System.currentTimeMillis() + 600_000
    @Volatile var status = "ready"
    @Volatile var bytes = 0L
    fun json() = obj("transferId" to id, "status" to status, "size" to size, "sha256" to sha256,
        "bytesTransferred" to bytes, "expiresAtMs" to expires)
}

class GaliaisMcpServer(val aclStore: McpAclStore, host: McpHostBridge) {
    private val files = FileTools(aclStore, host)
    private val transfers = ConcurrentHashMap<String, Transfer>()
    private val listener = HttpListener(::handle)
    val boundPort = listener.port
    val port get() = boundPort.value

    fun start(port: Int = aclStore.config.port, bindLan: Boolean = aclStore.config.bindLan): Int =
        listener.start(if (bindLan) "0.0.0.0" else "127.0.0.1", port)
    fun stop() {
        listener.stop()
        transfers.clear()
    }

    private fun handle(req: Request): Reply {
        if (req.path == "/health" && req.method == "GET") return jsonReply(obj("status" to "ok"))
        if (req.path != "/mcp" && !req.path.startsWith("/transfer/")) missing()
        val client = aclStore.authenticateBearer(req.headers["authorization"])
        if (aclStore.config.authEnabled && client == null) {
            return jsonReply(obj("error" to "Bearer token required"), 401).copy(headers = mapOf("WWW-Authenticate" to "Bearer"))
        }
        val owner = client?.id ?: "anonymous"
        if (req.path != "/mcp") return exchange(req, owner)
        if (req.method != "POST") throw HttpError(405, "POST required")
        val rpc = try { req.json() } catch (_: JSONException) { return rpcError(JSONObject.NULL, -32700, "Parse error", 400) }
        val id = rpc.opt("id") ?: JSONObject.NULL
        if (rpc.optString("jsonrpc") != "2.0" || rpc.opt("method") !is String) return rpcError(id, -32600, "Invalid request", 400)
        val method = rpc.getString("method")
        if (!rpc.has("id")) return Reply(202, "application/json", 0)
        val params = rpc.optJSONObject("params") ?: JSONObject()
        val result = when (method) {
            "initialize" -> {
                val version = params.optString("protocolVersion").takeIf { it in setOf("2025-03-26", "2025-06-18", "2025-11-25") }
                    ?: "2025-06-18"
                obj("protocolVersion" to version, "serverInfo" to obj("name" to "Galiais", "title" to APP_NAME, "version" to "1.0"),
                    "capabilities" to obj("tools" to JSONObject()))
            }
            "ping" -> JSONObject()
            "tools/list" -> obj("tools" to JSONArray(aclStore.enabledTools().map(::toolSpec)))
            "tools/call" -> call(params, owner, client?.name ?: "Anonymous", req.baseUrl)
            else -> return rpcError(id, -32601, "Method not found")
        }
        return jsonReply(obj("jsonrpc" to "2.0", "id" to id, "result" to result))
    }

    private fun rpcError(id: Any, code: Int, message: String, status: Int = 200) =
        jsonReply(obj("jsonrpc" to "2.0", "id" to id, "error" to obj("code" to code, "message" to message)), status)

    private fun call(params: JSONObject, owner: String, client: String, base: String): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val start = aclStore.recordStart(name, client, args.keys().asSequence().take(16).joinToString())
        return try {
            if (name !in aclStore.enabledTools()) refuse()
            for (field in toolInputs[name].orEmpty().split(' ').filter { it.isNotEmpty() && !it.startsWith("?") }) {
                require(args.has(field) && !args.isNull(field)) { "Missing argument: $field" }
            }
            val result = when (name) {
                "file_prepare_upload", "file_prepare_download" -> prepare(name, args, owner, base)
                "file_query_transfer", "file_cancel_transfer" -> {
                    val transfer = lookup(args.getString("transferId"), owner)
                    files.path(transfer.rawPath, transfer.tool == "file_prepare_upload")
                    synchronized(transfer) {
                        if (name == "file_cancel_transfer") transfer.status = "cancelled"
                        transfer.json()
                    }
                }
                else -> files.run(name, args)
            }
            aclStore.recordFinish(start, McpAuditStatus.SUCCESS, "OK")
            obj("content" to JSONArray().put(obj("type" to "text", "text" to result.toString())),
                "structuredContent" to result, "isError" to false)
        } catch (e: Exception) {
            val reason = e.message?.take(256) ?: "Tool failed"
            aclStore.recordFinish(start, McpAuditStatus.ERROR, reason)
            obj("content" to JSONArray().put(obj("type" to "text", "text" to reason)), "isError" to true)
        }
    }

    private fun prepare(name: String, args: JSONObject, owner: String, base: String): JSONObject {
        val upload = name == "file_prepare_upload"
        val raw = args.getString("path")
        val file = files.path(raw, upload)
        val hash = if (upload) args.getString("sha256").lowercase() else TextCodec.sha256File(regular(file))
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256" }
        val size = if (!upload) file.length() else if (args.has("size")) args.getLong("size").also { require(it >= 0) } else -1
        val transfer = Transfer(owner, name, raw, size, hash, !upload && args.optBoolean("multiRead"))
        synchronized(transfers) {
            val now = System.currentTimeMillis()
            transfers.entries.removeIf { it.value.expires <= now }
            require(transfers.size < 1024) { "Too many transfers" }
            transfers[transfer.id] = transfer
        }
        return transfer.json().put("url", "$base/transfer/${transfer.id}")
    }
    private fun lookup(id: String, owner: String): Transfer {
        val transfer = transfers[id]?.takeIf { it.owner == owner } ?: missing()
        if (transfer.expires <= System.currentTimeMillis()) throw HttpError(410, "Expired transfer")
        return transfer
    }
    private fun active(t: Transfer) {
        if (transfers[t.id] !== t || t.status == "cancelled" || t.expires <= System.currentTimeMillis()) throw HttpError(410, "Inactive transfer")
        if (t.tool !in aclStore.enabledTools()) refuse()
        if (aclStore.config.authEnabled && aclStore.tokens.value.none { it.id == t.owner }) refuse()
    }
    private fun exchange(req: Request, owner: String): Reply {
        val t = lookup(req.path.removePrefix("/transfer/"), owner)
        val upload = t.tool == "file_prepare_upload"
        if (req.method != if (upload) "PUT" else "GET") throw HttpError(405, "Wrong method")
        val file = files.path(t.rawPath, upload)
        synchronized(t) {
            active(t)
            if (t.status != "ready" && !(t.multiRead && t.status == "completed")) throw HttpError(409, "Transfer already used")
            t.status = "running"
            t.bytes = 0
        }
        if (upload) return receive(req, t, file)
        return Reply(200, "application/octet-stream", t.size, mapOf("X-Galiais-Sha256" to t.sha256)) { out ->
            try {
                regular(file).inputStream().use {
                    val count = it.copyLimited(out, t.size) { n -> active(t); t.bytes = n }
                    require(count == t.size) { "Source changed" }
                }
                synchronized(t) { active(t); t.status = "completed" }
            } finally { resetIncomplete(t) }
        }
    }
    private fun resetIncomplete(t: Transfer) {
        synchronized(t) { if (t.status == "running") t.status = "ready" }
    }
    private fun receive(req: Request, t: Transfer, file: File): Reply {
        val tmp = Files.createTempFile(requireNotNull(file.parentFile).toPath(), ".galiais-stage-", ".tmp").toFile()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val count = tmp.outputStream().use { out ->
                DigestInputStream(req.body, digest).copyLimited(out, if (t.size < 0) Long.MAX_VALUE else t.size) { n ->
                    active(t)
                    t.bytes = n
                }
            }
            require((t.size < 0 || count == t.size) && digest.digest().hex() == t.sha256) { "Upload integrity check failed" }
            synchronized(t) {
                active(t)
                if (files.path(t.rawPath, true) != file) refuse()
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                t.status = "completed"
            }
            return jsonReply(t.json())
        } finally { tmp.delete(); resetIncomplete(t) }
    }
}
