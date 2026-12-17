package com.galiais.agent

import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.magpie.MAGPIE_GATEWAY_KEY
import com.galiais.agent.engine.magpie.MAGPIE_GATEWAY_PORT
import com.galiais.agent.engine.magpie.MAGPIE_AUTO_RESTART_BACKOFF_MS
import com.galiais.agent.engine.magpie.MAGPIE_MAX_AUTO_RESTARTS
import com.galiais.agent.engine.magpie.MAGPIE_MAX_PORT_ATTEMPTS
import com.galiais.agent.engine.magpie.MAGPIE_PROVIDER_ID
import com.galiais.agent.engine.magpie.MAGPIE_WATCHDOG_FAIL_THRESHOLD
import com.galiais.agent.engine.magpie.MAGPIE_WEB_PORT
import com.galiais.agent.engine.magpie.MagpiePhase
import com.galiais.agent.engine.magpie.MagpieState
import com.galiais.agent.engine.magpie.magpieAutoRestartBackoffMs
import com.galiais.agent.engine.magpie.generateMagpieWebKey
import com.galiais.agent.engine.magpie.isValidMagpieWebKey
import com.galiais.agent.engine.magpie.magpieAbiSupported
import com.galiais.agent.engine.magpie.magpieGatewayBaseUrl
import com.galiais.agent.engine.magpie.magpieHealthUrl
import com.galiais.agent.engine.magpie.magpieProvider
import com.galiais.agent.engine.magpie.magpieWebKeyAccepted
import com.galiais.agent.engine.magpie.magpieWebUrl
import com.galiais.agent.engine.magpie.parseMagpieModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class MagpieIntegrationTest {

    @Test
    fun generatedWebKeysSatisfyMagpieConstraints() {
        val key = generateMagpieWebKey(SecureRandom(byteArrayOf(1, 2, 3, 4)))
        assertEquals(32, key.length)
        assertTrue(isValidMagpieWebKey(key))
        assertTrue(key.all { it.isLetterOrDigit() || it in "-_." })
        assertTrue(isValidMagpieWebKey(generateMagpieWebKey()))
    }

    @Test
    fun webKeyRejectsShortOrUnsafeValues() {
        assertFalse(isValidMagpieWebKey("short"))
        assertFalse(isValidMagpieWebKey("valid-length-but-with space"))
        assertFalse(isValidMagpieWebKey(""))
        assertTrue(isValidMagpieWebKey("0123456789abcdef"))
    }

    @Test
    fun loopbackUrlsMatchMagpieDefaults() {
        assertEquals("http://127.0.0.1:3425/v1", magpieGatewayBaseUrl())
        assertEquals("http://127.0.0.1:3425/api/hello", magpieHealthUrl())
        assertEquals("http://127.0.0.1:$MAGPIE_WEB_PORT/?k=abcdef0123456789", magpieWebUrl("abcdef0123456789"))
    }

    @Test
    fun builtInProviderUsesOpenAiChatBearerAgainstLoopback() {
        val provider = magpieProvider(models = listOf("claude/claude-sonnet-5"))
        assertEquals(MAGPIE_PROVIDER_ID, provider.id)
        assertEquals(ProviderProtocol.OPENAI_CHAT, provider.protocol)
        assertEquals(ProviderAuthMode.BEARER, provider.authMode)
        assertEquals("http://127.0.0.1:3425/v1", provider.baseUrl)
        assertEquals(listOf("claude/claude-sonnet-5"), provider.models)
        assertTrue(provider.enabled)
        assertEquals("magpie", MAGPIE_GATEWAY_KEY)
    }

    @Test
    fun modelsParseFromOpenAiAndBareShapes() {
        val openAi = """{"object":"list","data":[{"id":"magpie/claude"},{"id":"gpt-5.2"},{"id":"magpie/claude"}]}"""
        assertEquals(listOf("magpie/claude", "gpt-5.2"), parseMagpieModels(openAi))
        assertEquals(listOf("a", "b"), parseMagpieModels("""["a", "b"]"""))
        assertEquals(listOf("x"), parseMagpieModels("""{"models":[{"name":"x"},{"id":""}]}"""))
        assertEquals(emptyList<String>(), parseMagpieModels("not-json"))
    }

    @Test
    fun embeddedBinaryOnlySupportsArm64Devices() {
        assertTrue(magpieAbiSupported(listOf("arm64-v8a", "armeabi-v7a")))
        assertFalse(magpieAbiSupported(listOf("x86_64", "arm64-v8a")))
        assertFalse(magpieAbiSupported(emptyList()))
    }

    @Test
    fun autoRestartBacksOffAndCapsAtTheLastTier() {
        assertEquals(5_000L, magpieAutoRestartBackoffMs(0))
        assertEquals(15_000L, magpieAutoRestartBackoffMs(1))
        assertEquals(30_000L, magpieAutoRestartBackoffMs(2))
        assertEquals(60_000L, magpieAutoRestartBackoffMs(3))
        // 超出退避表后固定最后一档，不再无限增长。
        assertEquals(60_000L, magpieAutoRestartBackoffMs(4))
        assertEquals(60_000L, magpieAutoRestartBackoffMs(99))
        // 负数夹到第一档。
        assertEquals(5_000L, magpieAutoRestartBackoffMs(-1))
    }

    @Test
    fun watchdogRequiresPersistentFailuresAndBoundsRestarts() {
        // 单次探测失败不应重启：阈值至少为 2，避免瞬时抖动导致反复拉起。
        assertTrue(MAGPIE_WATCHDOG_FAIL_THRESHOLD >= 2)
        // 自动重启有上限，避免环境损坏时无限重启。
        assertTrue(MAGPIE_MAX_AUTO_RESTARTS in 1..20)
        assertTrue(MAGPIE_AUTO_RESTART_BACKOFF_MS.isNotEmpty())
        // 退避单调不减。
        assertTrue(MAGPIE_AUTO_RESTART_BACKOFF_MS.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun occupiedPortsMakeTheGatewayAndWebUrlsFollowTheActualPorts() {
        // 默认端口。
        val base = MagpieState()
        assertEquals(MAGPIE_GATEWAY_PORT, base.gatewayPort)
        assertEquals(MAGPIE_WEB_PORT, base.webPort)
        assertEquals("http://127.0.0.1:3425/v1", base.gatewayBaseUrl)
        assertEquals("", base.webUrl)

        // 端口被占用后顺延：地址与网页链接都要跟着实际端口走。
        val moved = MagpieState(phase = MagpiePhase.RUNNING, webKey = "k".repeat(16), gatewayPort = 3426, webPort = 3431)
        assertEquals("http://127.0.0.1:3426/v1", moved.gatewayBaseUrl)
        assertEquals("http://127.0.0.1:3431/?k=${"k".repeat(16)}", moved.webUrl)
        // 顺延次数有上限，避免无限试端口。
        assertTrue(MAGPIE_MAX_PORT_ATTEMPTS in 1..50)
    }

    @Test
    fun webKeyIsOnlyAcceptedOnTheRedirectThatSwapsTheCookie() {
        // magpie 只在带对密钥时回 303（换 cookie 并跳转到去密钥地址）。
        assertTrue(magpieWebKeyAccepted(303))
        assertFalse(magpieWebKeyAccepted(200))
        assertFalse(magpieWebKeyAccepted(401))
        assertFalse(magpieWebKeyAccepted(404))
    }
}
