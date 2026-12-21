package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolDetailsTest {
    @Test fun statusOnlyUpdatesKeepInputsOutputsAndToolNames() {
        val original = TimelineItem.ToolCall("t", "read_file", "{\"Path\":\"/workspace/sample.txt\"}", "File content", ItemStatus.RUNNING)
        val update = TimelineItem.ToolCall("t", "工具调用", "{}", null, ItemStatus.COMPLETED)
        assertEquals(original.copy(status = ItemStatus.COMPLETED), update.preserveToolDetails(original))
    }

    @Test fun repeatedClaudeAnnouncementsDoNotEraseCompletedResultsOrRestartTools() {
        val finished = TimelineItem.ToolCall("t", "Read", "{\"file_path\":\"sample.txt\"}", "File content", ItemStatus.COMPLETED)
        val announced = finished.copy(result = null, input = "{}", status = ItemStatus.RUNNING)
        assertEquals(finished, announced.preserveToolDetails(finished, preserveStatus = true))
        val command = TimelineItem.CommandRun("c", "cat sample.txt", "/workspace", "OUT", 0, ItemStatus.COMPLETED)
        assertEquals(command, command.copy(command = "", output = "", cwd = null, exitCode = null, status = ItemStatus.RUNNING)
            .preserveToolDetails(command, preserveStatus = true))
    }

    @Test fun structuredResultsKeepBothOutputStreamsAndErrors() {
        assertEquals("OUT\nstderr:\nERR", toolValueText(JSONObject().put("stdout", "OUT").put("stderr", "ERR")))
        assertTrue(toolValueText(JSONObject().put("error", JSONObject().put("message", "Access denied"))).contains("Access denied"))
        assertTrue(toolValueText(JSONObject().put("stdout", "").put("stderr", "").put("error", "Access denied")).contains("Access denied"))
        assertEquals("false", toolValueText(false))
    }

    @Test fun embeddedResourcesAndCodexContentItemsRemainReadable() {
        val content = JSONArray().put(JSONObject().put("type", "inputText").put("text", "CODEX_OUTPUT"))
            .put(JSONObject().put("type", "resource").put("resource", JSONObject().put("text", "RESOURCE_OUTPUT")))
        assertEquals("CODEX_OUTPUT\nRESOURCE_OUTPUT", toolOutputText(content))
        assertEquals("same", toolOutputText("same", JSONArray().put(JSONObject().put("type", "text").put("text", "same"))))
    }

    @Test fun stringEncodedAcpArgumentsCanBeClassifiedWithoutLosingTheOriginalText() {
        assertEquals("cat sample.txt", toolInputObject("{\"CommandLine\":\"cat sample.txt\"}")?.getString("CommandLine"))
        assertNull(toolInputObject("unstructured arguments"))
    }

    @Test fun piBashTerminalMetadataSuppliesCommandOutputCwdAndExitCode() {
        val update = JSONObject()
            .put("sessionUpdate", "tool_call_update")
            .put("title", "printf HELLO")
            .put("_meta", JSONObject()
                .put("terminal_info", JSONObject().put("terminal_id", "pi-bash").put("cwd", "/workspace"))
                .put("terminal_output", JSONObject().put("terminal_id", "pi-bash").put("data", "HELLO\n"))
                .put("terminal_exit", JSONObject().put("terminal_id", "pi-bash").put("exit_code", 0)))
        val blocks = JSONArray().put(JSONObject().put("type", "terminal").put("terminalId", "pi-bash")).objects()
        val terminal = acpTerminalEvent(update, blocks)
        assertEquals("HELLO\n", terminal.outputDelta)
        assertEquals(0, terminal.exitCode)
        assertEquals("/workspace", terminal.cwd)
        assertTrue(terminal.isTerminal)
        // A terminal content block only references the pty; it is not output text.
        assertEquals("", toolValueText(blocks.first()))
        assertEquals("printf HELLO", acpCommandTitle("printf HELLO", false))
        assertNull(acpCommandTitle("bash", false))
        assertNull(acpCommandTitle("printf HELLO", true))
    }

    @Test fun ompEvalEchoedScriptIsNotRenderedAsResult() {
        val code = "const files = await tools.demo.search();\nreturn files;"
        val input = JSONObject().put("language", "js").put("code", code)
        val echo = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js]\n$code"))
        val titledEcho = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js] Find retry\n$code"))
        val output = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "src/retry.ts\n"))
        val raw = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "src/retry.ts\n")))
            .put("details", JSONObject().put("cells", JSONArray().put(JSONObject().put("language", "js").put("code", code))))
        assertEquals("src/retry.ts\n", toolOutputTextWithoutInputEcho(raw, JSONArray().put(echo).put(output), input))
        assertEquals("src/retry.ts\n", toolOutputTextWithoutInputEcho(raw, JSONArray().put(titledEcho).put(output),
            JSONObject().put("cells", JSONArray().put(JSONObject().put("language", "js").put("title", "Find retry").put("code", code)))))
        // Multiple eval cells are joined into one start block by OMP.
        val multiCellEcho = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js]\nreturn 1\n[py]\nprint(2)"))
        assertEquals("1\n2", toolOutputTextWithoutInputEcho(
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "1\n2"))),
            JSONArray().put(multiCellEcho),
            JSONObject().put("cells", JSONArray()
                .put(JSONObject().put("language", "js").put("code", "return 1"))
                .put(JSONObject().put("language", "py").put("code", "print(2)"))),
        ))
        // A result block that merely repeats the output is not the script.
        val plainRaw = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "done")))
        val done = JSONObject().put("type", "content").put("content", JSONObject().put("type", "text").put("text", "done"))
        assertEquals("done", toolOutputTextWithoutInputEcho(plainRaw, JSONArray().put(done), input))
        // OMP truncates long start text with an ellipsis.
        val longCode = "x".repeat(5000)
        val truncated = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", longCode.take(3999) + "…"))
        assertEquals("ok", toolOutputTextWithoutInputEcho(
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ok"))),
            JSONArray().put(truncated),
            JSONObject().put("language", "js").put("code", longCode),
        ))
    }

    @Test fun multiCellEvalInputCountsAsScript() {
        assertTrue(hasToolScriptInput(JSONObject().put("cells", JSONArray()
            .put(JSONObject().put("language", "js").put("code", "return 1"))
            .put(JSONObject().put("language", "py").put("code", "print(2)")))))
        assertFalse(hasToolScriptInput(JSONObject().put("command", "ls -la")))
    }
}
