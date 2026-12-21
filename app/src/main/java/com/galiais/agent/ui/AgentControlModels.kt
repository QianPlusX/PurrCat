package com.galiais.agent.ui

import com.galiais.agent.engine.PREVIOUS_TITLE
import com.galiais.agent.engine.PREVIOUS_NAMESPACE
import org.json.JSONArray
import org.json.JSONObject

internal enum class ControlCenterTab(val label: String) {
    Prompts("提示词"),
    Injections("内置开关"),
    Tools("工具管控"),
    Wire("传输参数"),
    Runtime("启动与环境"),
}

internal data class PromptPatchDraft(
    val find: String = "",
    val replace: String = "",
    val isRegex: Boolean = false,
    val flags: String = "g",
    val enabled: Boolean = true,
)

internal data class PromptControlDraft(
    val mode: String = "default",
    val customSystemPrompt: String = "",
    val customSystemPromptFile: String = "",
    val developerInstructions: String = "",
    val compactPrompt: String = "",
    val planModeInstructions: String = "",
    val includeGaliaisArtifactsPrompt: Boolean = true,
    val galiaisArtifactsPromptOverride: String = "",
    val stripBillingHeader: Boolean = false,
    val stripXmlBlocks: List<String> = emptyList(),
    val promptPatches: List<PromptPatchDraft> = emptyList(),
)

internal data class CodexInjectionsDraft(
    val includePermissionsInstructions: Boolean? = null,
    val includeEnvironmentContext: Boolean? = null,
    val includeEnvironmentContextTime: Boolean? = null,
    val includeCollaborationModeInstructions: Boolean? = null,
    val includeAppsInstructions: Boolean? = null,
    val hideAgentReasoning: Boolean? = null,
    val showRawAgentReasoning: Boolean? = null,
    val allowLoginShell: Boolean? = null,
    val analyticsEnabled: Boolean? = null,
    val checkUpdates: Boolean? = null,
    val omitSkillDescriptions: Boolean? = null,
    val skipHostSkillDiscovery: Boolean? = null,
    val suppressModelChangeAnnouncements: Boolean? = null,
    val verbosity: String = "",
    val sandboxMode: String = "",
    val contextWindow: String = "",
    val autoCompactLimit: String = "",
    val toolOutputTokenLimit: String = "",
    val featuresJson: String = "",
    val configOverridesJson: String = "",
)

internal data class ClaudeInjectionsDraft(
    val settingSources: List<String>? = null,
    val verbatimPrompts: Boolean? = null,
    val strictMcpConfig: Boolean? = null,
    val promptSuggestions: Boolean? = null,
    val agentProgressSummaries: Boolean? = null,
    val enableFileCheckpointing: Boolean? = null,
    val persistSession: Boolean? = null,
    val includeHookEvents: Boolean? = null,
    val sandboxEnabled: Boolean? = null,
    val sandboxConfigJson: String = "",
    val maxTurns: String = "",
    val maxThinkingTokens: String = "",
    val thinkingMode: String = "",
    val taskBudget: String = "",
    val betasText: String = "",
    val skillsMode: String = "",
    val skillsListText: String = "",
    val mcpToolTimeoutMs: String = "",
    val disableNonEssentialTraffic: Boolean? = null,
    val disableAutoMemory: Boolean? = null,
    val disableClaudeMds: Boolean? = null,
    val disablePromptCaching: Boolean? = null,
    val autoCompactPct: String = "",
    val maxOutputTokens: String = "",
    val settingsPatchJson: String = "",
)

internal data class AgyInjectionsDraft(
    val includeDefaultCustomizations: Boolean? = null,
    val disableSlashCommands: Boolean? = null,
    val disableTelemetry: Boolean? = null,
    val disableLatex: Boolean? = null,
    val disableEmbeddedRipgrep: Boolean? = null,
    val autoCompactOverride: String = "",
    val cmdOutputPercentage: String = "",
    val printTimeoutSec: String = "",
    val overrideUserAgent: String = "",
    val autoReview: Boolean? = null,
    val customMetaJson: String = "",
)

internal data class InjectionsControlDraft(
    val codex: CodexInjectionsDraft = CodexInjectionsDraft(),
    val claude: ClaudeInjectionsDraft = ClaudeInjectionsDraft(),
    val agy: AgyInjectionsDraft = AgyInjectionsDraft(),
)

internal data class ToolsControlDraft(
    val mode: String = "default",
    val allowedToolsText: String = "",
    val disallowedToolsText: String = "",
    val toolAliasesText: String = "",
    val disableDynamicDelegationTools: Boolean = false,
)

internal data class WireControlDraft(
    val enableForOfficial: Boolean = false,
    val temperature: String = "",
    val topP: String = "",
    val topK: String = "",
    val maxOutputTokens: String = "",
    val stopSequencesText: String = "",
    val parallelToolCalls: Boolean? = null,
    val toolChoice: String = "",
    val extraHeadersText: String = "",
    val removeHeadersText: String = "",
    val bodyPatchJson: String = "",
    val deleteBodyKeysText: String = "",
)

internal data class RuntimeControlDraft(
    val extraCliArgsText: String = "",
    val extraEnvText: String = "",
    val unsetEnvText: String = "",
)

internal data class AgentControlDraft(
    val enabled: Boolean = false,
    val captureEnabled: Boolean = false,
    val prompt: PromptControlDraft = PromptControlDraft(),
    val injections: InjectionsControlDraft = InjectionsControlDraft(),
    val tools: ToolsControlDraft = ToolsControlDraft(),
    val wire: WireControlDraft = WireControlDraft(),
    val runtime: RuntimeControlDraft = RuntimeControlDraft(),
)

internal data class WireCaptureSnapshot(
    val agentId: String = "",
    val capturedAt: String = "",
    val protocol: String = "",
    val endpoint: String = "",
    val model: String = "",
    val mutated: Boolean = false,
    val originalSystemPrompt: String = "",
    val effectiveSystemPrompt: String = "",
    val originalToolNames: List<String> = emptyList(),
    val effectiveToolNames: List<String> = emptyList(),
)

internal fun resolveControlBaseEngine(agentId: String): String {
    val id = agentId.trim()
    return when {
        id == "codex" || id.startsWith("cx_") -> "codex"
        id == "claude" || id.startsWith("cc_") || id.startsWith("cl_") -> "claude"
        id == "antigravity" || id.startsWith("ag_") -> "antigravity"
        id == "pi" || id.startsWith("pi_") -> "pi"
        id == "opencode2" || id == "opencode" || id.startsWith("oc_") -> "opencode2"
        id == "omp" || id.startsWith("omp_") -> "omp"
        else -> id
    }
}

internal fun defaultSystemPromptFileFor(baseEngine: String): String = when (baseEngine) {
    "codex" -> "~/.codex/SYSTEM.md"
    "claude" -> "~/.claude/SYSTEM.md"
    "antigravity" -> "~/.gemini/SYSTEM.md"
    "pi" -> "~/.pi/agent/SYSTEM.md"
    "opencode2" -> "~/.config/opencode/AGENTS.md"
    "omp" -> "~/.omp/agent/SYSTEM.md"
    else -> "~/.galiais/SYSTEM.md"
}

internal val COMMON_XML_STRIP_TAGS = listOf(
    "identity",
    "artifacts",
    "guidelines",
    "communication_style",
    "slash_commands",
    "skills",
    "permissions instructions",
    "environment_context",
    "user_information",
)

private fun JSONObject.optBoolOrNull(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else optBoolean(key)

private fun JSONObject.optNumString(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val v = opt(key) ?: return ""
    return when (v) {
        is Number -> v.toString()
        is String -> v.trim()
        else -> ""
    }
}

private fun JSONObject.optStringList(key: String): List<String> {
    val arr = optJSONArray(key) ?: return emptyList()
    return buildList(arr.length()) {
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) add(s)
        }
    }
}

private fun JSONObject.optNullableStringList(key: String): List<String>? {
    if (!has(key) || isNull(key)) return null
    return optStringList(key)
}

private fun JSONObject.optObjPretty(key: String): String {
    val obj = optJSONObject(key) ?: return ""
    return if (obj.length() == 0) "" else runCatching { obj.toString(2) }.getOrDefault("")
}

private fun JSONObject.optKeyValueLines(key: String, sep: String = "="): String {
    val obj = optJSONObject(key) ?: return ""
    if (obj.length() == 0) return ""
    return obj.keys().asSequence().sorted().joinToString("\n") { k -> "$k$sep${obj.optString(k, "")}" }
}

internal fun parseControlLines(raw: String): List<String> =
    raw.split('\n', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

internal fun parseStrictLines(raw: String): List<String> =
    raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

internal fun parseKeyValueLines(raw: String, sep: Char = '='): JSONObject {
    val out = JSONObject()
    raw.split('\n').forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
        val idx = trimmed.indexOf(sep)
        if (idx > 0) {
            val k = trimmed.substring(0, idx).trim()
            val v = trimmed.substring(idx + 1).trim()
            if (k.isNotEmpty()) out.put(k, v)
        }
    }
    return out
}

internal fun parseOptionalJsonObject(raw: String, fieldLabel: String): JSONObject {
    val t = raw.trim()
    if (t.isEmpty()) return JSONObject()
    val parsed = runCatching { JSONObject(t) }.getOrNull()
        ?: throw IllegalArgumentException("$fieldLabel 必须是有效的 JSON 对象")
    return parsed
}

internal fun parseWireCaptureSnapshot(obj: JSONObject?): WireCaptureSnapshot? {
    if (obj == null || obj.length() == 0) return null
    return WireCaptureSnapshot(
        agentId = obj.optString("agentId", ""),
        capturedAt = obj.optString("capturedAt", ""),
        protocol = obj.optString("protocol", ""),
        endpoint = obj.optString("endpoint", ""),
        model = obj.optString("model", ""),
        mutated = obj.optBoolean("mutated", false),
        originalSystemPrompt = obj.optString("originalSystemPrompt", ""),
        effectiveSystemPrompt = obj.optString("effectiveSystemPrompt", ""),
        originalToolNames = obj.optStringList("originalToolNames"),
        effectiveToolNames = obj.optStringList("effectiveToolNames"),
    )
}

internal fun parseAgentControlDraft(obj: JSONObject?): AgentControlDraft {
    if (obj == null) return AgentControlDraft()
    val p = obj.optJSONObject("prompt") ?: JSONObject()
    val inj = obj.optJSONObject("injections") ?: JSONObject()
    val t = obj.optJSONObject("tools") ?: JSONObject()
    val w = obj.optJSONObject("wire") ?: JSONObject()
    val r = obj.optJSONObject("runtime") ?: JSONObject()
    val patchesArr = p.optJSONArray("promptPatches")
    val patches = buildList {
        if (patchesArr != null) {
            for (i in 0 until patchesArr.length()) {
                val item = patchesArr.optJSONObject(i) ?: continue
                add(
                    PromptPatchDraft(
                        find = item.optString("find", ""),
                        replace = item.optString("replace", ""),
                        isRegex = item.optBoolean("isRegex", false),
                        flags = item.optString("flags", "g"),
                        enabled = item.optBoolean("enabled", true),
                    )
                )
            }
        }
    }
    return AgentControlDraft(
        enabled = obj.optBoolean("enabled", false),
        captureEnabled = obj.optBoolean("captureEnabled", false),
        prompt = PromptControlDraft(
            mode = p.optString("mode", "default"),
            customSystemPrompt = p.optString("customSystemPrompt", ""),
            customSystemPromptFile = p.optString("customSystemPromptFile", ""),
            developerInstructions = p.optString("developerInstructions", ""),
            compactPrompt = p.optString("compactPrompt", ""),
            planModeInstructions = p.optString("planModeInstructions", ""),
            includeGaliaisArtifactsPrompt = p.optBoolean("includeGaliaisArtifactsPrompt", p.optBoolean("include${PREVIOUS_TITLE}ArtifactsPrompt", true)),
            galiaisArtifactsPromptOverride = p.optString("galiaisArtifactsPromptOverride", p.optString("${PREVIOUS_NAMESPACE}ArtifactsPromptOverride", "")),
            stripBillingHeader = p.optBoolean("stripBillingHeader", false),
            stripXmlBlocks = p.optStringList("stripXmlBlocks"),
            promptPatches = patches,
        ),
        injections = InjectionsControlDraft(
            codex = CodexInjectionsDraft(
                includePermissionsInstructions = inj.optBoolOrNull("codexIncludePermissionsInstructions"),
                includeEnvironmentContext = inj.optBoolOrNull("codexIncludeEnvironmentContext"),
                includeEnvironmentContextTime = inj.optBoolOrNull("codexIncludeEnvironmentContextTime"),
                includeCollaborationModeInstructions = inj.optBoolOrNull("codexIncludeCollaborationModeInstructions"),
                includeAppsInstructions = inj.optBoolOrNull("codexIncludeAppsInstructions"),
                hideAgentReasoning = inj.optBoolOrNull("codexHideAgentReasoning"),
                showRawAgentReasoning = inj.optBoolOrNull("codexShowRawAgentReasoning"),
                allowLoginShell = inj.optBoolOrNull("codexAllowLoginShell"),
                analyticsEnabled = inj.optBoolOrNull("codexAnalyticsEnabled"),
                checkUpdates = inj.optBoolOrNull("codexCheckUpdates"),
                omitSkillDescriptions = inj.optBoolOrNull("codexOmitSkillDescriptions"),
                skipHostSkillDiscovery = inj.optBoolOrNull("codexSkipHostSkillDiscovery"),
                suppressModelChangeAnnouncements = inj.optBoolOrNull("codexSuppressModelChangeAnnouncements"),
                verbosity = inj.optString("codexVerbosity", ""),
                sandboxMode = inj.optString("codexSandboxMode", ""),
                contextWindow = inj.optNumString("codexContextWindow"),
                autoCompactLimit = inj.optNumString("codexAutoCompactLimit"),
                toolOutputTokenLimit = inj.optNumString("codexToolOutputTokenLimit"),
                featuresJson = inj.optObjPretty("codexFeatures"),
                configOverridesJson = inj.optObjPretty("codexConfigOverrides"),
            ),
            claude = ClaudeInjectionsDraft(
                settingSources = inj.optNullableStringList("claudeSettingSources"),
                verbatimPrompts = inj.optBoolOrNull("claudeVerbatimPrompts"),
                strictMcpConfig = inj.optBoolOrNull("claudeStrictMcpConfig"),
                promptSuggestions = inj.optBoolOrNull("claudePromptSuggestions"),
                agentProgressSummaries = inj.optBoolOrNull("claudeAgentProgressSummaries"),
                enableFileCheckpointing = inj.optBoolOrNull("claudeEnableFileCheckpointing"),
                persistSession = inj.optBoolOrNull("claudePersistSession"),
                includeHookEvents = inj.optBoolOrNull("claudeIncludeHookEvents"),
                sandboxEnabled = inj.optBoolOrNull("claudeSandboxEnabled"),
                sandboxConfigJson = inj.optObjPretty("claudeSandboxConfig"),
                maxTurns = inj.optNumString("claudeMaxTurns"),
                maxThinkingTokens = inj.optNumString("claudeMaxThinkingTokens"),
                thinkingMode = inj.optString("claudeThinkingMode", ""),
                taskBudget = inj.optNumString("claudeTaskBudget"),
                betasText = inj.optStringList("claudeBetas").joinToString("\n"),
                skillsMode = inj.optString("claudeSkillsMode", ""),
                skillsListText = inj.optStringList("claudeSkillsList").joinToString("\n"),
                mcpToolTimeoutMs = inj.optNumString("claudeMcpToolTimeoutMs"),
                disableNonEssentialTraffic = inj.optBoolOrNull("claudeDisableNonEssentialTraffic"),
                disableAutoMemory = inj.optBoolOrNull("claudeDisableAutoMemory"),
                disableClaudeMds = inj.optBoolOrNull("claudeDisableClaudeMds"),
                disablePromptCaching = inj.optBoolOrNull("claudeDisablePromptCaching"),
                autoCompactPct = inj.optNumString("claudeAutoCompactPct"),
                maxOutputTokens = inj.optNumString("claudeMaxOutputTokens"),
                settingsPatchJson = inj.optObjPretty("claudeSettingsPatch"),
            ),
            agy = AgyInjectionsDraft(
                includeDefaultCustomizations = inj.optBoolOrNull("agyIncludeDefaultCustomizations"),
                disableSlashCommands = inj.optBoolOrNull("agyDisableSlashCommands"),
                disableTelemetry = inj.optBoolOrNull("agyDisableTelemetry"),
                disableLatex = inj.optBoolOrNull("agyDisableLatex"),
                disableEmbeddedRipgrep = inj.optBoolOrNull("agyDisableEmbeddedRipgrep"),
                autoCompactOverride = inj.optString("agyAutoCompactOverride", ""),
                cmdOutputPercentage = inj.optNumString("agyCmdOutputPercentage"),
                printTimeoutSec = inj.optNumString("agyPrintTimeoutSec"),
                overrideUserAgent = inj.optString("agyOverrideUserAgent", ""),
                autoReview = inj.optBoolOrNull("agyAutoReview"),
                customMetaJson = inj.optObjPretty("agyCustomMeta"),
            ),
        ),
        tools = ToolsControlDraft(
            mode = t.optString("mode", "default"),
            allowedToolsText = t.optStringList("allowedTools").joinToString("\n"),
            disallowedToolsText = t.optStringList("disallowedTools").joinToString("\n"),
            toolAliasesText = t.optKeyValueLines("toolAliases", "="),
            disableDynamicDelegationTools = t.optBoolean("disableDynamicDelegationTools", false),
        ),
        wire = WireControlDraft(
            enableForOfficial = w.optBoolean("enableForOfficial", false),
            temperature = w.optNumString("temperature"),
            topP = w.optNumString("topP"),
            topK = w.optNumString("topK"),
            maxOutputTokens = w.optNumString("maxOutputTokens"),
            stopSequencesText = w.optStringList("stopSequences").joinToString("\n"),
            parallelToolCalls = w.optBoolOrNull("parallelToolCalls"),
            toolChoice = w.optString("toolChoice", ""),
            extraHeadersText = w.optKeyValueLines("extraHeaders", ": "),
            removeHeadersText = w.optStringList("removeHeaders").joinToString("\n"),
            bodyPatchJson = w.optObjPretty("bodyPatch"),
            deleteBodyKeysText = w.optStringList("deleteBodyKeys").joinToString("\n"),
        ),
        runtime = RuntimeControlDraft(
            extraCliArgsText = r.optStringList("extraCliArgs").joinToString("\n"),
            extraEnvText = r.optKeyValueLines("extraEnv", "="),
            unsetEnvText = r.optStringList("unsetEnv").joinToString("\n"),
        ),
    )
}

private fun putNullableBool(obj: JSONObject, key: String, value: Boolean?) {
    obj.put(key, value ?: JSONObject.NULL)
}

private fun putNullableInt(obj: JSONObject, key: String, raw: String, label: String) {
    val t = raw.trim()
    if (t.isEmpty()) {
        obj.put(key, JSONObject.NULL)
        return
    }
    val n = t.toIntOrNull() ?: throw IllegalArgumentException("$label 必须是整数")
    obj.put(key, n)
}

private fun putNullableDouble(obj: JSONObject, key: String, raw: String, label: String) {
    val t = raw.trim()
    if (t.isEmpty()) {
        obj.put(key, JSONObject.NULL)
        return
    }
    val n = t.toDoubleOrNull() ?: throw IllegalArgumentException("$label 必须是数字")
    obj.put(key, n)
}

private fun toJsonArray(items: List<String>): JSONArray {
    val arr = JSONArray()
    items.forEach { arr.put(it) }
    return arr
}

private fun serializePromptSection(p: PromptControlDraft): JSONObject {
    val patches = JSONArray()
    p.promptPatches.filter { it.find.isNotEmpty() }.forEach { patch ->
        patches.put(
            JSONObject()
                .put("find", patch.find)
                .put("replace", patch.replace)
                .put("isRegex", patch.isRegex)
                .put("flags", patch.flags.ifBlank { "g" })
                .put("enabled", patch.enabled)
        )
    }
    return JSONObject()
        .put("mode", p.mode)
        .put("customSystemPrompt", p.customSystemPrompt)
        .put("customSystemPromptFile", p.customSystemPromptFile.trim())
        .put("developerInstructions", p.developerInstructions)
        .put("compactPrompt", p.compactPrompt)
        .put("planModeInstructions", p.planModeInstructions)
        .put("includeGaliaisArtifactsPrompt", p.includeGaliaisArtifactsPrompt)
        .put("galiaisArtifactsPromptOverride", p.galiaisArtifactsPromptOverride)
        .put("stripBillingHeader", p.stripBillingHeader)
        .put("stripXmlBlocks", toJsonArray(p.stripXmlBlocks))
        .put("promptPatches", patches)
}

private fun serializeInjectionsSection(inj: InjectionsControlDraft): JSONObject {
    val out = JSONObject()
    val cx = inj.codex
    putNullableBool(out, "codexIncludePermissionsInstructions", cx.includePermissionsInstructions)
    putNullableBool(out, "codexIncludeEnvironmentContext", cx.includeEnvironmentContext)
    putNullableBool(out, "codexIncludeEnvironmentContextTime", cx.includeEnvironmentContextTime)
    putNullableBool(out, "codexIncludeCollaborationModeInstructions", cx.includeCollaborationModeInstructions)
    putNullableBool(out, "codexIncludeAppsInstructions", cx.includeAppsInstructions)
    putNullableBool(out, "codexHideAgentReasoning", cx.hideAgentReasoning)
    putNullableBool(out, "codexShowRawAgentReasoning", cx.showRawAgentReasoning)
    putNullableBool(out, "codexAllowLoginShell", cx.allowLoginShell)
    putNullableBool(out, "codexAnalyticsEnabled", cx.analyticsEnabled)
    putNullableBool(out, "codexCheckUpdates", cx.checkUpdates)
    putNullableBool(out, "codexOmitSkillDescriptions", cx.omitSkillDescriptions)
    putNullableBool(out, "codexSkipHostSkillDiscovery", cx.skipHostSkillDiscovery)
    putNullableBool(out, "codexSuppressModelChangeAnnouncements", cx.suppressModelChangeAnnouncements)
    out.put("codexVerbosity", cx.verbosity)
    out.put("codexSandboxMode", cx.sandboxMode)
    putNullableInt(out, "codexContextWindow", cx.contextWindow, "Codex 上下文窗口")
    putNullableInt(out, "codexAutoCompactLimit", cx.autoCompactLimit, "Codex 自动压缩阈值")
    putNullableInt(out, "codexToolOutputTokenLimit", cx.toolOutputTokenLimit, "Codex 工具输出上限")
    out.put("codexFeatures", parseOptionalJsonObject(cx.featuresJson, "Codex features JSON"))
    out.put("codexConfigOverrides", parseOptionalJsonObject(cx.configOverridesJson, "Codex config 覆写 JSON"))

    val cc = inj.claude
    out.put("claudeSettingSources", cc.settingSources?.let { toJsonArray(it) } ?: JSONObject.NULL)
    putNullableBool(out, "claudeVerbatimPrompts", cc.verbatimPrompts)
    putNullableBool(out, "claudeStrictMcpConfig", cc.strictMcpConfig)
    putNullableBool(out, "claudePromptSuggestions", cc.promptSuggestions)
    putNullableBool(out, "claudeAgentProgressSummaries", cc.agentProgressSummaries)
    putNullableBool(out, "claudeEnableFileCheckpointing", cc.enableFileCheckpointing)
    putNullableBool(out, "claudePersistSession", cc.persistSession)
    putNullableBool(out, "claudeIncludeHookEvents", cc.includeHookEvents)
    putNullableBool(out, "claudeSandboxEnabled", cc.sandboxEnabled)
    out.put("claudeSandboxConfig", parseOptionalJsonObject(cc.sandboxConfigJson, "Claude 沙箱配置 JSON"))
    putNullableInt(out, "claudeMaxTurns", cc.maxTurns, "Claude 最大轮次")
    putNullableInt(out, "claudeMaxThinkingTokens", cc.maxThinkingTokens, "Claude 思考 Token 上限")
    out.put("claudeThinkingMode", cc.thinkingMode)
    putNullableInt(out, "claudeTaskBudget", cc.taskBudget, "Claude 任务预算")
    out.put("claudeBetas", toJsonArray(parseControlLines(cc.betasText)))
    out.put("claudeSkillsMode", cc.skillsMode)
    out.put("claudeSkillsList", toJsonArray(parseControlLines(cc.skillsListText)))
    putNullableInt(out, "claudeMcpToolTimeoutMs", cc.mcpToolTimeoutMs, "Claude MCP 超时")
    putNullableBool(out, "claudeDisableNonEssentialTraffic", cc.disableNonEssentialTraffic)
    putNullableBool(out, "claudeDisableAutoMemory", cc.disableAutoMemory)
    putNullableBool(out, "claudeDisableClaudeMds", cc.disableClaudeMds)
    putNullableBool(out, "claudeDisablePromptCaching", cc.disablePromptCaching)
    putNullableInt(out, "claudeAutoCompactPct", cc.autoCompactPct, "Claude 自动压缩百分比")
    putNullableInt(out, "claudeMaxOutputTokens", cc.maxOutputTokens, "Claude 最大输出 Token")
    out.put("claudeSettingsPatch", parseOptionalJsonObject(cc.settingsPatchJson, "Claude settings JSON"))

    val ag = inj.agy
    putNullableBool(out, "agyIncludeDefaultCustomizations", ag.includeDefaultCustomizations)
    putNullableBool(out, "agyDisableSlashCommands", ag.disableSlashCommands)
    putNullableBool(out, "agyDisableTelemetry", ag.disableTelemetry)
    putNullableBool(out, "agyDisableLatex", ag.disableLatex)
    putNullableBool(out, "agyDisableEmbeddedRipgrep", ag.disableEmbeddedRipgrep)
    out.put("agyAutoCompactOverride", ag.autoCompactOverride.trim())
    putNullableInt(out, "agyCmdOutputPercentage", ag.cmdOutputPercentage, "Antigravity 命令输出占比")
    putNullableInt(out, "agyPrintTimeoutSec", ag.printTimeoutSec, "Antigravity 超时秒数")
    out.put("agyOverrideUserAgent", ag.overrideUserAgent.trim())
    putNullableBool(out, "agyAutoReview", ag.autoReview)
    out.put("agyCustomMeta", parseOptionalJsonObject(ag.customMetaJson, "Antigravity _meta JSON"))
    return out
}

internal fun serializeAgentControlDraft(draft: AgentControlDraft): JSONObject {
    val t = draft.tools
    val w = draft.wire
    val r = draft.runtime
    val toolsObj = JSONObject()
        .put("mode", t.mode)
        .put("allowedTools", toJsonArray(parseControlLines(t.allowedToolsText)))
        .put("disallowedTools", toJsonArray(parseControlLines(t.disallowedToolsText)))
        .put("toolAliases", parseKeyValueLines(t.toolAliasesText, '='))
        .put("disableDynamicDelegationTools", t.disableDynamicDelegationTools)
    val wireObj = JSONObject()
        .put("enableForOfficial", w.enableForOfficial)
        .put("stopSequences", toJsonArray(parseStrictLines(w.stopSequencesText)))
        .put("toolChoice", w.toolChoice)
        .put("extraHeaders", parseKeyValueLines(w.extraHeadersText, ':'))
        .put("removeHeaders", toJsonArray(parseControlLines(w.removeHeadersText)))
        .put("bodyPatch", parseOptionalJsonObject(w.bodyPatchJson, "请求体 JSON"))
        .put("deleteBodyKeys", toJsonArray(parseControlLines(w.deleteBodyKeysText)))
    putNullableDouble(wireObj, "temperature", w.temperature, "Temperature")
    putNullableDouble(wireObj, "topP", w.topP, "Top-P")
    putNullableInt(wireObj, "topK", w.topK, "Top-K")
    putNullableInt(wireObj, "maxOutputTokens", w.maxOutputTokens, "最大输出 Token")
    putNullableBool(wireObj, "parallelToolCalls", w.parallelToolCalls)
    val runtimeObj = JSONObject()
        .put("extraCliArgs", toJsonArray(parseStrictLines(r.extraCliArgsText)))
        .put("extraEnv", parseKeyValueLines(r.extraEnvText, '='))
        .put("unsetEnv", toJsonArray(parseControlLines(r.unsetEnvText)))
    return JSONObject()
        .put("enabled", draft.enabled)
        .put("captureEnabled", draft.captureEnabled)
        .put("prompt", serializePromptSection(draft.prompt))
        .put("injections", serializeInjectionsSection(draft.injections))
        .put("tools", toolsObj)
        .put("wire", wireObj)
        .put("runtime", runtimeObj)
}
