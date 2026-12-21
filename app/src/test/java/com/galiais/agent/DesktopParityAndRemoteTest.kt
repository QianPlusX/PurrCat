package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationOptions
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.sessionTarget
import com.galiais.agent.engine.DesktopDiscoverySnapshot
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.buildCodexGuardianAssessmentEvent
import com.galiais.agent.engine.formatClaudeCacheBreakReason
import com.galiais.agent.engine.formatClaudeCompactResultNotice
import com.galiais.agent.engine.formatClaudeRateLimitEventNotice
import com.galiais.agent.engine.formatClaudeRefusalNoFallbackNotice
import com.galiais.agent.engine.formatCodexAuthRecoveryNotice
import com.galiais.agent.engine.formatCodexAutoApprovalStartedFocus
import com.galiais.agent.engine.formatCodexHookCompletedNotice
import com.galiais.agent.engine.inferModelContextWindow
import com.galiais.agent.engine.parseCodexHookCompleted
import com.galiais.agent.engine.parseRecommendedLabel
import com.galiais.agent.engine.mobile.MobileUiTreeDiff
import com.galiais.agent.engine.mobile.MobileUseLogic
import com.galiais.agent.engine.mobile.UiTreeNode
import com.galiais.agent.ui.describeToolCall
import com.galiais.agent.ui.isHighRiskApprovalRequest
import com.galiais.agent.ui.isNativeSubagentToolCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopParityAndRemoteTest {
    @Test
    fun desktopSessionEntryRequiresVerifiedRunnableTarget() {
        for (kind in RemoteEndpointKind.entries) {
            val ep = RemoteEndpointConfig("desk", kind.engine, kind, "Work")
            val state = com.galiais.agent.engine.RemoteConnectionsState(listOf(ep), mapOf(kind.engine to ep.id))
            assertEquals(ep.takeIf { kind.executable }, state.activeEndpointFor(kind.engine))
            assertNull(state.copy(verified = false).activeEndpointFor(kind.engine))
            assertNull(state.copy(tampered = true).activeEndpointFor(kind.engine))
            assertNull(state.copy(loadError = "offline").activeEndpointFor(kind.engine))
            assertNull(state.copy(activeByEngine = emptyMap()).activeEndpointFor(kind.engine))
        }
    }

    @Test
    fun desktopSessionsRestoreOnlyTheirOwnDeviceAndDirectory() {
        val ep = RemoteEndpointConfig("desk", "codex", RemoteEndpointKind.CODEX_WS, "Work",
            url = "ws://localhost", bearerToken = "never-store", updatedAt = 91)
        val key = ConversationKey(EngineKind.CODEX, "thread")
        val local = ConversationState(ConversationSummary(key, "test", "", "/phone", 1))
        val target = ep.sessionTarget("""C:\Dev\Test""")
        assertTrue(target.matches(ep))
        assertFalse(target.matches(ep.copy(updatedAt = 92)))
        assertFalse(target.matches(ep.copy(id = "other")))
        val stored = ConversationOptions.from(local.copy(desktop = target)).toJson()
        assertFalse(stored.toString().contains("never-store"))
        assertEquals(target, ConversationOptions.fromJson(stored).applyTo(local).desktop)
        stored.remove("desktop")
        assertNull(ConversationOptions.fromJson(stored).applyTo(local).desktop)
        assertEquals("", ep.sessionTarget().cwd)
        val ssh = RemoteEndpointConfig("agy", "antigravity", RemoteEndpointKind.ANTIGRAVITY_SSH, "PC")
        for (dir in listOf("", "project", "/tmp\nanything")) assertTrue(runCatching { ssh.sessionTarget(dir) }.isFailure)
        assertEquals("/srv/only-on-pc", ssh.sessionTarget(" /srv/only-on-pc ").cwd)
        val cloud = RemoteEndpointConfig("cc", "claude", RemoteEndpointKind.CLAUDE_CCR, "Claude")
        assertEquals("", cloud.sessionTarget("/phone").cwd)
    }

    @Test
    fun codexPairingRecognizesOfficialQrAndRejectsInvalidOrExpiredCodes() {
        val url = "https://chatgpt.com/codex/pair?pairing_code=cli.abc_123"
        val json = """{"pairingCode":"cli.abc_123","manualPairingCode":"ABCD-EFGH","environmentId":"env_1","expiresAt":4102444800}"""
        val pair = RemoteQrParser.parse(json) as ParsedRemoteQr.OpenWeb
        assertEquals(url, pair.webUrl)
        assertEquals(pair, RemoteQrParser.parse(url))
        assertFalse(pair.label.contains("cli.abc_123") || pair.detail.contains("cli.abc_123"))
        listOf(json.replace("4102444800", "1"), "$url&pairing_code=x", "$url&redirect=https://example.org",
            "$url#fragment", url.replace("chatgpt.com", "chatgpt.com.example.org"), "https://chatgpt.com/codex/pair").forEach { bad ->
            assertTrue(runCatching { RemoteQrParser.parse(bad) }.isFailure)
        }
    }

    @Test
    fun desktopSwitchRevertsBusyAndFailedRestartsWithoutClaimingRecovery() = kotlinx.coroutines.runBlocking {
        val writes = mutableListOf<String>()
        var calls = 0
        suspend fun switch(reload: () -> JSONObject) {
            com.galiais.agent.engine.switchDesktopRoute("codex", "old", "new",
                write = { target, expected -> writes += "$expected->$target" },
                reload = { calls++; reload() })
        }
        val busy = runCatching { switch { JSONObject().put("busy", true) } }.exceptionOrNull()
        assertTrue(busy?.message.orEmpty().contains("正在处理任务"))
        assertEquals(1, calls)
        assertEquals(listOf("old->new", "new->old"), writes)
        writes.clear()
        calls = 0
        val failed = runCatching {
            switch { if (calls == 1) error("offline") else JSONObject().put("info", JSONObject()) }
        }.exceptionOrNull()
        assertTrue(failed?.message.orEmpty().contains("已恢复原连接"))
        assertEquals(2, calls)
        assertEquals(listOf("old->new", "new->old"), writes)
        val lost = runCatching { switch { error("offline") } }.exceptionOrNull()
        assertTrue(lost?.message.orEmpty().contains("无法确认"))
        writes.clear()
        for (engine in listOf("claude", "antigravity")) {
            com.galiais.agent.engine.switchDesktopRoute(engine, "", "desktop",
                write = { target, _ -> writes += target }, reload = { error("Unexpected Codex restart") })
        }
        assertEquals(listOf("desktop", "desktop"), writes)
    }

    @Test
    fun desktopDraftSeparatesAccountAuthAndRetainsExplicitEdits() {
        val cfg = RemoteEndpointConfig(id = "home", engine = "claude", kind = RemoteEndpointKind.CLAUDE_CCR,
            name = "Home", sessionId = "cse_hello", accountAuth = true, updatedAt = 123L)
        assertEquals("https://api.anthropic.com", cfg.validated().url)
        assertTrue(runCatching { cfg.copy(url = "https://example.invalid").validated() }.isFailure)
        assertTrue(runCatching { cfg.copy(sessionId = "bad").validated() }.isFailure)
        val ssh = cfg.copy(kind = RemoteEndpointKind.CLAUDE_SSH, sshHost = "devbox", accountAuth = false)
        val changes = ssh.validated().toUpsertJson()
        assertEquals(123L, changes.getLong("expectedUpdatedAt"))
        assertEquals("", changes.getString("remoteCwd"))
        assertFalse(changes.has("bearerToken"))
        assertTrue(runCatching { ssh.copy(sshPort = 0).validated() }.isFailure)
        assertTrue(runCatching { ssh.copy(sshHost = "a b").validated() }.isFailure)
        assertFalse(RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST.executable)
        assertFalse(RemoteEndpointKind.ANTIGRAVITY_REMOTE_CONTROL.executable)
    }

    @Test
    fun desktopLinksKeepRoutingAndExtractSecretsWithoutChangingTheRequest() {
        val raw = "wss://pc.example/a%2Fb/?channel=x%26y&auth=pair%2Bkey&channel=z&flag"
        val direct = (RemoteQrParser.parse(raw) as ParsedRemoteQr.UpsertEndpoint).endpoint
        val wrapped = (RemoteQrParser.parse(JSONObject().put("kind", "codex_ws").put("url", raw).toString())
            as ParsedRemoteQr.UpsertEndpoint).endpoint
        for (ep in listOf(direct, wrapped)) {
            assertEquals("wss://pc.example/a%2Fb/?channel=x%26y&channel=z&flag", ep.url)
            assertEquals("pair+key", ep.bearerToken)
            assertFalse(ep.name.contains("pair"))
        }
        for (bad in listOf("wss://user:pass@pc.test", "ws://pc.test:99999", "ssh://user@pc.test:99999",
            "ws://pc.test?auth=a&token=b", "ssh://user@pc.test?engine=unknown")) {
            assertTrue(runCatching { RemoteQrParser.parse(bad) }.isFailure)
        }
    }

    @Test
    fun mobileUiTreeDiffComputesIncrementalDeltaAndFallsBackOnAppSwitch() {
        val diff = MobileUiTreeDiff()
        val base = listOf(
            UiTreeNode(index = 0, text = "Title", resourceId = "title", className = "android.widget.TextView", left = 0, top = 0, right = 400, bottom = 80),
            UiTreeNode(index = 1, text = "[REDACTED_PASSWORD]", resourceId = "pwd", className = "android.widget.EditText", left = 0, top = 90, right = 400, bottom = 150, editable = true, isPassword = true),
            UiTreeNode(index = 2, text = "Status: Idle", resourceId = "status", className = "android.widget.TextView", left = 0, top = 160, right = 400, bottom = 220),
            UiTreeNode(index = 3, text = "Submit", resourceId = "btn", className = "android.widget.Button", left = 0, top = 240, right = 400, bottom = 310, clickable = true),
            UiTreeNode(index = 4, text = "Help", resourceId = "help", className = "android.widget.TextView", left = 0, top = 320, right = 400, bottom = 380),
        )
        val first = diff.diffOrFull("com.demo.app", base)
        assertEquals("full", first.getString("mode"))
        assertEquals(1, first.getInt("passwordNodesRedacted"))

        val updated = base.map { if (it.index == 2) it.copy(text = "Status: Running") else it }
        val second = diff.diffOrFull("com.demo.app", updated)
        assertEquals("diff", second.getString("mode"))
        assertEquals(1, second.getJSONArray("changed").length())
        assertEquals(4, second.getInt("unchangedCount"))
        assertTrue(second.getInt("savedBytes") > 0)

        val switched = diff.diffOrFull("com.other.app", updated)
        assertEquals("full", switched.getString("mode"))
        assertEquals("no_baseline", switched.getString("fallbackReason"))
    }

    @Test
    fun mobileHardDenyBlocksPasswordManagersAndAllowsNormalApps() {
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.agilebits.onepassword"))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.x8bit.bitwarden"))
        assertTrue(MobileUseLogic.isHardDeniedPackage("com.android.systemui.keyguard"))
        assertFalse(MobileUseLogic.isHardDeniedPackage("com.android.chrome"))
    }

    @Test
    fun highRiskApprovalDwellTriggersForDangerousRequestsOnly() {
        val conv = ConversationKey(EngineKind.CLAUDE, "c1")
        assertTrue(isHighRiskApprovalRequest(PendingRequest.CommandApproval(EngineKind.CODEX, "r1", conv, "rm -rf tmp", "/tmp", null)))
        assertTrue(isHighRiskApprovalRequest(PendingRequest.FileApproval(EngineKind.CODEX, "r2", conv, null, emptyList())))
        assertTrue(isHighRiskApprovalRequest(PendingRequest.ToolApproval(EngineKind.CLAUDE, "r3", conv, "Bash", JSONObject(), null, emptyList())))
        assertFalse(isHighRiskApprovalRequest(PendingRequest.ToolApproval(EngineKind.CLAUDE, "r4", conv, "ExitPlanMode", JSONObject(), null, emptyList(), isExitPlanMode = true)))
    }

    @Test
    fun claudeAndCodexProtocolParityParsersHandleNewEvents() {
        val rlBlocked = formatClaudeRateLimitEventNotice(JSONObject("""{"rate_limit_info":{"status":"rejected","rate_limit_type":"five_hour","utilization":1.0}}"""))
        assertNotNull(rlBlocked)
        assertTrue(rlBlocked!!.second)
        assertTrue(rlBlocked.first.contains("5 小时窗口"))

        assertNull(formatClaudeRateLimitEventNotice(JSONObject("""{"rate_limit_info":{"status":"allowed"}}""")))
        assertTrue(formatClaudeCacheBreakReason("thinking_display_changed")!!.contains("思考展示模式"))
        assertTrue(formatClaudeCompactResultNotice(JSONObject("""{"status":"failed","error":"oom"}"""))!!.second)

        assertTrue(formatCodexAutoApprovalStartedFocus(JSONObject("""{"action":{"type":"commandExecution"}}""")).contains("commandExecution"))
        assertTrue(formatCodexAuthRecoveryNotice("account/authRecovery/failed", JSONObject("""{"reason":"expired"}"""))!!.second)
        assertTrue(formatCodexHookCompletedNotice(JSONObject("""{"hookName":"pre-commit","ok":false,"error":"lint failed"}"""))!!.second)
    }

    @Test
    fun remoteEndpointConfigRoundTripsAllThreeDesktopProtocols() {
        val ep = RemoteEndpointConfig(
            id = "ep-1",
            engine = "codex",
            kind = RemoteEndpointKind.CODEX_WS,
            name = "MacBook Codex",
            url = "ws://192.168.1.5:8765",
            accountAuth = true,
            machineName = "MacBook",
            webUrl = "https://chatgpt.com/codex",
            localOnlyGuard = true,
        )
        val parsed = RemoteEndpointConfig.fromJson(ep.toUpsertJson())
        assertNotNull(parsed)
        assertEquals(RemoteEndpointKind.CODEX_WS, parsed!!.kind)
        assertEquals("ws://192.168.1.5:8765", parsed.url)
        assertTrue(parsed.accountAuth)
        assertEquals("MacBook", parsed.machineName)
        assertEquals(RemoteEndpointKind.CLAUDE_CCR, RemoteEndpointKind.of("claude_ccr"))
        assertEquals(RemoteEndpointKind.ANTIGRAVITY_SSH, RemoteEndpointKind.of("antigravity_ssh"))
    }

    @Test
    fun remoteQrParserRecognizesDesktopQrFormatsAndSettingsSearchFindsDesktopConnect() {
        val claude = RemoteQrParser.parse("https://claude.ai/code/cse_desktop01") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.CLAUDE_CCR, claude.endpoint.kind)
        assertEquals("cse_desktop01", claude.endpoint.sessionId)
        assertTrue(claude.endpoint.accountAuth)

        val codex = RemoteQrParser.parse("wss://mac.lan:4500?token=secret-cap") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.CODEX_WS, codex.endpoint.kind)
        assertEquals("wss://mac.lan:4500", codex.endpoint.url)
        assertEquals("secret-cap", codex.endpoint.bearerToken)

        val ssh = RemoteQrParser.parse("ssh://dev@pc.local:2222/home/dev/repo?engine=antigravity") as ParsedRemoteQr.UpsertEndpoint
        assertEquals(RemoteEndpointKind.ANTIGRAVITY_SSH, ssh.endpoint.kind)
        assertEquals("dev", ssh.endpoint.sshUser)
        assertEquals(2222, ssh.endpoint.sshPort)
        assertEquals("/home/dev/repo", ssh.endpoint.remoteCwd)

        val agyWeb = RemoteQrParser.parse("https://antigravity.google.com/?instance=MyMac") as ParsedRemoteQr.OpenWeb
        assertEquals("antigravity", agyWeb.engine)

        val pcHint = RemoteQrParser.parse("""{"transport":"lan","address":"192.168.1.8","token":"tok"}""")
        assertTrue(pcHint is ParsedRemoteQr.PcAgentHint)

        val disc = EngineDiscoveryState.fromJson(
            "claude",
            JSONObject("""{"engine":"claude","loggedIn":true,"email":"a@b.com","items":[{"id":"cse_1","engine":"claude","kind":"claude_ccr","title":"PC","connectable":true}]}"""),
        )
        assertTrue(disc.loggedIn)
        assertEquals(1, disc.items.size)
        assertEquals("cse_1", DesktopDiscoverySnapshot(claude = disc).forEngine("claude").items.first().id)

        assertTrue(searchSettingsDestinations("扫码").any { it.route == "settings/remote" })
        assertTrue(searchSettingsDestinations("桌面").any { it.route == "settings/remote" })
    }

    @Test
    fun threeAgentProtocolAndUiParityFixesWorkEndToEnd() {
        // 1. Codex 0.174.0 Guardian snake_case enum normalization + timestamps + authRecovery + nested hook/completed
        val guardianEv = buildCodexGuardianAssessmentEvent(JSONObject("""{
            "reviewId": "rev-1",
            "status": "approved",
            "riskScore": 0.12,
            "riskLevel": "low",
            "startedAtMs": 1700000001000,
            "completedAtMs": 1700000002500,
            "reviewReason": "safe command",
            "action": {
                "type": "commandExecution",
                "source": "unifiedExec",
                "protocol": "socks5Tcp",
                "command": "ls"
            }
        }"""))
        assertEquals(1700000001000L, guardianEv.getLong("started_at_ms"))
        assertEquals(1700000002500L, guardianEv.getLong("completed_at_ms"))
        assertEquals("safe command", guardianEv.getString("review_reason"))
        val actionObj = guardianEv.getJSONObject("action")
        assertEquals("unified_exec", actionObj.getString("source"))
        assertEquals("socks5_tcp", actionObj.getString("protocol"))

        val authStart = formatCodexAuthRecoveryNotice("modelProvider/authRecoveryStarted", JSONObject("""{"providerId":"openai"}"""))
        assertNotNull(authStart)
        assertFalse(authStart!!.second)
        val authFail = formatCodexAuthRecoveryNotice("modelProvider/authRecoveryCompleted", JSONObject("""{"status":"failed","error":"invalid grant"}"""))
        assertNotNull(authFail)
        assertTrue(authFail!!.second)

        val hookDone = parseCodexHookCompleted(JSONObject("""{"run":{"id":"run-9","eventName":"PostToolUse","status":"failed","statusMessage":"lint failed"}}"""))
        assertNotNull(hookDone)
        assertEquals("run-9", hookDone!!.first)
        assertTrue(hookDone.third)

        // 2. Claude Code 2.1.336 rate_limit_event overage + group_pool + compact_result + refusal_no_fallback
        val claudeOverage = formatClaudeRateLimitEventNotice(JSONObject("""{
            "rate_limit_info": {
                "status": "allowed",
                "overageStatus": "allowed_warning",
                "overageResetsAt": 1760000000,
                "limitScope": "group_pool",
                "rateLimitType": "five_hour"
            }
        }"""))
        assertNotNull(claudeOverage)
        assertFalse(claudeOverage!!.second)
        assertTrue(claudeOverage.first.contains("团队共享配额池"))

        val claudeCompactFail = formatClaudeCompactResultNotice(JSONObject("""{"compact_result":"failed","compact_error":"context locked"}"""))
        assertNotNull(claudeCompactFail)
        assertTrue(claudeCompactFail!!.second)
        assertTrue(claudeCompactFail.first.contains("context locked"))

        val refusal = formatClaudeRefusalNoFallbackNotice(JSONObject("""{"api_refusal_category":"policy","api_refusal_explanation":"blocked by policy","original_model":"claude-opus-4-6"}"""))
        assertTrue(refusal.contains("blocked by policy"))

        // 3. Context windows & parseRecommendedLabel precision
        assertEquals(500_000L, inferModelContextWindow("gpt-6.2-sol"))
        assertEquals(372_000L, inferModelContextWindow("gpt-daybreak-red-latest"))
        assertEquals(200_000L, inferModelContextWindow("fable"))
        assertEquals(1_000_000L, inferModelContextWindow("sonnet[1m]"))
        assertFalse(parseRecommendedLabel("这是我的推荐方案说明").second)
        val (cleanRec, isRec) = parseRecommendedLabel("Option A (Recommended)")
        assertTrue(isRec)
        assertEquals("Option A", cleanRec)

        // 4. Tool classification & swarm management filter
        assertEquals("加载工具", describeToolCall("ToolSearch", """{"query":"select:Read"}""").badge)
        assertEquals("子代理交接", describeToolCall("SubagentHandback", """{"summary":"done"}""").badge)
        val agySub = describeToolCall("invoke_subagent", """{"Role":"Codebase Researcher","TypeName":"research","Prompt":"inspect"}""")
        assertEquals("子代理", agySub.badge)
        assertEquals("Codebase Researcher", agySub.summary)

        assertFalse(isNativeSubagentToolCall(TimelineItem.ToolCall("t1", "swarm", """{"action":"status"}""", null, ItemStatus.COMPLETED)))
        assertTrue(isNativeSubagentToolCall(TimelineItem.ToolCall("t2", "swarm", """{"action":"add","name":"worker"}""", null, ItemStatus.RUNNING)))
    }

    @Test
    fun codexDisconnectReloadAccountPoolAndBrowserFallbackInvariants() {
        val repo = generateSequence(java.io.File(".").canonicalFile) { it.parentFile }
            .first { java.io.File(it, "app/build.gradle.kts").isFile }
        val codexSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/engine/CodexEngine.kt").readText()
        assertTrue("plugin/list 必须默认限制 marketplaceKinds 为 local，防止拉取 180MB 远程插件目录炸断 16MB 通道",
            codexSrc.contains("""jsonOf("marketplaceKinds" to JSONArray().put("local"))"""))

        val vmSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/VmRuntimeService.kt").readText()
        assertTrue("断连引擎重载必须使用 --stop-detached 忽略积压的旧通知重放，防止重载死锁",
            vmSrc.contains("ignoreStaleReplay = previous == null") && vmSrc.contains("--stop-detached"))

        val agentsSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/AgentsScreen.kt").readText()
        assertTrue("已安装但断连的托管 CLI 应显示未连接而非未安装",
            agentsSrc.contains("disconnectedManaged -> \"未连接\""))

        val settingsSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/SettingsEngineScreens.kt").readText()
        assertTrue("自定义服务商模式下新增隔离账号仍须展示官方登录入口",
            settingsSrc.contains("codexProvider == null || codexPendingPoolLogin || showCodexOfficialAuth") &&
                settingsSrc.contains("claudeProvider == null || claudePendingPoolLogin || showClaudeOfficialAuth"))

        val remoteSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/RemoteConnectionsPanel.kt").readText()
        assertTrue("Codex 远程连接须保留 ChatGPT App 默认行为并提供浏览器兜底入口以绕过 Root 设备 Play Integrity login_failed",
            remoteSrc.contains("fun officialDesktopIntent(url: String, forceBrowser: Boolean = false)") &&
                remoteSrc.contains("""CompactActionButton("浏览器打开""""))
    }

    @Test
    fun antigravityRemoteUrlsCodexDirectCommandsAndWebReturnNoticesWork() {
        val agyR = RemoteQrParser.parse("https://antigravity.google.com/r/inst-123") as ParsedRemoteQr.OpenWeb
        assertEquals("antigravity", agyR.engine)
        assertEquals("https://antigravity.google.com/r/inst-123", agyR.webUrl)

        val agyRemote = RemoteQrParser.parse("https://antigravity.google.com/remote/agents/demo") as ParsedRemoteQr.OpenWeb
        assertEquals("antigravity", agyRemote.engine)
        assertTrue(runCatching { RemoteQrParser.parse("https://antigravity.google.com/r/../secret") }.isFailure)
        assertTrue(runCatching { RemoteQrParser.parse("https://antigravity.google.com.evil.test/r/inst-1") }.isFailure)

        val auth = RemoteQrParser.generateCodexDirectAuth()
        assertEquals(48, auth.token.length)
        assertEquals(64, auth.sha256.length)
        assertEquals(auth.sha256, RemoteQrParser.sha256Hex(auth.token))
        assertEquals(4500, RemoteQrParser.extractWsPort(""))
        assertEquals(4678, RemoteQrParser.extractWsPort("ws://192.168.1.9:4678"))
        val lanCmd = RemoteQrParser.codexLanCommand(4678, auth.sha256)
        assertTrue(lanCmd.contains("ws://0.0.0.0:4678") && lanCmd.contains("--ws-token-sha256 ${auth.sha256}"))
        assertFalse(lanCmd.contains(auth.token))
        assertTrue(RemoteQrParser.codexUsbCommand(4500).contains("adb reverse tcp:4500 tcp:4500"))

        val codexOnline = DesktopDiscoverySnapshot(
            codex = EngineDiscoveryState(
                engine = "codex",
                loggedIn = true,
                items = listOf(com.galiais.agent.engine.DiscoveredDesktopItem("env_1", "codex", "codex_remote_control", "GALIAIS", status = "online")),
            ),
        )
        val codexNotice = com.galiais.agent.ui.buildDesktopWebReturnNotice("codex", wasCodexPair = true, discovery = codexOnline)
        assertTrue(codexNotice.contains("GALIAIS") && codexNotice.contains("配置直连"))

        val claudeUnauthed = com.galiais.agent.ui.buildDesktopWebReturnNotice("claude", wasCodexPair = false, discovery = DesktopDiscoverySnapshot())
        assertTrue(claudeUnauthed.contains("去登录"))

        val agyFound = DesktopDiscoverySnapshot(
            antigravity = EngineDiscoveryState(
                engine = "antigravity",
                loggedIn = true,
                items = listOf(com.galiais.agent.engine.DiscoveredDesktopItem("inst-1", "antigravity", "antigravity_remote_control", "Workstation", status = "offline")),
            ),
        )
        val agyNotice = com.galiais.agent.ui.buildDesktopWebReturnNotice("antigravity", wasCodexPair = false, discovery = agyFound)
        assertTrue(agyNotice.contains("1 台"))
    }
}
