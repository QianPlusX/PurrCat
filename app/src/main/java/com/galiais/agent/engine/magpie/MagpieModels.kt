package com.galiais.agent.engine.magpie

import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** magpie 内置网关端口：3425 供 Agent 调用，3430 是网页控制台。 */
const val MAGPIE_GATEWAY_PORT = 3425
const val MAGPIE_WEB_PORT = 3430

/** magpie 网关对 loopback 客户端使用的固定密钥。 */
const val MAGPIE_GATEWAY_KEY = "magpie"

const val MAGPIE_PROVIDER_ID = "magpie"
const val MAGPIE_PROVIDER_NAME = "magpie"

/** 内置二进制在 APK assets 与 guest 根系统中的位置。 */
const val MAGPIE_BINARY_ASSET = "magpie/magpie-linux-arm64"
const val MAGPIE_GUEST_DIR = "/opt/magpie"
const val MAGPIE_GUEST_BIN = "$MAGPIE_GUEST_DIR/magpie"

/** 内置 magpie 只有 arm64-v8a 构建，x86_64 设备无法执行。 */
const val MAGPIE_SUPPORTED_ABI = "arm64-v8a"

/** magpie 网页密钥约束：16 个以上 [A-Za-z0-9._~-]。 */
private val MAGPIE_WEB_KEY_PATTERN = Regex("^[A-Za-z0-9._~-]{16,}$")

fun magpieAbiSupported(abis: List<String>): Boolean = abis.firstOrNull() == MAGPIE_SUPPORTED_ABI

fun magpieGatewayRootUrl(port: Int = MAGPIE_GATEWAY_PORT): String = "http://127.0.0.1:$port"

fun magpieGatewayBaseUrl(port: Int = MAGPIE_GATEWAY_PORT): String = "${magpieGatewayRootUrl(port)}/v1"

fun magpieHealthUrl(port: Int = MAGPIE_GATEWAY_PORT): String = "${magpieGatewayRootUrl(port)}/api/hello"

fun magpieWebUrl(key: String, port: Int = MAGPIE_WEB_PORT): String = "http://127.0.0.1:$port/?k=$key"

/**
 * 网页控制台只有对带正确密钥的链接回 303（换 cookie 并重定向到去密钥地址）才算接受了该密钥；
 * 401 等其余状态都说明当前 3430 上的 magpie 不是用本机这份密钥启动的实例。
 */
fun magpieWebKeyAccepted(statusCode: Int): Boolean = statusCode == 303

fun isValidMagpieWebKey(key: String): Boolean = MAGPIE_WEB_KEY_PATTERN.matches(key)

/** 生成符合 magpie 约束的网页访问密钥（默认 32 字符）。 */
fun generateMagpieWebKey(random: SecureRandom = SecureRandom(), length: Int = 32): String {
    require(length >= 16) { "magpie 网页密钥至少需要 16 个字符" }
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    val bytes = ByteArray(length)
    random.nextBytes(bytes)
    val builder = StringBuilder(length)
    bytes.forEach { byte -> builder.append(alphabet[(byte.toInt() and 0xff) % alphabet.length]) }
    return builder.toString()
}

/** 内置 magpie 服务商：OpenAI Chat 兼容网关，走 Bearer 认证。 */
fun magpieProvider(
    models: List<String> = emptyList(),
    baseUrl: String = magpieGatewayBaseUrl(),
): CustomProvider = CustomProvider(
    id = MAGPIE_PROVIDER_ID,
    name = MAGPIE_PROVIDER_NAME,
    protocol = ProviderProtocol.OPENAI_CHAT,
    baseUrl = baseUrl,
    authMode = ProviderAuthMode.BEARER,
    models = models,
    enabled = true,
)

/**
 * 解析 `GET /v1/models` 的返回：支持 OpenAI 的 `data` 数组、`models` 数组和裸数组；
 * 元素可以是字符串或带 `id`/`name` 的对象。
 */
fun parseMagpieModels(payload: String): List<String> {
    val trimmed = payload.trim()
    if (trimmed.isEmpty()) return emptyList()
    val array = runCatching {
        when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> JSONObject(trimmed).let { root ->
                root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
            }
        }
    }.getOrElse { JSONArray() }
    val result = LinkedHashSet<String>()
    for (index in 0 until array.length()) {
        val item = array.opt(index)
        val id = when (item) {
            is String -> item
            is JSONObject -> item.optString("id").ifBlank { item.optString("name") }
            else -> ""
        }.trim()
        if (id.isNotEmpty()) result += id
    }
    return result.toList()
}

/** 运行期探活间隔；每轮向网关 /api/hello 发一次请求。 */
const val MAGPIE_WATCHDOG_INTERVAL_MS = 30_000L

/** 连续多少次探活失败才判定断开并重启，避免瞬时抖动误重启。 */
const val MAGPIE_WATCHDOG_FAIL_THRESHOLD = 2

/** 自动重启的次数上限；超出后停在 ERROR 等用户手动重试。 */
const val MAGPIE_MAX_AUTO_RESTARTS = 5

/** 端口被占用时最多顺延几组端口（3425+0..N / 3430+0..N）。 */
const val MAGPIE_MAX_PORT_ATTEMPTS = 10

/** 自动重启的指数退避：5s、15s、30s、60s，之后固定 60s。 */
val MAGPIE_AUTO_RESTART_BACKOFF_MS = listOf(5_000L, 15_000L, 30_000L, 60_000L)

/** 第 [attempt] 次（从 0 起）自动重启应等待的毫秒数，超出退避表后取最后一档。 */
fun magpieAutoRestartBackoffMs(attempt: Int): Long =
    MAGPIE_AUTO_RESTART_BACKOFF_MS[attempt.coerceIn(0, MAGPIE_AUTO_RESTART_BACKOFF_MS.lastIndex)]

enum class MagpiePhase { STOPPED, INSTALLING, STARTING, RUNNING, ERROR }

@Immutable
data class MagpieState(
    val phase: MagpiePhase = MagpiePhase.STOPPED,
    val message: String = "magpie 未启动",
    val webKey: String = "",
    val runtimeReady: Boolean = false,
    val providerReady: Boolean = false,
    val log: List<String> = emptyList(),
    val lastError: String? = null,
    /** 实际使用的网关端口：默认端口被占用时自动顺延。 */
    val gatewayPort: Int = MAGPIE_GATEWAY_PORT,
    /** 实际使用的网页控制台端口：默认端口被占用时自动顺延。 */
    val webPort: Int = MAGPIE_WEB_PORT,
) {
    val running: Boolean get() = phase == MagpiePhase.RUNNING
    val busy: Boolean get() = phase == MagpiePhase.INSTALLING || phase == MagpiePhase.STARTING
    val webUrl: String get() = if (webKey.isEmpty()) "" else magpieWebUrl(webKey, webPort)
    val gatewayBaseUrl: String get() = magpieGatewayBaseUrl(gatewayPort)
}
