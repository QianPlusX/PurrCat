package com.galiais.agent.acceptance

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.FilesScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.TerminalSheet
import com.galiais.agent.ui.files.CodeEditorDialog
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class WorkspaceLayoutAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()
    private val app get() = compose.activity.application as GaliaisApplication

    @Test fun fileToolbarSwitchesBetweenSearchAndBrowsingWithoutRoot() {
        val application = app
        @Suppress("UNCHECKED_CAST")
        val root = getField(application.runtime, "rootAvailableFlow") as MutableStateFlow<Boolean?>
        val old = root.value
        try {
            root.value = false
            compose.setContent {
                GaliaisTheme(dark = false, reducedMotion = true) {
                    FilesScreen(application, Modifier, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                }
            }
            compose.onNodeWithContentDescription("搜索文件").assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("关闭搜索").assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription("更多工具").assertIsDisplayed()
        } finally {
            root.value = old
        }
    }

    @Test fun emptyTerminalOffersOptionsWithoutOpeningASession() {
        val application = app
        val manager = application.envSsh.nativeTerminals
        val initial = manager.sessions.value.size
        compose.setContent {
            GaliaisTheme(dark = true, reducedMotion = true) {
                TerminalSheet(application, application.filesDir.path, onDismiss = {})
            }
        }
        compose.onNodeWithText("PurrCat 终端").assertIsDisplayed()
        compose.onNodeWithContentDescription("终端选项").performClick()
        compose.onNodeWithText("外观、配色与自适应排版").assertIsDisplayed()
        compose.runOnIdle { assertEquals(initial, manager.sessions.value.size) }
    }

    @Test fun localEditorLoadsFileAndTogglesFindBarWithoutChangingContent() {
        val application = app
        val file = File.createTempFile("workspace-", ".txt", application.getExternalFilesDir(null))
        val data = "工作区示例"
        try {
            file.writeText(data)
            val ref = FileRef(FileScope.ANDROID_STORAGE, file.absolutePath)
            compose.setContent {
                GaliaisTheme(dark = false, reducedMotion = true) {
                    CodeEditorDialog(application, ref, onDismiss = {})
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithText(data, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("查找替换").performClick()
            compose.onNodeWithContentDescription("关闭查找").performClick()
            compose.onNodeWithText(data, substring = true).assertIsDisplayed()
            assertEquals(data, file.readText())
        } finally {
            file.delete()
        }
    }
}
