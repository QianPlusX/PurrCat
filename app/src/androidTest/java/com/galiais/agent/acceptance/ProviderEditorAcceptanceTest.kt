package com.galiais.agent.acceptance

import android.view.View
import android.view.autofill.AutofillManager
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.ProviderEditorDialog
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ProviderEditorAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()
    private val saved = AtomicReference<CustomProvider?>()
    private val app get() = compose.activity.application as GaliaisApplication

    @After fun cleanup() {
        compose.runOnUiThread { compose.activity.getSystemService(AutofillManager::class.java)?.cancel() }
        saved.get()?.let { app.settings.deleteProvider(it.id) }
    }

    @Test fun bareHostAutomaticallySelectsAnthropicAndItsAuthentication() {
        show()
        compose.onNodeWithText("自动识别").assertIsDisplayed()
        fill("服务商名称", "Provider device test")
        fill("服务商地址", "api.anthropic.com")
        fill("API Key", "device-test-key")
        save()
        val provider = saved.get()!!
        assertTrue(provider.autoDetectProtocol)
        assertEquals(ProviderProtocol.ANTHROPIC_MESSAGES, provider.protocol)
        assertEquals("https://api.anthropic.com/v1", provider.baseUrl)
        assertEquals(ProviderAuthMode.X_API_KEY, provider.authMode)
        assertEquals("device-test-key", app.settings.providerApiKey(provider.id))
    }

    @Test fun pastedCompletionEndpointTakesPriorityOverTheKnownHost() {
        show()
        fill("服务商名称", "Provider endpoint test")
        fill("服务商地址", "https://api.openai.com/v1/chat/completions")
        save()
        val provider = saved.get()!!
        assertTrue(provider.autoDetectProtocol)
        assertEquals(ProviderProtocol.OPENAI_CHAT, provider.protocol)
        assertEquals("https://api.openai.com/v1/chat/completions", provider.baseUrl)
        assertEquals("POST ${provider.baseUrl}", provider.protocol.resolvedEndpointPreview(provider.baseUrl))
    }

    @Test fun editingALegacyProviderKeepsItsExplicitProtocol() {
        val initial = CustomProvider("device-provider-manual", "Manual provider", ProviderProtocol.OPENAI_CHAT,
            "https://relay.example/v1", ProviderAuthMode.BEARER, listOf("custom-model"))
        show(initial)
        compose.onNodeWithText("服务商地址").performScrollTo().performTextReplacement("api.openai.com")
        save()
        val provider = saved.get()!!
        assertFalse(provider.autoDetectProtocol)
        assertEquals(ProviderProtocol.OPENAI_CHAT, provider.protocol)
        assertEquals("https://api.openai.com/v1", provider.baseUrl)
        assertEquals(listOf("custom-model"), provider.models)
    }

    @Test fun renamingALegacyProviderKeepsItsVersionlessEndpoint() {
        val initial = CustomProvider("device-provider-versionless", "Legacy provider", ProviderProtocol.OPENAI_CHAT,
            "https://relay.example", ProviderAuthMode.BEARER, listOf("custom-model"))
        show(initial)
        compose.onNodeWithText("服务商名称").performScrollTo().performTextReplacement("Renamed provider")
        compose.onNodeWithText("POST https://relay.example/chat/completions").performScrollTo().assertIsDisplayed()
        save()
        assertEquals(initial.baseUrl, saved.get()!!.baseUrl)
        assertEquals(initial.baseUrl, app.settings.state.value.providers.single { it.id == initial.id }.baseUrl)
    }

    @Test fun requestParametersPersistWithNonStreamingAndProtocolOverrides() {
        show()
        fill("服务商名称", "Request parameters")
        fill("服务商地址", "api.openai.com")
        compose.onNodeWithText("请求参数").performScrollTo().performClick()
        compose.onNodeWithText("非流式").performScrollTo().performClick()
        fill("采样温度", "0.4")
        fill("最大输出 Token 数", "8192")
        fill("停止序列 JSON", "[\"END\"]")
        compose.onNodeWithText("协议参数 JSON").performScrollTo().performClick()
        fill("Responses 参数 JSON", "{\"text\":{\"verbosity\":\"low\"}}")
        save()
        val options = app.settings.state.value.providers.single { it.id == saved.get()!!.id }.requestOptions
        assertEquals("non_stream", options.streamMode)
        val json = options.toJson()
        assertEquals(0.4, json.getJSONObject("parameters").getDouble("temperature"), 0.0)
        assertEquals(8192, json.getJSONObject("parameters").getInt("maxOutputTokens"))
        assertEquals("END", json.getJSONObject("parameters").getJSONArray("stop").getString(0))
        assertEquals("low", json.getJSONObject("overrides").getJSONObject("openai_responses").getJSONObject("text").getString("verbosity"))
    }

    @Test fun existingParametersCanBeClearedAndSwitchedToStreaming() {
        val options = ProviderRequestOptions.fromFields("non_stream", mapOf("temperature" to "0.8"), emptyMap())
        show(CustomProvider("device-parameters", "Parameters", ProviderProtocol.OPENAI_CHAT,
            "https://relay.example/v1", ProviderAuthMode.BEARER, listOf("test-model"), requestOptions = options))
        compose.onNodeWithText("流式", substring = false).performScrollTo().performClick()
        compose.onNodeWithText("采样温度").performScrollTo().performTextClearance()
        save()
        assertEquals("stream", saved.get()!!.requestOptions.streamMode)
        assertFalse(saved.get()!!.requestOptions.toJson().getJSONObject("parameters").has("temperature"))
    }

    @Test fun invalidParametersCannotBeSaved() {
        show()
        fill("服务商名称", "Invalid parameters")
        fill("服务商地址", "api.openai.com")
        compose.onNodeWithText("请求参数").performScrollTo().performClick()
        fill("采样温度", "3")
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        assertNull(saved.get())
        compose.onNodeWithText("采样温度").performScrollTo().performTextReplacement("0.5")
        save()
    }

    private fun show(initial: CustomProvider? = null) {
        // System password-save dialogs must not interrupt the isolated UI test activity.
        compose.runOnUiThread {
            compose.activity.window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            compose.activity.getSystemService(AutofillManager::class.java)?.cancel()
        }
        compose.setContent {
            GaliaisTheme(dark = false) {
                ProviderEditorDialog(app, initial, onDismiss = {}, onSaved = { saved.set(it) })
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("服务商名称").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun fill(label: String, value: String) {
        compose.onNodeWithText(label).performScrollTo().performTextInput(value)
    }

    private fun save() {
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.waitUntil(5000) { saved.get() != null }
    }
}
