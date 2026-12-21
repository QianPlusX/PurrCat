package com.galiais.agent

import com.galiais.agent.ui.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AgentControlCenterTest {

    @Test
    fun `agent control draft json round-trip preserves all engine overrides`() {
        val draft = AgentControlDraft(
            enabled = true,
            prompt = PromptControlDraft(
                mode = "replace",
                customSystemPrompt = "You are a pure minimalist assistant.",
                customSystemPromptFile = "~/.codex/SYSTEM.md",
                developerInstructions = "Always answer concisely.",
                compactPrompt = "Preserve file paths.",
                planModeInstructions = "Output checklist only.",
                includeGaliaisArtifactsPrompt = false,
                galiaisArtifactsPromptOverride = "Custom artifacts template",
                stripBillingHeader = true,
                stripXmlBlocks = listOf("identity", "guidelines"),
                promptPatches = listOf(
                    PromptPatchDraft(find = "foo", replace = "bar", isRegex = true, flags = "gi", enabled = true),
                ),
            ),
            injections = InjectionsControlDraft(
                codex = CodexInjectionsDraft(
                    includePermissionsInstructions = false,
                    includeEnvironmentContext = true,
                    includeEnvironmentContextTime = false,
                    sandboxMode = "workspace-write",
                    verbosity = "low",
                    contextWindow = "512000",
                    autoCompactLimit = "400000",
                    toolOutputTokenLimit = "16000",
                    featuresJson = """{"ultrafast_mode": true}""",
                    configOverridesJson = """{"model_reasoning_summary": "detailed"}""",
                ),
                claude = ClaudeInjectionsDraft(
                    settingSources = listOf("user"),
                    verbatimPrompts = true,
                    strictMcpConfig = true,
                    promptSuggestions = false,
                    sandboxEnabled = true,
                    thinkingMode = "enabled",
                    maxThinkingTokens = "24000",
                    maxTurns = "20",
                    taskBudget = "150000",
                    betasText = "context-1m-2025-08-07",
                    skillsMode = "none",
                    mcpToolTimeoutMs = "3600000",
                    disableNonEssentialTraffic = true,
                    disableAutoMemory = true,
                    disableClaudeMds = true,
                    disablePromptCaching = false,
                    autoCompactPct = "75",
                    maxOutputTokens = "32000",
                    settingsPatchJson = """{"alwaysThinkingEnabled": true}""",
                ),
                agy = AgyInjectionsDraft(
                    includeDefaultCustomizations = false,
                    disableSlashCommands = true,
                    disableTelemetry = true,
                    disableLatex = true,
                    disableEmbeddedRipgrep = true,
                    autoCompactOverride = "0.8",
                    cmdOutputPercentage = "35",
                    printTimeoutSec = "600",
                    overrideUserAgent = "GaliaisCustom",
                    autoReview = false,
                    customMetaJson = """{"trace": false}""",
                ),
            ),
            tools = ToolsControlDraft(
                mode = "blocklist",
                disallowedToolsText = "WebSearch\nmcp__bad__*",
                toolAliasesText = "Bash=Shell",
                disableDynamicDelegationTools = true,
            ),
            wire = WireControlDraft(
                enableForOfficial = true,
                temperature = "0.25",
                topP = "0.9",
                topK = "32",
                maxOutputTokens = "8192",
                stopSequencesText = "END_MARKER",
                parallelToolCalls = false,
                toolChoice = "auto",
                extraHeadersText = "x-trace-id: galiais-1",
                removeHeadersText = "x-stainless-os",
                bodyPatchJson = """{"store": false}""",
                deleteBodyKeysText = "metadata.user_id",
            ),
            runtime = RuntimeControlDraft(
                extraCliArgsText = "-c\ncustom=true",
                extraEnvText = "CUSTOM_VAR=1",
                unsetEnvText = "OLD_VAR",
            ),
        )

        val serialized = serializeAgentControlDraft(draft)
        val restored = parseAgentControlDraft(serialized)

        assertTrue(restored.enabled)
        assertEquals("replace", restored.prompt.mode)
        assertEquals("You are a pure minimalist assistant.", restored.prompt.customSystemPrompt)
        assertFalse(restored.prompt.includeGaliaisArtifactsPrompt)
        assertTrue(restored.prompt.stripBillingHeader)
        assertEquals(listOf("identity", "guidelines"), restored.prompt.stripXmlBlocks)
        assertEquals(1, restored.prompt.promptPatches.size)
        assertEquals("workspace-write", restored.injections.codex.sandboxMode)
        assertEquals(false, restored.injections.codex.includePermissionsInstructions)
        assertEquals("512000", restored.injections.codex.contextWindow)
        assertEquals(listOf("user"), restored.injections.claude.settingSources)
        assertEquals("enabled", restored.injections.claude.thinkingMode)
        assertEquals("24000", restored.injections.claude.maxThinkingTokens)
        assertEquals(false, restored.injections.agy.includeDefaultCustomizations)
        assertEquals(false, restored.injections.agy.autoReview)
        assertEquals("blocklist", restored.tools.mode)
        assertTrue(restored.tools.disableDynamicDelegationTools)
        assertTrue(restored.wire.enableForOfficial)
        assertEquals("0.25", restored.wire.temperature)
        assertEquals(false, restored.wire.parallelToolCalls)
        assertEquals("-c\ncustom=true", restored.runtime.extraCliArgsText)
        assertEquals("CUSTOM_VAR=1", restored.runtime.extraEnvText)
        assertEquals("OLD_VAR", restored.runtime.unsetEnvText)
    }

    @Test
    fun `invalid json override fails fast with readable message`() {
        val bad = AgentControlDraft(
            enabled = true,
            wire = WireControlDraft(bodyPatchJson = "{not-valid-json"),
        )
        val ex = runCatching { serializeAgentControlDraft(bad) }.exceptionOrNull()
        assertNotNull(ex)
        assertTrue(ex!!.message.orEmpty().contains("JSON"))
    }

    @Test
    fun `runtime packaging manifest includes agent-control module and base engine resolver handles clones`() {
        assertEquals("codex", resolveControlBaseEngine("cx_clone1"))
        assertEquals("claude", resolveControlBaseEngine("cc_clone2"))
        assertEquals("antigravity", resolveControlBaseEngine("ag_clone3"))
        assertEquals("pi", resolveControlBaseEngine("pi_clone4"))

        val root = File(System.getProperty("user.dir") ?: ".").let { dir ->
            if (File(dir, "runtime/components.json").exists()) dir else dir.parentFile
        }
        val components = JSONObject(File(root, "runtime/components.json").readText())
        val runtimeFiles = components.getJSONArray("runtimeFiles")
        val names = (0 until runtimeFiles.length()).map { runtimeFiles.getString(it) }
        assertTrue("agent-control.mjs must be registered in runtime/components.json", "agent-control.mjs" in names)
    }
}
