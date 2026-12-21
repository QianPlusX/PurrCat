package com.galiais.agent.engine.fs

import android.content.Intent
import com.galiais.agent.ui.files.buildPathBreadcrumbs
import com.galiais.agent.ui.files.computeLineDiffLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileManagerUnitTest {

    @Test
    fun vfsPathNormalizationAndJoin() {
        assertEquals("/", normalizeVfsPath(""))
        assertEquals("/", normalizeVfsPath("///"))
        assertEquals("/home/agent", normalizeVfsPath("/home/agent/"))
        assertEquals("/home/work", normalizeVfsPath("/home/agent/../work/./"))
        assertEquals("/", normalizeVfsPath("/../../.."))
        assertEquals("saf://abc123/doc", normalizeVfsPath("saf://abc123/doc"))
        assertEquals("/home/agent/a.txt", joinVfsPath("/home/agent", "a.txt"))
        assertEquals("/a.txt", joinVfsPath("/", "/a.txt"))
    }

    @Test
    fun textCodecRoundtripEncodingsAndLineEndings() {
        val sample = "第一行 Hello\n第二行 World\n"

        // UTF-8 BOM + CRLF
        val bomCrlf = TextCodec.encodeText(sample, TextEncoding.UTF_8_BOM, LineEnding.CRLF)
        assertEquals(0xEF.toByte(), bomCrlf[0])
        assertEquals(0xBB.toByte(), bomCrlf[1])
        assertEquals(0xBF.toByte(), bomCrlf[2])
        val decodedBom = TextCodec.decodeBytes(bomCrlf)
        assertEquals(TextEncoding.UTF_8_BOM, decodedBom.encoding)
        assertEquals(LineEnding.CRLF, decodedBom.lineEnding)
        assertEquals(sample, decodedBom.text)

        // UTF-16 LE BOM
        val u16 = TextCodec.encodeText("你好 Galiais\nLine2", TextEncoding.UTF_16_LE, LineEnding.LF)
        val decodedU16 = TextCodec.decodeBytes(u16)
        assertEquals(TextEncoding.UTF_16_LE, decodedU16.encoding)
        assertEquals("你好 Galiais\nLine2", decodedU16.text)

        // GB18030 / GBK auto-detect (non-UTF-8 CJK bytes)
        val gbBytes = "中文配置文件测试=成功\r\n第二行".toByteArray(Charset.forName("GB18030"))
        val decodedGb = TextCodec.decodeBytes(gbBytes)
        assertEquals(TextEncoding.GB18030, decodedGb.encoding)
        assertEquals(LineEnding.CRLF, decodedGb.lineEnding)
        assertEquals("中文配置文件测试=成功\n第二行", decodedGb.text)
    }

    @Test
    fun textCodecMagicClassificationAndHexDump() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val pdfHeader = "%PDF-1.7\n".toByteArray()
        val sqliteHeader = "SQLite format 3\u0000".toByteArray()
        val elfHeader = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)

        assertEquals(ViewerCategory.IMAGE, TextCodec.classifyFile("unknown.bin", pngHeader))
        assertEquals(ViewerCategory.PDF, TextCodec.classifyFile("doc.dat", pdfHeader))
        assertEquals(ViewerCategory.SQLITE, TextCodec.classifyFile("data.bin", sqliteHeader))
        assertEquals(ViewerCategory.BINARY_HEX, TextCodec.classifyFile("tool", elfHeader))
        assertEquals(ViewerCategory.TEXT_CODE, TextCodec.classifyFile("Main.kt", "fun main() {}".toByteArray()))
        assertTrue(TextCodec.detectMagicDescription(elfHeader).contains("ELF"))

        val tmp = File.createTempFile("galiais-codec-", ".bin")
        try {
            tmp.writeBytes("Hello Galiais!".toByteArray())
            val hashes = TextCodec.computeHashes(tmp)
            assertEquals(32, hashes.md5.length)
            assertEquals(40, hashes.sha1.length)
            assertEquals(64, hashes.sha256.length)
            assertEquals(128, hashes.sha512.length)

            val (hexBytes, total) = TextCodec.readHexPage(tmp, offset = 0L, pageBytes = 32)
            assertEquals(14L, total)
            assertEquals("Hello Galiais!", String(hexBytes, Charsets.UTF_8))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun archiveEngineRoundtripAndZipSlipGuard() {
        val srcDir = java.nio.file.Files.createTempDirectory("galiais-zip-src-").toFile()
        val outDir = java.nio.file.Files.createTempDirectory("galiais-zip-out-").toFile()
        val zipFile = File.createTempFile("galiais-archive-", ".zip")
        try {
            File(srcDir, "hello.txt").writeText("Galiais File Manager")
            File(srcDir, "sub").mkdirs()
            File(srcDir, "sub/data.json").writeText("""{"ok":true}""")

            val packed = zipFile.outputStream().use { out ->
                ArchiveEngine.createZipStream(
                    sources = listOf("hello.txt" to File(srcDir, "hello.txt"), "sub" to File(srcDir, "sub")),
                    output = out,
                    excludeBuildDirs = false,
                )
            }
            assertEquals(2, packed)

            val listed = ArchiveEngine.listZipEntries(zipFile)
            assertTrue(listed.any { it.path == "hello.txt" })
            assertTrue(listed.any { it.path == "sub/data.json" })

            val entryBytes = ArchiveEngine.readZipEntryBytes(zipFile, "sub/data.json")
            assertEquals("""{"ok":true}""", entryBytes.toString(Charsets.UTF_8))

            val extracted = zipFile.inputStream().use { ArchiveEngine.extractZipStream(it, outDir) }
            assertEquals(2, extracted)
            assertEquals("Galiais File Manager", File(outDir, "hello.txt").readText())
            assertEquals("""{"ok":true}""", File(outDir, "sub/data.json").readText())

            // Zip-Slip path traversal must be rejected strictly
            val evilZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("../../evil.txt"))
                    zos.write("pwned".toByteArray())
                    zos.closeEntry()
                }
            }.toByteArray()
            val evilOut = java.nio.file.Files.createTempDirectory("galiais-evil-out-").toFile()
            try {
                val blocked = runCatching { ArchiveEngine.extractZipStream(ByteArrayInputStream(evilZip), evilOut) }.isFailure
                assertTrue(blocked)
                assertFalse(File(evilOut.parentFile, "evil.txt").exists())
            } finally {
                evilOut.deleteRecursively()
            }
        } finally {
            srcDir.deleteRecursively()
            outDir.deleteRecursively()
            zipFile.delete()
        }
    }

    @Test
    fun lineDiffHighlightsChanges() {
        val diff = computeLineDiffLines("a\nb\nc", "a\nb2\nc\nd")
        assertTrue(diff.any { it.first == '-' && it.second == "b" })
        assertTrue(diff.any { it.first == '+' && it.second == "b2" })
        assertTrue(diff.any { it.first == '+' && it.second == "d" })
    }

    @Test
    fun safFallbackDisplayNameHandlesTreeDocIdsAndEncoding() {
        assertEquals(
            "Projects",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FProjects",
                lastPathSegment = "primary:Download/Projects",
                treeDocId = "primary:Download/Projects",
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "Camera",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = null,
                lastPathSegment = null,
                treeDocId = "primary:DCIM/Camera/",
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "内部存储",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = "content://com.android.externalstorage.documents/tree/primary%3A",
                lastPathSegment = "primary:",
                treeDocId = "primary:",
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "文档",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2F%E6%96%87%E6%A1%A3",
                lastPathSegment = null,
                treeDocId = null,
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "C++ Notes",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = null,
                lastPathSegment = "primary%3ADownload%2FC%2B%2B%20Notes",
                treeDocId = null,
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "1234-5678",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = null,
                lastPathSegment = null,
                treeDocId = "1234-5678:",
                defaultName = "外部目录",
            ),
        )
        assertEquals(
            "外部目录",
            ExternalStorageBridge.extractFallbackDisplayName(
                rawUriString = "content://example.provider/tree",
                lastPathSegment = "tree",
                treeDocId = null,
                defaultName = "外部目录",
            ),
        )
    }

    @Test
    fun safPersistablePermissionCandidatesFallbackToReadOnly() {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val rw = read or write

        assertEquals(listOf(rw, read), ExternalStorageBridge.persistableGrantFlagCandidates(0))
        assertEquals(listOf(rw, read), ExternalStorageBridge.persistableGrantFlagCandidates(rw))
        assertEquals(listOf(read), ExternalStorageBridge.persistableGrantFlagCandidates(read))
        assertEquals(listOf(write), ExternalStorageBridge.persistableGrantFlagCandidates(write))
    }

    @Test
    fun safFileRefParentPathNameAndBreadcrumbs() {
        val rootRef = FileRef(FileScope.ANDROID_STORAGE, "saf://a1b2c3d4/")
        assertEquals("saf://a1b2c3d4", rootRef.normalizedPath)
        assertEquals("saf://a1b2c3d4", rootRef.parentPath)
        assertEquals("a1b2c3d4", rootRef.name)

        val childRef = FileRef(FileScope.ANDROID_STORAGE, "saf://a1b2c3d4/primary%3ADownload%2Fhello%20world.txt")
        assertEquals("saf://a1b2c3d4", childRef.parentPath)
        assertEquals("hello world.txt", childRef.name)

        val trees = listOf(MountedSafTree("a1b2c3d4", "content://com.android.externalstorage.documents/tree/primary%3ADownload", "Download"))
        assertEquals(
            listOf("SAF · Download" to "saf://a1b2c3d4"),
            buildPathBreadcrumbs("saf://a1b2c3d4", trees),
        )
        assertEquals(
            listOf(
                "SAF · Download" to "saf://a1b2c3d4",
                "SubDir" to "saf://a1b2c3d4/primary%3ADownload%2FSubDir",
            ),
            buildPathBreadcrumbs("saf://a1b2c3d4/primary%3ADownload%2FSubDir", trees),
        )
        assertEquals("SAF·Download", FileTab(scope = FileScope.ANDROID_STORAGE, path = "saf://a1b2c3d4").displayTitle(trees))
        assertEquals("SubDir", FileTab(scope = FileScope.ANDROID_STORAGE, path = "saf://a1b2c3d4/primary%3ADownload%2FSubDir").displayTitle(trees))
    }

    @Test
    fun scopeSwitchRemembersMountedSafPathAndFallsBackCleanly() {
        val treeA = MountedSafTree("treeA", "content://ext/tree/primary%3ADownload", "Download")
        val treeB = MountedSafTree("treeB", "content://ext/tree/1234-5678%3AProjects", "Projects")
        val trees = listOf(treeA, treeB)

        // Switching back to ANDROID_STORAGE preserves mounted SAF directory (and nested subfolder)
        assertEquals(
            "saf://treeA/primary%3ADownload%2Fnotes",
            resolveScopeSwitchTarget(
                targetScope = FileScope.ANDROID_STORAGE,
                rememberedPath = "saf://treeA/primary%3ADownload%2Fnotes",
                defaultPath = "/storage/emulated/0",
                mountedSafTrees = trees,
                hasDirectAndroidStorageAccess = true,
            ),
        )

        // Unmounted remembered SAF tree falls back to remaining mounted SAF when direct storage access is absent
        assertEquals(
            "saf://treeB",
            resolveScopeSwitchTarget(
                targetScope = FileScope.ANDROID_STORAGE,
                rememberedPath = "saf://removedId",
                defaultPath = "/storage/emulated/0",
                mountedSafTrees = trees,
                hasDirectAndroidStorageAccess = false,
            ),
        )

        // Without direct storage access, even a prior /storage/emulated/0 path switches into mounted SAF tree
        assertEquals(
            "saf://treeB",
            resolveScopeSwitchTarget(
                targetScope = FileScope.ANDROID_STORAGE,
                rememberedPath = "/storage/emulated/0",
                defaultPath = "/storage/emulated/0",
                mountedSafTrees = trees,
                hasDirectAndroidStorageAccess = false,
            ),
        )

        // With direct storage access, explicit internal storage subfolder is remembered
        assertEquals(
            "/storage/emulated/0/DCIM",
            resolveScopeSwitchTarget(
                targetScope = FileScope.ANDROID_STORAGE,
                rememberedPath = "/storage/emulated/0/DCIM",
                defaultPath = "/storage/emulated/0",
                mountedSafTrees = trees,
                hasDirectAndroidStorageAccess = true,
            ),
        )

        // Workspace scope remembers last visited subdirectory
        assertEquals(
            "/home/agent/workspace/Galiais",
            resolveScopeSwitchTarget(
                targetScope = FileScope.LINUX_WORKSPACE,
                rememberedPath = "/home/agent/workspace/Galiais",
                defaultPath = "/home/agent/workspace",
                mountedSafTrees = trees,
                hasDirectAndroidStorageAccess = false,
            ),
        )
    }

    @Test
    fun safMirrorPathDisambiguationIncrementalSkipAndJsonCompat() {
        val t1 = MountedSafTree("1111aaaa", "content://ext/tree/1", "My Project", "/home/agent/workspace/mounts/My_Project", 1_700_000_005_000L)
        val t2 = MountedSafTree("2222bbbb", "content://ext/tree/2", "My Project")

        assertEquals("/home/agent/workspace/mounts/My_Project", resolveSafMirrorPath(t1, listOf(t1, t2)))
        assertEquals("/home/agent/workspace/mounts/My_Project_2222", resolveSafMirrorPath(t2, listOf(t1, t2)))

        // Backwards-compatible JSON roundtrip
        val parsedNew = MountedSafTree.fromJson(t1.toJson())!!
        assertEquals(t1, parsedNew)
        val legacyJson = org.json.JSONObject().put("id", "old1").put("uri", "content://ext/tree/old").put("name", "Legacy")
        val parsedLegacy = MountedSafTree.fromJson(legacyJson)!!
        assertEquals(MountedSafTree("old1", "content://ext/tree/old", "Legacy", null, 0L), parsedLegacy)

        // Incremental sync skip rules (whole-second comparison)
        assertTrue(shouldSkipSyncFile(100L, 1_700_000_005_400L, 100L, 1_700_000_005_000L))
        assertFalse(shouldSkipSyncFile(100L, 1_700_000_008_100L, 100L, 1_700_000_005_900L))
        assertFalse(shouldSkipSyncFile(101L, 1_700_000_005_000L, 100L, 1_700_000_005_000L))
        assertFalse(shouldSkipSyncFile(100L, 0L, 100L, 1_700_000_005_000L))
    }
}
