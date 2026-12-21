package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PluginWorkbenchTest {
    private val id = "test.workbench"
    private val manifest = jsonOf("id" to id, "entrypoint" to "lib/main.mjs", "version" to "1.0.0")
    private fun source(generation: String = "one", main: String = "before", other: String = "view") =
        PluginSourceDraft.read(id, generation, jsonOf(
            "pluginId" to id, "generationId" to generation, "manifest" to manifest,
            "files" to jsonOf("lib/main.mjs" to main, "view.js" to other, "package.json" to "{}"),
        ))

    @Test fun applyRequiresTheReviewedGenerationAndCompleteDraft() {
        val draft = source().edit("lib/main.mjs", "after").edit("assets/new.txt", "你好").remove("view.js")
        assertEquals(setOf("lib/main.mjs", "assets/new.txt", "view.js"), draft.changed.toSet())
        val response = jsonOf("ok" to true, "normalizedManifest" to manifest,
            "warnings" to JSONArray().put("review"), "checkedFiles" to JSONArray().put("lib/main.mjs"))
        val review = CheckedPluginSource(draft, response)
        assertTrue(review.ok)
        assertFalse(review.requiresImport(HostPluginInfo.fromJson(manifest)))
        assertTrue(review.requiresImport(HostPluginInfo.fromJson(manifest).copy(requiredCapabilities = listOf("rpc"))))
        assertEquals(listOf("review"), review.warnings)
        val payload = review.application(draft, "one")
        assertEquals("one", payload.getString("expectedGenerationId"))
        assertEquals(id, payload.getString("pluginId"))
        assertEquals("lib/main.mjs", payload.getJSONObject("manifest").getString("entrypoint"))
        assertFalse(payload.has("grantedCapabilities"))
        val files = payload.getJSONObject("files")
        assertEquals(3, files.length())
        assertFalse(files.has("view.js"))
        assertEquals("after", files.getString("lib/main.mjs"))
        assertEquals("你好", files.getString("assets/new.txt"))
        assertEquals("{}", files.getString("package.json"))
        assertThrows(IllegalStateException::class.java) { review.application(draft, "two") }
        assertThrows(IllegalStateException::class.java) { review.application(draft.edit("view.js", "other"), "one") }
        assertThrows(IllegalStateException::class.java) { CheckedPluginSource(draft, JSONObject()).application(draft, "one") }
        assertTrue(draft.revert("view.js").revert("assets/new.txt").revert("lib/main.mjs").changed.isEmpty())
    }

    @Test fun newServicePeersAndDependenciesRequireAuthorization() {
        val installed = HostPluginInfo.fromJson(manifest)
        for (field in listOf("bridgeTargets", "bridgeClients", "flows", "dependencies")) {
            val edited = JSONObject(manifest.toString()).put(field, if (field == "dependencies")
                jsonOf("demo.remote" to "^1.0.0") else JSONArray().put("demo.remote"))
            val draft = source().edit(PLUGIN_MANIFEST, edited.toString())
            val checked = CheckedPluginSource(draft, jsonOf("ok" to true, "normalizedManifest" to edited))
            assertTrue(checked.requiresImport(installed))
        }
    }

    @Test fun draftsRejectPathCollisionsInvalidManifestAndPartialReads() {
        val draft = source()
        for (path in listOf("/entry", "A:/a", "\\test", "../a", "node_modules/a", ".git/index", "a//b",
            "a/./b", "a/../b", "__proto__", PLUGIN_MANIFEST, "lib", "view.js/sub", "package-lock.json")) {
            assertNotNull(path, draft.pathError(path))
        }
        assertFalse(draft.canRemove("package.json"))
        assertFalse(draft.canRemove(PLUGIN_MANIFEST))
        assertThrows(IllegalArgumentException::class.java) { draft.edit("x", "你".repeat(90000)).payload() }
        assertThrows(IllegalArgumentException::class.java) { draft.edit(PLUGIN_MANIFEST, """{"id":"other"}""").payload() }
        assertThrows(IllegalArgumentException::class.java) { draft.edit(PLUGIN_MANIFEST, "$manifest trailing").payload() }
        val invalid = jsonOf("pluginId" to id, "generationId" to "one", "manifest" to manifest,
            "files" to jsonOf("index.js" to false))
        assertThrows(IllegalArgumentException::class.java) { PluginSourceDraft.read(id, "one", invalid) }
        val nested = draft.remove("view.js").edit("view.js/main.js", "nested")
        assertThrows(IllegalArgumentException::class.java) { nested.revert("view.js") }
        invalid.put("files", JSONObject()).put("generationId", "two")
        assertThrows(IllegalArgumentException::class.java) { PluginSourceDraft.read(id, "one", invalid) }
    }

    @Test fun rollbackKeepsLocalDraftAndConcurrentChangesRequireResolution() {
        val draft = source().edit("lib/main.mjs", "local").edit("data.txt", "new")
        val merged = draft.mergeOnto(source("two", other = "remote"))
        assertEquals("two", merged.generation)
        assertEquals("remote", merged.documents["view.js"])
        assertEquals("local", merged.documents["lib/main.mjs"])
        assertEquals("new", merged.documents["data.txt"])
        assertFalse("lib/main.mjs" in draft.mergeOnto(source("two", main = "local")).changed)
        assertThrows(IllegalArgumentException::class.java) { draft.mergeOnto(source("two", main = "other")) }
        val failed = PluginApplyReport(jsonOf("ok" to false, "error" to "failed", "rolledBack" to true))
        assertFalse(failed.ok)
        assertTrue(failed.message.contains("已恢复原版"))
        val recoveryFailed = PluginApplyReport(jsonOf("ok" to false, "error" to "failed", "rollbackError" to "read only"))
        assertTrue(recoveryFailed.message.contains("read only"))
        assertFalse(recoveryFailed.message.contains("已恢复"))
        val disabled = PluginApplyReport(jsonOf("ok" to true, "plugin" to jsonOf("status" to "disabled")))
        assertTrue(disabled.message.contains("停用"))
    }

    @Test fun staticPreviewAndLiveTestsUseDifferentInputs() {
        val draft = source().edit("ui.json", """{"nodes":[{"type":"text","text":"hello"}]}""")
        assertEquals("hello", draft.previewTree("ui.json").getJSONArray("nodes").getJSONObject(0).getString("text"))
        assertThrows(IllegalArgumentException::class.java) { draft.previewTree("lib/main.mjs") }
        val plugin = HostPluginInfo(id, "test", "1", "", enabled = true, status = "active",
            surfaces = listOf(HostPluginSurface(id, "main", "页面")),
            commands = listOf(HostPluginCommand("hello", "test", hasHandler = false)), grantedCapabilities = listOf("rpc"))
        val params = PluginTestKind.SURFACE.request(plugin, "one", "/cwd", "main", """{"x":3}""")
        assertEquals(3, params.getJSONObject("params").getInt("x"))
        assertEquals("main", params.getString("surfaceId"))
        assertEquals("one", params.getString("expectedGenerationId"))
        assertFalse(params.has("files"))
        assertEquals("hi", PluginTestKind.COMMAND.request(plugin, "one", null, "hello", "hi").getString("args"))
        assertThrows(IllegalArgumentException::class.java) { PluginTestKind.RPC.request(plugin, "one", null, "test", "[]") }
        assertThrows(IllegalArgumentException::class.java) {
            PluginTestKind.RPC.request(plugin.copy(grantedCapabilities = emptyList()), "one", null, "test", "")
        }
        assertThrows(IllegalArgumentException::class.java) { PluginTestKind.SURFACE.request(plugin, "one", null, "gone", "") }
    }

    @Test fun monitoringRejectsAnotherGenerationAndDoesNotInventSamples() {
        val response = jsonOf("pluginId" to id, "generationId" to "one", "calls" to 0, "errors" to 0)
        val idle = PluginMetrics(id, "one", response)
        assertNull(idle.lastMs)
        assertNull(idle.averageMs)
        assertNull(idle.activationMs)
        assertThrows(IllegalArgumentException::class.java) { PluginMetrics(id, "two", response) }
        val metrics = PluginMetrics(id, "one", response.put("calls", 2).put("errors", 1).put("totalMs", 7)
            .put("lastMs", 2).put("maxMs", 5)
            .put("rpcMethods", JSONArray().put("show").put("show"))
            .put("recent", JSONArray().put(jsonOf("operation" to "test", "ms" to 2, "ok" to false, "at" to 100)))
            .put("recentLogs", JSONArray().put(jsonOf("ts" to 100, "message" to "error"))))
        assertEquals(3.5, metrics.averageMs!!, 0.001)
        assertEquals(1L, metrics.errors)
        assertEquals(listOf("show"), metrics.rpcMethods)
        assertFalse(metrics.recent.single().ok)
        assertEquals("error", metrics.logs.single().message)
    }
}
