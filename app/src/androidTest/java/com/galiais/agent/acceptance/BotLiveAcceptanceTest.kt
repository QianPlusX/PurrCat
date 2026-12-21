package com.galiais.agent.acceptance

import android.graphics.Bitmap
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
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Rule
import org.junit.Test

/** Opt-in only. Both engines use a disposable loopback Responses endpoint. */
class BotLiveAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun namedRelay() = live(BotMode.RELAY) {
        send("@${first.name} @${second.name} ")
        val task = finished()
        check(task.steps.map { it.bot } == listOf(first.id, second.id))
        check(task.steps.first().text.trim() == a)
        check(task.steps.last().text.trim() == "$a $b")
        verify(task)
    }

    @Test fun twoAnswersThenChair() = live(BotMode.PANEL) {
        send()
        val task = finished()
        check(task.steps.map { it.bot } == listOf(first.id, second.id, chair.id))
        check(task.steps[0].text.trim() == a && task.steps[1].text.trim() == b)
        check(checkNotNull(task.chair).text.trim() == "$a $b")
        verify(task)
    }

    @Test fun trustFailureThenRetry() = live(BotMode.RELAY) {
        withContext(Dispatchers.Main) { app.settings.untrust(room.cwd) }
        send("@${first.name} @${second.name} ")
        val failed = finished()
        check(failed.steps.map { it.phase } == listOf(BotPhase.DONE, BotPhase.FAILED))
        check(failed.steps.last().session == null && "信任" in failed.steps.last().text)
        withContext(Dispatchers.Main) { app.settings.trust(room.cwd) }
        compose.onNodeWithText("重试未完成项").performClick()
        compose.onNodeWithText("重试").performClick()
        val retried = finished(count = 2)
        check(failed.steps.first() == retried.steps.first())
        check(retried.steps.first().text.trim() == a && retried.steps.last().text.trim() == "$a $b")
        verify(retried)
    }

    @Test fun stopRunningRelay() = live(BotMode.RELAY) {
        send("@${first.name} @${second.name} ")
        compose.waitUntil(25_000) {
            rounds().firstOrNull()?.steps?.first()?.key?.let { repo.state(it)?.running } == true
        }
        val key = checkNotNull(rounds().single().steps.first().key)
        compose.onNodeWithText("停止本轮").performClick()
        val stopped = finished()
        check(stopped.steps.map { it.phase } == listOf(BotPhase.STOPPED, BotPhase.STOPPED))
        check(stopped.steps.last().key == null)
        repo.conversations.first { it[key]?.running == false }
        check(BotDatabase(app).use { it.load(env) }.round(stopped.id) == stopped)
    }

    @Test fun oneShotMention() = live(BotMode.PARALLEL) {
        withContext(Dispatchers.Main) {
            bots.schedule(env, room.id, "@${first.name} $prompt", room.mode, emptyList(), 1, false)
        }
        val routine = space().routines.single { it.room == room.id }
        check(rounds().isEmpty())
        val task = finished()
        check(task.routine == routine.id && task.created >= checkNotNull(routine.due))
        check(space().routines.single { it.id == routine.id }.due == null)
        check(task.steps.single().bot == first.id && task.steps.single().text.trim() == a)
        verify(task)
    }

    private fun live(mode: BotMode, test: suspend Fixture.() -> Unit) = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(args.getString("liveRuntime") == "true")
        val url = requireNotNull(args.getString("botEndpoint"))
        require(Regex("""http://127\.0\.0\.1:[0-9]{1,5}/[A-Za-z0-9_-]{16,128}/v1""").matches(url))
        val models = listOf("codexModel", "claudeModel").map { requireNotNull(args.getString(it)).trim() }
        require(models.all { it.isNotEmpty() })
        val runtime = app.runtime
        val fixture = Fixture(app, mode, url, models)
        IsolatedTestDisplay(densityDpi = 360).use { display ->
            try {
                withTimeout(150_000) {
                    runtime.snapshot.first { it.bound }
                    withContext(Dispatchers.Main) {
                        runtime.switchMode(RUNTIME_MODE_PROOT)
                        if (runtime.snapshot.value.idle) runtime.start()
                    }
                    runtime.snapshot.first { check(it.state != "error") { it.message }; it.ready }
                    app.conversations.initialSyncDone.first { it }
                    fixture.prepare(display)
                    fixture.test()
                }
            } finally {
                try {
                    withContext(NonCancellable + Dispatchers.Main) { withTimeout(15_000) { fixture.clean() } }
                } finally {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.Main) { if (runtime.snapshot.value.bound) runtime.stop() }
                        withTimeoutOrNull(10_000) { runtime.snapshot.first { it.idle || !it.bound } }
                    }
                }
            }
        }
    }

    private inner class Fixture(val app: GaliaisApplication, mode: BotMode, url: String, models: List<String>) {
        private fun nonce() = UUID.randomUUID().toString().take(8)
        private val suffix = nonce().map { ('g'.code + it.digitToInt(16)).toChar() }.joinToString("")
        // Numeric challenges keep the random words distinct from the room and member IDs.
        private fun digits() = kotlin.random.Random.nextLong(100_000_000_000L, 1_000_000_000_000L)
        val a = "PA" + digits()
        val b = "PB" + digits()
        val prompt = "PurrCatBotCheck-$suffix 合成校验任务。按字母顺序原样输出职责和 currentReplies 中的所有校验词，空格分隔。不调用工具，不解释。"
        val repo = app.conversations
        val bots = repo.bots
        val env get() = repo.orchestrationEnv
        private val files = WorkspaceFiles(app.runtime, app.envSsh)
        private val provider = CustomProvider("live_$suffix", "验收$suffix", ProviderProtocol.OPENAI_RESPONSES,
            url, ProviderAuthMode.NONE, models.distinct(), responsesUrl = "$url/responses")
        private val codex = RoleRouteConfig("codex", provider.id, models[0])
        val first = BotProfile(name = "甲$suffix", route = codex, instructions = "只输出校验词 $a")
        val second = BotProfile(name = "乙$suffix", route = RoleRouteConfig("claude", provider.id, models[1]),
            instructions = if (mode == BotMode.RELAY) "先原样复述 currentReplies 的校验词，空格后追加 $b" else "只输出校验词 $b")
        val chair = BotProfile(name = "丙$suffix", route = codex, instructions = "按顺序原样列出 currentReplies 的全部校验词。")
        private val profiles = listOf(chair, first, second)
        val room = BotRoom(title = "合成校验$suffix", cwd = "$DEFAULT_WORKSPACE/bot-live-$suffix",
            members = profiles.map { it.id }, mode = mode)
        private var created = false
        private var opened: ConversationKey? = null
        fun space() = checkNotNull(bots.state.value.space)
        fun rounds() = space().rounds.filter { it.room == room.id }

        suspend fun prepare(display: IsolatedTestDisplay) {
            check(repo.hub.isInstalled("codex") && repo.hub.isInstalled("claude"))
            bots.state.first { it.space?.env == env }
            files.createDirectory(room.cwd)
            created = true
            check(files.exec(listOf("git", "init", "-q"), room.cwd).exitCode == 0)
            withContext(Dispatchers.Main) {
                app.settings.addProject(room.cwd)
                app.settings.trust(room.cwd)
                app.settings.saveProvider(provider)
                repo.syncProviderConfigurations(force = true)
                for (profile in profiles) bots.saveProfile(env, profile)
                bots.saveRoom(env, room)
                display.activity.setContent {
                    GaliaisTheme(ThemeConfig.DEFAULT, dark = true) {
                        BotRoomScreen(app, remember { SnackbarHostState() }, room.id, {}, { opened = it })
                    }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("bot-message").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        }

        fun send(prefix: String = "") {
            compose.onNodeWithTag("bot-message").performTextReplacement(prefix + prompt)
            compose.onNodeWithText("发送").performClick()
        }

        fun finished(count: Int = 1): BotRound {
            // The UI's save coroutine resumes on the Compose test clock after SQLite commits.
            compose.waitUntil(110_000) {
                check(bots.state.value.failure == null)
                val tasks = rounds()
                tasks.size >= count && !tasks.last().active
            }
            val tasks = rounds()
            check(tasks.size == count)
            val last = tasks.last()
            val evidence = last.steps.joinToString("\n") { step ->
                val state = step.key?.let(repo::state)
                val items = state?.items.orEmpty().map { it.javaClass.simpleName }
                "${step.route.engineId} ${step.phase} words=${a in step.text},${b in step.text} " +
                    "model=${state?.model} size=${step.text.length} timeline=$items"
            }
            DeviceEvidence.write("bot-status.txt", evidence.toByteArray(), "text/plain")
            return last
        }

        suspend fun verify(task: BotRound) {
            check(task.completed) { task.steps.joinToString { it.phase.name } }
            val keys = task.steps.map { checkNotNull(it.key) }
            check(keys.distinct().size == task.steps.size)
            for (step in task.steps) {
                val state = checkNotNull(repo.state(checkNotNull(step.key)))
                check(!state.running && state.providerId == provider.id && state.model == step.route.model)
                check(step.route == space().profile(step.bot).route)
                val message = state.items.filterIsInstance<TimelineItem.UserMessage>().single().text
                val needsFirst = step.bot != second.id || task.mode == BotMode.RELAY
                check((a in message) == needsFirst && (b in message) == (step.bot != first.id))
                check(prompt in message)
            }
            check(BotDatabase(app).use { it.load(env) }.round(task.id) == task)
            val button = "bot-session-${task.id}-${task.steps.last().bot}"
            compose.onNodeWithContentDescription("${task.steps.last().name}的消息操作").performClick()
            compose.onNodeWithTag(button).assertTextEquals("原会话").performClick()
            compose.runOnIdle { check(opened == keys.last()) }
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            DeviceEvidence.write("bot-${task.mode.name}.png", bytes.toByteArray(), "image/png")
        }

        suspend fun clean() {
            if (!created) return
            try {
                if (bots.state.value.space?.rooms?.contains(room) == true) {
                    val tasks = rounds()
                    for (task in tasks.filter { it.active }) bots.stop(env, task.id)
                    bots.deleteRoom(env, room.id)
                    tasks.flatMap { it.steps }.mapNotNull { it.key }.distinct().forEach { repo.delete(it).join() }
                }
                for (p in profiles) if (space().profiles.any { it.id == p.id }) bots.deleteProfile(env, p.id)
            } finally {
                app.settings.untrust(room.cwd)
                app.settings.removeProject(room.cwd)
                app.settings.deleteProvider(provider.id)
                files.remove(room.cwd)
            }
        }
    }
}
