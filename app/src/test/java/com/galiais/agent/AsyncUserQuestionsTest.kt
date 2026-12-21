package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.TurnBlockIncrementalCache
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AsyncUserQuestionsTest {
    @Test fun answerEchoHidesOnlyItsBubbleAndKeepsBothFinalsAcrossCacheUpdates() {
        val cache = TurnBlockIncrementalCache()
        val question = codexAgentMessage(message(), false)
        val answered = question.copy(questionAnswers = mapOf("q_0" to listOf("Later")))
        val first = TimelineItem.AgentMessage("first", "Checked", false, "final_answer")
        val second = first.copy(id = "second", text = "Done")
        val echo = TimelineItem.UserMessage("echo", "Continue testing?\n回答：Later", turnId = "b")
        fun group(q: TimelineItem.AgentMessage, reply: TimelineItem.UserMessage = echo) = cache.group(
            listOf(TimelineItem.UserMessage("start", "Start"), q, first, reply, second, echo.copy(id = "manual")),
            mapOf("b" to 234L), false)
        assertEquals(echo, group(question)[1].userMessage)
        assertNull(group(question.copy(pendingQuestionReply = echo.text))[1].userMessage)
        assertEquals(echo, group(question.copy(questionAnswers = emptyMap()))[1].userMessage)
        val turns = group(answered)
        assertEquals(3, turns.size)
        assertEquals(first, turns.first().finalMessage)
        assertNull(turns[1].userMessage)
        assertEquals("echo", turns[1].id)
        assertEquals(234L, turns[1].durationMs)
        assertEquals(second, turns[1].finalMessage)
        assertEquals("manual", turns[2].userMessage?.id)
        val late = listOf(question.copy(questionAnswers = answered.questionAnswers),
            TimelineItem.UserMessage("manual", "Other work"), first, echo.copy(id = "steer-answer-late"), second)
        assertNull(cache.group(late, emptyMap(), false).last().userMessage)
        assertNotNull(cache.group(late.drop(1), emptyMap(), false).last().userMessage)
        val replay = listOf(first, echo.copy(id = "steer-answer-late"), answered, second)
        assertNull(cache.group(replay, emptyMap(), false).last().userMessage)
        assertEquals(echo, group(question)[1].userMessage)
        for (reply in listOf(echo.copy(imageCount = 1), echo.copy(submissionUnknown = true),
                echo.copy(text = "Unrelated"), echo.copy(text = echo.text + "!"))) {
            val visible = group(answered, reply)
            assertEquals(reply, visible[1].userMessage)
            assertNotNull(visible[2].userMessage)
        }
    }

    private fun message() = JSONObject().put("type", "agentMessage").put("id", "question-1")
        .put("text", "Continue testing?\n- Continue now\n- Later").put("phase", "final_answer").put("delivery", "async")
        .put("questions", JSONArray().put(JSONObject().put("title", "Continue testing?").put("options", JSONArray(listOf("Continue now", "Later")))))

    @Test fun actualAsyncMessageShapeRetainsStructuredOptions() {
        val item = codexAgentMessage(message(), live = true)
        assertEquals("async", item.delivery)
        assertFalse(item.streaming)
        assertEquals("Continue testing?", item.questions.single().text)
        assertEquals(listOf("Continue now", "Later"), item.questions.single().options)
        assertTrue(item.questions.single().allowOther)
        assertNull(item.questionAnswers)
    }

    @Test fun asyncQuestionsRemainVisibleAfterLaterWorkAndFinalMessages() {
        val question = codexAgentMessage(message(), false)
        val final = TimelineItem.AgentMessage("final", "Finished", false, "final_answer")
        val items = listOf(TimelineItem.UserMessage("user", "Start"), question,
            TimelineItem.ToolCall("tool", "test", "{}", "passed", ItemStatus.COMPLETED), final)
        val block = TurnBlockIncrementalCache().group(items, emptyMap(), false).single()
        assertEquals(listOf(question), block.questionMessages)
        assertEquals(final, block.finalMessage)
        assertFalse(block.traceItems.any { it.id == question.id })
        val pending = TurnBlockIncrementalCache().group(items.dropLast(1), emptyMap(), true).single()
        assertNull(pending.finalMessage)
        assertEquals(listOf(question), pending.questionMessages)
    }

    @Test fun multipleQuestionsSupportStringOptionsObjectOptionsAndFreeText() {
        val questions = parseAsyncUserQuestions(JSONArray()
            .put(JSONObject().put("title", "Choose").put("options", JSONArray().put("One").put(JSONObject().put("label", "Two").put("description", "Details"))))
            .put(JSONObject().put("title", "Describe your preference")))
        assertEquals(listOf("One", "Two"), questions[0].options)
        assertEquals(listOf("", "Details"), questions[0].optionDescriptions)
        assertTrue(questions[1].options.isEmpty())
        assertEquals("Choose\n回答：Two\n\nDescribe your preference\n回答：Custom", formatAsyncQuestionAnswer(questions, mapOf("q_0" to listOf("Two"), "q_1" to listOf("Custom"))))
    }

    @Test fun ordinaryMarkdownIsNotTurnedIntoAnInteractiveQuestion() {
        val item = codexAgentMessage(message().apply { remove("questions"); remove("delivery") }, false)
        assertTrue(item.questions.isEmpty())
        assertTrue(parseAsyncUserQuestions(JSONArray().put(JSONObject().put("title", ""))).isEmpty())
    }

    @Test fun invalidOrPartialAnswersAreRejectedBeforeSending() {
        val questions = codexAgentMessage(message(), false).questions
        for (answer in listOf(emptyMap(), mapOf("q_0" to listOf(" ")), mapOf("q_0" to listOf("Continue now", "Later")), mapOf("wrong" to listOf("Later")))) {
            assertTrue(runCatching { formatAsyncQuestionAnswer(questions, answer) }.isFailure)
        }
        assertEquals("Continue testing?\n回答：A different time", formatAsyncQuestionAnswer(questions, mapOf("q_0" to listOf(" A different time "))))
    }
}
