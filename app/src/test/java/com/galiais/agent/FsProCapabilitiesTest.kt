package com.galiais.agent

import com.galiais.agent.engine.fs.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class FsProCapabilitiesTest {
    @Test fun sqliteWriteTargetsFollowTheLoadedPageAndStorageType() {
        val page = SqliteQueryResult(listOf("text", "data"), listOf(listOf("X'01'", "X'01'")), listOf(1L),
            sourceTable = "first", blobCells = setOf(0 to 1))
        assertEquals("first", page.editableTable("first", true))
        assertNull(page.editableTable("second", true))
        assertNull(page.editableTable("first", false))
        assertNull(page.copy(sourceTable = null).editableTable("first", true))
        assertTrue(page.canEditCell(0, 0))
        assertFalse(page.canEditCell(0, 1))
        assertFalse(page.copy(rowIds = listOf(null)).canEditCell(0, 0))
    }

    @get:Rule val tmp = TemporaryFolder()
    private fun file(name: String, contents: String) = File(tmp.root, name).apply { writeText(contents) }

    @Test fun documentIdsRoundTripAndRejectEscapes() {
        val root = tmp.newFolder("root")
        val roots = mapOf("root_workspace" to root)
        fun decode(id: String) = SolbraidDocumentsProvider.decodeAndResolveFile(id, roots)
        val id = SolbraidDocumentsProvider.encodeDocumentId("root_workspace", "dir/音乐:a b.txt")
        assertEquals(root.resolve("dir/音乐:a b.txt"), decode(id))
        assertEquals(root, decode("root_workspace:"))
        for (path in listOf("../root2", "/abs", "a/../b", "a//b", "a\\b", ".", "\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { decode("root_workspace:$path") }
        }
        assertThrows(java.io.FileNotFoundException::class.java) { decode("unknown:") }
        Files.createSymbolicLink(root.resolve("escape").toPath(), tmp.newFolder("root2").toPath())
        assertThrows(SecurityException::class.java) { decode("root_workspace:escape/private") }
    }

    @Test fun davListsSuccessfulDirectChildrenWithDecodedNames() {
        fun response(href: String, properties: String, status: Int = 200) =
            "<d:response><d:href>$href</d:href><d:propstat><d:prop>$properties</d:prop>" +
                "<d:status>HTTP/1.1 $status</d:status></d:propstat></d:response>"
        val xml = "<d:multistatus xmlns:d='DAV:'>" + response("/dav/", "") +
            response("https://host/dav/a%20b+1", "<d:getcontentlength>7</d:getcontentlength><d:getcontenttype>text/plain</d:getcontenttype>") +
            response("/dav/folder/", "<d:resourcetype><d:collection/></d:resourcetype>") +
            response("/dav/folder/deeper", "") + response("/dav/missing", "", 404) + "</d:multistatus>"
        val entries = RemoteVfsClient.parseWebDavPropfindXml(xml, "/dav/")
        assertEquals(listOf("a b+1", "folder"), entries.map { it.name })
        assertEquals(7L, entries.first().size)
        assertEquals("text/plain", entries.first().contentType)
        assertTrue(entries.last().isDirectory)
        assertThrows(IllegalArgumentException::class.java) { RemoteVfsClient.parseWebDavPropfindXml("<!DOCTYPE x><x/>", "/") }
    }

    @Test fun s3SeparatesFolderMarkersAndObjectMetadata() {
        val xml = """<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
            <Prefix>root/</Prefix><Contents><Key>root/</Key></Contents>
            <CommonPrefixes><Prefix>root/photos/</Prefix></CommonPrefixes>
            <Contents><Key>root/a&amp;b</Key><LastModified>2026-12-11T14:30:05Z</LastModified><Size>19</Size></Contents>
            </ListBucketResult>"""
        val entries = RemoteVfsClient.parseS3ListObjectsXml(xml)
        assertEquals(2, entries.size)
        assertTrue(entries.single { it.name == "photos" }.isDirectory)
        val obj = entries.single { !it.isDirectory }
        assertEquals("/root/a&b", obj.path)
        assertEquals(19L, obj.size)
        assertTrue(obj.lastModifiedMs > 0)
    }

    @Test fun sigV4MatchesAwsPublishedGetObjectVector() {
        fun sign(query: String) = RemoteVfsClient.signAwsV4("GET", URI("https://examplebucket.s3.amazonaws.com/test.txt$query"),
            mapOf("Range" to "bytes=0-9"), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1", "20130524T000000Z")
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41", sign("").getValue("Authorization").substringAfter("Signature="))
        assertEquals(sign("?b=%2F&a=%20"), sign("?a=%20&b=%2F"))
        assertNotEquals(sign("?a=+"), sign("?a=%20"))
    }

    @Test fun ftpParsesMlsdUnixAndDosListings() {
        fun parse(line: String) = RemoteVfsClient.parseFtpListLine(line, "/docs")
        val entry = requireNotNull(parse("Type=file;Size=40;Modify=20261211143005; a file"))
        assertEquals("/docs/a file", entry.path)
        assertEquals(40L, entry.size)
        assertTrue(entry.lastModifiedMs > 0)
        assertNull(parse("type=cdir; ."))
        assertTrue(requireNotNull(parse("drwxr-xr-x 2 u g 4096 Dec 11 14:30 new folder")).isDirectory)
        assertEquals("link", parse("lrwxrwxrwx 1 u g 3 Dec 11 2026 link -> old")?.name)
        assertTrue(requireNotNull(parse("12-11-26  02:30PM       <DIR>  my folder")).isDirectory)
    }

    @Test fun remoteMountSettingsPersistAndReplaceById() {
        val path = tmp.root.resolve("mounts.json")
        val mount = RemoteMountConfig("1", "r2", RemoteProtocol.S3, "host", basePath = "/prefix", password = "p", bucket = "b")
        RemoteStorageStore(path).apply { upsert(mount); upsert(mount.copy(port = 8080)) }
        val store = RemoteStorageStore(path)
        assertEquals(listOf(mount.copy(port = 8080)), store.mounts.value)
        store.remove("1")
        assertNull(RemoteStorageStore(path).getById("1"))
    }

    @Test fun corruptMountAndVaultFilesDegradeInsteadOfCrashing() {
        // 旧实现把下面这些输入直接交给 JSONArray/JSONObject，先确认输入本身会抛异常。
        assertThrows(Exception::class.java) { org.json.JSONArray("[{\"id\":\"1\",\"name\":") }
        assertThrows(Exception::class.java) { org.json.JSONArray("[{\"protocol\":\"telnet\"}]").let { it.getJSONObject(0) }
            .let { o -> java.util.EnumSet.allOf(RemoteProtocol::class.java).first { p -> p.id == o.getString("protocol") } } }
        val mounts = file("broken-mounts.json", "[{\"id\":\"1\",\"name\":")
        assertTrue(RemoteStorageStore(mounts).mounts.value.isEmpty())
        assertFalse(mounts.exists())
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("${mounts.name}.corrupt-") })
        val mixed = file("mixed-mounts.json",
            """[{"id":"gone","name":"n","protocol":"telnet","endpoint":"h"},{"id":"b","name":"n","protocol":"s3","endpoint":"h"}]""")
        assertEquals(listOf("b"), RemoteStorageStore(mixed).mounts.value.map { it.id })
        val brokenVault = file("broken-vault.json", "{\"passwords\":[\"ok\"")
        assertEquals(emptyList<String>(), PasswordVault(brokenVault).passwords.value)
        assertNull(PasswordVault(brokenVault).lastMatchedPassword)
        val oddVault = file("odd-vault.json", """{"passwords":["a",null,7,"b"],"lastMatchedPassword":null}""")
        assertEquals(listOf("a", "b"), PasswordVault(oddVault).passwords.value)
        assertNull(PasswordVault(oddVault).lastMatchedPassword)
    }

    @Test fun folderSizeIndexCachesInvalidatesAndPersists() = kotlinx.coroutines.runBlocking {
        val root = tmp.newFolder("size-root")
        java.io.File(root, "a/b").mkdirs()
        java.io.File(root, "a/x.txt").writeText("12345")
        java.io.File(root, "a/b/y.txt").writeText("1234567890")
        java.io.File(root, "z.txt").writeText("1")
        val store = java.io.File(tmp.root, "sizes.json")
        val index = FolderSizeIndex(store, resolve = { ref: FileRef -> java.io.File(root, ref.path.trimStart('/')) })
        val a = FileRef(FileScope.LINUX_WORKSPACE, "/a")
        assertEquals(15L, index.size(a))
        assertEquals(15L, index.cached(a))
        // 新增文件后失效，重算得到新值；未失效前仍命中缓存。
        java.io.File(root, "a/new.txt").writeText("123")
        assertEquals(15L, index.cached(a))
        index.invalidate(a)
        assertEquals(null, index.cached(a))
        assertEquals(18L, index.size(a))
        // 重新打开索引文件可从磁盘恢复缓存（落盘在后台线程，等待写入完成）。
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline &&
            !(store.isFile && store.readText().contains("18"))) Thread.sleep(20)
        val reloaded = FolderSizeIndex(store, resolve = { ref: FileRef -> java.io.File(root, ref.path.trimStart('/')) })
        assertEquals(18L, reloaded.cached(a))
        // 损坏文件降级为空并按新数据重建。
        store.writeText("{broken")
        val rebuilt = FolderSizeIndex(store, resolve = { ref: FileRef -> java.io.File(root, ref.path.trimStart('/')) })
        assertEquals(null, rebuilt.cached(a))
        assertEquals(18L, rebuilt.size(a))
    }

    @Test fun folderDiffAndDirectionalSync() {
        val left = tmp.newFolder("left")
        val right = tmp.newFolder("right")
        left.resolve("dir").mkdir()
        left.resolve("dir/a").writeText("new")
        right.resolve("other").writeText("other")
        left.resolve("file").writeText("aaa")
        right.resolve("file").writeText("bbb")
        listOf(left, right).forEach { it.resolve("same").writeText("same") }
        val diff = FolderCompareEngine.compareFolders(left, right, true)
        assertEquals(2, diff.onlyLeftCount)
        assertEquals(1, diff.onlyRightCount)
        assertEquals(1, diff.modifiedCount)
        assertEquals(1, diff.identicalCount)
        assertEquals(3, FolderCompareEngine.syncFolderEntries(left, right, diff.entries, true))
        assertEquals("new", right.resolve("dir/a").readText())
        assertEquals("aaa", right.resolve("file").readText())
        assertEquals(1, FolderCompareEngine.syncFolderEntries(left, right, FolderCompareEngine.compareFolders(left, right, true).entries, false))
        assertEquals("other", left.resolve("other").readText())
        assertEquals(2, FolderCompareEngine.compareFolders(left, right, maxEntries = 2).entries.size)
    }

    private fun zip(name: String, vararg files: Pair<String, String>): File {
        val file = tmp.newFile(name)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((path, text) in files) {
                val bytes = text.toByteArray()
                out.putNextEntry(ZipEntry(path).apply {
                    method = ZipEntry.STORED
                    time = 1_600_000_000_000L
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                })
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }

    @Test fun archiveDiffAndAtomicReplacementPreserveMetadata() {
        val left = zip("l.apk", "a" to "aa", "old" to "o", "same" to "s")
        val right = zip("r.zip", "a" to "bb", "new" to "n", "same" to "s")
        val diff = FolderCompareEngine.compareArchives(left, right)
        assertEquals(listOf(1, 1, 1, 1), listOf(diff.addedCount, diff.removedCount, diff.modifiedCount, diff.unchangedCount))
        assertEquals(4L, diff.leftTotalBytes)
        ZipFile(left).use { old ->
            ArchiveExtras.updateZipEntry(left, "a", "updated".toByteArray())
            assertEquals("aa", old.getInputStream(old.getEntry("a")).bufferedReader().use { it.readText() })
        }
        ArchiveExtras.updateZipEntry(left, "add", "new".toByteArray())
        ZipFile(left).use { updated ->
            val entry = updated.getEntry("a")
            assertEquals(ZipEntry.STORED, entry.method)
            assertEquals(1_600_000_000_000L, entry.time)
            assertEquals("updated", updated.getInputStream(entry).bufferedReader().use { it.readText() })
            assertNotNull(updated.getEntry("same"))
            assertNotNull(updated.getEntry("add"))
        }
        assertEquals(4, ArchiveExtras.verifyZipIntegrity(left).entriesChecked)
        assertTrue(ArchiveExtras.verifyZipIntegrity(left).ok)
    }

    @Test fun zipIntegrityDetectsStoredPayloadCorruption() {
        val file = zip("bad.zip", "data" to "unique-content")
        val bytes = file.readBytes()
        val index = String(bytes, Charsets.ISO_8859_1).indexOf("unique-content")
        assertTrue(index > 0)
        bytes[index] = 0
        file.writeBytes(bytes)
        val result = ArchiveExtras.verifyZipIntegrity(file)
        assertFalse(result.ok)
        assertEquals(listOf("data"), result.failedEntries)
        assertFalse(ArchiveExtras.verifyZipIntegrity(file("broken.zip", "truncated")).ok)
    }

    @Test fun archiveFormatsAndPasswordRetriesSurviveReload() {
        val formats = listOf("zip", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "zst", "7z", "rar")
        formats.forEach { assertEquals(it, ArchiveExtras.detectArchiveFormat("A." + it.uppercase())) }
        assertNull(ArchiveExtras.detectArchiveFormat("a.jpg"))
        val storage = tmp.root.resolve("vault.json")
        val vault = PasswordVault(storage)
        vault.add("right pass"); vault.add("wrong"); vault.add("right pass"); vault.move(1, 0)
        assertEquals(listOf("wrong", "right pass"), PasswordVault(storage).passwords.value)
        val attempted = mutableListOf<String>()
        val code = ArchiveExtras.tryExtractWithVault(file("input.7z", ""), tmp.newFolder(), vault) { args ->
            val pw = args.single { it.startsWith("-p") }.drop(2)
            attempted.add(pw)
            (if (pw == "right pass") 0 else 2) to ""
        }
        assertEquals(0, code.first)
        assertEquals(listOf("wrong", "right pass"), attempted)
        assertEquals("right pass", PasswordVault(storage).lastMatchedPassword)
        vault.remove("right pass")
        assertNull(PasswordVault(storage).lastMatchedPassword)
    }

    @Test fun binaryDiffHandlesUnequalTailsAndOffsetBudget() {
        val left = file("left", "abcdef")
        val right = file("right", "aBcDe")
        val diff = FolderCompareEngine.compareBinaryFiles(left, right, 2)
        assertEquals(3L, diff.diffByteCount)
        assertEquals(1L, diff.firstDiffOffset)
        assertEquals(listOf(1L, 3L), diff.diffOffsets)
        val row = FolderCompareEngine.readHexComparePage(left, right, 4).single()
        assertEquals(4L, row.offset)
        assertTrue(row.differs)
        assertArrayEquals("e".toByteArray(), row.rightBytes)
        assertNull(FolderCompareEngine.compareBinaryFiles(left, left).firstDiffOffset)
    }

    @Test fun extendedHashesMatchKnownValues() {
        val hashes = FolderCompareEngine.computeExtendedHashes(file("sample", "abc"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", hashes.md5)
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", hashes.sha1)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hashes.sha256)
        assertEquals("352441c2", hashes.crc32)
        assertEquals(true to "CRC32", FolderCompareEngine.verifyHashMatch(hashes, "CRC32: 352441C2"))
        assertFalse(FolderCompareEngine.verifyHashMatch(hashes, "deadbeef").first)
    }

    @Test fun hexSearchSpansChunksAndPreservesOverlaps() {
        val file = tmp.newFile()
        file.writeBytes(ByteArray(65534) + "aaaaa".toByteArray())
        val pattern = "aaa".toByteArray()
        assertEquals(listOf(65534L, 65535L, 65536L), HexEditorEngine.searchHexPattern(file, pattern).map { it.offset })
        assertEquals(65535L, HexEditorEngine.searchHexPattern(file, pattern, 65535, 1).single().offset)
        assertEquals(0, HexEditorEngine.searchHexPattern(file, pattern, maxHits = 0).size)
    }

    @Test fun hexPatchBackupAndEndianInspector() {
        val file = file("elf", "12345678")
        val patch = HexEditorEngine.parseHexString("7F 45 4C 46")
        assertArrayEquals(patch, HexEditorEngine.parseHexString("7f454c46"))
        assertThrows(IllegalArgumentException::class.java) { HexEditorEngine.parseHexString("abc") }
        HexEditorEngine.patchBytes(file, 1, patch)
        assertArrayEquals("1".toByteArray() + patch + "678".toByteArray(), file.readBytes())
        assertEquals("12345678", File(file.path + ".bak").readText())
        assertThrows(IllegalArgumentException::class.java) { HexEditorEngine.patchBytes(file, 7, patch) }
        val bytes = byteArrayOf(0, -1, 1, 2, 3, 4, 5, 6, 7)
        val info = HexEditorEngine.inspectBytesAt(bytes, 1)
        assertEquals(255, info.uint8)
        assertEquals(511.toShort(), info.int16Le)
        assertEquals((-255).toShort(), info.int16Be)
        assertEquals(0x030201ff, info.int32Le)
        assertEquals(0x07060504030201ffL, info.int64Le)
        assertNull(HexEditorEngine.inspectBytesAt(bytes, 8).float32Le)
    }

    private fun jpeg(order: ByteOrder): File {
        val buf = ByteBuffer.allocate(280).order(order)
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
            if (type == 3 && count == 1) buf.putShort(value.toShort()).putShort(0) else buf.putInt(value)
        }
        fun asciiRef(tag: Int, value: Char) {
            buf.putShort(tag.toShort()).putShort(2).putInt(2).put(value.code.toByte()).put(0).putShort(0)
        }
        buf.putShort(if (order == ByteOrder.BIG_ENDIAN) 0x4d4d else 0x4949).putShort(42).putInt(8)
        buf.putShort(4)
        entry(0x10f, 2, 6, 176); entry(0x112, 3, 1, 6); entry(0x8769, 4, 1, 64); entry(0x8825, 4, 1, 104)
        buf.position(64); buf.putShort(2)
        entry(0x9003, 2, 20, 184); entry(0xa002, 4, 1, 640)
        buf.position(104); buf.putShort(4)
        asciiRef(1, 'N'); entry(2, 5, 3, 208); asciiRef(3, 'W'); entry(4, 5, 3, 232)
        buf.position(176); buf.put("Canon\u0000".toByteArray())
        buf.position(184); buf.put("2026:12:11 14:30:05\u0000".toByteArray())
        buf.position(208)
        for (n in listOf(30, 30, 0, 120, 15, 0)) buf.putInt(n).putInt(1)
        return tmp.newFile().apply { DataOutputStream(outputStream()).use { out ->
            out.writeShort(0xffd8); out.writeShort(0xffe1); out.writeShort(8 + buf.capacity())
            out.write("Exif\u0000\u0000".toByteArray()); out.write(buf.array()); out.writeShort(0xffd9)
        } }
    }

    @Test fun parsesExifSubdirectoriesInBothByteOrders() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val info = requireNotNull(ExifReader.readExif(jpeg(order)))
            assertEquals("Canon", info.make)
            assertEquals(6, info.orientation)
            assertEquals(640, info.width)
            assertEquals(30.5, requireNotNull(info.gpsLatitude), 0.000001)
            assertEquals(-120.25, requireNotNull(info.gpsLongitude), 0.000001)
            assertEquals("20261211_143005", ExifReader.formatExifDateToken(info))
            assertNull(ExifReader.formatExifDateToken(info.copy(dateTimeOriginal = "2026:02:30 00:00:00")))
        }
        assertNull(ExifReader.readExif(file("bad.jpg", "xx")))
    }

    @Test fun csvPreservesCommasQuotesNewlinesAndTrailingEmptyFields() {
        val fields = listOf("one", "a,b", "a\"b", "", "line1\r\nline2", "")
        val encoded = fields.joinToString(",", transform = SqliteEditorEngine::escapeCsvField)
        assertEquals(fields, SqliteEditorEngine.parseCsvLine(encoded))
        assertEquals(listOf(""), SqliteEditorEngine.parseCsvLine(""))
        assertEquals("", SqliteEditorEngine.escapeCsvField(null))
        assertThrows(IllegalArgumentException::class.java) { SqliteEditorEngine.parseCsvLine("\"unterminated") }
    }
}
