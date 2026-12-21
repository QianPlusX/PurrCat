package com.galiais.agent

import com.galiais.agent.engine.server.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MobileServerAndMcpTest {
    @get:Rule val temp = TemporaryFolder()
    private val home by lazy { temp.newFolder("home") }
    private val settings by lazy { File(temp.root, "acl.json") }
    private fun store() = McpAclStore(settings).apply { saveConfig(config.copy(homeDir = home.path, port = 0, bindLan = false)) }
    private fun json(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun aclOrderBoundariesSymlinksAndProtectedPaths() {
        val store = store()
        val other = temp.newFolder("other")
        val nested = File(other, "nested")
        store.addRule(PathAclRule("outer", other.path, PathAccessMode.READ_ONLY))
        store.addRule(PathAclRule("inner", nested.path, PathAccessMode.READ_WRITE))
        assertFalse(store.evaluatePath(nested.path, true).allowed)
        assertTrue(store.evaluatePath(nested.path, false).allowed)
        store.moveRule(1, 0)
        assertTrue(store.evaluatePath(nested.path, true).allowed)
        assertFalse(store.evaluatePath(File(other.path + "suffix").path, false).allowed)
        store.updateRuleMode("inner", PathAccessMode.DENY)
        assertFalse(store.evaluatePath(nested.path, false).allowed)
        Files.createSymbolicLink(File(home, "outside").toPath(), other.toPath())
        assertFalse(store.evaluatePath(File(home, "outside/nested").path, false).allowed)
        assertFalse(store.evaluatePath(File(home, "../other/nested").path, true).allowed)
        assertFalse(store.evaluatePath("bad\u0000path", false).allowed)
        store.removeRule("outer")
        store.addRule(PathAclRule("root", "/", PathAccessMode.READ_WRITE))
        for (path in listOf("/proc/kcore", "/data/data/com.galiais.agent/shared_prefs/t.xml",
            "/data/user/0/com.galiais.agent/files/mcp-tokens.json",
            "/data/user/0/com.galiais.agent/files/archive-passwords.json",
            "/data/user/0/com.galiais.agent/files/remote-mounts.json", settings.path)) {
            assertFalse(path, store.evaluatePath(path, false).allowed)
        }
        store.saveConfig(store.config.copy(rules = listOf(PathAclRule("no", "/", PathAccessMode.DENY))))
        assertTrue(McpAclStore(settings).evaluatePath(File(home, "new").path, true).allowed)
    }

    @Test fun corruptionSurvivesTokenUpdatesUntilExplicitSave() {
        for (invalid in listOf("{", """{"config":{"rules":"bad"},"tokens":[]}""")) {
            settings.writeText(invalid)
            val store = McpAclStore(settings)
            assertTrue(store.configCorrupted)
            assertFalse(store.evaluatePath(temp.root.path, false).allowed)
            assertTrue(store.evaluatePath(store.config.homeDir, true).allowed)
            store.createToken("device")
            assertTrue(McpAclStore(settings).configCorrupted)
            store.saveConfig(store.config.copy(defaultAllowOtherPaths = PathAccessMode.READ_ONLY))
            assertTrue(McpAclStore(settings).evaluatePath(temp.root.path, false).allowed)
        }
    }

    @Test fun tokensPersistOnlyHashesAndRespectRevocationAndCap() {
        val store = store()
        val (client, raw) = store.createToken("one")
        val (second, other) = store.createToken("two")
        assertNotEquals(raw, other)
        assertEquals(hash(raw.toByteArray()), client.tokenHashSha256)
        assertFalse(settings.readText().contains(raw))
        for (invalid in listOf(null, raw, "Basic $raw", "Bearer ${raw}x")) assertNull(store.authenticateBearer(invalid))
        assertEquals(client.id, store.authenticateBearer("bearer $raw")?.id)
        assertTrue(McpAclStore(settings).tokens.value.first().lastUsedAtMs > 0)
        repeat(30) { store.createToken("client-$it") }
        assertThrows(IllegalArgumentException::class.java) { store.createToken("extra") }
        store.revokeToken(client.id)
        assertNull(McpAclStore(settings).authenticateBearer("Bearer $raw"))
        assertEquals(second.id, store.authenticateBearer("Bearer $other")?.id)
        store.createToken("replacement")
    }

    @Test fun auditIsBoundedAndClearsOnlyFinishedCalls() {
        val store = store()
        repeat(205) { store.recordFinish(store.recordStart("fs_list", "user", "path"), McpAuditStatus.SUCCESS, "ok") }
        val active = store.recordStart("fs_hash", "user", "path")
        assertEquals(200, store.auditLog.value.size)
        store.clearFinishedLogs()
        assertEquals(active, store.auditLog.value.single().id)
        store.recordFinish(active, McpAuditStatus.ERROR, "Missing")
        assertEquals(McpAuditStatus.ERROR, store.auditLog.value.single().status)
    }

    private data class Response(val code: Int, val bytes: ByteArray, val headers: Map<String, String>) {
        val text get() = bytes.toString(Charsets.UTF_8)
        fun json() = JSONObject(text)
    }
    private fun request(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: ByteArray? = null,
                        chunked: Boolean = false): Response {
        val http = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            http.connectTimeout = 3000
            http.readTimeout = 5000
            http.requestMethod = method
            headers.forEach(http::setRequestProperty)
            if (body != null) {
                http.doOutput = true
                if (chunked) http.setChunkedStreamingMode(1024) else http.setFixedLengthStreamingMode(body.size)
                http.outputStream.use { it.write(body) }
            }
            val code = http.responseCode
            val bytes = (if (code >= 400) http.errorStream else http.inputStream)?.use { it.readBytes() } ?: byteArrayOf()
            return Response(code, bytes, http.headerFields.entries.filter { it.key != null }.associate { it.key.lowercase() to it.value.first() })
        } finally { http.disconnect() }
    }
    private inner class McpFixture(val acl: McpAclStore) : AutoCloseable {
        val server = GaliaisMcpServer(acl, object : McpHostBridge {
            override fun hostTool(name: String, arguments: JSONObject) = json("name" to name)
        })
        val base = "http://127.0.0.1:${server.start()}"
        val token = acl.createToken("laptop").second
        val auth = mapOf("Authorization" to "Bearer $token")
        fun rpc(method: String, params: JSONObject = JSONObject(), headers: Map<String, String> = auth): Response =
            request("$base/mcp", "POST", headers, json("jsonrpc" to "2.0", "method" to method, "id" to 1, "params" to params).toString().toByteArray())
        fun call(name: String, vararg fields: Pair<String, Any>): JSONObject =
            rpc("tools/call", json("name" to name, "arguments" to json(*fields))).json().getJSONObject("result")
        fun ok(name: String, vararg fields: Pair<String, Any>): JSONObject {
            val reply = call(name, *fields)
            assertFalse(reply.toString(), reply.getBoolean("isError"))
            return reply.getJSONObject("structuredContent")
        }
        override fun close() = server.stop()
    }

    @Test fun mcpNegotiationCatalogFileToolsAndLivePermissions() {
        McpFixture(store()).use { m ->
            assertEquals(401, m.rpc("initialize", headers = emptyMap()).code)
            assertFalse(request("${m.base}/health").text.contains(m.token))
            val serverInfo = m.rpc("initialize").json().getJSONObject("result").getJSONObject("serverInfo")
            assertEquals("Galiais", serverInfo.getString("name"))
            assertEquals("PurrCat", serverInfo.getString("title"))
            assertEquals(202, request("${m.base}/mcp", "POST", m.auth,
                json("jsonrpc" to "2.0", "method" to "notifications/initialized").toString().toByteArray()).code)
            assertTrue(m.rpc("ping").json().has("result"))
            val catalog = m.rpc("tools/list").json().getJSONObject("result").getJSONArray("tools")
            assertEquals(DEFAULT_BASIC_TOOLS, (0 until catalog.length()).map { catalog.getJSONObject(it).getString("name") }.toSet())
            val path = "note.txt"
            m.ok("fs_write_text", "path" to path, "content" to "abc猫")
            assertEquals("abc猫", m.ok("fs_read_text", "path" to path).getString("content"))
            m.ok("fs_replace_text", "path" to path, "oldText" to "abc", "newText" to "123")
            assertEquals(hash("123猫".toByteArray()), m.ok("fs_hash", "path" to path).getString("sha256"))
            assertTrue(m.call("fs_read_text", "path" to settings.path).getBoolean("isError"))
            assertTrue(m.call("fs_write_text", "path" to "../bad", "content" to "x").getBoolean("isError"))
            assertFalse(File(temp.root, "bad").exists())
            m.acl.saveConfig(m.acl.config.copy(toolPreset = McpToolPreset.CUSTOM, enabledTools = setOf("fs_list")))
            assertTrue(m.call("fs_hash", "path" to path).getBoolean("isError"))
            assertEquals(7, m.acl.auditLog.value.size)
            assertEquals(3, m.acl.auditLog.value.count { it.status == McpAuditStatus.ERROR })
        }
    }

    @Test fun twoPhaseUploadDownloadIntegrityOwnershipAndCancellation() {
        McpFixture(store()).use { m ->
            val target = File(home, "blob")
            val bytes = ByteArray(180_011) { (it * 13).toByte() }
            target.writeText("old")
            val upload = m.ok("file_prepare_upload", "path" to target.path, "sha256" to hash(bytes), "size" to bytes.size)
            val url = upload.getString("url")
            val other = mapOf("Authorization" to "Bearer ${m.acl.createToken("other").second}")
            assertEquals(404, request(url, "PUT", other, bytes).code)
            assertEquals(400, request(url, "PUT", m.auth, bytes.reversedArray()).code)
            assertEquals("old", target.readText())
            assertEquals(200, request(url, "PUT", m.auth, bytes, chunked = true).code)
            assertArrayEquals(bytes, target.readBytes())
            val status = m.ok("file_query_transfer", "transferId" to upload.getString("transferId"))
            assertEquals("completed", status.getString("status"))
            assertEquals(bytes.size, status.getInt("bytesTransferred"))
            val download = m.ok("file_prepare_download", "path" to target.path)
            assertEquals(hash(bytes), download.getString("sha256"))
            assertArrayEquals(bytes, request(download.getString("url"), headers = m.auth).bytes)
            assertEquals(409, request(download.getString("url"), headers = m.auth).code)
            val multi = m.ok("file_prepare_download", "path" to target.path, "multiRead" to true)
            repeat(2) { assertArrayEquals(bytes, request(multi.getString("url"), headers = m.auth).bytes) }
            m.ok("file_cancel_transfer", "transferId" to multi.getString("transferId"))
            assertEquals(410, request(multi.getString("url"), headers = m.auth).code)
        }
    }

    private inner class WebFixture : AutoCloseable {
        val server = LanWebManagerServer(home) { name ->
            assertEquals("web-workbench/index.html", name)
            "<html>workbench</html>".toByteArray()
        }
        val base = "http://127.0.0.1:${server.start(0, false)}"
        fun pair(code: String): Response = request("$base/api/auth/pair", "POST", body =
            json("code" to code, "deviceName" to "Browser").toString().toByteArray())
        val device = pair(server.pairingCode).json()
        val auth = mapOf("X-Galiais-Token" to device.getString("token"))
        fun get(path: String): Response = request(base + path, headers = auth)
        fun post(path: String, vararg fields: Pair<String, Any>, method: String = "POST"): Response =
            request(base + path, method, auth, json(*fields).toString().toByteArray())
        override fun close() = server.stop()
    }

    @Test fun workbenchPairingResumableUploadRangeTicketsAndClipboard() {
        WebFixture().use { w ->
            assertEquals("<html>workbench</html>", request(w.base + "/").text)
            assertEquals(401, w.pair("wrong").code)
            assertEquals(401, request(w.base + "/api/scopes").code)
            assertTrue(w.get("/api/auth/status").json().getBoolean("authenticated"))
            assertEquals(1, w.get("/api/auth/devices").json().getJSONArray("devices").length())
            val path = "/api/fs/upload?scope=workspace&dirPath=/&fileName=a.txt&uploadId=123&chunkTotal=2"
            fun chunk(i: Int, value: String) = request(w.base + path + "&chunkIndex=$i", "POST", w.auth, value.toByteArray()).json()
            assertFalse(chunk(1, "world").getBoolean("complete"))
            assertFalse(File(home, "a.txt").exists())
            assertFalse(chunk(1, "world").getBoolean("complete"))
            assertTrue(chunk(0, "hello").getBoolean("complete"))
            assertTrue(chunk(0, "hello").getBoolean("complete"))
            val list = w.get("/api/fs/list?scope=workspace&path=/").json().getJSONArray("entries")
            assertEquals("a.txt", list.getJSONObject(0).getString("name"))
            val dl = w.base + "/api/fs/download?scope=workspace&path=/a.txt"
            val part = request(dl, headers = w.auth + ("Range" to "bytes=3-7"))
            assertEquals(206, part.code)
            assertEquals("lowor", part.text)
            assertEquals("bytes 3-7/10", part.headers["content-range"])
            val ticket = w.post("/api/auth/content-ticket", "scope" to "workspace", "path" to "/a.txt").json().getString("ticket")
            assertEquals("helloworld", request("$dl&ticket=$ticket").text)
            assertEquals(401, request("$dl&ticket=$ticket").code)
            w.post("/api/clipboard", "text" to "first")
            w.post("/api/clipboard", "text" to "second")
            val clip = w.get("/api/clipboard").json()
            assertEquals("second", clip.getString("text"))
            assertEquals("first", clip.getJSONArray("history").getString(1))
            assertEquals(200, request(w.base + "/api/auth/devices/" + w.device.getString("deviceId"), "DELETE", w.auth).code)
            assertEquals(401, w.get("/api/auth/status").code)
        }
    }

    @Test fun webEntryOperationsPreserveTargetsAndRejectStaleWrites() {
        WebFixture().use { w ->
            val s = "scope" to "workspace"
            val dir = File(home, "original").apply { mkdirs() }
            val doc = File(dir, "notes").apply { writeText("\uFEFF中文\r\n") }
            val link = File(home, "link").toPath()
            Files.createSymbolicLink(link, dir.toPath())
            assertEquals(200, w.post("/api/fs/rename", s, "path" to "/link", "newName" to "alias").code)
            assertTrue(Files.isSymbolicLink(File(home, "alias").toPath()))
            assertEquals(200, w.post("/api/fs/delete", s, "path" to "/alias").code)
            assertTrue(doc.isFile)
            Files.createSymbolicLink(link, File(home, "missing").toPath())
            assertEquals(200, w.post("/api/fs/delete", s, "path" to "/link").code)
            assertFalse(Files.isSymbolicLink(link))
            val p = "path" to "/original/notes"
            assertEquals(409, w.post("/api/fs/create", s, p).code)
            val data = w.get("/api/fs/read?scope=workspace&path=/original/notes").json()
            assertEquals("\uFEFF中文\r\n", data.getString("content"))
            fun save() = w.post("/api/fs/write", s, p, "version" to data.getString("version"), "content" to "updated", method = "PUT")
            assertEquals(200, save().code)
            doc.writeText("external")
            assertEquals(409, save().code)
            assertEquals("external", doc.readText())
            doc.writeBytes(byteArrayOf(-1, -2))
            assertTrue(w.get("/api/fs/read?scope=workspace&path=/original/notes").json().getBoolean("binary"))
            assertEquals(415, save().code)
            assertArrayEquals(byteArrayOf(-1, -2), doc.readBytes())
        }
    }

    @Test fun webPlaybackAllowsRepeatedRangesUntilRevoked() {
        WebFixture().use { w ->
            File(home, "a.mp4").writeText("abcdefgh")
            val ticket = w.post("/api/auth/content-ticket", "scope" to "workspace", "path" to "/a.mp4",
                "playback" to true).json().getString("ticket")
            val url = "${w.base}/api/fs/download?scope=workspace&path=/a.mp4&ticket=$ticket"
            assertEquals("abc", request(url, headers = mapOf("Range" to "bytes=0-2")).text)
            assertEquals("ef", request(url, headers = mapOf("Range" to "bytes=4-5")).text)
            assertEquals(401, request("$url&download=1").code)
            request(w.base + "/api/auth/devices/" + w.device.getString("deviceId"), "DELETE", w.auth)
            assertEquals(401, request(url).code)
        }
    }

    @Test fun workbenchMutationsZipAndEscapingScope() {
        WebFixture().use { w ->
            val s = "scope" to "workspace"
            assertEquals(200, w.post("/api/fs/mkdir", s, "dirPath" to "/", "name" to "dir").code)
            assertEquals(200, w.post("/api/fs/write", s, "path" to "/dir/test", "content" to "ok", method = "PUT").code)
            assertEquals(200, w.post("/api/fs/rename", s, "path" to "/dir/test", "newName" to "note").code)
            assertEquals("ok", w.get("/api/fs/read?scope=workspace&path=/dir/note").json().getString("content"))
            assertEquals(1, w.get("/api/fs/search?scope=workspace&path=/&q=note").json().getJSONArray("entries").length())
            val zip = w.post("/api/fs/download-zip", s, "paths" to JSONArray().put("/dir"))
            ZipInputStream(zip.bytes.inputStream()).use {
                assertEquals("dir/", it.nextEntry.name)
                assertEquals("dir/note", it.nextEntry.name)
                assertEquals("ok", it.readBytes().toString(Charsets.UTF_8))
            }
            Files.createSymbolicLink(File(home, "link").toPath(), temp.root.toPath())
            assertEquals(403, w.post("/api/fs/write", s, "path" to "/link/no", "content" to "bad", method = "PUT").code)
            assertEquals(200, w.post("/api/fs/delete", s, "paths" to JSONArray().put("/dir")).code)
            assertFalse(File(home, "dir").exists())
        }
    }

    @Test fun quickTransferChecksMetadataDigestAndPreservesDestinationOnFailure() {
        WebFixture().use { w ->
            val src = File(home, "file").apply { writeText("data") }
            val share = w.server.createQuickShareFile("workspace", "/file")
            val dest = File(temp.root, "dest")
            assertEquals(share.sha256, request(share.url).json().getString("sha256"))
            assertEquals(share.sha256, request(share.url + "?download=1").headers["x-galiais-sha256"])
            val result = w.server.receiveQuickTransferFromUrl(share.url, dest)
            assertEquals(4L, result.size)
            assertEquals("data", dest.readText())
            src.writeText("oops")
            assertThrows(IllegalArgumentException::class.java) { w.server.receiveQuickTransferFromUrl(share.url, dest) }
            assertEquals("data", dest.readText())
            val text = w.server.createQuickShareText("文字")
            assertEquals(hash("文字".toByteArray()), text.sha256)
            assertEquals("文字", request(text.url + "?download=1").text)
        }
    }

    @Test fun sharePagesProtectedAccessFolderZipDropBoxReadOnlyAndFilenameRestore() {
        val shareHtml = "<html>share-page</html>"
        val server = LanWebManagerServer(home) { name ->
            when (name) {
                "web-workbench/index.html" -> "<html>workbench</html>".toByteArray()
                "web-workbench/share.html" -> shareHtml.toByteArray()
                else -> throw IllegalArgumentException("unexpected asset $name")
            }
        }
        val base = "http://127.0.0.1:${server.start(0, false)}"
        try {
            // 1. Password-protected file share + maxDownloads limit + /share/{token} page + original filename restore
            val report = File(home, "quarterly-report.md").apply { writeText("# Q4 Summary\nAll green.") }
            val lockedShare = server.createQuickShareFile(
                "workspace", "/quarterly-report.md",
                QuickShareOptions(ttlMs = 300_000L, accessCode = "8848", maxDownloads = 2, note = "审阅用"),
            )
            assertTrue(lockedShare.shareUrl.contains("/share/${lockedShare.token}"))
            assertEquals(shareHtml, request(lockedShare.shareUrl).text)
            val lockedMeta = request(lockedShare.url).json()
            assertTrue(lockedMeta.getBoolean("locked"))
            assertFalse(lockedMeta.has("sha256"))
            assertFalse(lockedMeta.has("textPreview"))
            assertEquals(401, request(lockedShare.url + "?download=1").code)
            assertEquals(401, request("${lockedShare.url}/unlock", "POST", body = json("code" to "0000").toString().toByteArray()).code)

            val unlock = request("${lockedShare.url}/unlock", "POST", body = json("code" to "8848").toString().toByteArray()).json()
            assertTrue(unlock.getBoolean("ok"))
            val accessTok = unlock.getString("accessToken")
            val unlockedMeta = request(lockedShare.url, headers = mapOf("X-Share-Token" to accessTok)).json()
            assertFalse(unlockedMeta.getBoolean("locked"))
            assertEquals(lockedShare.sha256, unlockedMeta.getString("sha256"))
            assertTrue(unlockedMeta.getString("textPreview").contains("Q4 Summary"))

            // Download via /share/{token} restoring original filename + deduplicating second download
            val recvDir = temp.newFolder("received")
            val r1 = server.receiveQuickTransferToDirectory(lockedShare.shareUrl, recvDir, accessCode = "8848")
            assertEquals("quarterly-report.md", r1.file.name)
            assertEquals("# Q4 Summary\nAll green.", r1.file.readText())
            val r2 = server.receiveQuickTransferToDirectory(lockedShare.shareUrl, recvDir, accessCode = "8848")
            assertEquals("quarterly-report (1).md", r2.file.name)
            // 3rd download hits maxDownloads=2 -> 410 Gone
            assertEquals(410, request("${lockedShare.url}?download=1&access=$accessTok").code)

            // 2. Folder share entries, traversal guard, inline preview & ZIP download
            val folder = File(home, "album").apply { mkdirs() }
            File(folder, "readme.txt").writeText("hello folder")
            val folderShare = server.createQuickShareFolder("workspace", "/album")
            val entriesRes = request("${folderShare.url}/entries?path=").json().getJSONArray("entries")
            assertEquals(1, entriesRes.length())
            assertEquals("readme.txt", entriesRes.getJSONObject(0).getString("name"))
            assertEquals(400, request("${folderShare.url}/entries?path=../").code)
            assertEquals("hello folder", request("${folderShare.url}?entry=readme.txt&inline=1").text)
            val folderZip = request("${folderShare.url}?zip=1")
            assertEquals(200, folderZip.code)
            ZipInputStream(folderZip.bytes.inputStream()).use { zis ->
                val names = generateSequence { zis.nextEntry?.name }.toList()
                assertTrue(names.contains("album/readme.txt"))
            }

            // 3. Guest Drop Box upload + text drop
            val dropDir = File(home, "inbox").apply { mkdirs() }
            val drop = server.createDropBox("workspace", "/inbox", QuickShareOptions(ttlMs = 300_000L, accessCode = "2468"))
            assertTrue(drop.shareUrl.contains("/drop/${drop.token}"))
            assertEquals(shareHtml, request(drop.shareUrl).text)
            assertEquals(401, request("$base/api/drop/${drop.token}/upload?fileName=note.bin", "POST", body = "abc".toByteArray()).code)
            val dropUnlock = request("${drop.url}/unlock", "POST", body = json("code" to "2468").toString().toByteArray()).json().getString("accessToken")
            val upRes = request("$base/api/drop/${drop.token}/upload?fileName=hello.txt", "POST",
                headers = mapOf("X-Share-Token" to dropUnlock), body = "from-pc".toByteArray())
            assertEquals(200, upRes.code)
            assertEquals("from-pc", File(dropDir, "hello.txt").readText())
            val txtDrop = request("$base/api/drop/${drop.token}/text", "POST",
                headers = mapOf("X-Share-Token" to dropUnlock), body = json("title" to "clip.md", "text" to "hi phone").toString().toByteArray())
            assertEquals(200, txtDrop.code)
            assertEquals("hi phone", File(dropDir, "clip.md").readText())
            assertEquals(2, server.droppedItems.value.size)

            // 4. Workbench /api/server/info, /api/shares, and Read-Only protection
            val pair = request("$base/api/auth/pair", "POST", body = json("code" to server.pairingCode, "deviceName" to "PC").toString().toByteArray()).json()
            val auth = mapOf("X-Galiais-Token" to pair.getString("token"))
            val info = request("$base/api/server/info", headers = auth).json()
            assertFalse(info.getBoolean("readOnly"))
            assertTrue(info.getInt("shareCount") >= 3)
            val createdViaApi = request("$base/api/shares", "POST", headers = auth,
                body = json("kind" to "text", "title" to "snippet.kt", "text" to "fun main() {}").toString().toByteArray()).json().getJSONObject("share")
            assertEquals("snippet.kt", createdViaApi.getString("name"))
            assertEquals(200, request("$base/api/shares/${createdViaApi.getString("token")}", "DELETE", headers = auth).code)
            assertEquals(404, request(createdViaApi.getString("url")).code)

            server.setReadOnly(true)
            assertTrue(request("$base/api/server/info", headers = auth).json().getBoolean("readOnly"))
            assertEquals(403, request("$base/api/fs/write", "PUT", headers = auth,
                body = json("scope" to "workspace", "path" to "/blocked.txt", "content" to "no").toString().toByteArray()).code)
            assertEquals(403, request("$base/api/fs/upload?scope=workspace&dirPath=/&fileName=no.txt", "POST", headers = auth, body = "no".toByteArray()).code)
            assertEquals(200, request("$base/api/fs/list?scope=workspace&path=/", headers = auth).code)
        } finally { server.stop() }
    }

    @Test fun loopbackMediaHonorsRangeHeadEmptyAndUnregister() {
        val server = LocalMediaStreamServer()
        try {
            val bytes = "0123456789".toByteArray()
            var opens = 0
            val url = server.registerStream("视频 + 1.mp4", "video/mp4", 10) { offset, length ->
                opens++
                bytes.inputStream(offset.toInt(), length.toInt())
            }
            val head = request(url, "HEAD", mapOf("Range" to "bytes=-3"))
            assertEquals(206, head.code)
            assertEquals("3", head.headers["content-length"])
            assertEquals(0, opens)
            for ((range, expected) in listOf("bytes=2-5" to "2345", "bytes=-2" to "89", "bytes=7-" to "789", "bytes=9-100" to "9")) {
                val response = request(url, headers = mapOf("Range" to range))
                assertEquals(206, response.code)
                assertEquals(expected, response.text)
            }
            assertEquals("bytes */10", request(url, headers = mapOf("Range" to "bytes=10-")).headers["content-range"])
            val empty = server.registerStream("empty", "text/plain", 0) { _, _ -> byteArrayOf().inputStream() }
            assertEquals(416, request(empty, headers = mapOf("Range" to "bytes=0-")).code)
            assertEquals(200, request(empty).code)
            val archive = temp.newFile("media.zip")
            ZipOutputStream(archive.outputStream()).use { it.putNextEntry(ZipEntry("a.bin")); it.write(bytes) }
            val entry = server.registerZipEntry(archive, "a.bin", "application/octet-stream")
            assertEquals("345", request(entry, headers = mapOf("Range" to "bytes=3-5")).text)
            server.unregister(URI(url).rawPath.split('/')[2])
            assertEquals(404, request(url).code)
        } finally { server.stop() }
        assertEquals(0, server.port)
    }

    @Test fun securityDefaultsProtectLoopbackLinuxRootsAndSubpathDeny() {
        val defaultMcp = McpServerConfig()
        assertFalse("MCP server must default to loopback-only (bindLan=false)", defaultMcp.bindLan)
        val acl = store()
        acl.addRule(PathAclRule("root-rw", "/", PathAccessMode.READ_WRITE))
        val protectedRoots = listOf("linux", "linux-proot", "lx", "vm-runtime")
        for (dirName in protectedRoots) {
            val target = "/data/data/com.galiais.agent/files/$dirName/etc/shadow"
            assertFalse("Protected runtime dir $dirName must not be readable via MCP", acl.evaluatePath(target, false).allowed)
        }
        assertTrue(
            "Hidden credential dir inside Linux home must remain protected",
            com.galiais.agent.engine.server.isProtected(File("/data/user/0/com.galiais.agent/files/linux/home/agent/.galiais/config.json")),
        )
        assertFalse(
            "Physical Android workspace path must remain accessible to LAN Web & MCP",
            com.galiais.agent.engine.server.isProtected(File("/data/user/0/com.galiais.agent/files/linux/home/agent/workspace/PurrCat/README.md")),
        )
        assertFalse(
            "Physical PRoot workspace path must remain accessible",
            com.galiais.agent.engine.server.isProtected(File("/data/user/0/com.galiais.agent/files/linux-proot/home/agent/workspace/demo.txt")),
        )
        assertFalse(
            "Physical isolated lx env workspace path must remain accessible",
            com.galiais.agent.engine.server.isProtected(File("/data/user/0/com.galiais.agent/files/lx/lx1a2b3c/home/agent/workspace/demo.txt")),
        )
        val secretSubdir = File(home, "private-secrets").apply { mkdirs() }
        val secretFile = File(secretSubdir, "key.pem").apply { writeText("secret") }
        val roSubdir = File(home, "readonly-docs").apply { mkdirs() }
        val roFile = File(roSubdir, "spec.md").apply { writeText("spec") }
        acl.saveConfig(acl.config.copy(
            rules = listOf(
                PathAclRule("deny-secrets", secretSubdir.canonicalPath, PathAccessMode.DENY),
                PathAclRule("ro-docs", roSubdir.canonicalPath, PathAccessMode.READ_ONLY),
            ),
        ))
        assertFalse("Explicit subpath DENY inside homeDir must block reads", acl.evaluatePath(secretFile.path, false).allowed)
        assertFalse("Explicit subpath DENY inside homeDir must block writes", acl.evaluatePath(secretFile.path, true).allowed)
        assertTrue("Explicit subpath READ_ONLY inside homeDir must allow reads", acl.evaluatePath(roFile.path, false).allowed)
        assertFalse("Explicit subpath READ_ONLY inside homeDir must block writes", acl.evaluatePath(roFile.path, true).allowed)
    }
}
