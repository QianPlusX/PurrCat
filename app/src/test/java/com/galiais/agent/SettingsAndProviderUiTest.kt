package com.galiais.agent

import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobileUseStatus
import com.galiais.agent.engine.validateProviderBaseUrl
import com.galiais.agent.ui.ProviderFormValidation
import com.galiais.agent.ui.QuickTransferDraft
import com.galiais.agent.ui.RuntimeChange
import com.galiais.agent.ui.RuntimeChangeGuard
import com.galiais.agent.ui.SettingsTarget
import com.galiais.agent.ui.addUniqueModelId
import com.galiais.agent.ui.desktopSelectionSummary
import com.galiais.agent.ui.mobileControlSummary
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.ui.settingsHomeGroups
import com.galiais.agent.ui.settingsSearchCatalog
import com.galiais.agent.ui.settingsSshHint
import com.galiais.agent.ui.settingsTargetFor
import com.galiais.agent.ui.validateProviderForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsAndProviderUiTest {
    @Test fun settingsSearchUnderstandsControlNamesAndScreenChoices() {
        mapOf(
            "副屏" to "settings/mobileuse",
            "独立副屏" to "settings/mobileuse",
            "Mobile Use" to "settings/mobileuse",
            "控制当前屏幕" to "settings/mobileuse",
            "操作记录" to "settings/mobileuse",
            "输入框阴影" to "settings/general",
            "自动跟随" to "settings/general",
            "会话筛选" to "settings/general",
            "自动换行" to "settings/workspace",
            "缩进" to "settings/workspace",
            "审批提示音" to "settings/island",
            "默认子代理" to "settings/workspace",
            "MCP 服务" to "settings/mobile-server",
        ).forEach { (query, route) ->
            assertEquals(query, route, searchSettingsDestinations(query).firstOrNull()?.route)
        }
    }

    @Test fun settingsResultsOpenTheRightTabAndControl() {
        mapOf(
            "独立副屏" to (SettingsTarget.DISPLAY to 0),
            "手机权限" to (SettingsTarget.ABILITIES to 1),
            "执行系统命令" to (SettingsTarget.HOST_SHELL to 1),
            "操作记录" to (SettingsTarget.AUDIT to 2),
            "保活" to (SettingsTarget.KEEP_ALIVE to 1),
            "存储与维护" to (SettingsTarget.STORAGE to 2),
            "通知权限" to (SettingsTarget.ADAPTATION to 1),
            "投递箱" to (SettingsTarget.INBOX to 1),
            "扫码快传" to (SettingsTarget.SHARE to 1),
            "MCP 服务" to (SettingsTarget.MCP to 2),
            "手动构建" to (SettingsTarget.BUILD_ACTIONS to 1),
            "启动健康检查" to (SettingsTarget.BUILD_HEALTH to 0),
            "签名配置文件路径" to (SettingsTarget.BUILD_PATH to 0),
            "后台保活" to (SettingsTarget.BACKGROUND to 1),
            "常驻待命" to (SettingsTarget.STANDBY to 1),
            "检查 Agent 更新" to (SettingsTarget.CHANNELS to 2),
            "MCP 工具开放范围" to (SettingsTarget.MCP_TOOLS to 2),
            "路径 ACL" to (SettingsTarget.MCP_PATH to 2),
            "Bearer" to (SettingsTarget.MCP_AUTH to 2),
            "只读保护模式" to (SettingsTarget.READ_ONLY to 0),
            "悬浮急停按钮" to (SettingsTarget.OVERLAY_STOP to 1),
            "读取短信" to (SettingsTarget.READ_SMS to 1),
            "会话筛选" to (SettingsTarget.FILTER to 0),
            "提问置顶" to (SettingsTarget.ANCHOR_TOP to 0),
            "用量环" to (SettingsTarget.USAGE_RING to 0),
            "缩进" to (SettingsTarget.INDENT to 0),
        ).forEach { (query, expected) ->
            val result = searchSettingsDestinations(query).first()
            assertEquals(query, expected.first, result.target)
            assertEquals(query, expected.second, result.target?.tab)
            assertEquals(query, result.route + "?focus=" + expected.first.name, result.destination)
        }
        SettingsTarget.entries.forEach { target ->
            val result = searchSettingsDestinations(target.label).first()
            assertEquals(target.label, target, result.target)
            assertEquals(target, settingsTargetFor(result.route, result.destination.substringAfter("?focus=")))
            assertNull(settingsTargetFor("settings/about", target.name))
        }
        assertNull(settingsTargetFor("settings/runtime", null))
        assertNull(settingsTargetFor("settings/mobile-server", "MISSING"))
        assertEquals("settings/mobile-server", searchSettingsDestinations("移动服务器").first().destination)
    }

    @Test fun homeGroupsAndSshHintsKeepTheSettingsStackSeparate() {
        assertEquals(listOf("模型与 Agent", "对话与外观", "工作区与协作", "设备与连接", "Linux 与开发"), settingsHomeGroups.keys.toList())
        assertEquals(listOf(5, 3, 3, 4, 6), settingsHomeGroups.values.map { it.size }) // Linux 与开发含 magpie
        assertEquals(settingsSearchCatalog.drop(1).dropLast(1), settingsHomeGroups.values.flatten())
        assertEquals("settings/runtime", settingsSearchCatalog.first().route)
        assertEquals("settings/about", settingsSearchCatalog.last().route)
        for (query in listOf("SSH", "SFTP", "终端", " SSH 工作台 ")) {
            assertTrue(query, settingsSshHint(query))
            assertTrue(searchSettingsDestinations(query).all { it.destination.startsWith("settings/") })
        }
        assertFalse(settingsSshHint("手机操控"))
        assertFalse(settingsSshHint("sh"))
    }

    @Test fun summariesDistinguishUnavailableDisplaysAndDesktopSelectionFromConnectivity() {
        val accessibility = MobileUseStatus(activeBackend = MobileBackendKind.ACCESSIBILITY, accessibilityConnected = true)
        assertEquals("副屏不可用", mobileControlSummary(true, accessibility))
        assertEquals("主屏", mobileControlSummary(true, accessibility.copy(foreground = true)))
        assertEquals("待授权", mobileControlSummary(true, MobileUseStatus(foreground = true)))
        val display = MobileUseStatus(activeBackend = MobileBackendKind.ROOT, rootAvailable = true, displaySupported = true)
        assertEquals("独立副屏", mobileControlSummary(true, display))
        assertEquals("已关闭", mobileControlSummary(false, display))
        assertEquals("已急停", mobileControlSummary(false, display.copy(emergencyStopped = true)))
        assertEquals("2 个引擎已选用", desktopSelectionSummary(2, 1))
        assertEquals("已保存 1 个", desktopSelectionSummary(0, 1))
        assertEquals("未配置", desktopSelectionSummary(0, 0))
    }

    @Test fun runtimeStopAndRestartUseLiveTaskStateAndOnlyExecuteOnceAfterConfirmation() {
        var running = false
        val applied = mutableListOf<RuntimeChange>()
        val guard = RuntimeChangeGuard({ running }) { applied += it }
        running = true
        for (action in RuntimeChange.entries) {
            applied.clear()
            guard.request(action)
            assertEquals(action, guard.pending)
            guard.cancel()
            guard.confirm()
            assertTrue(applied.isEmpty())
            guard.request(action)
            guard.request(RuntimeChange.RESTART)
            assertTrue(applied.isEmpty())
            guard.confirm()
            guard.confirm()
            assertEquals(listOf(action), applied)
            assertNull(guard.pending)
        }
        running = false
        applied.clear()
        guard.request(RuntimeChange.STOP)
        assertNull(guard.pending)
        assertEquals(listOf(RuntimeChange.STOP), applied)
    }

    @Test fun inboxNavigationOnlyPreparesAnIsolatedPageDraft() {
        val inbox = QuickTransferDraft(openInbox = true)
        assertEquals("drop", inbox.shareMode)
        assertTrue(inbox.targetPath.endsWith("/quick-received"))
        assertFalse(inbox.creating || inbox.receiving)
        assertNull(inbox.activeShare)
        inbox.accessCode = "1234"
        inbox.shareText = "local draft"
        val nextPage = QuickTransferDraft(openInbox = false)
        assertEquals("text", nextPage.shareMode)
        assertTrue(nextPage.accessCode.isEmpty() && nextPage.shareText.isEmpty())
        assertEquals("1234", inbox.accessCode)
    }

    @Test fun settingsSearchFindsChineseAndEnglishDestinations() {
        val expected = mapOf(
            "MCP" to "settings/extensions",
            "深色" to "settings/theme",
            "用户消息样式" to "settings/theme",
            "柔和底栏" to "settings/theme",
            "shizuku" to "settings/mobileuse",
            "apk" to "settings/selfbuild",
            "投递箱" to "settings/mobile-server",
            "配对令牌" to "settings/computeruse",
            "openai" to "settings/providers",
            "工具链" to "settings/toolchains",
        )
        expected.forEach { (query, route) ->
            assertEquals(query, route, searchSettingsDestinations(query).firstOrNull()?.route)
        }
    }

    @Test fun settingsSearchTrimsQueriesAndIgnoresEnglishCase() {
        assertEquals(searchSettingsDestinations("shizuku"), searchSettingsDestinations("  sHiZuKu\t"))
        assertEquals(searchSettingsDestinations("MCP"), searchSettingsDestinations("mcp"))
    }

    @Test fun blankAndUnmatchedSearchesHaveNoResults() {
        listOf("", " \t\n ", "没有这个设置 xyz-no-match").forEach {
            assertTrue(it, searchSettingsDestinations(it).isEmpty())
        }
    }

    @Test fun titleMatchesRankAheadOfEarlierKeywordMatches() {
        // 环境中心 appears before 工具链中心 in the catalog, but only its keywords match.
        val toolchainRoutes = searchSettingsDestinations("工具链").map { it.route }
        assertEquals("settings/toolchains", toolchainRoutes.first())
        assertTrue(toolchainRoutes.indexOf("settings/env") > 0)
        assertTrue(toolchainRoutes.indexOf("settings/selfbuild") > 0)

        val agentRoutes = searchSettingsDestinations("agent").map { it.route }
        assertEquals(listOf("settings/agents", "settings/superagent"), agentRoutes.take(2))
        assertTrue(agentRoutes.indexOf("settings/runtime") > agentRoutes.indexOf("settings/superagent"))
    }

    @Test fun productSearchFindsTheRebrandedAboutPage() {
        assertEquals("PurrCat", BuildConfig.APP_NAME)
        for (query in listOf("PurrCat", "purrcat", "PURRCAT")) {
            val entry = searchSettingsDestinations(query).first()
            assertEquals("settings/about", entry.route)
            assertEquals("关于 PurrCat", entry.title)
        }
    }

    @Test fun catalogIncludesEveryNavigableDestinationExactlyOnce() {
        val expected = mapOf(
            "本地运行环境" to "settings/runtime",
            "常规" to "settings/general",
            "主题与外观" to "settings/theme",
            "Agent 管理" to "settings/agents",
            "服务商" to "settings/providers",
            "用量中心" to "settings/usage",
            "资源库" to "settings/extensions",
            "Super-Agent 编排" to "settings/superagent",
            "环境中心" to "settings/env",
            "工具链中心" to "settings/toolchains",
            "工作区与会话" to "settings/workspace",
            "手机操控" to "settings/mobileuse",
            "电脑操控" to "settings/computeruse",
            "移动服务器" to "settings/mobile-server",
            "本机构建 APK" to "settings/selfbuild",
            "关于 PurrCat" to "settings/about",
            "灵动岛与实况通知" to "settings/island",
            "Agent 克隆分身" to "settings/clones",
            "连接电脑桌面端" to "settings/remote",
            "Linux 管理" to "settings/linux-envs",
            "Bot 中心" to "settings/bots",
            "magpie 网关" to "settings/magpie",
            "调试工具箱" to "settings/debug",
        )
        val entries = expected.map { (title, route) ->
            val matches = searchSettingsDestinations(title)
            assertEquals(title, route, matches.firstOrNull()?.route)
            matches.first()
        }
        assertEquals(23, entries.size)
        assertEquals(expected.size, settingsSearchCatalog.size)
        assertEquals(expected.values.toSet(), settingsSearchCatalog.map { it.route }.toSet())
        assertEquals(expected.values.toSet(), entries.map { it.route }.toSet())
        assertTrue(entries.all { it.section.isNotBlank() && it.keywords.isNotEmpty() })
        assertTrue(
            "Settings catalog must stay inside settings/ and never jump back to top-level tabs",
            settingsSearchCatalog.all { it.route.startsWith("settings/") },
        )
        (expected.keys + listOf("Agent", "环境", "API", "工具", "Key", "a")).forEach { query ->
            val routes = searchSettingsDestinations(query).map { it.route }
            assertEquals(query, routes.size, routes.distinct().size)
        }
    }

    @Test fun validStandardProviderHasNoErrors() {
        val result = validate()
        assertEquals(ProviderFormValidation(), result)
        assertTrue(result.isValid)
    }

    @Test fun blankNamesAreRejected() {
        listOf("", " \t\n ").forEach { name ->
            val result = validate(name = name)
            assertEquals("请输入服务商名称", result.nameError)
            assertFalse(result.isValid)
        }
        assertTrue(validate(name = "  My provider  ").isValid)
    }

    @Test fun invalidUrlsSurfaceExistingValidatorErrors() {
        listOf("", "https://", "http://relay.example/v1", "https://relay.example/v1?key=secret").forEach { url ->
            val expectedError = runCatching { validateProviderBaseUrl(url) }.exceptionOrNull()
            assertNotNull(url, expectedError)
            val result = validate(baseUrl = url)
            assertEquals(url, expectedError?.message, result.baseUrlError)
            assertFalse(url, result.isValid)
        }
    }

    @Test fun bareHostsLocalUrlsAndLegacyEndpointsRemainValid() {
        listOf("api.anthropic.com", "api.openai.com", "localhost:11434", "http://192.168.1.8:1234/v1",
            "https://relay.example", "https://api.openai.com/v1/chat/completions").forEach { url ->
            assertTrue(url, validate(baseUrl = url).isValid)
        }
    }

    @Test fun customProtocolRequiresATranslatorId() {
        // Custom protocols use plugin:<id> alongside a built-in wire protocol in this engine.
        listOf("plugin:", " plugin:  ", " \t ").forEach { id ->
            val result = validate(customProtocolId = id)
            assertEquals("请选择自定义协议转换器", result.customProtocolError)
            assertFalse(result.isValid)
        }
        assertTrue(validate(customProtocolId = "plugin:my-translator").isValid)
        ProviderProtocol.entries.forEach { protocol ->
            assertNull(validate(protocol = protocol, customProtocolId = "").customProtocolError)
        }
    }

    @Test fun negativeNonNumericAndNonFiniteRatesAreRejected() {
        listOf("-0.01", "NaN", "Infinity", "-Infinity", "1e309", "", " ", "invalid").forEach { rate ->
            val result = validate(priceRateText = rate)
            assertEquals(rate, "倍率须为大于等于 0 的数字", result.priceRateError)
            assertFalse(rate, result.isValid)
        }
    }

    @Test fun zeroAndFinitePositiveRatesAreAcceptedForAutomaticAndPayAsYouGoBilling() {
        listOf("", "payg").forEach { kind ->
            listOf("0", "-0.0", " 0.5 ", "1.0", "1e3").forEach { rate ->
                assertTrue("$kind / $rate", validate(billingKind = kind, priceRateText = rate).isValid)
            }
        }
    }

    @Test fun freeAndPlanBillingBypassRateValidation() {
        listOf("free", "plan").forEach { kind ->
            listOf("", "-1", "NaN", "Infinity", "invalid").forEach { rate ->
                val result = validate(billingKind = kind, priceRateText = rate)
                assertNull(result.priceRateError)
                assertTrue("$kind / $rate", result.isValid)
            }
        }
    }

    @Test fun emptyOrObjectRequestBodiesAreAccepted() {
        listOf("", " \n ", "{}", " {\"temperature\": 0.7, \"nested\": {\"stop\": [\"END\"]}} ").forEach { body ->
            assertTrue(body, validate(extraBodyJson = body).isValid)
        }
    }

    @Test fun arraysInvalidJsonAndTrailingDataAreRejected() {
        listOf("[]", "[{\"temperature\": 0.7}]", "not JSON", "{\"temperature\":", "null", "42", "\"text\"",
            "{} trailing", "{} {}").forEach { body ->
            val result = validate(extraBodyJson = body)
            assertEquals(body, "扩展请求体必须是有效的 JSON 对象", result.extraBodyJsonError)
            assertFalse(body, result.isValid)
        }
    }

    @Test fun validationReportsAllInvalidFieldsTogether() {
        val result = validate(name = " ", baseUrl = "", customProtocolId = "plugin:", priceRateText = "-1", extraBodyJson = "[]")
        assertNotNull(result.nameError)
        assertNotNull(result.baseUrlError)
        assertNotNull(result.customProtocolError)
        assertNotNull(result.priceRateError)
        assertNotNull(result.extraBodyJsonError)
        assertFalse(result.isValid)
    }

    @Test fun addingModelTrimsInputAndPreservesOrderWithoutMutatingExistingList() {
        val existing = listOf("gpt-4.1", "claude-sonnet")
        val (updated, added) = addUniqueModelId(existing, " \tgemini-pro\n")
        assertTrue(added)
        assertEquals(listOf("gpt-4.1", "claude-sonnet", "gemini-pro"), updated)
        assertEquals(listOf("gpt-4.1", "claude-sonnet"), existing)
    }

    @Test fun blankAndDuplicateModelIdsAreRejected() {
        val existing = listOf("gpt-4.1", "claude-sonnet")
        listOf("", " \n\t ", "gpt-4.1", "  claude-sonnet  ").forEach { raw ->
            val (updated, added) = addUniqueModelId(existing, raw)
            assertFalse(raw, added)
            assertEquals(existing, updated)
        }
        assertFalse(addUniqueModelId(listOf(" model "), "model").second)
    }

    @Test fun modelIdsRetainTheirCaseAndCanStartAnEmptyList() {
        assertEquals(listOf("Model-A") to true, addUniqueModelId(emptyList(), " Model-A "))
        assertEquals(listOf("Model-A", "model-a") to true, addUniqueModelId(listOf("Model-A"), "model-a"))
    }

    @Test fun settingsLayoutGuardsKeepTopInsetAndRightAlignedOverviewStatus() {
        val repo = generateSequence(java.io.File(".").canonicalFile) { it.parentFile }
            .first { java.io.File(it, "app/build.gradle.kts").isFile }
        val tabsSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/SettingsTabs.kt").readText()
        assertTrue(
            "SettingsTabs outer column must include top padding so pinned header and tabs never touch top bar hairline",
            tabsSrc.contains("top = D.space(12.dp)"),
        )
        val themeSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/ThemeSettingsScreen.kt").readText()
        assertTrue(
            "ThemeSettingsScreen SegmentedPillBar must include top padding below SubPageScaffold top bar",
            themeSrc.contains("padding(start = 16.dp, end = 16.dp, top = 12.dp)"),
        )
        val settingsSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/SettingsScreen.kt").readText()
        val runtimeOverview = settingsSrc.substringAfter("private fun RuntimeOverview(").substringBefore("private fun SettingsResults(")
        assertFalse(
            "RuntimeOverview must not pair two weighted siblings with fill=false, which strands status text near the horizontal center",
            runtimeOverview.contains("weight(1f, fill = false)"),
        )
        assertTrue(
            "RuntimeOverview status text must align flush right next to chevron",
            runtimeOverview.contains("textAlign = TextAlign.End") && runtimeOverview.contains("Spacer(Modifier.weight(1f))"),
        )
        val boardSrc = java.io.File(repo, "app/src/main/java/com/galiais/agent/ui/SuperAgentBoardSections.kt").readText()
        assertFalse(
            "SuperAgentBoardSections branch label must not share row weight with a leading weighted Spacer",
            boardSrc.contains("Spacer(Modifier.weight(1f))\n                if (ticket.isolated && ticket.branch != null)"),
        )
    }

    private fun validate(
        name: String = "My provider",
        baseUrl: String = "https://api.openai.com/v1",
        protocol: ProviderProtocol = ProviderProtocol.OPENAI_CHAT,
        customProtocolId: String = "",
        billingKind: String = "payg",
        priceRateText: String = "1.0",
        extraBodyJson: String = "",
    ): ProviderFormValidation = validateProviderForm(
        name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson,
    )
}
