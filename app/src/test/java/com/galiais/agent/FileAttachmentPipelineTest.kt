package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.engine.browser.InAppBrowserPromptFormatter
import com.galiais.agent.ui.*
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FileAttachmentPipelineTest {
    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("file-att-test").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    @Test
    fun `file classification handles code office archives media svg and oversized text cleanly`() {
        assertTrue(isRasterImageCandidate("photo.jpg", "image/jpeg"))
        assertTrue(isRasterImageCandidate("shot.HEIC", "application/octet-stream"))
        assertFalse("SVG should remain code/text file", isRasterImageCandidate("icon.svg", "image/svg+xml"))
        assertFalse(isRasterImageCandidate("report.pdf", "application/pdf"))

        val pyDoc = classifyFileBytes("script.py", "application/octet-stream", "print('你好')\n".toByteArray())
        assertTrue(pyDoc.isText)
        assertFalse(pyDoc.isPdf)
        assertFalse(pyDoc.isBinary)
        assertEquals("text/x-python", pyDoc.mimeType)
        assertEquals("print('你好')\n", pyDoc.data)
        assertEquals(FileAttachmentCategory.CODE, classifyFileCategory(pyDoc.name, pyDoc.mimeType))
        assertEquals("PY", fileBadgeLabel(pyDoc.name, pyDoc.mimeType))

        val xlsxBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x14, 0x06)
        val xlsxDoc = classifyFileBytes("Q4报表.xlsx", "application/octet-stream", xlsxBytes)
        assertTrue(xlsxDoc.isBinary)
        assertFalse(xlsxDoc.isPdf)
        assertFalse(xlsxDoc.isText)
        assertEquals(FileAttachmentCategory.SPREADSHEET, classifyFileCategory(xlsxDoc.name, xlsxDoc.mimeType))
        assertEquals("XLSX", fileBadgeLabel(xlsxDoc.name, xlsxDoc.mimeType))
        assertArrayEquals(xlsxBytes, Base64.getDecoder().decode(xlsxDoc.data))

        val zipDoc = classifyFileBytes("bundle.zip", null, byteArrayOf(0x50, 0x4B, 0x05, 0x06))
        assertTrue(zipDoc.isBinary)
        assertEquals(FileAttachmentCategory.ARCHIVE, classifyFileCategory(zipDoc.name, zipDoc.mimeType))

        val mp3Doc = classifyFileBytes("voice.mp3", "audio/mpeg", byteArrayOf(0x49, 0x44, 0x33, 0x00, 0x01))
        assertTrue(mp3Doc.isBinary)
        assertEquals(FileAttachmentCategory.AUDIO, classifyFileCategory(mp3Doc.name, mp3Doc.mimeType))

        // Unknown extension with clean UTF-8 sniffs as text; NUL byte sniffs as binary
        val sniffedText = classifyFileBytes("NOTES", "application/octet-stream", "plain utf8 文本".toByteArray())
        assertTrue(sniffedText.isText)
        assertEquals("text/plain", sniffedText.mimeType)
        val sniffedBin = classifyFileBytes("dump.raw", "application/octet-stream", byteArrayOf(1, 2, 0, 4))
        assertTrue(sniffedBin.isBinary)

        // Small PDF -> native Claude PDF; >5MB PDF -> binary workspace-staged (still MIME application/pdf)
        val smallPdf = classifyFileBytes("spec.pdf", "application/pdf", "%PDF-1.7".toByteArray())
        assertTrue(smallPdf.isPdf)
        assertTrue(smallPdf.isBinary)
        val largePdf = classifyFileBytes("big.pdf", "application/pdf", ByteArray(DraftAttachmentStore.MAX_PDF_NATIVE_BYTES + 16) { 0x25 })
        assertFalse(largePdf.isPdf)
        assertTrue(largePdf.isBinary)
        assertEquals("application/pdf", largePdf.mimeType)

        // Oversized text log (>512KB) downgrades to binary/staged instead of failing
        val largeLog = classifyFileBytes("server.log", "text/plain", ByteArray(DraftAttachmentStore.MAX_TEXT_RAW_BYTES + 64) { 'a'.code.toByte() })
        assertTrue(largeLog.isBinary)
        assertFalse(largeLog.isText)
    }

    @Test
    fun `draft store persists multiple mixed file types alongside images and recovers failed sends`() = withTempDir { dir ->
        val store = DraftAttachmentStore(dir)
        val img = ImageAttachment("img-1", "ui.png", "image/png", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)), 4)
        val pdf = PendingClaudeDocument("design.pdf", "application/pdf", Base64.getEncoder().encodeToString("%PDF".toByteArray()), isPdf = true)
        val code = PendingClaudeDocument("main.kt", "text/x-kotlin", "fun main() = println(\"hi\")", isPdf = false)
        val zipBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x7F, -1)
        val zip = PendingClaudeDocument("logs.zip", "application/zip", Base64.getEncoder().encodeToString(zipBytes), isPdf = false, isBinary = true)

        val saved = store.saveFiles("codex/s1", listOf(img), listOf(pdf, code, zip))
        assertEquals(1, saved.attachments.images.size)
        assertEquals(3, saved.attachments.documents.size)
        assertEquals(pdf, saved.attachments.document)

        // Cold restart reloads all 3 files with exact binary & text fidelity
        val cold = DraftAttachmentStore(dir)
        val loaded = cold.load("codex/s1")
        assertEquals(listOf(img), loaded.images)
        assertEquals(listOf(pdf, code, zip), loaded.documents)

        // beginSendFiles clears editable draft and completeSendFiles recovers all files on failure
        val inFlight = store.beginSendFiles("codex/s1", "op-1", listOf(img), listOf(pdf, code, zip), "local-op-1")
        assertTrue(inFlight.attachments.images.isEmpty())
        assertTrue(inFlight.attachments.documents.isEmpty())
        val recovered = store.completeSendFiles("codex/s1", "op-1", listOf(img), listOf(pdf, code, zip))
        assertEquals(listOf(img), recovered.attachments.images)
        assertEquals(listOf(pdf, code, zip), recovered.attachments.documents)

        // Rejects exceeding MAX_FILES without disturbing committed draft
        val seven = List(DraftAttachmentStore.MAX_FILES + 1) { i ->
            PendingClaudeDocument("f$i.txt", "text/plain", "body-$i", isPdf = false)
        }
        assertThrows(IllegalArgumentException::class.java) { store.saveFiles("codex/s1", emptyList(), seven) }
        assertEquals(3, DraftAttachmentStore(dir).load("codex/s1").documents.size)
    }

    @Test
    fun `message image store saves restores and previews binary and text files with staged paths`() = withTempDir { dir ->
        val store = MessageImageStore(dir)
        val key = ConversationKey(EngineKind.CODEX, "thread-1")
        val code = PendingClaudeDocument("schema.sql", "application/sql", "SELECT 1;", isPdf = false)
        val xlsxBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 9, 8, 7)
        val xlsx = PendingClaudeDocument("metrics.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", Base64.getEncoder().encodeToString(xlsxBytes), isPdf = false, isBinary = true)

        val refs = store.saveDocuments(
            key, "local-1", listOf(code, xlsx),
            stagedPaths = mapOf(0 to "/ws/.purrcat-attachments/1-schema.sql", 1 to "/ws/.purrcat-attachments/2-metrics.xlsx"),
        )
        assertEquals(2, refs.size)
        assertEquals("/ws/.purrcat-attachments/1-schema.sql", refs[0].stagedPath)
        assertEquals(xlsxBytes.size, refs[1].sizeBytes)

        val msg = TimelineItem.UserMessage("local-1", "分析这两个文件", documents = refs)
        val restored = MessageImageStore(dir).restoreDocuments(key, msg)
        assertEquals(listOf(code, xlsx), restored)

        val preview = store.readDocumentPayload(key, "local-1", refs[0])
        assertEquals(code, preview)
        val binPreview = store.readDocumentPayload(key, "local-1", refs[1])
        assertEquals(xlsx, binPreview)
    }

    @Test
    fun `universal staging partitions claude native docs vs workspace staged files and strips cleanly`() = runBlocking {
        val pdf = PendingClaudeDocument("paper.pdf", "application/pdf", Base64.getEncoder().encodeToString("%PDF-1.7".toByteArray()), isPdf = true)
        val code = PendingClaudeDocument("app.ts", "text/typescript", "export const x = 42;\n", isPdf = false)
        val zipBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3)
        val zip = PendingClaudeDocument("../../evil;name.zip", "application/zip", Base64.getEncoder().encodeToString(zipBytes), isPdf = false, isBinary = true)

        // 1. Claude: PDF + TS go native, ZIP stages into workspace
        val claudeStaged = linkedMapOf<String, ByteArray>()
        val claudeKey = ConversationKey(EngineKind.CLAUDE, "c1")
        val claudeDelivery = prepareAttachmentsForDelivery(
            key = claudeKey,
            userPrompt = "帮我检查这几个文件",
            documents = listOf(pdf, code, zip),
            cwd = "/home/agent/workspace/proj",
            isRemoteDesktop = false,
            stageFileBytes = { p, b -> claudeStaged[p] = b },
        )
        assertEquals(listOf(pdf, code), claudeDelivery.claudeNativeDocuments)
        assertEquals(1, claudeStaged.size)
        val stagedZipPath = claudeStaged.keys.single()
        assertTrue(stagedZipPath.startsWith("/home/agent/workspace/proj/.purrcat-attachments/"))
        assertFalse(stagedZipPath.contains(".."))
        assertFalse(stagedZipPath.contains(";"))
        assertArrayEquals(zipBytes, claudeStaged.values.single())
        assertEquals("帮我检查这几个文件", InAppBrowserPromptFormatter.stripAmbientContext(claudeDelivery.wirePrompt))
        val extractedClaude = extractAttachedFileDocuments(claudeDelivery.wirePrompt)
        assertEquals(1, extractedClaude.size)
        assertEquals(stagedZipPath, extractedClaude.single().stagedPath)

        // 2. Codex: ALL 3 files stage into workspace, small code inlined, binary has NO base64 leaked into prompt
        val codexStaged = linkedMapOf<String, ByteArray>()
        val codexKey = ConversationKey(EngineKind.CODEX, "x1")
        val codexDelivery = prepareAttachmentsForDelivery(
            key = codexKey,
            userPrompt = "",
            documents = listOf(pdf, code, zip),
            cwd = "/home/agent/workspace/proj",
            isRemoteDesktop = false,
            stageFileBytes = { p, b -> codexStaged[p] = b },
        )
        assertTrue(codexDelivery.claudeNativeDocuments.isEmpty())
        assertEquals(3, codexStaged.size)
        assertTrue(codexDelivery.wirePrompt.contains("export const x = 42;"))
        assertFalse(codexDelivery.wirePrompt.contains(zip.data))
        assertEquals("", InAppBrowserPromptFormatter.stripAmbientContext(codexDelivery.wirePrompt))

        // History reconstruction from Codex/Hub wire prompt recovers all 3 MessageDocuments
        val codexItem = JSONObject().put("id", "m1").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", codexDelivery.wirePrompt)))
        val rebuiltCodex = codexUserMessage(codexItem)
        assertEquals("", rebuiltCodex.text)
        assertEquals(3, rebuiltCodex.documents.size)
        assertEquals("paper.pdf", rebuiltCodex.documents[0].name)

        val hubItem = JSONObject().put("id", "h1").put("text", "请分析\n\n" + codexDelivery.wirePrompt)
        val rebuiltHub = hubUserMessage(hubItem)
        assertEquals("请分析", rebuiltHub.text)
        assertEquals(3, rebuiltHub.documents.size)

        // 3. Antigravity: larger text file (>48KB) emits @relativePath hint for ACP embeddedContext
        val agyEngine = EngineKind.of("antigravity")
        val bigText = PendingClaudeDocument("README.md", "text/markdown", "a".repeat(INLINE_TEXT_FILE_MAX_BYTES + 128), isPdf = false)
        val agyStaged = linkedMapOf<String, ByteArray>()
        val agyDelivery = prepareAttachmentsForDelivery(
            key = ConversationKey(agyEngine, "a0"),
            userPrompt = "阅读文档",
            documents = listOf(bigText),
            cwd = "/home/agent/workspace/proj",
            isRemoteDesktop = false,
            stageFileBytes = { p, b -> agyStaged[p] = b },
        )
        assertEquals(1, agyStaged.size)
        assertTrue(agyDelivery.wirePrompt.contains("@.purrcat-attachments/"))
        assertEquals("阅读文档", InAppBrowserPromptFormatter.stripAmbientContext(agyDelivery.wirePrompt))

        // 4. Remote desktop: small text succeeds inline; binary fails with clear message
        val remoteText = prepareAttachmentsForDelivery(
            key = ConversationKey(agyEngine, "a1"),
            userPrompt = "看看",
            documents = listOf(code),
            cwd = "/remote/proj",
            isRemoteDesktop = true,
            stageFileBytes = { _, _ -> fail("Remote desktop must not call local staging") },
        )
        assertTrue(remoteText.wirePrompt.contains("export const x = 42;"))
        val remoteBinErr = runCatching {
            prepareAttachmentsForDelivery(
                key = ConversationKey(agyEngine, "a1"),
                userPrompt = "看看",
                documents = listOf(zip),
                cwd = "/remote/proj",
                isRemoteDesktop = true,
                stageFileBytes = { _, _ -> Unit },
            )
        }.exceptionOrNull()
        assertNotNull(remoteBinErr)
        assertTrue(remoteBinErr!!.message.orEmpty().contains("远端桌面"))
    }

    @Test
    fun `sanitize filename queued multi-file preview merge helper and notices behave deterministically`() {
        assertEquals("passwd", sanitizeAttachmentFileName("../../etc/passwd"))
        assertEquals("attachment.bin", sanitizeAttachmentFileName("..."))
        val longName = "a".repeat(120) + ".tar.gz"
        val sanitizedLong = sanitizeAttachmentFileName(longName)
        assertTrue(sanitizedLong.length <= 96)
        assertTrue(sanitizedLong.endsWith(".gz"))

        val f1 = PendingClaudeDocument("a.pdf", "application/pdf", "JVBERg==", true)
        val f2 = PendingClaudeDocument("b.py", "text/x-python", "pass", false)
        val f3 = PendingClaudeDocument("c.zip", "application/zip", "UEs=", false, true)
        val singleQueued = QueuedSubmission("q1", "说明", editable = true, document = f1)
        assertEquals("[文档: a.pdf] 说明", singleQueued.displayPreview)
        val multiQueued = QueuedSubmission("q2", "检查", editable = true, document = f1, extraDocuments = listOf(f2, f3))
        assertEquals("[3个文件: a.pdf 等] 检查", multiQueued.displayPreview)
        assertFalse(multiQueued.canSteerNow)

        val merged = mergeDraftAttachmentDocuments(
            localDocs = listOf(f1, f3),
            savedDocs = listOf(f1, f2),
            baselineDocs = listOf(f1, f2),
        )
        assertEquals(listOf(f1, f3), merged)

        assertNull(formatMultiFileImportNotice(addedCount = 2, routedImageCount = 1))
        val notice = formatMultiFileImportNotice(addedCount = 1, tooLargeCount = 2, overflowCount = 1)!!
        assertTrue(notice.contains("已添加 1 个文件"))
        assertTrue(notice.contains("2 个超过 8 MB"))
        assertTrue(notice.contains("忽略 1 个"))

        assertTrue(shouldHideLegacyDocumentPlaceholder("[文档：a.pdf]", listOf(MessageDocument("a.pdf", "application/pdf"))))
        assertFalse(shouldHideLegacyDocumentPlaceholder("帮我总结这份文件", listOf(MessageDocument("a.pdf", "application/pdf"))))
    }
}
