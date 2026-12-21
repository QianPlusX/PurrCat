package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class BotRoomAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = (inst.targetContext.applicationContext as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
    }

    @Test fun pluginDriverSelectionRequiresRebindingAfterUpdate() {
        val host = app
        val plugin = HostPluginInfo("demo.bot", "本地工具", "1.0.0", "", enabled = true, status = "active",
            executionTier = "process-isolated", grantedCapabilities = listOf("bot.driver", "agent.driver"))
        val driver = HostAgentDriver("demo.stats", "字符统计", "plugin-driver", executable = true,
            pluginId = plugin.id, botBinding = "demo.bot:" + "a".repeat(64))
        var plugins by mutableStateOf(HostPluginSnapshot(plugins = listOf(plugin), drivers = listOf(driver)))
        var route by mutableStateOf(RoleRouteConfig("codex"))
        IsolatedTestDisplay(densityDpi = 420).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.background(G.surface)) {
                            BotDriverSelector(host, plugins, route, loadModels = { listOf("lines" to "统计行数") }) {
                                route = it
                            }
                        }
                    }
                }
            }
            compose.waitUntil(6_000) {
                compose.onAllNodesWithText(driver.name).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText(driver.name).performClick()
            compose.onNodeWithText("统计行数").performClick()
            compose.runOnIdle {
                check(route.pluginBinding == driver.botBinding && route.model == "lines" && route.providerId == "")
                plugins = plugins.copy(drivers = listOf(driver.copy(botBinding = "demo.bot:" + "b".repeat(64))))
            }
            compose.onNodeWithText("驱动已变化", substring = true).assertIsDisplayed()
            compose.onNodeWithText("统计行数").assertDoesNotExist()
            compose.onNodeWithText(driver.name).performClick()
            compose.runOnIdle { check(route.pluginBinding == plugins.drivers.single().botBinding && route.model == null) }
            compose.onNodeWithText("内置 Agent").performClick()
            compose.runOnIdle { check(route.pluginBinding == null) }
        }
    }

    @Test fun portraitsDistinguishTwentyMembersOnOneEngine() {
        val ids = listOf("Aa", "BB") + (3..20).map { "avatar-$it" }
        val space = ids.fold(BotSpace("fixture")) { data, id ->
            data.withProfile(BotProfile(id, id, RoleRouteConfig("codex")))
        }
        var classic by mutableStateOf(false)
        IsolatedTestDisplay(densityDpi = 420).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(if (classic) ThemeConfig() else ThemeConfig.DEFAULT, dark = classic) {
                        Column(Modifier.testTag("portraits").background(G.surface)) {
                            ids.chunked(4).forEach { row ->
                                Row {
                                    row.forEach { id ->
                                        Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                                            BotPortraits(space, listOf(id), if (classic) 26.dp else 80.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(6_000) {
                compose.onAllNodesWithTag("portraits").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            val grid = compose.onNodeWithTag("portraits")
            for (small in listOf(false, true)) {
                compose.runOnIdle { classic = small }
                capture(if (small) "avatars-small" else "avatars", grid)
                checkDistinctCells(grid, 4, ids)
            }
        }
    }

    @Test fun everyPortraitLayerChangesTheRoomThumbnail() {
        val samples = buildList {
            add(0)
            var stride = 1
            for (count in listOf(BotAvatar.BACKGROUNDS, BotAvatar.COATS, BotAvatar.MARKINGS, BotAvatar.ACCESSORIES,
                BotAvatar.EXPRESSIONS, BotAvatar.OUTLINES, BotAvatar.COLLARS)) {
                for (value in 1 until count) add(stride * value)
                stride *= count
            }
        }
        IsolatedTestDisplay(densityDpi = 420).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.testTag("variants").background(G.surface)) {
                            for (row in samples.chunked(5)) Row {
                                for (code in row) Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                                    BotPortrait(BotAvatar(code), 26.dp)
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(6_000) {
                compose.onAllNodesWithTag("variants").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            val grid = compose.onNodeWithTag("variants")
            capture("variants", grid)
            checkDistinctCells(grid, 5, samples.map(Int::toString))
        }
    }

    private fun checkDistinctCells(grid: SemanticsNodeInteraction, columns: Int, labels: List<String>) {
        val sheet = grid.captureToImage().asAndroidBitmap()
        val side = sheet.width / columns
        val cells = labels.indices.map { Bitmap.createBitmap(sheet, it % columns * side, it / columns * side, side, side) }
        for (i in cells.indices) for (j in 0 until i) {
            check(!cells[j].sameAs(cells[i])) { "Duplicate portrait for ${labels[i]} and ${labels[j]}" }
        }
    }

    @Test fun legacyProfilesGetUniqueAvatarsOnFirstOpenAndKeepThemOnDisk() = runBlocking {
        val env = "legacy-" + UUID.randomUUID()
        val host = object : SuperAgentHost by RepositorySuperAgentHost(app.conversations, app.runtime, app.settings) {
            override val environment = env
        }
        val profiles = listOf("规划师", "开发者", "评审员", "验收员").mapIndexed { index, name ->
            BotProfile(name = name, route = RoleRouteConfig(if (index < 2) "codex" else "claude", "", "Qwen3.8-Flash-Next"),
                instructions = "示例职责-$index", privateMemory = "示例记忆-$index")
        }
        val empty = BotSpace(env)
        try {
            val migrated = BotDatabase(app).use { database ->
                for (profile in profiles) {
                    val legacy = JSONObject(BotCodec.encode(profile)).apply { remove("avatar") }
                    database.writableDatabase.execSQL("INSERT INTO records(env,kind,id,body) VALUES(?,'bot',?,?)",
                        arrayOf(env, profile.id, legacy.toString()))
                }
                check(database.load(env).profiles == profiles)
                val manager = BotCoordinator(host, database, this)
                manager.connect(ready = false)
                checkNotNull(manager.state.value.space)
            }
            val avatars = migrated.profiles.map { it.avatar }
            check(avatars.all { it.valid } && avatars.distinct().size == profiles.size)
            check(avatars.map { it.coat }.distinct().size == profiles.size)
            check(avatars.map { it.accessory }.distinct().size == profiles.size)
            check(migrated.profiles.map { it.copy(avatar = BotAvatar(-1)) } == profiles)
            BotDatabase(app).use { database ->
                check(database.load(env) == migrated)
                val manager = BotCoordinator(host, database, this)
                manager.connect(ready = false)
                check(manager.state.value.space == migrated)
            }
        } finally {
            BotDatabase(app).use { it.save(it.load(env), empty) }
        }
    }

    @Test fun avatarPreviewCancelsSavesAndGivesCopiesANewFace() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(8_000) { bots.state.value.space != null }
        val env = checkNotNull(bots.state.value.space).env
        val member = BotProfile(name = "规划师", route = RoleRouteConfig("codex", "", "Qwen3.8-Flash-Next"),
            instructions = "梳理需求，拆解任务", privateMemory = "私聊草稿")
        val copyName = "副本" + UUID.randomUUID().toString().take(8)
        fun update(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { block() } }
        fun stored() = runBlocking { BotDatabase(owner).use { it.load(env) } }
        fun face(): Bitmap {
            val image = compose.onNodeWithTag("bot-avatar").captureToImage().asAndroidBitmap()
            val side = image.width * 2 / 3
            return Bitmap.createBitmap(image, (image.width - side) / 2, (image.height - side) / 2, side, side)
        }
        fun edit() = compose.onNodeWithContentDescription("编辑${member.name}").performClick()
        fun tap(label: String) = compose.onNodeWithText(label).performTouchInput { click() }
        try {
            update { bots.saveProfile(env, member) }
            val original = stored().profile(member.id)
            check(original.avatar.valid)
            IsolatedTestDisplay(densityDpi = 420).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = false, reducedMotion = true) {
                            InWindowPopoverHost(Modifier.fillMaxSize()) {
                                BotCenterScreen(owner, remember { SnackbarHostState() }, {}, {})
                            }
                        }
                    }
                }
                compose.waitUntil(6_000) {
                    compose.onAllNodesWithText("Bot").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                tap("Bot")
                edit()
                val seen = mutableListOf(face())
                repeat(6) {
                    tap("换头像")
                    val next = face()
                    check(seen.none { it.sameAs(next) }) { "Preview repeated" }
                    seen += next
                }
                tap("取消")
                check(original == stored().profile(member.id))
                edit()
                check(face().sameAs(seen.first())) { "Canceled preview persisted" }
                tap("换头像")
                val preview = face()
                capture("avatar-editor")
                tap("保存")
                compose.waitUntil(5_000) { bots.state.value.space?.profile(member.id)?.avatar != original.avatar }
                val saved = stored().profile(member.id)
                check(saved.avatar != original.avatar && saved.copy(avatar = original.avatar) == original)
                edit()
                check(face().sameAs(preview)) { "Reopened portrait differs from saved preview" }
                tap("取消")
                compose.onNodeWithContentDescription("复制${member.name}").performClick()
                check(!face().sameAs(preview))
                compose.onNodeWithTag("bot-name").performTextReplacement(copyName)
                tap("保存")
                compose.waitUntil(5_000) { bots.state.value.space?.profiles?.any { it.name == copyName } == true }
                val copy = stored().profiles.single { it.name == copyName }
                check(copy.avatar.valid && copy.avatar != saved.avatar && copy.id != saved.id)
                check(copy.route == saved.route && copy.instructions == saved.instructions && copy.privateMemory.isEmpty())
            }
        } finally {
            update {
                val created = bots.state.value.space?.profiles.orEmpty().filter { it.id == member.id || it.name == copyName }
                for (bot in created) bots.deleteProfile(env, bot.id)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun modelMenuReceivesTouchesAndBackBeforeBotEditor() {
        val owner = app
        val hub = owner.conversations.hub
        val catalog = getField(hub, "globalModels") as MutableMap<String, List<ModelOption>>
        val statuses = getField(hub, "statusesFlow") as MutableStateFlow<Map<String, AgentRuntimeStatus>>
        val runtime = getField(owner.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val engine = "antigravity"
        val oldModels = catalog[engine]
        val oldStatuses = statuses.value
        val oldRuntime = runtime.value
        val draft = BotProfile(name = "复核", route = RoleRouteConfig(engine, "", "sample-1"), avatar = BotAvatar(0))
        val space = BotSpace("fixture", profiles = listOf(draft))
        var visible by mutableStateOf(true)
        try {
            inst.runOnMainSync {
                catalog[engine] = (1..9).map { ModelOption("sample-$it", "样例模型 $it") }
                statuses.value = oldStatuses + (engine to AgentRuntimeStatus(engine, installed = true))
                runtime.value = RuntimeSnapshot("ready", "Device acceptance")
            }
            IsolatedTestDisplay(densityDpi = 420).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = false, reducedMotion = false) {
                            InWindowPopoverHost(Modifier.fillMaxSize()) {
                                if (visible) BotEditor(owner, space, draft, { visible = false }, { error("Unexpected save") })
                            }
                        }
                    }
                }
                compose.waitUntil(6_000) {
                    compose.onAllNodesWithText("样例模型 1").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                fun open(index: Int) {
                    compose.onNodeWithText("样例模型 $index").performScrollTo().performTouchInput { click() }
                    compose.onNodeWithText("样例模型 3").assertIsDisplayed()
                }
                open(1)
                capture("model-menu")
                compose.onNodeWithText("样例模型 2").performTouchInput { click() }
                compose.onNode(hasSetTextAction() and hasText("sample-2")).assertExists()
                compose.onNodeWithText("样例模型 3").assertDoesNotExist()
                open(2)
                inst.runOnMainSync { display.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithText("样例模型 3").assertDoesNotExist()
                compose.onNodeWithText("编辑 Bot").assertIsDisplayed()
                open(2)
                compose.onRoot().performTouchInput { click(topLeft + Offset(12f, 12f)) }
                compose.onNodeWithText("样例模型 3").assertDoesNotExist()
                inst.runOnMainSync {
                    catalog[engine] = (1..40).map { ModelOption("sample-$it", "样例模型 $it") }
                }
                compose.onNodeWithText("刷新模型").performScrollTo().performTouchInput { click() }
                open(2)
                compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
                compose.onNodeWithText("样例模型 40").performTouchInput { click() }
                compose.onNode(hasSetTextAction() and hasText("sample-40")).assertExists()
                compose.onNodeWithText("取消").performTouchInput { click() }
                compose.onNodeWithText("编辑 Bot").assertDoesNotExist()
                compose.runOnIdle { visible = true }
                compose.onNode(hasSetTextAction() and hasText("sample-1")).assertExists()
            }
        } finally {
            inst.runOnMainSync {
                runtime.value = oldRuntime
                statuses.value = oldStatuses
                if (oldModels == null) catalog.remove(engine) else catalog[engine] = oldModels
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun centerKeepsEachSearchWhenTabsChangeQuickly() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(8_000) { bots.state.value.space != null }
        val flow = getField(bots, "mutable") as MutableStateFlow<BotState>
        val previous = flow.value
        val member = BotProfile(name = "审阅员", route = RoleRouteConfig("codex"))
        val room = BotRoom(title = "计划讨论", cwd = "/workspace", members = listOf(member.id))
        val profiles = listOf(member) + (1..18).map { BotProfile(name = "审阅$it", route = member.route) }
        val space = BotSpace(checkNotNull(previous.space).env, profiles, listOf(room)).repairAvatars()
        try {
            inst.runOnMainSync { flow.value = BotState(space) }
            IsolatedTestDisplay(densityDpi = 420).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = true, reducedMotion = false) {
                            InWindowPopoverHost(Modifier.fillMaxSize()) {
                                BotCenterScreen(owner, remember { SnackbarHostState() }, {}, {})
                            }
                        }
                    }
                }
                compose.waitUntil(6_000) {
                    compose.onAllNodesWithText(room.title).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                val field = compose.onNode(hasSetTextAction())
                field.performTextReplacement("不存在")
                compose.onNodeWithText("未找到房间").assertIsDisplayed()
                compose.onNodeWithText("Bot").performTouchInput { click() }
                compose.onNodeWithText(member.name).assertIsDisplayed()
                field.performTextReplacement("审阅")
                compose.mainClock.autoAdvance = false
                try {
                    for (label in listOf("房间", "Bot", "任务", "房间")) {
                        compose.onNodeWithText(label).performTouchInput { click() }
                        compose.mainClock.advanceTimeBy(64)
                    }
                } finally {
                    compose.mainClock.autoAdvance = true
                }
                compose.onNodeWithText("未找到房间").assertIsDisplayed()
                compose.onNode(hasText("不存在") and hasSetTextAction()).assertIsDisplayed()
                compose.onNodeWithText("Bot").performTouchInput { click() }
                compose.onNode(hasText("审阅") and hasSetTextAction()).assertIsDisplayed()
                compose.onNodeWithText(member.name).assertIsDisplayed()
                compose.onNode(hasScrollToIndexAction()).performScrollToIndex(12)
                val row = compose.onNodeWithText("审阅12")
                val top = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
                compose.onNodeWithText("任务").performTouchInput { click() }
                compose.onNodeWithText("还没有任务").assertIsDisplayed()
                row.assertDoesNotExist()
                compose.onNodeWithText("Bot").performTouchInput { click() }
                check(kotlin.math.abs(row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top - top) <= 1f)
                compose.runOnIdle { flow.value = BotState(BotSpace(space.env)) }
                compose.onNodeWithText("创建第一位 Bot").assertIsDisplayed()
                compose.onNodeWithText("房间").performTouchInput { click() }
                compose.onNodeWithText("还没有房间").assertIsDisplayed()
                compose.onNodeWithTag("bot-create").performTouchInput { click() }
                compose.onNodeWithTag("bot-name").assertIsDisplayed()
                compose.onNodeWithText("取消").performTouchInput { click() }
                compose.onNodeWithTag("bot-name").assertDoesNotExist()
            }
        } finally {
            inst.runOnMainSync { flow.value = previous }
        }
    }

    @Test fun savingNewBotKeepsTypedModelWithoutAnExtraApplyStep() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(8_000) { bots.state.value.space != null }
        val space = checkNotNull(bots.state.value.space)
        val draft = BotProfile(name = "草稿" + UUID.randomUUID().toString().take(8), route = RoleRouteConfig("codex", "", "initial"))
        try {
            IsolatedTestDisplay(densityDpi = 540).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = true, reducedMotion = true) {
                            InWindowPopoverHost(Modifier.fillMaxSize()) {
                                var visible by remember { mutableStateOf(true) }
                                if (visible) BotEditor(owner, space, draft, { error("Unexpected cancel") }, { visible = false })
                            }
                        }
                    }
                }
                compose.waitUntil(6_000) {
                    compose.onAllNodesWithText("新建 Bot").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNode(hasSetTextAction() and hasText("initial")).performScrollTo().performTextReplacement(" custom-v2 ")
                compose.onNodeWithText("保存").performTouchInput { click() }
                compose.waitUntil(6_000) { bots.state.value.space?.profiles?.any { it.id == draft.id } == true }
                val stored = runBlocking { BotDatabase(owner).use { it.load(space.env) } }.profile(draft.id)
                check(stored.route == draft.route.copy(model = "custom-v2")) { "Saved model: ${stored.route.model}" }
            }
        } finally {
            if (bots.state.value.space?.profiles?.any { it.id == draft.id } == true) {
                runBlocking { withContext(Dispatchers.Main) { bots.deleteProfile(space.env, draft.id) } }
            }
        }
    }

    @Test fun offlineBotEditorUsesOnlyTheSelectedProvidersConfiguredModels() {
        val owner = app
        val first = CustomProvider(UUID.randomUUID().toString(), "本地甲", ProviderProtocol.OPENAI_RESPONSES,
            "https://example.invalid/v1", ProviderAuthMode.NONE, (1..8).map { "alpha-$it" })
        val second = first.copy(id = UUID.randomUUID().toString(), name = "本地乙", models = listOf("beta"))
        val draft = BotProfile(name = "审校", route = RoleRouteConfig("codex", first.id, "alpha-1"))
        try {
            IsolatedTestDisplay(densityDpi = 420).use { display ->
                inst.runOnMainSync {
                    owner.settings.saveProvider(first)
                    owner.settings.saveProvider(second)
                    display.activity.setContent {
                        GaliaisTheme(dark = true, reducedMotion = true) {
                            InWindowPopoverHost(Modifier.fillMaxSize()) {
                                BotEditor(owner, BotSpace("fixture"), draft, {}, { error("Unexpected save") })
                            }
                        }
                    }
                }
                compose.waitUntil(6_000) {
                    compose.onAllNodesWithText("新建 Bot").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                fun tap(text: String) = compose.onNode(hasText(text) and hasClickAction() and !hasSetTextAction())
                    .performScrollTo().performTouchInput { click() }
                tap("alpha-1")
                compose.onNodeWithText("alpha-3").assertIsDisplayed().performTouchInput { click() }
                compose.onNode(hasSetTextAction() and hasText("alpha-3")).assertExists()
                tap("alpha-3")
                compose.onNodeWithText("alpha-5").assertIsDisplayed()
                inst.runOnMainSync { owner.settings.saveProvider(first.copy(models = (1..8).map { "revised-$it" })) }
                compose.onNodeWithText("alpha-5").assertDoesNotExist()
                compose.onNodeWithText("revised-1").assertDoesNotExist()
                tap("alpha-3")
                compose.onNodeWithText("revised-1").performTouchInput { click() }
                compose.onNode(hasSetTextAction() and hasText("revised-1")).assertExists()
                tap(second.name)
                compose.onNodeWithText("alpha-3").assertDoesNotExist()
                compose.onNodeWithText("revised-1").assertDoesNotExist()
                tap("beta")
                compose.onNode(hasSetTextAction() and hasText("beta")).assertExists()
                tap("官方服务商")
                compose.onNodeWithText("beta").assertDoesNotExist()
                compose.onNodeWithText("刷新模型").assertDoesNotExist()
            }
        } finally {
            inst.runOnMainSync {
                owner.settings.deleteProvider(first.id)
                owner.settings.deleteProvider(second.id)
            }
        }
    }

    @Test fun roomChooserUsesOrderedRecipientsAndKeepsSchedulingSeparateFromSending() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(10_000) { bots.state.value.space != null }
        val env = checkNotNull(bots.state.value.space).env
        val suffix = UUID.randomUUID().toString().take(8)
        val members = listOf("研究", "复核").map { BotProfile(name = it + suffix, route = RoleRouteConfig("codex")) }
        val group = BotRoom(title = "讨论$suffix", members = members.map { it.id }, cwd = owner.settings.state.value.defaultCwd)
        fun click(text: String) = compose.onNodeWithText(text).performClick()
        fun update(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        try {
            update {
                for (p in members) bots.saveProfile(env, p)
                bots.saveRoom(env, group)
            }
            IsolatedTestDisplay(densityDpi = 540).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true) {
                            val snackbar = remember { SnackbarHostState() }
                            var id by remember { mutableStateOf<String?>(null) }
                            if (id == null) BotCenterScreen(owner, snackbar, {}, { id = it })
                            else BotRoomScreen(owner, snackbar, checkNotNull(id), { id = null }, { error("Unexpected session") })
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithText(group.title).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                click(group.title)
                click("全体 · 分别回答")
                click(members.last().name)
                click(members.first().name)
                click("依次接力")
                click("确认")
                compose.onNodeWithTag("bot-message").performTextReplacement("列出本周需要复核的内容")
                click("定时")
                compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement("1440")
                click("创建")
                compose.waitUntil(5_000) { bots.state.value.space?.routines?.any { it.room == group.id } == true }
                val reread = runBlocking { BotDatabase(owner).use { it.load(env) } }
                val plan = reread.routines.single { it.room == group.id }
                check(plan.minutes == 1440L && plan.mode == BotMode.RELAY && !plan.repeat)
                check(plan.targets == group.members.reversed())
                check(reread.rounds.none { it.room == group.id })
            }
        } finally {
            update {
                if (bots.state.value.space?.rooms?.contains(group) == true) bots.deleteRoom(env, group.id)
                for (p in members) if (bots.state.value.space?.profiles?.any { it.id == p.id } == true) bots.deleteProfile(env, p.id)
            }
        }
    }

    @Test fun roomPolicyRequiresSaveAndSurvivesReopenWithoutSending() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(10_000) { bots.state.value.space != null }
        val env = checkNotNull(bots.state.value.space).env
        val p = BotProfile(name = "执行" + UUID.randomUUID().toString().take(8), route = RoleRouteConfig("codex"))
        val room = BotRoom(title = p.name, cwd = owner.settings.state.value.defaultCwd, members = listOf(p.id))
        fun update(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        fun stored() = runBlocking { BotDatabase(owner).use { it.load(env) } }
        fun openPolicy() = compose.onNodeWithTag("bot-execution-policy").performClick()
        fun choose(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
        try {
            update {
                bots.saveProfile(env, p)
                bots.saveRoom(env, room)
            }
            IsolatedTestDisplay(densityDpi = 540).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true) {
                            val snackbar = remember { SnackbarHostState() }
                            BotRoomScreen(owner, snackbar, room.id, {}, { error("Unexpected session") })
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithTag("bot-execution-policy").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithTag("bot-message").performTextReplacement("保留草稿")
                openPolicy()
                choose("bot-approval-FULL_ACCESS")
                check(!stored().room(room.id).canEdit)
                compose.onNodeWithText("启用完全访问").performClick()
                compose.waitUntil(5_000) {
                    bots.state.value.space?.room(room.id)?.approvalFor(p.id) == BotApproval.FULL_ACCESS
                }
                val persisted = stored()
                check(persisted.privateChat(p.id, room.cwd)?.approvalFor(p.id) == BotApproval.FULL_ACCESS)
                check(persisted.rounds.none { it.room == room.id })
                compose.onNodeWithTag("bot-message").assertTextContains("保留草稿")
                openPolicy()
                compose.onNodeWithTag("bot-approval-FULL_ACCESS").assertIsSelected()
                choose("bot-workspace-READ_ONLY")
                compose.onNodeWithText("保存").performClick()
                compose.waitUntil(5_000) { bots.state.value.space?.room(room.id)?.canEdit == false }
                check(stored().room(room.id).memberApprovals.isEmpty())
            }
        } finally {
            update {
                if (bots.state.value.space?.rooms?.any { it.id == room.id } == true) bots.deleteRoom(env, room.id)
                if (bots.state.value.space?.profiles?.any { it.id == p.id } == true) bots.deleteProfile(env, p.id)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun assignedCodexTitleSurvivesFirstTurnWithoutSampling() = runBlocking {
        val owner = app
        val repo = owner.conversations
        val host = RepositorySuperAgentHost(repo, owner.runtime, owner.settings)
        val snapshot = getField(owner.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
        val title = "讨论 · 校对"
        val rpc = withContext(Dispatchers.Main) { ProtocolFixture(owner, ready = true) }
        try {
            val turn = async(Dispatchers.Main) {
                val options = BotStep("review", "校对", RoleRouteConfig("codex", "", "gpt-5.4"),
                    approval = BotApproval.FULL_ACCESS).options(BotWorkspacePolicy.DIRECT_WORKSPACE)
                val created = repo.codex.create(DEFAULT_WORKSPACE, options)
                check(host.matchesBotPolicy(created, options))
                check(created == key)
                host.title(key, title)
                repo.codex.send(key, "只校对本句")
            }
            compose.waitUntil(5_000) { rpc.sent("model/list").isNotEmpty() }
            rpc.complete(rpc.sent("model/list").single(), jsonOf("data" to org.json.JSONArray().put(jsonOf("model" to "gpt-5.4"))))
            compose.waitUntil(5_000) { rpc.sent("thread/start").isNotEmpty() }
            val thread = JSONObject().put("id", key.id).put("cwd", DEFAULT_WORKSPACE).put("modelProvider", "openai")
            val start = rpc.sent("thread/start").single()
            check(start.getJSONObject("params").getString("approvalPolicy") == "never")
            check(start.getJSONObject("params").getString("sandbox") == "danger-full-access")
            rpc.complete(start, JSONObject().put("thread", thread))
            compose.waitUntil(5_000) { rpc.sent("turn/start").isNotEmpty() }
            val turnRequest = rpc.sent("turn/start").single()
            val params = turnRequest.getJSONObject("params")
            check(params.getString("approvalPolicy") == "never")
            check(params.getJSONObject("sandboxPolicy").getString("type") == "dangerFullAccess")
            rpc.complete(turnRequest, JSONObject().put("turn", JSONObject().put("id", "turn")))
            turn.await()
            inst.waitForIdleSync()
            check(rpc.sent("thread/sample").isEmpty()) { "Assigned title triggered a second model call" }
            val rename = rpc.sent("thread/name/set").single()
            check(rename.getJSONObject("params").getString("name") == title)
            rpc.complete(rename)
            check(repo.state(key)?.summary?.title == title)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                (getField(repo.codex, "attached") as MutableSet<String>).remove(key.id)
                (getField(repo.codex, "newEmptyThreads") as MutableSet<String>).remove(key.id)
                repo.remove(key)
                owner.settings.removeConversationOptions(key)
                rpc.close()
                snapshot.value = previous
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun panelHighlightsChairAndOpensTheirSession() {
        val owner = app
        val bots = owner.conversations.bots
        compose.waitUntil(8_000) { bots.state.value.space != null }
        val flow = getField(bots, "mutable") as MutableStateFlow<BotState>
        val previous = flow.value
        val profiles = listOf("小满", "阿栗", "青禾").mapIndexed { index, name ->
            BotProfile(id = "member-$index", name = name,
                route = RoleRouteConfig(if (index == 1) "claude" else "codex", model = "Qwen3.8-Flash-Next"),
                instructions = listOf("梳理需求，确认范围", "检查交互与无障碍", "主持讨论，汇总下一步")[index])
        }
        val room = BotRoom(title = "移动端设计", cwd = "/workspace/PurrCat",
            members = listOf(profiles.last().id) + profiles.take(2).map { it.id }, mode = BotMode.PANEL)
        val answers = listOf("先让用户看清谁在回答，再精简每条消息下的操作。",
            "窄屏保留成员名和状态。长回复可以从原会话继续阅读。",
            "优先调整发言顺序和主持结论，再检查大字号下的阅读体验。")
        val task = BotRound(room = room.id, prompt = "这一版的房间界面先改哪里？", mode = room.mode,
            steps = profiles.mapIndexed { i, p -> BotStep(p.id, p.name, p.route, BotPhase.DONE, "session-$i", answers[i]) },
            created = System.currentTimeMillis())
        val other = room.copy(id = "second", title = "版本复核", members = room.members.drop(1), mode = BotMode.RELAY)
        val plan = BotRoutine(room = other.id, prompt = "核对今天的构建记录", mode = other.mode,
            targets = other.members, minutes = 60, repeat = true, due = task.created + 3600000L, binding = "fixture")
        val sample = BotSpace(checkNotNull(previous.space).env, profiles, listOf(room, other), listOf(task), listOf(plan)).repairAvatars()
        val opened = mutableListOf<ConversationKey>()
        try {
            inst.runOnMainSync { flow.value = BotState(sample) }
            IsolatedTestDisplay(densityDpi = 420).use { display ->
                val dark = mutableStateOf(false)
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT, dark = dark.value) {
                            val snackbar = remember { SnackbarHostState() }
                            var id by remember { mutableStateOf<String?>(null) }
                            if (id == null) BotCenterScreen(owner, snackbar, {}, { id = it })
                            else BotRoomScreen(owner, snackbar, checkNotNull(id), { id = null }, { opened.add(it) })
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithText(room.title).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                capture("rooms")
                compose.onNodeWithText("Bot").performClick()
                compose.waitForIdle()
                compose.onNodeWithText("阿栗").assertIsDisplayed()
                capture("members")
                compose.onNodeWithText("任务").performClick()
                compose.waitForIdle()
                compose.onNodeWithText(plan.prompt).assertIsDisplayed()
                capture("tasks")
                compose.onNodeWithText("房间").performClick()
                compose.waitForIdle()
                compose.onNodeWithText(plan.prompt).assertDoesNotExist()
                compose.onNodeWithText(room.title).performClick()
                compose.waitForIdle()
                capture("panel")
                compose.runOnIdle { dark.value = true }
                compose.waitForIdle()
                capture("night")
                val chair = checkNotNull(task.chair)
                val bubble = "bot-bubble-${task.id}-${chair.bot}"
                compose.onNodeWithText(chair.text, useUnmergedTree = true).performTouchInput { longClick() }
                compose.onNodeWithText("复制回答").assertIsDisplayed()
                compose.onNodeWithText("记到房间").assertIsDisplayed()
                compose.onNodeWithTag("bot-session-${task.id}-${chair.bot}").assertTextEquals("原会话").performClick()
                compose.runOnIdle { check(opened.single() == chair.key) }
                compose.onNodeWithText("主持").assertIsDisplayed()
                compose.onNodeWithContentDescription("青禾的消息操作").performClick()
                compose.onNodeWithContentDescription("引用青禾的回答").performClick()
                compose.onNodeWithText("取消引用").assertIsDisplayed().performClick()
                compose.onNodeWithText("取消引用").assertDoesNotExist()
                compose.onNodeWithText("全体 · 主持汇总").assertIsDisplayed()
                fun changeAnswer(text: String) {
                    val updated = task.update(chair.copy(text = text))
                    compose.runOnIdle { flow.value = BotState(sample.replace(updated)) }
                    compose.waitForIdle()
                }
                changeAnswer("已确认")
                val shortWidth = compose.onNodeWithTag(bubble).fetchSemanticsNode().boundsInRoot.width
                check(shortWidth < compose.onNodeWithTag("bot-room-history").fetchSemanticsNode().boundsInRoot.width / 2)
                compose.onNodeWithTag(bubble).performTouchInput { longClick() }
                compose.onNodeWithText("选择文本").performClick()
                compose.onNodeWithText("关闭").performClick()
                changeAnswer("**验收结果**\n\n| 页面 | 状态 |\n|---|---|\n| 对话 | 通过 |\n\n```kotlin\nval ready = true\n```")
                val wide = compose.onNodeWithTag(bubble).fetchSemanticsNode().boundsInRoot
                val list = compose.onNodeWithTag("bot-room-history").fetchSemanticsNode().boundsInRoot
                check(wide.width >= list.width * .95f && wide.right <= list.right)
                capture("rich")
                compose.onNodeWithContentDescription("青禾的消息操作").performClick()
                compose.onNodeWithText("记到房间").performClick()
                compose.onNodeWithText("房间设置").assertIsDisplayed()
                compose.onNodeWithText("取消").performClick()
                compose.onNodeWithText("房间设置").assertDoesNotExist()
            }
        } finally {
            inst.runOnMainSync { flow.value = previous }
        }
    }

    private fun capture(name: String, node: SemanticsNodeInteraction = compose.onRoot()) {
        val bitmap = node.captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("bot-ui-$name.png", bytes.toByteArray(), "image/png")
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun narrowRoomFollowsLiveEventsAndKeepsOneSpeaker() {
        val owner = app
        val repo = owner.conversations
        compose.waitUntil(8_000) { repo.bots.state.value.space != null }
        val rooms = getField(repo.bots, "mutable") as MutableStateFlow<BotState>
        val chats = getField(repo, "conversationsFlow") as MutableStateFlow<Map<ConversationKey, ConversationState>>
        val previous = rooms.value
        val person = BotProfile(name = "设计复核员", route = RoleRouteConfig("codex", model = "Qwen3.8-Flash-Next"))
        val room = BotRoom(title = "设计复核", cwd = "/workspace/PurrCat", members = listOf(person.id))
        val step = BotStep(person.id, person.name, person.route, BotPhase.RUNNING, UUID.randomUUID().toString())
        val task = BotRound(room = room.id, prompt = "窄屏也能正常阅读吗？", mode = BotMode.PARALLEL,
            steps = listOf(step), created = System.currentTimeMillis())
        val sample = BotSpace(checkNotNull(previous.space).env, listOf(person), listOf(room), listOf(task)).repairAvatars()
        val key = checkNotNull(step.key)
        val chat = ConversationState(ConversationSummary(key, room.title, "", room.cwd, task.created), running = true)
        fun emit(item: TimelineItem) {
            inst.runOnMainSync { chats.value = chats.value + (key to chat.copy(items = listOf(item))) }
            compose.waitForIdle()
        }
        try {
            inst.runOnMainSync { rooms.value = BotState(sample) }
            IsolatedTestDisplay(densityDpi = 540).use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true) {
                            CompositionLocalProvider(LocalReducedMotion provides true) {
                                BotRoomScreen(owner, remember { SnackbarHostState() }, room.id, {}, { error("Unexpected session") })
                            }
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithText(task.prompt).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                emit(TimelineItem.Reasoning("summary", "", true, mapOf(0 to "核对字号与间距")))
                compose.onNodeWithText("核对字号与间距").assertIsDisplayed()
                emit(TimelineItem.CommandRun("cmd", "npm test", room.cwd, "", null, ItemStatus.RUNNING))
                compose.onNodeWithText("正在运行命令 · npm test").assertIsDisplayed()
                compose.onNodeWithText("核对字号与间距").assertDoesNotExist()
                val message = TimelineItem.AgentMessage("answer", "已检查", streaming = true)
                emit(message)
                compose.onNodeWithText("正在回复").assertIsDisplayed()
                val answer = "已检查窄屏，所有操作都可以直接访问。"
                emit(message.copy(text = answer))
                compose.onAllNodesWithTag("bot-bubble-${task.id}-${step.bot}").assertCountEquals(1)
                compose.runOnIdle {
                    rooms.value = BotState(sample.replace(task.update(step.copy(phase = BotPhase.DONE, text = answer))))
                }
                compose.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText("正在回复").assertDoesNotExist()
                capture("narrow")
                compose.onNodeWithText(task.prompt).performTouchInput { longClick() }
                compose.onNodeWithText("复制消息").assertIsDisplayed()
                compose.onNodeWithContentDescription("关闭消息操作").performClick()
                compose.onNodeWithText("复制消息").assertDoesNotExist()
                compose.onNodeWithText(answer, useUnmergedTree = true).performTouchInput { longClick() }
                compose.onNodeWithText("复制回答").assertIsDisplayed()
                compose.onNodeWithText("记到房间").assertIsDisplayed()
                capture("actions", compose.onNode(isDialog()))
                compose.onNodeWithContentDescription("关闭消息操作").performClick()
                compose.onNodeWithText("复制回答").assertDoesNotExist()
            }
        } finally {
            inst.runOnMainSync { rooms.value = previous; chats.value = chats.value - key }
        }
    }

    @Test fun diskCommitRestoresSessionsAndDeletesOnlyTheSelectedEnvironment() = runBlocking {
        val env = "fixture-" + UUID.randomUUID()
        val a = BotSpace(env)
        val b = BotSpace("other-$env")
        val bot = BotProfile(name = "校对", route = RoleRouteConfig("codex", ""))
        val room = BotRoom(title = "核对", cwd = "/test", members = listOf(bot.id))
        val step = BotStep(bot.id, bot.name, bot.route, BotPhase.RUNNING, "fixture")
        val round = BotRound(room = room.id, prompt = "检查", mode = BotMode.PARALLEL, steps = listOf(step), created = 1L)
        val first = a.withProfile(bot).withRoom(room).copy(rounds = listOf(round))
        val second = first.copy(env = b.env)
        try {
            BotDatabase(app).use {
                it.save(a, first)
                it.save(b, second)
                it.save(first, first.replace(round.update(step.copy(phase = BotPhase.DONE, text = "完成"))))
            }
            BotDatabase(app).use {
                val saved = it.load(env)
                check(saved.round(round.id).completed && saved.round(round.id).steps.single().session == "fixture")
                it.save(saved, a)
                check(it.load(env) == a && it.load(b.env) == second)
            }
        } finally {
            BotDatabase(app).use { it.save(it.load(env), a); it.save(it.load(b.env), b) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun boardSheetUpdatesWhileActiveAndInlineRequestDockShowsInRoom() {
        val owner = app
        val bots = owner.conversations.bots
        val rooms = getField(bots, "mutable") as MutableStateFlow<BotState>
        val reqFlow = getField(owner.conversations, "requestsFlow") as MutableStateFlow<List<PendingRequest>>
        val previousState = rooms.value
        val previousReqs = reqFlow.value
        val env = "fixture-v2-" + UUID.randomUUID()
        val bot = BotProfile(name = "评审", route = RoleRouteConfig("codex", ""), avatar = BotAvatar(3))
        val room = BotRoom(title = "深度协作", cwd = "/test", members = listOf(bot.id))
        val key = ConversationKey(EngineKind.CODEX, "bot-inline-${UUID.randomUUID()}")
        val step = BotStep(bot.id, bot.name, bot.route, BotPhase.RUNNING, key.id)
        val round = BotRound(room = room.id, prompt = "核对权限", mode = BotMode.PARALLEL, steps = listOf(step), created = 100L, seq = 1)
        val sample = BotSpace(env, listOf(bot), listOf(room), listOf(round), knownSessions = setOf(key))
        val approval = PendingRequest.CommandApproval(
            engine = EngineKind.CODEX,
            requestId = "req-inline-1",
            conversation = key,
            command = "git status",
            cwd = "/test",
            reason = "检查工作区状态",
        )
        try {
            inst.runOnMainSync {
                rooms.value = BotState(sample)
                reqFlow.value = listOf(approval)
            }
            IsolatedTestDisplay().use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT, dark = false) {
                            CompositionLocalProvider(LocalReducedMotion provides true) {
                                BotRoomScreen(owner, remember { SnackbarHostState() }, room.id, {}, { error("Unexpected session") })
                            }
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithTag("bot-inline-request-dock").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithTag("bot-inline-request-dock").assertIsDisplayed()
                compose.onNodeWithTag("bot-room-board").performClick()
                compose.onNodeWithText("房间黑板").assertIsDisplayed()
                compose.onNodeWithText("新增条目").performClick()
                compose.onNodeWithTag("bot-board-title").performTextReplacement("接口约束")
                compose.onNodeWithTag("bot-board-content").performTextReplacement("不可修改外部签名")
                compose.onNodeWithContentDescription("关闭黑板").assertExists()
            }
        } finally {
            inst.runOnMainSync {
                rooms.value = previousState
                reqFlow.value = previousReqs
            }
        }
    }

    @Test fun databaseV2PersistsStructuredBoardThreadsAndKnownSessions() = runBlocking {
        val env = "fixture-v2-db-" + UUID.randomUUID()
        val empty = BotSpace(env)
        val bot = BotProfile(
            name = "架构师",
            route = RoleRouteConfig("codex", ""),
            avatar = BotAvatar(5),
            policy = BotProfilePolicy(BotContextStrategy.PERSISTENT_THREAD, BotOutputStyle.STRUCTURED),
            projectMemories = mapOf("/repo" to "遵循单库事务"),
        )
        val key = ConversationKey(EngineKind.CODEX, "sess-v2-1")
        val room = BotRoom(
            title = "架构评审",
            cwd = "/repo",
            members = listOf(bot.id),
            workspacePolicy = BotWorkspacePolicy.ISOLATED_WORKTREE,
            allowEdits = true,
            board = listOf(BotBoardItem(kind = BotBoardKind.DECISION, title = "分表存储", content = "按实体建表")),
            memberThreads = mapOf(bot.id to BotThreadBinding("codex", key.id, "/repo", "", null, 1, 50L)),
            memberJoinSeq = mapOf(bot.id to 0),
            topicResetSeq = 0,
        )
        val space = empty.withProfile(bot).withRoom(room).copy(knownSessions = setOf(key))
        try {
            BotDatabase(app).use { it.save(empty, space) }
            BotDatabase(app).use {
                val loaded = it.load(env)
                check(loaded == space) { "SQLite v2 round-trip mismatch" }
                check(key in loaded.allTrackedBotSessions())
            }
        } finally {
            BotDatabase(app).use { it.save(it.load(env), empty) }
        }
    }
}
