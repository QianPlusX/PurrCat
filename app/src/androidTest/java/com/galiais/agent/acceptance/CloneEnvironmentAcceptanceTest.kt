package com.galiais.agent.acceptance

import android.net.Uri
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.ui.CreateAgentCloneDialog
import com.galiais.agent.ui.GaliaisTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CloneEnvironmentAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()
    private val app get() = (compose.activity.application as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
    }

    @Test fun suiteAllowsPiAndRequiresAtLeastOneMember() {
        val application = app
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = true) {
                CreateAgentCloneDialog(application, suiteModeInitial = true, onDismiss = {}, onCreated = {})
            }
        }
        compose.onNodeWithText("创建 3 个分身").assertIsEnabled()
        compose.onNodeWithText("Pi").performClick()
        compose.onNodeWithText("创建 4 个分身").assertIsEnabled()
        for (name in listOf("Pi", "Codex", "Claude Code", "Antigravity")) {
            compose.onNodeWithText(name).performClick()
        }
        compose.onNodeWithText("创建 0 个分身").assertIsNotEnabled()
    }

    @Test fun failedImportDoesNotPublishOrChangeDefault() {
        val application = app
        val before = application.settings.state.value.linuxEnvs.map { it.id to it.isDefault }
        val directory = File(application.filesDir, "lx")
        val previous = directory.list().orEmpty().toSet()
        val input = File.createTempFile("bad-guest-", ".tar", application.cacheDir)
        try {
            input.writeText("incomplete")
            runBlocking {
                assertTrue(runCatching {
                    application.linuxEnvs.createFromLocalTar("incomplete", Uri.fromFile(input), RUNTIME_MODE_PROOT)
                }.isFailure)
            }
            assertEquals(before, application.settings.state.value.linuxEnvs.map { it.id to it.isDefault })
            assertEquals(previous, directory.list().orEmpty().toSet())
            assertEquals(null, application.linuxEnvs.activeTask.value)
        } finally { input.delete() }
    }

    @Test fun staleEditsCannotRecreateDeletedEntries() {
        val application = app
        val settings = application.settings
        val env = LinuxEnvConfig(id = LinuxEnvConfig.newShortEnvId(), name = "test", backend = RUNTIME_MODE_PROOT)
        val profile = AgentProfile(id = AgentProfile.newProfileId("pi"), baseEngineId = "pi", name = "test",
            defaultLinuxEnvId = env.id)
        val original = settings.state.value.defaultLinuxEnv().id
        settings.saveLinuxEnv(env, creating = true)
        try {
            settings.publishAgentProfiles(listOf(profile), updating = false)
            settings.deleteLinuxEnv(env.id)
            assertTrue(runCatching { application.linuxEnvs.saveEnvConfig(env) }.isFailure)
            assertTrue(runCatching { application.linuxEnvs.getEnv(env.id) }.isFailure)
            assertEquals("default", settings.state.value.agentProfile(profile.id)?.defaultLinuxEnvId)
            settings.deleteAgentProfile(profile.id)
            assertTrue(runCatching {
                settings.publishAgentProfiles(listOf(profile.copy(defaultLinuxEnvId = "default")), updating = true)
            }.isFailure)
            assertEquals(original, settings.state.value.defaultLinuxEnv().id)
        } finally {
            settings.deleteAgentProfile(profile.id)
            settings.deleteLinuxEnv(env.id)
        }
    }
}
