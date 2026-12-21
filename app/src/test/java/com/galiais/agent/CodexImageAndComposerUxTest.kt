package com.galiais.agent

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.ui.CODEX_IMAGE_TARGET_BYTES
import com.galiais.agent.ui.ComposerPrimaryAction
import com.galiais.agent.ui.ITERATIVE_SCALE_CAP
import com.galiais.agent.ui.ImageDimensionMemory
import com.galiais.agent.ui.LARGE_PASTE_CHAR_THRESHOLD
import com.galiais.agent.ui.MAX_COMPOSER_TOTAL_BASE64_CHARS
import com.galiais.agent.ui.PastedTextAttachment
import com.galiais.agent.ui.STREAM_PENDING_IMAGE_URL
import com.galiais.agent.ui.SendBlockReason
import com.galiais.agent.ui.computeAdaptiveImageTargetBytes
import com.galiais.agent.ui.computeComposerState
import com.galiais.agent.ui.computeIterativeScaleFactor
import com.galiais.agent.ui.computeNextScaledDimensions
import com.galiais.agent.ui.detectLargePasteInsertion
import com.galiais.agent.ui.extractMarkdownImages
import com.galiais.agent.ui.formatAttachmentBytes
import com.galiais.agent.ui.formatCompactCharCount
import com.galiais.agent.ui.isModelVisionUnsupported
import com.galiais.agent.ui.mergePromptWithPastedTexts
import com.galiais.agent.ui.shouldShowInlineBlockBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 对标 Codex 26.1212 的图片迭代压缩、Zero-CLS 尺寸缓存、5K 大粘贴折叠、Markdown 多图画廊与视觉门禁回归测试。 */
class CodexImageAndComposerUxTest {

    @Before
    fun resetMemory() {
        ImageDimensionMemory.clear()
    }

    @Test
    fun `iterative scale factor follows Codex min(0_85, sqrt(target_over_current)) formula`() {
        // Already within budget -> 1.0
        assertEquals(1.0, computeIterativeScaleFactor(2 * 1024 * 1024, CODEX_IMAGE_TARGET_BYTES), 1e-6)
        // Slightly above target (4.2 MiB vs 4.0 MiB) -> capped at 0.85 so convergence never stalls
        assertEquals(ITERATIVE_SCALE_CAP, computeIterativeScaleFactor(4_400_000, CODEX_IMAGE_TARGET_BYTES), 1e-6)
        // 4x over target (16 MiB vs 4 MiB) -> sqrt(0.25) = 0.5
        assertEquals(0.5, computeIterativeScaleFactor(16 * 1024 * 1024, CODEX_IMAGE_TARGET_BYTES), 1e-6)
    }

    @Test
    fun `computeNextScaledDimensions always shrinks strictly until 1x1`() {
        val (w1, h1) = computeNextScaledDimensions(2048, 1536, 16 * 1024 * 1024, CODEX_IMAGE_TARGET_BYTES)
        assertEquals(1024, w1)
        assertEquals(768, h1)

        // Tiny image where rounding might keep same size still shrinks strictly
        val (w2, h2) = computeNextScaledDimensions(3, 2, 10_000, 9_000)
        assertTrue(w2 < 3 || h2 < 2)

        // 1x1 terminates safely
        assertEquals(1 to 1, computeNextScaledDimensions(1, 1, 10_000, 1_000))
    }

    @Test
    fun `adaptive image target narrows smoothly as draft Base64 budget fills`() {
        assertEquals(CODEX_IMAGE_TARGET_BYTES, computeAdaptiveImageTargetBytes(0L))
        val narrowed = computeAdaptiveImageTargetBytes(MAX_COMPOSER_TOTAL_BASE64_CHARS - 1_000_000L)
        assertTrue("Expected narrowed target < 4 MiB, got $narrowed", narrowed in 600_000..800_000)
        assertEquals(0, computeAdaptiveImageTargetBytes(MAX_COMPOSER_TOTAL_BASE64_CHARS))
    }

    @Test
    fun `ImageDimensionMemory normalizes inline data URIs and clamps aspect ratio`() {
        val fakeDataUri = "data:image/png;base64," + "A".repeat(2048)
        val key = ImageDimensionMemory.normalizeKey(fakeDataUri)
        assertTrue("Expected inline hashed key, got $key", key.startsWith("inline:${fakeDataUri.length}:"))
        assertTrue("Key should stay compact instead of retaining full base64", key.length < 64)

        ImageDimensionMemory.record(fakeDataUri, 1920, 1080)
        assertEquals(1920 to 1080, ImageDimensionMemory.get(fakeDataUri))
        assertEquals(1920f / 1080f, ImageDimensionMemory.rememberedAspectRatio(fakeDataUri), 1e-4f)

        // Extreme panorama clamped cleanly to maxRatio
        ImageDimensionMemory.record("https://example.com/pano.jpg", 6000, 500)
        assertEquals(2.6f, ImageDimensionMemory.rememberedAspectRatio("https://example.com/pano.jpg"), 1e-4f)

        // Unknown source falls back to default 3:2 ratio
        assertEquals(240f / 160f, ImageDimensionMemory.rememberedAspectRatio("https://example.com/unknown.png"), 1e-4f)
    }

    @Test
    fun `detectLargePasteInsertion ignores normal typing, deletion, and pastes below 5000 chars`() {
        val empty = TextFieldValue("")
        assertNull(detectLargePasteInsertion(empty, TextFieldValue("hello", TextRange(5))))
        assertNull(detectLargePasteInsertion(TextFieldValue("abcdef", TextRange(6)), TextFieldValue("abc", TextRange(3))))
        val almost = "x".repeat(LARGE_PASTE_CHAR_THRESHOLD - 1)
        assertNull(detectLargePasteInsertion(empty, TextFieldValue(almost, TextRange(almost.length))))
    }

    @Test
    fun `detectLargePasteInsertion folds 5000+ char paste inside surrounding text and restores cursor`() {
        val prefix = "请帮我排查：\n"
        val suffix = "\n谢谢"
        val prev = TextFieldValue(prefix + suffix, TextRange(prefix.length))
        val pastedBody = "# Error Log\n" + "line of stack trace\n".repeat(300)
        assertTrue(pastedBody.length >= LARGE_PASTE_CHAR_THRESHOLD)
        val nextText = prefix + pastedBody + suffix
        val next = TextFieldValue(nextText, TextRange(prefix.length + pastedBody.length))

        val detected = detectLargePasteInsertion(prev, next)
        assertNotNull(detected)
        detected!!
        assertEquals(pastedBody, detected.attachment.text)
        assertTrue(detected.attachment.isMarkdown)
        assertTrue(detected.attachment.name.endsWith(".md"))
        assertEquals(prefix + suffix, detected.restoredValue.text)
        assertEquals(TextRange(prefix.length), detected.restoredValue.selection)
    }

    @Test
    fun `mergePromptWithPastedTexts preserves raw body when prompt empty and joins cleanly when prompt present`() {
        val p1 = PastedTextAttachment(id = "p1", name = "粘贴文本.txt", text = "RAW_LOG_CONTENT")
        assertEquals("RAW_LOG_CONTENT", mergePromptWithPastedTexts("   ", listOf(p1)))

        val merged = mergePromptWithPastedTexts("分析这个报错", listOf(p1))
        assertTrue(merged.startsWith("分析这个报错\n\n[附件文本：粘贴文本.txt"))
        assertTrue(merged.endsWith("RAW_LOG_CONTENT"))
    }

    @Test
    fun `extractMarkdownImages extracts gallery images in order while ignoring code blocks and pending sentinel`() {
        val md = """
            先看第一张图：![架构图](https://example.com/arch.png)
            ```markdown
            ![代码块内忽略](https://example.com/ignored.png)
            ```
            再看第二张图：![流程图](/tmp/flow.png "Flow")
            流式占位：![]($STREAM_PENDING_IMAGE_URL)
        """.trimIndent()
        val images = extractMarkdownImages(md)
        assertEquals(2, images.size)
        assertEquals("https://example.com/arch.png", images[0].source)
        assertEquals("架构图", images[0].name)
        assertEquals("/tmp/flow.png", images[1].source)
        assertEquals("流程图", images[1].name)
    }

    @Test
    fun `composer state blocks while images preparing or when model lacks vision capability`() {
        val preparing = computeComposerState(hasText = true, preparingImages = true)
        assertFalse(preparing.canSendPrimary)
        assertFalse(preparing.canQueue)
        assertEquals(SendBlockReason.IMAGES_PREPARING, preparing.blockReason)
        assertTrue(shouldShowInlineBlockBanner(false, hasPayload = false, composerState = preparing))

        val noVisionWithImages = computeComposerState(hasImages = true, visionUnsupported = true)
        assertFalse(noVisionWithImages.canSendPrimary)
        assertFalse(noVisionWithImages.canQueue)
        assertEquals(SendBlockReason.VISION_UNSUPPORTED, noVisionWithImages.blockReason)
        assertTrue(shouldShowInlineBlockBanner(false, hasPayload = true, composerState = noVisionWithImages))

        // Text-only prompt on text-only model remains fully sendable
        val noVisionTextOnly = computeComposerState(hasText = true, hasImages = false, visionUnsupported = true)
        assertTrue(noVisionTextOnly.canSendPrimary)
        assertEquals(SendBlockReason.NONE, noVisionTextOnly.blockReason)

        // Document send with pending images still permitted (images deferred to next turn)
        val noVisionWithDoc = computeComposerState(hasImages = true, hasDocument = true, visionUnsupported = true)
        assertTrue(noVisionWithDoc.canSendPrimary)

        // Pasted-text-only draft enables sending and queueing
        val pastedOnly = computeComposerState(hasPastedText = true)
        assertTrue(pastedOnly.canSendPrimary)
        assertEquals(ComposerPrimaryAction.SEND, pastedOnly.primaryAction)

        val pastedQueued = computeComposerState(running = true, hasPastedText = true)
        assertTrue(pastedQueued.canQueue)
    }

    @Test
    fun `vision capability check respects ModelOption inputTypes`() {
        val textOnly = ModelOption(id = "deepseek-reasoner", label = "DeepSeek R1", inputTypes = listOf("text"))
        val multimodal = ModelOption(id = "gpt-5.4", label = "GPT-5.4", inputTypes = listOf("text", "image"))
        val unknownCaps = ModelOption(id = "custom", label = "Custom", inputTypes = emptyList())

        assertTrue(isModelVisionUnsupported(textOnly))
        assertFalse(isModelVisionUnsupported(multimodal))
        assertFalse(isModelVisionUnsupported(unknownCaps))
        assertFalse(isModelVisionUnsupported(null))
    }

    @Test
    fun `size and character count formatters produce compact readable badges`() {
        assertEquals("512 B", formatAttachmentBytes(512))
        assertEquals("420 KB", formatAttachmentBytes(420 * 1024))
        assertEquals("2.5 MB", formatAttachmentBytes((2.5 * 1024 * 1024).toInt()))
        assertEquals("850字", formatCompactCharCount(850))
        assertEquals("6.4K字", formatCompactCharCount(6420))
        assertEquals("1.2万字", formatCompactCharCount(12_300))
    }
}
