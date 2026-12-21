package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

const val CUSTOM_PROTOCOL_PREFIX = "custom:"

val CUSTOM_BASE_PROTOCOL_OPTIONS = listOf(
    "openai_chat" to "OpenAI Chat 兼容适配",
    "openai_responses" to "OpenAI Responses 适配",
    "anthropic_messages" to "Anthropic Messages 适配",
    "google_gemini" to "Google Gemini 适配",
    "raw_passthrough" to "原始 JSON 透传（按 JSONPath 提取）",
)

val CUSTOM_HTTP_METHODS = setOf("POST", "GET", "PUT")

private val SAFE_CUSTOM_PROTOCOL_ID = Regex("^[a-z0-9][a-z0-9_-]{1,47}$")

/** 内置完整标准协议接口目录项（供服务商中心「协议接口」页签展示各标准协议的完整端点集合）。 */
@Immutable
data class BuiltinProtocolDescriptor(
    val protocol: ProviderProtocol,
    val title: String,
    val summary: String,
    val endpoints: List<Pair<String, String>>,
    val capabilities: List<String>,
)

val BUILTIN_PROTOCOL_CATALOG: List<BuiltinProtocolDescriptor> = listOf(
    BuiltinProtocolDescriptor(
        protocol = ProviderProtocol.OPENAI_RESPONSES,
        title = "OpenAI Responses API",
        summary = "Codex 原生直连，Claude / Antigravity 自动双向转换",
        endpoints = listOf(
            "POST" to "/v1/responses",
            "POST" to "/v1/responses/compact",
            "GET" to "/v1/models",
        ),
        capabilities = listOf("流式 SSE", "多模态", "工具调用", "思考深度"),
    ),
    BuiltinProtocolDescriptor(
        protocol = ProviderProtocol.OPENAI_CHAT,
        title = "OpenAI Chat Completions",
        summary = "标准 OpenAI 兼容协议族，覆盖对话、补全、嵌入、重排与内容审核完整接口",
        endpoints = listOf(
            "POST" to "/v1/chat/completions",
            "POST" to "/v1/completions",
            "POST" to "/v1/embeddings",
            "POST" to "/v1/rerank",
            "POST" to "/v1/moderations",
            "GET" to "/v1/models",
        ),
        capabilities = listOf("流式 SSE", "多模态", "工具调用", "JSON Schema", "Rerank / Embeddings"),
    ),
    BuiltinProtocolDescriptor(
        protocol = ProviderProtocol.ANTHROPIC_MESSAGES,
        title = "Anthropic Messages API",
        summary = "Claude Code 原生直连，支持 Prompt Cache、Token 计数与 Extended Thinking",
        endpoints = listOf(
            "POST" to "/v1/messages",
            "POST" to "/v1/messages/count_tokens",
            "GET" to "/v1/models",
        ),
        capabilities = listOf("流式 SSE", "多模态", "工具调用", "思考签名"),
    ),
    BuiltinProtocolDescriptor(
        protocol = ProviderProtocol.GOOGLE_GEMINI,
        title = "Google Gemini API",
        summary = "Antigravity 原生直连，支持流式生成、非流式生成、上下文缓存与思维签名",
        endpoints = listOf(
            "POST" to "/v1beta/models/{model}:streamGenerateContent",
            "POST" to "/v1beta/models/{model}:generateContent",
            "POST" to "/v1beta/models/{model}:countTokens",
            "GET" to "/v1beta/models",
        ),
        capabilities = listOf("流式 SSE", "多模态", "工具调用", "上下文缓存"),
    ),
)

/**
 * 用户可自行添加与管理的自定义服务商协议接口定义。
 * 网关按 `custom:<id>` 路由并应用鉴权头、默认请求头、子端点映射、请求模板合并与 JSONPath 响应提取。
 */
@Immutable
data class CustomProtocolSpec(
    val id: String,
    val name: String,
    val shortLabel: String = "",
    val description: String = "",
    val baseProtocol: String = ProviderProtocol.OPENAI_CHAT.id,
    val endpointPath: String = "/v1/chat/completions",
    val modelsPath: String = "/v1/models",
    val healthPath: String = "/health",
    val httpMethod: String = "POST",
    val defaultAuth: ProviderAuthMode = ProviderAuthMode.BEARER,
    val customAuthHeader: String = "",
    val defaultHeaders: Map<String, String> = emptyMap(),
    val extraEndpoints: Map<String, String> = emptyMap(),
    val requestTemplateJson: String = "",
    val responseTextPath: String = "",
    val supportsStreaming: Boolean = true,
    val supportsVision: Boolean = true,
    val isDecisionProtocol: Boolean = false,
) {
    val wireId: String get() = "$CUSTOM_PROTOCOL_PREFIX$id"

    fun displayBadge(): String = shortLabel.ifBlank { name }.take(14)

    fun previewEndpoint(rawBaseUrl: String): String {
        val base = rawBaseUrl.trim().trimEnd('/')
        val path = normalizeEndpointPath(endpointPath)
        val method = httpMethod.uppercase()
        return if (base.isEmpty()) "$method $path" else "$method $base$path"
    }

    fun validated(): CustomProtocolSpec {
        val cleanId = sanitizeCustomProtocolSlug(id)
        require(SAFE_CUSTOM_PROTOCOL_ID.matches(cleanId)) {
            "协议标识需由 2-48 位小写字母、数字、下划线或连字符组成（如 custom_rest）"
        }
        val cleanName = name.trim().take(48)
        require(cleanName.isNotEmpty()) { "请填写协议接口名称" }
        val cleanBase = baseProtocol.trim().lowercase().takeIf { b -> CUSTOM_BASE_PROTOCOL_OPTIONS.any { it.first == b } }
            ?: ProviderProtocol.OPENAI_CHAT.id
        val cleanMethod = httpMethod.trim().uppercase().takeIf { it in CUSTOM_HTTP_METHODS } ?: "POST"
        val cleanPath = normalizeEndpointPath(endpointPath)
        val cleanModelsPath = modelsPath.trim().let { if (it.isEmpty()) "" else normalizeEndpointPath(it) }
        val cleanHealthPath = healthPath.trim().let { if (it.isEmpty()) "" else normalizeEndpointPath(it) }
        val cleanAuthHeader = customAuthHeader.trim().take(64)
        require(!cleanAuthHeader.any { it == '\r' || it == '\n' || it.isWhitespace() }) { "自定义认证请求头名称不能含空白或换行" }
        val cleanTemplate = requestTemplateJson.trim()
        if (cleanTemplate.isNotEmpty()) {
            val parsed = runCatching { JSONObject(cleanTemplate) }.getOrNull()
            require(parsed != null) { "默认请求模板必须是合法 JSON 对象" }
        }
        val cleanHeaders = linkedMapOf<String, String>()
        defaultHeaders.forEach { (k, v) ->
            val ck = k.trim()
            if (ck.isNotEmpty() && !ck.any { it == '\r' || it == '\n' }) {
                cleanHeaders[ck] = v.trim().replace("\r", "").replace("\n", "")
            }
        }
        val cleanExtras = linkedMapOf<String, String>()
        extraEndpoints.forEach { (k, v) ->
            val ck = k.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "")
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) {
                cleanExtras[ck] = normalizeEndpointPath(cv)
            }
        }
        return copy(
            id = cleanId,
            name = cleanName,
            shortLabel = shortLabel.trim().take(16).ifEmpty { cleanName.take(12) },
            description = description.trim().take(200),
            baseProtocol = cleanBase,
            endpointPath = cleanPath,
            modelsPath = cleanModelsPath,
            healthPath = cleanHealthPath,
            httpMethod = cleanMethod,
            customAuthHeader = cleanAuthHeader,
            defaultHeaders = cleanHeaders,
            extraEndpoints = cleanExtras,
            requestTemplateJson = cleanTemplate,
            responseTextPath = responseTextPath.trim().take(128),
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("wireId", wireId)
        .put("name", name)
        .put("shortLabel", shortLabel)
        .put("description", description)
        .put("baseProtocol", baseProtocol)
        .put("endpointPath", endpointPath)
        .put("modelsPath", modelsPath)
        .put("healthPath", healthPath)
        .put("httpMethod", httpMethod)
        .put("defaultAuth", defaultAuth.id)
        .put("customAuthHeader", customAuthHeader)
        .put("defaultHeaders", JSONObject(defaultHeaders))
        .put("extraEndpoints", JSONObject(extraEndpoints))
        .put("requestTemplateJson", requestTemplateJson)
        .put("responseTextPath", responseTextPath)
        .put("supportsStreaming", supportsStreaming)
        .put("supportsVision", supportsVision)
        .put("isDecisionProtocol", isDecisionProtocol)

    companion object {
        fun fromJson(obj: JSONObject): CustomProtocolSpec {
            val headers = linkedMapOf<String, String>()
            obj.optJSONObject("defaultHeaders")?.let { h ->
                h.keys().forEach { k -> headers[k] = h.optString(k) }
            }
            val extras = linkedMapOf<String, String>()
            obj.optJSONObject("extraEndpoints")?.let { e ->
                e.keys().forEach { k -> extras[k] = e.optString(k) }
            }
            return CustomProtocolSpec(
                id = obj.optString("id").trim().removePrefix(CUSTOM_PROTOCOL_PREFIX),
                name = obj.optString("name").trim().ifEmpty { obj.optString("id").trim() },
                shortLabel = obj.optString("shortLabel", "").trim(),
                description = obj.optString("description", "").trim(),
                baseProtocol = obj.optString("baseProtocol", ProviderProtocol.OPENAI_CHAT.id).trim(),
                endpointPath = obj.optString("endpointPath", "/v1/chat/completions").trim(),
                modelsPath = obj.optString("modelsPath", "/v1/models").trim(),
                healthPath = obj.optString("healthPath", "/health").trim(),
                httpMethod = obj.optString("httpMethod", "POST").trim(),
                defaultAuth = ProviderAuthMode.of(obj.optString("defaultAuth", "bearer")),
                customAuthHeader = obj.optString("customAuthHeader", "").trim(),
                defaultHeaders = headers,
                extraEndpoints = extras,
                requestTemplateJson = obj.optString("requestTemplateJson", "").trim(),
                responseTextPath = obj.optString("responseTextPath", "").trim(),
                supportsStreaming = obj.optBoolean("supportsStreaming", true),
                supportsVision = obj.optBoolean("supportsVision", true),
                isDecisionProtocol = obj.optBoolean("isDecisionProtocol", false),
            ).validated()
        }
    }
}

fun sanitizeCustomProtocolSlug(raw: String): String = raw
    .trim()
    .removePrefix(CUSTOM_PROTOCOL_PREFIX)
    .lowercase()
    .replace(Regex("[^a-z0-9_-]+"), "_")
    .trim('_')
    .take(48)

fun normalizeEndpointPath(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return "/"
    if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
    return if (t.startsWith("/")) t else "/$t"
}

/** 通用自定义协议模板，帮助用户一键按需创建私有网关、重排或多端点 REST 协议接口。 */
val CUSTOM_PROTOCOL_PRESETS: List<CustomProtocolSpec> = listOf(
    CustomProtocolSpec(
        id = "private_openai",
        name = "私有路径 OpenAI 网关",
        shortLabel = "私有Chat",
        description = "自定义路径与鉴权头的 OpenAI Chat 兼容接口（适合企业网关或内网中转）",
        baseProtocol = ProviderProtocol.OPENAI_CHAT.id,
        endpointPath = "/api/v1/chat/completions",
        modelsPath = "/api/v1/models",
        healthPath = "/health",
        httpMethod = "POST",
        defaultAuth = ProviderAuthMode.BEARER,
        supportsStreaming = true,
        supportsVision = true,
        isDecisionProtocol = false,
    ),
    CustomProtocolSpec(
        id = "rerank_rest",
        name = "Rerank / 评分 REST 接口",
        shortLabel = "Rerank",
        description = "原始 JSON POST 透传并通过 JSONPath 提取结果（适合重排、评分或分类服务）",
        baseProtocol = "raw_passthrough",
        endpointPath = "/v1/rerank",
        modelsPath = "/v1/models",
        healthPath = "/health",
        httpMethod = "POST",
        defaultAuth = ProviderAuthMode.BEARER,
        responseTextPath = "results[0].document",
        supportsStreaming = false,
        supportsVision = false,
        isDecisionProtocol = false,
    ),
    CustomProtocolSpec(
        id = "custom_multi_rest",
        name = "自定义多端点 REST 协议",
        shortLabel = "多端点JSON",
        description = "自由定义主路径与多个命名子端点映射、默认请求模板与自定义认证请求头",
        baseProtocol = "raw_passthrough",
        endpointPath = "/v1/infer",
        modelsPath = "/v1/models",
        healthPath = "/health",
        httpMethod = "POST",
        defaultAuth = ProviderAuthMode.BEARER,
        extraEndpoints = linkedMapOf(
            "infer" to "/v1/infer",
            "route" to "/v1/route",
            "guard" to "/v1/guard",
            "batch" to "/v1/batch",
        ),
        supportsStreaming = false,
        supportsVision = true,
        isDecisionProtocol = true,
    ),
)

fun encodeCustomProtocolsJson(list: List<CustomProtocolSpec>): String =
    JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()

fun decodeCustomProtocolsJson(raw: String?): List<CustomProtocolSpec> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        JSONArray(raw).objects().mapNotNull { runCatching { CustomProtocolSpec.fromJson(it) }.getOrNull() }
            .distinctBy { it.id }
    }.getOrDefault(emptyList())
}

fun AppSettings.saveCustomProtocol(spec: CustomProtocolSpec) {
    val clean = spec.validated()
    val current = state.value.customProtocols
    val idx = current.indexOfFirst { it.id == clean.id }
    val next = if (idx >= 0) current.toMutableList().apply { this[idx] = clean } else current + clean
    setCustomProtocols(next)
}

fun AppSettings.deleteCustomProtocol(id: String) {
    val cleanId = sanitizeCustomProtocolSlug(id)
    setCustomProtocols(state.value.customProtocols.filterNot { it.id == cleanId })
}
