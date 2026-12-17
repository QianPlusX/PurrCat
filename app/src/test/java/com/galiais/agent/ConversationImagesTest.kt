package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ConversationImagesTest {
    private val image = MessageImage("data:image/png;base64,aW1hZ2U=", "image/png", "sample.png")
    private val key = ConversationKey(EngineKind.CODEX, "thread")

    @Test fun codexKeepsImagesSeparateFromTextAndSupportsLocalHistoryPaths() {
        val item = codexUserMessage(JSONObject("""{"id":"remote","clientId":"local","content":[
            {"type":"text","text":"Look at this"},
            {"type":"image","url":"${image.source}"},
            {"type":"localImage","path":"/home/agent/picture.png"},
            {"type":"image"}
        ]}"""))
        assertEquals("local", item.id)
        assertEquals("Look at this", item.text)
        assertEquals(3, item.imageCount)
        assertEquals(listOf(image.source, "/home/agent/picture.png"), item.images.map { it.source })
    }

    @Test fun claudeImageOnlyLiveEventsAndHistoryUseTheSameParser() {
        val message = JSONObject("""{"uuid":"user","message":{"content":[
            {"type":"image","source":{"type":"base64","media_type":"image/png","data":"aW1hZ2U="}}
        ]}}""")
        val parsed = claudeUserMessage(message)!!
        assertEquals("", parsed.text)
        assertEquals(image.source, parsed.images.single().source)
        assertEquals(1, parsed.imageCount)
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isSynthetic", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("is_meta", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isMeta", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isCompactSummary", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isVisibleInTranscriptOnly", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isSidechain", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("isCompletedLocalCommand", true)))
        assertNull(claudeUserMessage(JSONObject(message.toString()).put("interruptedByShutdown", true)))
        assertNull(claudeUserMessage(JSONObject("""{"message":{"content":[{"type":"tool_result","content":"ok"}]}}""")))
        assertNull(claudeUserMessage(JSONObject("""{"uuid":"int-1","message":{"content":"[Request interrupted by user]"}}""")))
        assertNull(claudeUserMessage(JSONObject("""{"uuid":"int-2","message":{"content":[{"type":"text","text":"[Request interrupted by user]"}]}}""")))
        assertNull(claudeUserMessage(JSONObject("""{"uuid":"int-3","message":{"content":[{"type":"tool_result","tool_use_id":"t1","is_error":true,"content":"[Request interrupted by user for tool use]"},{"type":"text","text":"[Request interrupted by user for tool use]"}]}}""")))
        assertNull(claudeUserMessage(JSONObject("""{"uuid":"int-4","message":{"content":"<local-command-stdout>Compacted</local-command-stdout>"}}""")))
        assertNull(claudeUserMessage(JSONObject("""{"uuid":"int-5","message":{"content":"<system-reminder>hook note</system-reminder>"}}""")))
        // 正常用户消息提及中断文案时绝不误伤
        val realPrompt = claudeUserMessage(JSONObject("""{"uuid":"real-1","message":{"content":"请修复 [Request interrupted by user] 变成用户气泡的问题"}}"""))
        assertEquals("请修复 [Request interrupted by user] 变成用户气泡的问题", realPrompt?.text)
    }

    @Test fun hubReadsDurableReferencesAndOldCountOnlyRecords() {
        val saved = hubUserMessage(JSONObject("""{"id":"u","text":"","imageCount":1,"images":[
            {"type":"localImage","path":"/home/agent/.galiais/agent-sessions/images/abc","mimeType":"image/png"}
        ]}"""))
        assertTrue(saved.images.single().source.endsWith("/images/abc"))
        val old = hubUserMessage(JSONObject("""{"id":"old","text":"question","imageCount":2}"""))
        assertEquals(2, old.imageCount)
        assertTrue(old.images.isEmpty())
        assertEquals("question", old.text)
    }

    @Test fun streamAcknowledgementsAndIdleHistoryReloadDoNotErasePictures() {
        val local = TimelineItem.UserMessage("u", "hello", 1, "turn", 12L, listOf(image))
        val echo = TimelineItem.UserMessage("u", "hello")
        assertEquals(local, echo.preserveUserImages(local))
        val state = ConversationState(ConversationSummary(key, "Title", "", null, 0), items = listOf(local))
        assertEquals(local, state.mergeHistoryItems(state, listOf(echo)).single())
        val running = state.copy(running = true)
        assertEquals(local, running.mergeHistoryItems(state, listOf(echo)).single())
        assertEquals(echo.copy(id = "other"), echo.copy(id = "other").preserveUserImages(local))
    }

    @Test fun imagesSurviveRestartWithoutBase64InTimelineAndAreScopedByConversation() {
        val directory = Files.createTempDirectory("message-images-").toFile()
        try {
            val store = MessageImageStore(directory)
            val sent = TimelineItem.UserMessage("u", "hello", 1, images = listOf(image))
            val retained = store.retain(key, sent)
            assertTrue(retained.images.single().source.startsWith("attachment:"))
            assertEquals("image", store.file(retained.images.single())!!.readText())
            val restarted = MessageImageStore(directory)
            assertEquals(retained, restarted.retain(key, sent.copy(images = emptyList())))
            assertTrue(restarted.retain(key.copy(id = "another-thread"), sent.copy(images = emptyList())).images.isEmpty())
            for (engine in listOf(EngineKind.CODEX, EngineKind.CLAUDE, EngineKind.of("antigravity"))) {
                restarted.retain(ConversationKey(engine, "same-bytes"), sent)
            }
            assertEquals(1, directory.resolve("blobs").listFiles()!!.size)
        } finally { directory.deleteRecursively() }
    }

    @Test fun brokenDocumentIndexDoesNotBreakConversationLoad() {
        assertThrows(Exception::class.java) { org.json.JSONArray("{\"name\":") }
        val directory = Files.createTempDirectory("message-images-").toFile()
        try {
            val store = MessageImageStore(directory)
            store.saveDocuments(key, "u", listOf(PendingClaudeDocument("a.txt", "text/plain", "hello", false)))
            directory.walkTopDown().first { it.name == "index.json" }.writeText("{\"name\":")
            val message = TimelineItem.UserMessage("u", "with docs", 0, documents = listOf(MessageDocument("a.txt", "text/plain")))
            assertEquals(message.documents, store.retain(key, message).documents)
            val error = runCatching { store.restoreDocuments(key, message) }.exceptionOrNull()
            assertTrue(error is IllegalStateException && error.message!!.contains("文档附件缺失"))
            val promptOnly = message.copy(documents = emptyList(), text = "[文档：a.txt]")
            val promptError = runCatching { store.restoreDocuments(key, promptOnly) }.exceptionOrNull()
            assertTrue(promptError is IllegalStateException && promptError.message!!.contains("重新选择"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun brokenHistoricalImageDoesNotHideOtherContent() {
        val directory = Files.createTempDirectory("message-images-").toFile()
        try {
            val message = TimelineItem.UserMessage("u", "still readable", 1, images = listOf(image.copy(source = "data:image/png;base64,broken!")))
            assertEquals(message, MessageImageStore(directory).retain(key, message))
        } finally { directory.deleteRecursively() }
    }
}
