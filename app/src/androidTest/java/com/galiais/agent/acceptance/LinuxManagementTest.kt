package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.os.SystemClock
import android.system.Os
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test

class LinuxManagementTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = (inst.targetContext.applicationContext as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
    }

    private fun withEnvironments(block: (LinuxEnvConfig, LinuxEnvConfig, File) -> Unit) {
        val first = LinuxEnvConfig(id = LinuxEnvConfig.newShortEnvId(), name = "编译环境", backend = RUNTIME_MODE_PROOT,
            distroLabel = "Debian 13", distroId = "debian", distroVersion = "13")
        val second = LinuxEnvConfig(id = LinuxEnvConfig.newShortEnvId(), name = "测试环境", backend = RUNTIME_MODE_PROOT,
            distroLabel = "Alpine 3.21", distroId = "alpine", distroVersion = "3.21")
        val owned = mutableListOf<Pair<LinuxEnvConfig, File>>()
        try {
            for (env in listOf(first, second)) {
                val root = LinuxEnvOps.resolveEnvRoot(app, env)
                check(app.settings.state.value.linuxEnv(env.id) == null && root.mkdirs())
                owned.add(env to root)
                File(root, ".galiais-ready").writeText("fixture")
                File(root, "home/agent/workspace").apply { mkdirs() }.resolve("file").writeBytes(ByteArray(16384) { 1 })
                app.settings.saveLinuxEnv(env, creating = true)
            }
            block(first, second, owned.first().second)
        } finally {
            for ((env, root) in owned) {
                app.settings.deleteLinuxEnv(env.id)
                root.deleteRecursively()
                val backups = File(app.filesDir, "lx-backups/${env.id}")
                if (backups.isDirectory) check(backups.delete())
            }
        }
    }

    @Test fun publishesEveryInstallationBeforeWalkingTheFirstTree() = withEnvironments { first, second, root ->
        val tree = File(root, "usr/lib").apply { mkdirs() }
        repeat(6000) { File(tree, "lib$it").createNewFile() }
        val manager = app.linuxEnvs
        runBlocking {
            withTimeout(15000) {
                val start = SystemClock.elapsedRealtimeNanos()
                manager.refreshAllStates()
                val initial = manager.states.first { it[first.id]?.installed == true && it[second.id]?.installed == true }
                val ready = SystemClock.elapsedRealtimeNanos()
                val done = manager.states.first { (it[first.id]?.diskBytes ?: 0L) > 0 && (it[second.id]?.diskBytes ?: 0L) > 0 }
                val end = SystemClock.elapsedRealtimeNanos()
                val result = "files=6000 readyUs=${(ready-start)/1000} completeUs=${(end-start)/1000} firstBytesAtReady=${initial[first.id]?.diskBytes}"
                check(initial[first.id]?.diskBytes == 0L) { result }
                val measured = done.getValue(first.id)
                check(measured.workspaceBytes > 0 && measured.measuredAt != null)

                // A missing sibling marker proves that the second batch has finished probing.
                check(File(LinuxEnvOps.resolveEnvRoot(app, second), ".galiais-ready").delete())
                val returning = SystemClock.elapsedRealtimeNanos()
                val observer = launch { manager.observeStates(null) }
                val cached = try {
                    manager.states.first { it[second.id]?.let { state -> state.checked && !state.installed } == true }
                } finally { observer.cancelAndJoin() }
                val cachedUs = (SystemClock.elapsedRealtimeNanos() - returning) / 1000
                check(cached.getValue(first.id) == measured)
                DeviceEvidence.write("linux-timing.txt", "$result returnUs=$cachedUs".toByteArray(), "text/plain")
            }
        }
    }

    private fun capture(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("linux-$name.png", bytes.toByteArray(), "image/png")
    }

    @Test fun managerShowsConfiguredEnvironmentsAndOpensDetails() = withEnvironments { first, _, _ ->
        IsolatedTestDisplay(densityDpi = 500).use { display ->
            val target = app
            var detail = ""
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        LinuxEnvManagerScreen(target, remember { SnackbarHostState() }, {}, { detail = it }, {}, {})
                    }
                }
            }
            compose.onNodeWithText(first.name).assertIsDisplayed()
            compose.waitUntil(5000) { target.linuxEnvs.states.value[first.id]?.measuredAt != null }
            compose.onNodeWithText("未安装").assertIsDisplayed()
            compose.onAllNodesWithText("已停止").assertCountEquals(2)
            capture("list")
            compose.onNodeWithText("Linux 管理").assertIsDisplayed()
            compose.onNodeWithText(first.name).performClick()
            compose.runOnIdle { check(detail == first.id) }
            compose.onNodeWithText("新建环境").performClick()
            compose.onNodeWithText("新建 Linux 环境").assertIsDisplayed()
            compose.onNodeWithText("运行模式").assertIsDisplayed()
        }
    }

    @Test fun directDetailRefreshesOnlyThisEnvironment() = withEnvironments { first, second, root ->
        val target = app
        val states = target.linuxEnvs.states
        val backups = File(target.filesDir, "lx-backups/${first.id}")
        check(target.linuxEnvs.listSnapshots(first.id).isEmpty() && !backups.exists())
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true) {
                        LinuxEnvDetailScreen(target, first.id, remember { SnackbarHostState() }, {}, {})
                    }
                }
            }
            compose.waitUntil(5000) { states.value[first.id]?.measuredAt != null }
            compose.onNodeWithText("已停止").assertIsDisplayed()
            val usage = states.value.getValue(first.id)
            check(usage.installed && usage.workspaceBytes > 0L && states.value[second.id] == null)
            File(root, "var/cache").apply { mkdirs() }.resolve("package").writeBytes(ByteArray(65536) { 7 })
            compose.onNodeWithContentDescription("刷新状态").performClick()
            compose.waitUntil(5000) { (states.value[first.id]?.cacheBytes ?: 0L) > usage.cacheBytes }
            check(states.value[second.id] == null)
            val updated = states.value.getValue(first.id)
            compose.onNodeWithText(updated.storageLabel(details = true)).assertIsDisplayed()
            compose.onNodeWithText(formatEnvSize(updated.diskBytes).substringBefore(' ')).assertIsDisplayed()
            check(!backups.exists())
            capture("detail")
        }
    }

    @Test fun storageExcludesMountsAndLinksAndValidatesMarker() = withEnvironments { first, _, root ->
        val env = first.copy(mounts = listOf(LinuxBindMount(hostPath = "/sdcard/Download", guestPath = "/mnt/docs")))
        fun measure() = LinuxEnvOps.computeSafeDiskStats(app, env, checkNotNull(LinuxEnvOps.installation(app, env))) {}
        val before = measure()
        val workspace = File(root, "home/agent/workspace")
        // App sandboxes may deny link(2). The JVM case also checks a real hard link.
        try {
            Os.link(File(workspace, "file").path, File(workspace, "alias").path)
        } catch (e: android.system.ErrnoException) {
            if (e.errno != android.system.OsConstants.EACCES) throw e
        }
        for (path in listOf("mnt/docs", "shared", "sdcard")) {
            File(root, path).apply { mkdirs() }.resolve("excluded").writeBytes(ByteArray(32768) { 1 })
        }
        Os.symlink(File(root, "shared/excluded").path, File(workspace, "link").path)
        check(before.workspace > 0 && !before.partial && measure() == before)
        val marker = File(root, ".galiais-ready")
        check(marker.delete() && LinuxEnvOps.installation(app, env) == null)
        Os.symlink(File(workspace, "file").path, marker.path)
        check(runCatching { LinuxEnvOps.installation(app, env) }.isFailure)
    }
}
