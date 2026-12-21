package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PluginFrameworkV2Test {
    @Test
    fun sduiImageSourceRejectsLocalFilesystemPathsAndAllowsValidBase64DataUri() {
        assertTrue(isAllowedSduiImageSource("data:image/png;base64,iVBORw0KGgo="))
        assertTrue(isAllowedSduiImageSource("data:image/jpeg;base64,/9j/4AAQ"))
        assertTrue(isAllowedSduiImageSource("data:image/webp;base64,UklGR"))
        assertTrue(isAllowedSduiImageSource("data:image/gif;base64,R0lGODlh"))

        assertFalse(isAllowedSduiImageSource("/etc/passwd"))
        assertFalse(isAllowedSduiImageSource("/data/data/com.galiais.agent/files/secret.png"))
        assertFalse(isAllowedSduiImageSource("file:///etc/hosts"))
        assertFalse(isAllowedSduiImageSource("https://example.com/a.png"))
        assertFalse(isAllowedSduiImageSource("data:image/svg+xml;base64,PHN2Zz4="))
        assertFalse(isAllowedSduiImageSource(""))
    }

    @Test
    fun sanitizeInlineSduiNodesEnforcesNodeCountAndDepthBounds() {
        val many = (1..300).map { JSONObject().put("type", "text").put("text", "item-$it") }
        val bounded = sanitizeInlineSduiNodes(many, maxNodes = 240, maxDepth = 10)
        assertEquals(240, bounded.size)

        var deep = JSONObject().put("type", "text").put("text", "leaf")
        repeat(15) { i ->
            deep = JSONObject()
                .put("type", "column")
                .put("children", JSONArray().put(deep))
                .put("id", "d-$i")
        }
        val clipped = sanitizeInlineSduiNodes(listOf(deep), maxNodes = 240, maxDepth = 10)
        assertEquals(1, clipped.size)
        var depth = 0
        var cur: JSONObject? = clipped.first()
        while (cur != null) {
            val kids = cur.optJSONArray("children")
            if (kids != null && kids.length() > 0) {
                depth += 1
                cur = kids.optJSONObject(0)
            } else {
                cur = null
            }
        }
        assertTrue("Expected depth <= 10, was $depth", depth <= 10)
    }

    @Test
    fun studioViewerSecurityHeadersProvideStrictCspAndNoSniff() {
        val headers = studioViewerSecurityHeaders()
        val csp = headers["Content-Security-Policy"].orEmpty()
        assertTrue(csp.contains("default-src 'none'"))
        assertTrue(csp.contains("script-src 'self'"))
        assertTrue(csp.contains("object-src 'none'"))
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("no-store", headers["Cache-Control"])
    }

    @Test
    fun matchTypedHostPluginSlashCommandMatchesOnlyHostPluginsCaseInsensitively() {
        val cmds = listOf(
            SlashCommand(name = "help", description = "builtin", localAction = "builtin:help"),
            SlashCommand(name = "gh-pulse", description = "GitHub Pulse", localAction = "hostplugin:official.github-pulse:gh-pulse"),
        )
        assertNull(matchTypedHostPluginSlashCommand("help", cmds))
        assertEquals("gh-pulse", matchTypedHostPluginSlashCommand("GH-PULSE", cmds)?.name)
        assertNull(matchTypedHostPluginSlashCommand("", cmds))
    }

    @Test
    fun pluginCapabilityRiskTierAndAllowedDomainsAndBotLlmInvokeContracts() {
        assertEquals("高危", pluginCapabilityRiskTier("net.http"))
        assertEquals("高危", pluginCapabilityRiskTier("llm.invoke"))
        assertEquals("高危", pluginCapabilityRiskTier("workspace.write"))
        assertEquals("中危", pluginCapabilityRiskTier("secrets.local"))
        assertEquals("中危", pluginCapabilityRiskTier("ui.slot"))
        assertEquals("常规", pluginCapabilityRiskTier("commands"))

        val pluginJson = jsonOf(
            "id" to "official.bot",
            "name" to "Review Bot",
            "version" to "1.0.0",
            "executionTier" to "process-isolated",
            "status" to "active",
            "enabled" to true,
            "grantedCapabilities" to JSONArray(listOf("host.info", "log", "lifecycle", "agent.driver", "bot.driver", "llm.invoke")),
            "allowedDomains" to JSONArray(listOf("api.github.com")),
            "uiSlots" to JSONArray().put(
                jsonOf("id" to "s1", "slot" to "home.banner", "label" to "Card", "priority" to 40, "hasRender" to true),
            ),
            "translators" to JSONArray().put(
                jsonOf("id" to "t1", "name" to "Stream", "streaming" to true),
            ),
        )
        val info = HostPluginInfo.fromJson(pluginJson)
        assertTrue(info.isProcessIsolated)
        assertEquals(listOf("api.github.com"), info.allowedDomains)
        assertEquals(40, info.uiSlots.single().priority)
        assertTrue(info.translators.single().streaming)

        val snap = HostPluginSnapshot(
            plugins = listOf(info),
            drivers = listOf(
                HostAgentDriver(
                    id = "official-code-reviewer",
                    name = "Review Bot",
                    protocol = "plugin-driver",
                    executable = true,
                    pluginId = "official.bot",
                    botBinding = "official.bot:" + "a".repeat(64),
                ),
            ),
        )
        assertEquals(1, snap.botDrivers.size)
    }

    @Test
    fun workbenchTestKindsCoverSlotsAndHooksAndRequireAuthForDomainChanges() {
        val plugin = HostPluginInfo(
            id = "demo.test",
            name = "Demo",
            version = "1.0.0",
            description = "",
            status = "active",
            enabled = true,
            grantedCapabilities = listOf("ui.slot", "hooks.prompt"),
            uiSlots = listOf(HostPluginUiSlot(pluginId = "demo.test", id = "card1", slot = "home.banner", label = "Card", description = "", hasRender = true)),
        )
        assertEquals(listOf("card1"), PluginTestKind.SLOT.targets(plugin))
        assertEquals(listOf("beforePrompt", "afterResponse"), PluginTestKind.HOOK.targets(plugin))

        val hookReq = PluginTestKind.HOOK.request(plugin, "gen-1", "/tmp", "beforePrompt", "hello world")
        assertEquals("hook", hookReq.getString("kind"))
        assertEquals("beforePrompt", hookReq.getString("target"))
        assertEquals("hello world", hookReq.getJSONObject("params").getString("text"))

        val baseManifest = jsonOf("id" to "demo.test", "version" to "1.0.0", "allowedDomains" to JSONArray(listOf("api.github.com")))
        val nextManifest = jsonOf("id" to "demo.test", "version" to "1.0.0", "allowedDomains" to JSONArray(listOf("api.github.com", "evil.example.com")))
        val draft = PluginSourceDraft.read(
            "demo.test",
            "gen-1",
            jsonOf("pluginId" to "demo.test", "generationId" to "gen-1", "manifest" to baseManifest, "files" to JSONObject()),
        ).edit(PLUGIN_MANIFEST, nextManifest.toString(2))
        val checked = CheckedPluginSource(draft, jsonOf("ok" to true, "normalizedManifest" to nextManifest))
        assertTrue(checked.requiresImport(HostPluginInfo.fromJson(baseManifest)))
    }
}
