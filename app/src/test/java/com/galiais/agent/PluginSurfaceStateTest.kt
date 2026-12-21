package com.galiais.agent

import com.galiais.agent.engine.HostPluginInfo
import com.galiais.agent.engine.HostPluginSnapshot
import com.galiais.agent.engine.HostPluginSurface
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.ui.pluginSurfaceKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PluginSurfaceStateTest {
    private val runtime = RuntimeSnapshot("ready", "")
    private val slot = HostPluginUiSlot("local.demo", "dashboard", "nav.tab", surfaceId = "overview")
    private val info = HostPluginInfo(
        slot.pluginId, "测试插件", "1", "", status = "active", enabled = true, uiSlots = listOf(slot),
        surfaces = listOf(HostPluginSurface(slot.pluginId, "overview", "概览")),
        grantedCapabilities = listOf("ui.sdui", "rpc"),
    )
    private val snapshot = HostPluginSnapshot(generationId = "gen-1", plugins = listOf(info))

    private fun key(
        host: HostPluginSnapshot = snapshot, state: RuntimeSnapshot = runtime, cwd: String = "/one",
        target: String = "overview", slotId: String? = null,
    ) = host.pluginSurfaceKey(state, info.id, target, cwd, slotId)

    @Test fun sameGenerationDisableSafeModeAndDisconnectInvalidateLiveSurfaces() {
        for (slotId in listOf(null, slot.id)) {
            val active = key(slotId = slotId)
            assertNull(active.unavailable)
            for (changed in listOf(
                key(snapshot.copy(plugins = listOf(info.copy(status = "disabled", enabled = false))), slotId = slotId),
                key(snapshot.copy(plugins = listOf(info.copy(status = "failed"))), slotId = slotId),
                key(snapshot.copy(plugins = emptyList()), slotId = slotId),
                key(snapshot.copy(safeMode = true), slotId = slotId),
                key(state = runtime.copy(state = "stopped"), slotId = slotId),
                key(host = HostPluginSnapshot(), slotId = slotId),
            )) {
                assertNotEquals(active, changed)
                assertNotNull(changed.unavailable)
            }
        }
    }

    @Test fun formIdentityChangesWithWorkspaceGenerationAndGrantsButNotUnrelatedRefresh() {
        val active = key()
        assertNotEquals(active, key(cwd = "/two"))
        assertNotEquals(active, key(host = snapshot.copy(generationId = "gen-2")))
        assertNotEquals(active, key(state = runtime.copy(mode = "other")))
        assertNotEquals(active, key(snapshot.copy(plugins = listOf(info.copy(grantedCapabilities = listOf("ui.sdui"))))))
        assertEquals(active, key(snapshot.copy(hasLastKnownGood = true)))
        assertEquals(active, key(state = runtime.copy(message = "后台状态变更")))
        assertNotNull(key(target = "removed").unavailable)
        assertNotNull(key(slotId = "removed").unavailable)
    }

    @Test fun pluginWebViewBridgeRequiresTheOpenedGenerationWorkspaceAndRpcGrant() {
        val owner = key(target = "")
        assertTrue(owner.canInvokeRpc("gen-1", "/one"))
        assertFalse(owner.canInvokeRpc("gen-2", "/one"))
        assertFalse(owner.canInvokeRpc("gen-1", "/two"))
        assertFalse(owner.copy(unavailable = "已停用").canInvokeRpc("gen-1", "/one"))
        assertFalse(owner.copy(grants = listOf("ui.panel")).canInvokeRpc("gen-1", "/one"))
    }

    @Test fun staleRequestDoesNotRunOrPublishAfterItsOwnerChanges() = runBlocking {
        val owner = key()
        var live = owner
        var calls = 0
        var published = ""
        suspend fun render() {
            published = owner.request({ live }) {
                calls++
                live = key(cwd = "/two")
                "旧工作区的结果"
            }
        }
        repeat(2) {
            assertTrue(runCatching { render() }.exceptionOrNull() is CancellationException)
        }
        assertEquals(1, calls)
        assertEquals("", published)
        assertEquals("新结果", live.request({ live }) { "新结果" })
        val offline = key(state = runtime.copy(state = "stopped"))
        assertTrue(runCatching { offline.request({ offline }) { calls++ } }.exceptionOrNull() is CancellationException)
        assertEquals(1, calls)
    }
}
