package com.galiais.agent

import com.galiais.agent.ui.*
import org.junit.Assert.*
import org.junit.Test

class ToolImagesTest {
    @Test fun imageToolsAndFileReads() {
        val path = "/tmp/workspace/example.png"
        val input = """{"path":"$path"}"""
        val meta = describeToolCall("view_image", input, "read")
        assertEquals(ToolCallKind.IMAGE, meta.kind)
        assertEquals(path, toolImages(meta.kind, input, null).single().source)
        assertEquals("example.png", toolImages(ToolCallKind.READ_FILE, input, null).single().name)
        assertEquals("a+b.png", toolImages(ToolCallKind.IMAGE, "a+b.png", null).single().source)
        assertTrue(toolImages(ToolCallKind.TERMINAL, input, path).isEmpty())
        assertTrue(toolImages(ToolCallKind.READ_FILE, """{"path":"https://example.org/a.png"}""", path).isEmpty())
        assertTrue(toolImages(ToolCallKind.READ_FILE, """{"file_path":"file.ts"}""", null).isEmpty())
    }

    @Test fun screenshotsPreferStructuredResultAndLimitGallery() {
        val meta = describeToolCall("mcp__host__galiais_ctl", """{"action":"mobileScreenshot"}""")
        assertEquals(ToolCallKind.IMAGE, meta.kind)
        val result = """{"structuredContent":{"imagePath":"out.png"},"content":[{"path":"out.png"},{"type":"image","mimeType":"image/png","data":"AQID"}]}"""
        assertEquals(listOf("out.png"),
            toolImages(meta.kind, """{"path":"in.png"}""", result).map { it.source })
        assertEquals("data:image/png;base64,AQID", toolImages(meta.kind, "{}", """{"type":"image","mimeType":"image/png","data":"AQID"}""").single().source)
        val many = (1..40).joinToString(",", "[", "]") { """{"path":"$it.png"}""" }
        assertEquals(6, toolImages(meta.kind, many, null).size)
        assertTrue(toolImages(meta.kind, "[".repeat(8000) + "]".repeat(8000), null).isEmpty())
        assertTrue(toolImages(meta.kind, """{"path":"javascript:bad"}""", null).isEmpty())
        assertTrue(toolImages(meta.kind, """{"path":"missing""", null).isEmpty())
    }

    @Test fun literalPathsAreNotMarkdownFragments() {
        val path = "/tmp/测试#1 100%+%2F.png"
        val image = toolLocalImage(path, requireExtension = true)!!
        assertEquals(path, parseFileLinkTarget(image.source)?.first)
        assertEquals("测试#1 100%+%2F.png", image.name)
        assertNull(toolLocalImage("https://example.com/image.png", true))
    }

    @Test fun fullScreenshotsKeepTheirResolutionWithinPixelBudget() {
        assertEquals(1, previewSampleSize(1080, 2376, 4096))
        assertEquals(4, previewSampleSize(1080, 2376, 640))
        assertEquals(2, previewSampleSize(4096, 4096, 4096))
        assertTrue(previewSampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 4096) > 524288)
    }
}
