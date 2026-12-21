package com.galiais.agent.engine

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.runtime.Immutable

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 桌面端扫码 / 链接解析结果（手机 -> 电脑桌面端）。
 */
@Immutable
sealed class ParsedRemoteQr {
    data class UpsertEndpoint(
        val label: String,
        val endpoint: RemoteEndpointConfig,
    ) : ParsedRemoteQr()

    @Immutable
    data class OpenWeb(
        val engine: String,
        val label: String,
        val webUrl: String,
        val detail: String,
    ) : ParsedRemoteQr()

    @Immutable
    data class PcAgentHint(
        val label: String,
        val detail: String,
        val raw: String,
    ) : ParsedRemoteQr()
}

/**
 * 纯 Kotlin 桌面端二维码 / URL / 配对信息解析器（与 runtime/remote-desktop-discovery.mjs 规则完全一致）。
 * 支持离线即时解析与单元测试，无需往返 Node 运行时。
 */
object RemoteQrParser {
    private val claudeCodePathRegex = Regex("""/code/((?:cse|session)_[A-Za-z0-9_-]+)/?""")
    private val claudeQuerySessionRegex = Regex("""(?:cse|session)_[A-Za-z0-9_-]+""")
    private val bareClaudeSessionRegex = Regex("""^((?:cse|session)_[A-Za-z0-9_-]{8,})$""")
    internal fun splitCodexAddress(text: String): Pair<String, String> {
        val raw = text.trim()
        val uri = runCatching { URI(raw) }.getOrNull()
        require(uri != null && uri.scheme?.lowercase() in setOf("ws", "wss") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)) { "请填写不含账号密码的 ws 或 wss 地址" }
        val secrets = mutableSetOf<String>()
        fun isCredential(part: String): Boolean {
            val key = URLDecoder.decode(part.substringBefore('='), "UTF-8").lowercase()
            if (key != "token" && key != "auth") return false
            val token = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8").trim()
            if (token.isNotEmpty()) secrets.add(token)
            return true
        }
        val kept = uri.rawQuery?.split('&')?.filterNot(::isCredential)?.joinToString("&").orEmpty()
        require(uri.rawFragment.isNullOrEmpty() || uri.rawFragment.split('&').all(::isCredential)) { "WebSocket 地址不能包含其他片段" }
        require(secrets.size <= 1) { "连接地址包含多个不同令牌" }
        return (raw.substringBefore('#').substringBefore('?') + if (kept.isBlank()) "" else "?$kept") to secrets.firstOrNull().orEmpty()
    }

    fun computeDesktopHostShortFingerprint(pubKey: String): String {
        val trimmed = pubKey.trim()
        require(trimmed.isNotEmpty()) { "公钥内容为空" }
        val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return hex.chunked(4).joinToString("-")
    }

    fun officialWebService(raw: String): String? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in setOf(-1, 443)) return null
        val host = uri.host?.lowercase() ?: return null
        if (!uri.rawAuthority.equals(host, true) && !uri.rawAuthority.equals("$host:443", true)) return null
        val path = uri.rawPath.orEmpty()
        if (!Regex("""(?:/[A-Za-z0-9._~-]*)*""").matches(path) || path.split('/').any { it == "." || it == ".." }) return null
        return when {
            host == "claude.ai" && (path == "/code" || path.startsWith("/code/")) -> "claude"
            host in setOf("chatgpt.com", "www.chatgpt.com") && (path == "/codex" || path.startsWith("/codex/")) -> "codex"
            host == "antigravity.google.com" && (
                path in setOf("", "/", "/pair", "/pair/", "/remote", "/remote/") ||
                    path.startsWith("/remote/") ||
                    path.startsWith("/r/")
                ) -> "antigravity"
            else -> null
        }
    }

    private fun codexPairing(code: String): ParsedRemoteQr.OpenWeb {
        require(code.matches(Regex("[A-Za-z0-9._~+/=-]{1,2048}"))) { "Codex 配对码无效" }
        val encoded = java.net.URLEncoder.encode(code, "UTF-8").replace("%7E", "~")
        return ParsedRemoteQr.OpenWeb(
            engine = "codex", label = "配对 ChatGPT 设备",
            webUrl = "https://chatgpt.com/codex/pair?pairing_code=$encoded",
            detail = "此码仅限官方 ChatGPT 应用配对，网页登录无法回传。应用内对话请用 WebSocket 或 SSH 直连。",
        )
    }

    data class CodexDirectAuth(val token: String, val sha256: String)

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun generateCodexDirectAuth(): CodexDirectAuth {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        return CodexDirectAuth(token = token, sha256 = sha256Hex(token))
    }

    fun extractWsPort(rawUrl: String, defaultPort: Int = 4500): Int {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return defaultPort
        return uri.port.takeIf { it in 1..65535 } ?: defaultPort
    }

    fun codexLanCommand(port: Int, tokenSha256: String): String =
        "codex app-server --listen ws://0.0.0.0:$port --ws-auth capability-token --ws-token-sha256 $tokenSha256"

    fun codexUsbCommand(port: Int = 4500): String =
        "adb reverse tcp:$port tcp:$port && codex app-server --listen ws://127.0.0.1:$port"

    fun parse(rawInput: String): ParsedRemoteQr {
        val raw = rawInput.trim()
        require(raw.isNotEmpty()) { "二维码内容为空" }

        // 1. JSON 格式（PurrCat 远端端点 / DesktopHost / PC Agent）
        if (raw.startsWith("{") && raw.endsWith("}")) {
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            if (obj != null) {
                if (obj.has("pairingCode")) {
                    if (obj.has("expiresAt") && !obj.isNull("expiresAt")) {
                        val expires = obj.optLong("expiresAt", 0)
                        val now = System.currentTimeMillis()
                        require(expires > if (expires < 1_000_000_000_000L) now / 1000 else now) { "Codex 配对码已过期，请在电脑上重新生成" }
                    }
                    return codexPairing(obj.opt("pairingCode") as? String ?: error("Codex 配对码无效"))
                }
                val transport = obj.optString("transport").trim()
                if (transport in setOf("usb", "lan", "ssh", "relay", "public") &&
                    obj.optString("token").isNotBlank() &&
                    obj.optString("kind").isBlank()
                ) {
                    return ParsedRemoteQr.PcAgentHint(
                        label = "$APP_NAME 电脑操控配对码",
                        detail = "这是电脑配对信息，请在「设置 → 电脑操控」中导入。",
                        raw = raw,
                    )
                }
                val kindId = obj.optString("kind").trim().ifBlank { inferKindFromJson(obj) }
                val kind = RemoteEndpointKind.of(kindId)
                if (kind != null) {
                    val pubKey = obj.optString("desktopHostPubKey").ifBlank {
                        obj.optString("pubKey").ifBlank { obj.optString("publicKey") }
                    }.trim()
                    val fp = if (pubKey.isNotBlank()) computeDesktopHostShortFingerprint(pubKey) else ""
                    val token = obj.optString("bearerToken").ifBlank { obj.optString("token") }.trim()
                    val address = obj.optString("url").trim()
                    val ws = if (kind == RemoteEndpointKind.CODEX_WS) splitCodexAddress(address) else null
                    require(ws?.second.isNullOrBlank() || token.isBlank() || ws.second == token) { "地址与输入的令牌不一致" }
                    val name = obj.optString("name").ifBlank {
                        obj.optString("title").ifBlank {
                            obj.optString("sshHost").ifBlank {
                                ws?.let { URI(it.first).host } ?: kind.label
                            }
                        }
                    }.trim().take(80)
                    return ParsedRemoteQr.UpsertEndpoint(
                        label = name,
                        endpoint = RemoteEndpointConfig(
                            engine = kind.engine,
                            kind = kind,
                            name = name,
                            url = ws?.first ?: address,
                            socketPath = obj.optString("socketPath").trim(),
                            sshHost = obj.optString("sshHost").ifBlank { obj.optString("host") }.trim(),
                            sshUser = obj.optString("sshUser").ifBlank { obj.optString("user") }.trim(),
                            sshPort = if (kind.ssh) {
                                val rawPort = when {
                                    obj.has("sshPort") && !obj.isNull("sshPort") -> obj.optString("sshPort").trim()
                                    obj.has("port") && !obj.isNull("port") -> obj.optString("port").trim()
                                    else -> "22"
                                }
                                rawPort.toIntOrNull()?.takeIf { it in 1..65535 }
                                    ?: throw IllegalArgumentException("SSH 端口无效")
                            } else 22,
                            remoteCwd = obj.optString("remoteCwd").ifBlank { obj.optString("cwd") }.trim(),
                            remoteBinary = obj.optString("remoteBinary").trim(),
                            sessionId = obj.optString("sessionId").trim(),
                            bearerToken = token.ifBlank { ws?.second.orEmpty() },
                            accountAuth = obj.optBoolean("accountAuth", token.isBlank() && kind == RemoteEndpointKind.CLAUDE_CCR),
                            desktopHostPubKey = pubKey,
                            desktopHostFingerprint = fp,
                            localOnlyGuard = true,
                        ),
                    )
                }
            }
        }

        // 2. PEM 公钥（Antigravity DesktopHost）
        if (raw.contains("BEGIN PUBLIC KEY")) {
            val fp = computeDesktopHostShortFingerprint(raw)
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Antigravity DesktopHost · $fp",
                endpoint = RemoteEndpointConfig(
                    engine = "antigravity",
                    kind = RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST,
                    name = "DesktopHost ${fp.take(9)}",
                    desktopHostPubKey = raw,
                    desktopHostFingerprint = fp,
                    localOnlyGuard = true,
                ),
            )
        }

        // 3. Claude Code Remote Control URL 或 cse_* / session_* ID
        val service = officialWebService(raw)
        val claudeSid = if (service == "claude") {
            val uri = URI(raw)
            val query = parseQueryParams(uri.rawQuery)
            claudeCodePathRegex.matchEntire(uri.rawPath)?.groupValues?.getOrNull(1)
                ?: (query["session"] ?: query["session_id"])?.takeIf { claudeQuerySessionRegex.matches(it) }
        } else bareClaudeSessionRegex.matchEntire(raw)?.groupValues?.getOrNull(1)
        if (!claudeSid.isNullOrBlank()) {
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Claude 桌面会话 · ${claudeSid.take(14)}",
                endpoint = RemoteEndpointConfig(
                    engine = "claude",
                    kind = RemoteEndpointKind.CLAUDE_CCR,
                    name = "Claude 桌面 · ${claudeSid.takeLast(6)}",
                    url = "https://api.anthropic.com",
                    sessionId = claudeSid,
                    accountAuth = true,
                    webUrl = "https://claude.ai/code/$claudeSid",
                    localOnlyGuard = true,
                ),
            )
        }

        // 4. Codex WebSocket URL (ws:// | wss://，支持 ?token= / #token=)
        if (raw.startsWith("ws://", ignoreCase = true) || raw.startsWith("wss://", ignoreCase = true)) {
            val (cleanUrl, bearerToken) = splitCodexAddress(raw)
            val uri = URI(cleanUrl)
            val hostLabel = buildString {
                append(uri.host ?: cleanUrl)
                if (uri.port > 0) append(":${uri.port}")
            }
            return ParsedRemoteQr.UpsertEndpoint(
                label = "Codex 桌面 · $hostLabel",
                endpoint = RemoteEndpointConfig(
                    engine = "codex",
                    kind = RemoteEndpointKind.CODEX_WS,
                    name = "Codex 桌面 · $hostLabel",
                    url = cleanUrl,
                    bearerToken = bearerToken,
                    localOnlyGuard = true,
                ),
            )
        }

        // 5. SSH URI (ssh://user@host:port/path?engine=codex|claude|antigravity)
        if (raw.startsWith("ssh://", ignoreCase = true)) {
            val uri = runCatching { URI(raw) }.getOrNull() ?: error("SSH 地址无效")
            require(uri.userInfo?.contains(':') != true) { "请勿在 SSH 地址中填写密码" }
            val host = uri.host?.trim().orEmpty()
            require(host.isNotEmpty()) { "SSH 链接缺少主机地址" }
            val queryParams = parseQueryParams(uri.rawQuery)
            val eng = queryParams["engine"]?.lowercase() ?: "codex"
            require(eng in setOf("codex", "claude", "antigravity")) { "SSH 链接指定的引擎不受支持" }
            require(uri.port == -1 || uri.port in 1..65535) { "SSH 端口无效" }
            val kind = when (eng) {
                "claude" -> RemoteEndpointKind.CLAUDE_SSH
                "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH
                else -> RemoteEndpointKind.CODEX_SSH
            }
            val user = uri.userInfo?.substringBefore(':')?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
            val port = uri.port.takeIf { it in 1..65535 } ?: 22
            val cwd = uri.path?.trim()?.takeIf { it.isNotBlank() && it != "/" }.orEmpty()
            val prefix = when (eng) {
                "claude" -> "Claude"
                "antigravity" -> "Antigravity"
                else -> "Codex"
            }
            return ParsedRemoteQr.UpsertEndpoint(
                label = "$prefix SSH · $host",
                endpoint = RemoteEndpointConfig(
                    engine = eng,
                    kind = kind,
                    name = "$prefix · $host",
                    sshHost = host,
                    sshUser = user,
                    sshPort = port,
                    remoteCwd = cwd,
                    localOnlyGuard = true,
                ),
            )
        }

        // 6. Antigravity Remote Control / DesktopHost URL
        if (service == "antigravity" || raw.substringBefore("?").equals("antigravity://pair", true)) {
            val uri = runCatching { URI(raw) }.getOrNull()
            val queryParams = parseQueryParams(uri?.rawQuery)
            val pubKey = (queryParams["pubkey"] ?: queryParams["public_key"] ?: "").trim()
            val inst = (queryParams["instance"] ?: queryParams["name"] ?: "").trim()
            val name = if (inst.isNotBlank()) "Antigravity · $inst" else "Antigravity 桌面端"
            if (pubKey.isNotBlank()) {
                val fp = computeDesktopHostShortFingerprint(pubKey)
                return ParsedRemoteQr.UpsertEndpoint(
                    label = "$name · $fp",
                    endpoint = RemoteEndpointConfig(
                        engine = "antigravity",
                        kind = RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST,
                        name = name,
                        desktopHostPubKey = pubKey,
                        desktopHostFingerprint = fp,
                        webUrl = if (service == "antigravity") raw else "https://antigravity.google.com",
                        localOnlyGuard = true,
                    ),
                )
            }
            return ParsedRemoteQr.OpenWeb(
                engine = "antigravity",
                label = name,
                webUrl = if (service == "antigravity") raw else "https://antigravity.google.com",
                detail = "已识别 Antigravity 远控链接，可直接在浏览器中以同 Google 账号打开并控制电脑端。",
            )
        }

        // 7. ChatGPT Codex 远控链接
        if (service == "codex") {
            val uri = URI(raw)
            if (uri.rawPath.trimEnd('/') == "/codex/pair") {
                require(uri.rawFragment == null && !uri.rawQuery.orEmpty().contains('&')) { "Codex 配对链接无效" }
                return codexPairing(parseQueryParams(uri.rawQuery)["pairing_code"].orEmpty())
            }
            return ParsedRemoteQr.OpenWeb(
                engine = "codex",
                label = "ChatGPT Codex 远控",
                webUrl = raw,
                detail = "请在 ChatGPT 中选择已配对的电脑。",
            )
        }

        // 8. 通用 claude.ai/code 链接
        if (service == "claude") {
            return ParsedRemoteQr.OpenWeb(
                engine = "claude",
                label = "Claude Code 远控页",
                webUrl = raw,
                detail = "链接未指定会话，请打开链接或刷新同账号桌面。",
            )
        }

        throw IllegalArgumentException("无法识别二维码。支持 Claude 远控链接、Codex WebSocket、SSH URI、Antigravity 链接或公钥及 JSON 配置")
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val k = runCatching { URLDecoder.decode(part.substring(0, eq), "UTF-8") }.getOrDefault(part.substring(0, eq))
            val v = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrDefault(part.substring(eq + 1))
            k to v
        }.toMap()
    }

    private fun inferKindFromJson(obj: JSONObject): String {
        val eng = obj.optString("engine").trim().lowercase()
        if (obj.optString("desktopHostPubKey").isNotBlank() ||
            obj.optString("pubKey").isNotBlank() ||
            obj.optString("publicKey").isNotBlank()
        ) return RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST.id
        val sid = obj.optString("sessionId").trim()
        if (sid.startsWith("cse_", ignoreCase = true) || sid.startsWith("session_", ignoreCase = true)) {
            return RemoteEndpointKind.CLAUDE_CCR.id
        }
        val url = obj.optString("url").trim()
        if (url.startsWith("ws://", ignoreCase = true) || url.startsWith("wss://", ignoreCase = true)) {
            return RemoteEndpointKind.CODEX_WS.id
        }
        if (obj.optString("socketPath").isNotBlank()) return RemoteEndpointKind.CODEX_DAEMON.id
        if (obj.optString("sshHost").isNotBlank() || obj.optString("host").isNotBlank()) {
            return when (eng) {
                "claude" -> RemoteEndpointKind.CLAUDE_SSH.id
                "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH.id
                else -> RemoteEndpointKind.CODEX_SSH.id
            }
        }
        return ""
    }
}
