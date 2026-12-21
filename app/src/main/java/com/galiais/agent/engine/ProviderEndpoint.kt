package com.galiais.agent.engine

import java.net.URI

private val generationEndpoint = Regex("/models/[^/]+:(?:streamGenerateContent|generateContent|countTokens)$", RegexOption.IGNORE_CASE)
private val completionEndpoint = Regex("/(?:chat/completions|responses|messages|models)$", RegexOption.IGNORE_CASE)

private data class ProviderEndpointHint(val protocol: ProviderProtocol, val url: String, val authMode: ProviderAuthMode) {
    val address: URI = URI(url)
}

// Endpoint recognition is independent of the provider account catalog and editor UI.
private val knownEndpoints = listOf(
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://api.openai.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.anthropic.com", ProviderAuthMode.X_API_KEY),
    ProviderEndpointHint(ProviderProtocol.GOOGLE_GEMINI, "https://generativelanguage.googleapis.com/v1beta", ProviderAuthMode.X_GOOG_API_KEY),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.deepseek.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://api.x.ai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.moonshot.cn/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://open.bigmodel.cn/api/paas/v4", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.minimaxi.com/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://ark.cn-beijing.volces.com/api/coding/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://tokenhub.tencentmaas.com/plan/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://qianfan.baidubce.com/v2/tokenplan/personal", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.modelarts-maas.com/plan/v2", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://openrouter.ai/api/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.siliconflow.cn/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://aihubmix.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.302.ai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://ai-gateway.vercel.sh/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://opencode.ai/zen/v1", ProviderAuthMode.NONE),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://api.groq.com/openai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://integrate.api.nvidia.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://api-inference.modelscope.cn/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "http://127.0.0.1:11434/v1", ProviderAuthMode.NONE),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "http://127.0.0.1:1234/v1", ProviderAuthMode.NONE),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.openai.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://generativelanguage.googleapis.com/v1beta/openai", ProviderAuthMode.X_GOOG_API_KEY),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.deepseek.com/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.x.ai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.moonshot.cn/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.moonshot.ai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.moonshot.ai/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.kimi.com/coding/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.kimi.com/coding", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://open.bigmodel.cn/api/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://open.bigmodel.cn/api/coding/paas/v4", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.z.ai/api/paas/v4", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.z.ai/api/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.z.ai/api/coding/paas/v4", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.minimaxi.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.minimax.io/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.minimax.io/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://ark.cn-beijing.volces.com/api/coding/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://ark.cn-beijing.volces.com/api/coding", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://ark.cn-beijing.volces.com/api/plan/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://ark.cn-beijing.volces.com/api/plan/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://ark.cn-beijing.volces.com/api/plan", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://ark.cn-beijing.volces.com/api/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://ark.cn-beijing.volces.com/api/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://token-plan.cn-beijing.maas.aliyuncs.com/apps/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://token-plan.maas.qianwenaiapi.com/compatible-mode/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://token-plan.maas.qianwenaiapi.com/apps/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://dashscope.aliyuncs.com/compatible-mode/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://dashscope.aliyuncs.com/apps/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://dashscope-intl.aliyuncs.com/apps/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://tokenhub.tencentmaas.com/plan/v3", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://tokenhub.tencentmaas.com/plan/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://tokenhub.tencentmaas.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://tokenhub.tencentmaas.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://tokenhub.tencentmaas.com", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://tokenhub-intl.tencentmaas.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://tokenhub-intl.tencentmaas.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://tokenhub-intl.tencentmaas.com", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://qianfan.baidubce.com/v2/tokenplan/personal", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://qianfan.baidubce.com/anthropic/tokenplan/personal", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://qianfan.baidubce.com/v2/tokenplan/team", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://qianfan.baidubce.com/v2/tokenplan/team", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://qianfan.baidubce.com/anthropic/tokenplan/team", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://qianfan.baidubce.com/v2", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_RESPONSES, "https://qianfan.baidubce.com/v2", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://qianfan.baidubce.com/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.modelarts-maas.com/plan/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.modelarts-maas.com/openai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.modelarts-maas.com/anthropic", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://openrouter.ai/api", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.siliconflow.com/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://aihubmix.com", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://api.302.ai", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://ai-gateway.vercel.sh/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://ai-gateway.vercel.sh", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://opencode.ai/zen/v1", ProviderAuthMode.NONE),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "https://opencode.ai/zen", ProviderAuthMode.NONE),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api.groq.com/openai/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.OPENAI_CHAT, "https://api-inference.modelscope.cn/v1", ProviderAuthMode.BEARER),
    ProviderEndpointHint(ProviderProtocol.ANTHROPIC_MESSAGES, "http://127.0.0.1:11434", ProviderAuthMode.NONE),
)

/** Match the parsed host and path, never a provider name embedded in another host. */
fun suggestProtocolForUrl(rawUrl: String): ProviderProtocol? {
    val uri = runCatching { URI(validateProviderBaseUrl(rawUrl)) }.getOrNull() ?: return null
    val path = uri.rawPath.orEmpty().trimEnd('/').lowercase()
    return when {
        path.endsWith("/chat/completions") -> ProviderProtocol.OPENAI_CHAT
        path.endsWith("/responses") -> ProviderProtocol.OPENAI_RESPONSES
        path.endsWith("/messages") || Regex("(?:^|/)anthropic(?:/|$)").containsMatchIn(path) -> ProviderProtocol.ANTHROPIC_MESSAGES
        generationEndpoint.containsMatchIn(path) -> ProviderProtocol.GOOGLE_GEMINI
        "compatible-mode" in path -> ProviderProtocol.OPENAI_CHAT
        uri.host.equals("generativelanguage.googleapis.com", true) ->
            if (path.endsWith("/openai")) ProviderProtocol.OPENAI_CHAT else ProviderProtocol.GOOGLE_GEMINI
        path.isEmpty() -> knownEndpoints.firstOrNull { hint ->
            uri.host.equals(hint.address.host, true) && uri.port == hint.address.port
        }?.protocol
        else -> knownEndpoints.mapNotNull { hint ->
            val prefix = hint.address.rawPath.orEmpty().trimEnd('/').lowercase()
            if (uri.host.equals(hint.address.host, true) && uri.port == hint.address.port &&
                (path == prefix || path.startsWith("$prefix/"))) hint.protocol to prefix.length else null
        }.maxByOrNull { it.second }?.first
    }
}

/** Accept an origin, API root, model-list URL or complete generation endpoint. */
fun normalizeProviderEndpoint(rawUrl: String, protocol: ProviderProtocol): String {
    val uri = URI(validateProviderBaseUrl(rawUrl))
    var path = uri.rawPath.orEmpty().trimEnd('/')
    if (path.isEmpty()) {
        path = knownEndpoints.firstOrNull { hint ->
            hint.protocol == protocol && uri.host.equals(hint.address.host, true) && uri.port == hint.address.port
        }?.address?.rawPath.orEmpty()
        if (path.isEmpty()) path = if (protocol == ProviderProtocol.GOOGLE_GEMINI) "/v1beta" else "/v1"
    }
    return "${uri.scheme}://${uri.rawAuthority}$path"
}

fun providerEndpointPreview(rawUrl: String, protocol: ProviderProtocol, preserveBase: Boolean = false): String {
    val base = runCatching { if (preserveBase) validateProviderBaseUrl(rawUrl) else normalizeProviderEndpoint(rawUrl, protocol) }.getOrNull() ?: return ""
    val path = URI(base).rawPath.orEmpty()
    val root = generationEndpoint.replace(base, "").let { completionEndpoint.replace(it, "") }
    val suffix = when (protocol) {
        ProviderProtocol.OPENAI_CHAT -> "/chat/completions"
        ProviderProtocol.OPENAI_RESPONSES -> "/responses"
        ProviderProtocol.ANTHROPIC_MESSAGES -> if (root.endsWith("/v1") || path.endsWith("/messages")) "/messages" else "/v1/messages"
        ProviderProtocol.GOOGLE_GEMINI -> "/models/{model}:streamGenerateContent"
    }
    return "POST $root$suffix"
}

fun suggestedProviderAuth(rawUrl: String, protocol: ProviderProtocol): ProviderAuthMode {
    val uri = runCatching { URI(validateProviderBaseUrl(rawUrl)) }.getOrNull() ?: return protocol.defaultAuth
    return knownEndpoints.firstOrNull { hint ->
        hint.protocol == protocol && uri.host.equals(hint.address.host, true) && uri.port == hint.address.port
    }?.authMode ?: protocol.defaultAuth
}

fun CustomProvider.normalizedEndpoints(previous: CustomProvider? = null): CustomProvider {
    fun unchanged(address: String, oldAddress: String?) = oldAddress != null && address.trim().trimEnd('/') == oldAddress.trim().trimEnd('/')
    fun optional(address: String, kind: ProviderProtocol, oldAddress: String?) = when {
        address.isBlank() -> ""
        unchanged(address, oldAddress) -> validateProviderBaseUrl(address)
        else -> normalizeProviderEndpoint(address, kind)
    }
    return copy(
        baseUrl = if (customProtocolId.startsWith("plugin:") || customProtocolId.startsWith(CUSTOM_PROTOCOL_PREFIX) || unchanged(baseUrl, previous?.baseUrl)) validateProviderBaseUrl(baseUrl) else normalizeProviderEndpoint(baseUrl, protocol),
        chatUrl = optional(chatUrl, ProviderProtocol.OPENAI_CHAT, previous?.chatUrl),
        responsesUrl = optional(responsesUrl, ProviderProtocol.OPENAI_RESPONSES, previous?.responsesUrl),
        anthropicUrl = optional(anthropicUrl, ProviderProtocol.ANTHROPIC_MESSAGES, previous?.anthropicUrl),
        geminiUrl = optional(geminiUrl, ProviderProtocol.GOOGLE_GEMINI, previous?.geminiUrl),
        customProtocolEndpoints = customProtocolEndpoints.mapValues { (_, v) -> validateProviderBaseUrl(v) },
    )
}
