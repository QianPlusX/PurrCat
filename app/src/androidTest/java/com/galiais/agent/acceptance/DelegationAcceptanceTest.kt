package com.galiais.agent.acceptance

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.DelegationNavigationBar
import com.galiais.agent.ui.GaliaisTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DelegationAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()
    private val parent = ConversationKey(EngineKind.CODEX, "delegation-parent")
    private val child = ConversationKey(EngineKind.CLAUDE, "delegation-child")

    @Test fun childReturnControlWorksOnNarrowLargeTextLayout() {
        var opened: ConversationKey? = null
        compose.setContent {
            GaliaisTheme(dark = false) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Box(Modifier.width(320.dp)) {
                        DelegationNavigationBar(parent, emptyList(), "", { opened = it }, {})
                    }
                }
            }
        }
        compose.onNodeWithText("返回父会话").assertIsDisplayed().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(parent, opened) }
    }

    @Test fun parentShowsWaitingChildAndOpensManager() {
        var managed = false
        val run = ActiveDelegationInfo("run", parent, child, EngineKind.CLAUDE, "Review", "Review source",
            "test-model", "high", false, false, 1L, awaitingApproval = true)
        compose.setContent {
            GaliaisTheme(dark = false) {
                DelegationNavigationBar(null, listOf(run), "继承父会话", {}, { managed = true })
            }
        }
        compose.onNodeWithText("子代理 · 1 个").assertIsDisplayed().assertHasClickAction().assertTextContains("1 个待确认").performClick()
        compose.runOnIdle { assertTrue(managed) }
    }

    @Test fun openingLoadedRunningChildAndParentNeverReloadsOrRestarts() {
        val app = compose.activity.application as GaliaisApplication
        compose.runOnUiThread {
            ProtocolFixture(app).use { fixture ->
                val repo = app.conversations
                repo.update(parent) { it.copy(loaded = true, running = true, activeTurnId = "parent-turn") }
                repo.update(child) { it.copy(loaded = true, running = true, activeTurnId = "child-turn",
                    summary = it.summary.copy(parent = parent)) }
                repeat(3) { repo.open(child); repo.open(parent) }
                for (method in listOf("thread/read", "thread/resume", "turn/start", "session/open", "session/prompt", "sessions/load", "sessions/prompt")) {
                    assertTrue("Navigation must not send $method", fixture.sent(method).isEmpty())
                }
                assertEquals("child-turn", repo.state(child)?.activeTurnId)
                assertEquals("parent-turn", repo.state(parent)?.activeTurnId)
                assertEquals(parent, repo.state(child)?.summary?.parent)
                repo.remove(child)
                repo.remove(parent)
            }
        }
    }
}
