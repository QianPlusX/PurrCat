package com.galiais.agent

import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.parseModelCatalogCapabilities
import org.junit.Assert.*
import org.junit.Test

class ProviderModelCapabilityTest {
    @Test fun searchKeyBelongsToOneVendorAndEndpoint() {
        fun key(api: String, url: String = "") = com.galiais.agent.engine.webSearchKeyId(api, url)
        assertNotEquals(key("tavily"), key("brave"))
        val a = key("tavily", "https://EXAMPLE.com:443/api/")
        assertEquals(a, key("tavily", "https://example.com/api"))
        for (url in listOf("", "https://example.com:9443/api", "http://example.com/api", "https://other.example/api", "https://example.com/other")) {
            assertNotEquals(a, key("tavily", url))
        }
        assertTrue(runCatching { key("tavily", "https://x@example.com/api") }.isFailure)
    }

    private fun provider() = CustomProvider(
        "cap", "Capabilities", ProviderProtocol.OPENAI_CHAT, "https://example.com/v1",
        ProviderAuthMode.NONE, listOf("claude-sonnet-4-6", "unknown-model"),
    )

    @Test fun explicitCapabilitiesSurviveSerializationAndMergeWithInference() {
        val configured = provider().copy(
            modelCapabilities = mapOf(
                "claude-sonnet-4-6" to ModelCapability(contextWindow = 200_000, maxOutputTokens = 64_000, inputTypes = listOf("text", "image")),
            ),
        )
        val restored = CustomProvider.fromJson(configured.toMetadataJson(), hasApiKey = false)
        val claude = restored.capabilityFor("claude-sonnet-4-6")
        assertEquals(200_000L, claude.contextWindow)
        assertEquals(64_000L, claude.maxOutputTokens)
        assertEquals(listOf("text", "image"), claude.inputTypes)
        assertEquals(true, claude.supportsReasoning)

        val unknown = restored.capabilityFor("unknown-model")
        assertNull(unknown.contextWindow)
        assertEquals(listOf("text"), unknown.inputTypes)
    }

    @Test fun modelOptionExposesEditedCapabilities() {
        val option = provider().copy(
            modelCapabilities = mapOf("claude-sonnet-4-6" to ModelCapability(contextWindow = 123_456, maxOutputTokens = 7_890, inputTypes = listOf("text", "image"))),
        ).modelOption("claude-sonnet-4-6")
        assertEquals(123_456L, option.contextWindow)
        assertEquals(7_890L, option.maxOutputTokens)
        assertEquals(listOf("text", "image"), option.inputTypes)
    }

    @Test fun catalogCapabilitiesBeatInferenceAndExplicitEditsWin() {
        val catalog = listOf(ModelOption(
            "mystery-llm", "mystery-llm",
            contextWindow = 200_000, maxOutputTokens = 32_000, inputTypes = listOf("text", "image"),
        ))
        val base = provider().copy(models = listOf("mystery-llm"))
        val fromCatalog = base.modelOption("mystery-llm", catalog)
        assertEquals(200_000L, fromCatalog.contextWindow)
        assertEquals(32_000L, fromCatalog.maxOutputTokens)
        assertEquals(listOf("text", "image"), fromCatalog.inputTypes)

        val edited = base.copy(
            modelCapabilities = mapOf("mystery-llm" to ModelCapability(contextWindow = 100_000, inputTypes = listOf("text"))),
        ).modelOption("mystery-llm", catalog)
        assertEquals(100_000L, edited.contextWindow)
        assertEquals(32_000L, edited.maxOutputTokens)
        assertEquals(listOf("text"), edited.inputTypes)
    }

    @Test fun fetchedCatalogMetadataParsesIntoCapabilities() {
        val catalog = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "m1").put("contextWindow", 128_000).put("maxOutputTokens", 16_000)
                .put("inputTypes", org.json.JSONArray().put("text").put("image")).put("supportsReasoning", true))
        val parsed = parseModelCatalogCapabilities(catalog)
        assertEquals(128_000L, parsed.getValue("m1").contextWindow)
        assertEquals(16_000L, parsed.getValue("m1").maxOutputTokens)
        assertEquals(listOf("text", "image"), parsed.getValue("m1").inputTypes)
        assertEquals(true, parsed.getValue("m1").supportsReasoning)
    }

    @Test fun inputTypesAlwaysIncludeTextAndRejectUnknownKinds() {
        assertEquals(listOf("text", "image"), ModelCapability.normalizeInputTypes(listOf("IMAGE", "bogus")))
        assertEquals(listOf("text", "audio", "video"), ModelCapability.normalizeInputTypes(listOf("audio", "video")))
        assertTrue(ModelCapability.normalizeInputTypes(listOf("bogus")).isEmpty())
    }
}
