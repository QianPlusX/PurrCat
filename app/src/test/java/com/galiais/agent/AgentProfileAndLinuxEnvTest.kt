package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.awaitGuestStartLine
import com.galiais.agent.engine.startBootServices
import com.galiais.agent.engine.LinuxManagedService
import kotlinx.coroutines.runBlocking
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.CreateOptions
import com.galiais.agent.engine.LinuxBackupPolicy
import com.galiais.agent.engine.checkedPackages
import com.galiais.agent.engine.isNumericDnsAddress
import com.galiais.agent.engine.due
import com.galiais.agent.engine.sshService
import com.galiais.agent.engine.withProfileDefaults
import com.galiais.agent.engine.ownsProfilePreference
import com.galiais.agent.engine.decodeSettingsEntries
import com.galiais.agent.engine.normalizeEnvironments
import com.galiais.agent.engine.validateGuestRoot
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.AgentProfileCloneOptions
import com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.LinuxBindMount
import com.galiais.agent.engine.LinuxDevicePassthrough
import com.galiais.agent.engine.LinuxDistroCatalog
import com.galiais.agent.engine.LinuxDistroOpsConfig
import com.galiais.agent.engine.LinuxEnvOps
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxEnvRuntimeState
import com.galiais.agent.engine.LinuxEnvStats
import com.galiais.agent.engine.LinuxFileLinks
import com.galiais.agent.engine.storageKey
import com.galiais.agent.engine.LinuxDiskUsage
import com.galiais.agent.engine.LinuxInstallation
import com.galiais.agent.ui.cacheRatio
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.ui.statusLabel
import com.galiais.agent.ui.storageLabel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeout
import com.galiais.agent.engine.LinuxNetworkConfig
import com.galiais.agent.engine.LinuxRuntimeTuning
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.ui.accountAuthModeLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProfileAndLinuxEnvTest {
    @Test
    fun linuxManagementPreservesAliasesAndCustomEnvironmentNames() {
        for (query in listOf("Linux 管理", "Linux管理", "多 Linux 环境", "多linux环境", "切换发行版", "多发行版管理")) {
            val match = searchSettingsDestinations(query).single { it.route == "settings/linux-envs" }
            assertEquals("Linux 管理", match.title)
        }
        val old = LinuxEnvConfig.defaultPrimary().copy(name = "默认主环境", isDefault = false)
        val other = old.copy(id = "lxother", distroLabel = "Debian", isDefault = true)
        val normalized = normalizeEnvironments(listOf(old, other), RUNTIME_MODE_PROOT)
        val settings = SettingsState(linuxEnvs = normalized)
        assertEquals("主环境", settings.requireLinuxEnv(DEFAULT_LINUX_ENV_ID).name)
        assertEquals(other, settings.defaultLinuxEnv())
        assertEquals("工作机", normalizeEnvironments(listOf(old.copy(name = "工作机")), RUNTIME_MODE_ROOT).first().name)
    }

    @Test
    fun linuxStatsCountRealHardLinksOnce() {
        val dir = java.nio.file.Files.createTempDirectory("linux-links")
        try {
            val first = java.nio.file.Files.write(dir.resolve("one"), byteArrayOf(1, 2))
            val second = java.nio.file.Files.createLink(dir.resolve("two"), first)
            val links = LinuxFileLinks()
            val total = listOf(first, second).sumOf { file ->
                val attrs = java.nio.file.Files.readAttributes(file, "unix:ino,nlink,size")
                if (links.first(attrs["ino"] as Long, (attrs["nlink"] as Number).toLong())) attrs["size"] as Long else 0L
            }
            assertEquals(2L, total)
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test
    fun linuxStateSeparatesPendingMissingAndPartialStorage() {
        val state = LinuxEnvRuntimeState("lxabc")
        assertEquals("检查中", state.statusLabel())
        assertEquals("", state.storageLabel())
        assertEquals("未安装", state.copy(checked = true).statusLabel())
        assertEquals("已停止", state.copy(checked = true, installed = true).statusLabel())
        assertEquals("读取失败", state.copy(storageError = "失败").statusLabel())
        assertEquals("正在统计", state.copy(measuring = true).storageLabel())
        val measured = state.copy(measuredAt = 1, diskBytes = 10240, workspaceBytes = 2048, cacheBytes = 5120)
        assertEquals(0.5f, measured.cacheRatio(), 0.0001f)
        assertEquals("至少 10 KB · 更新中", measured.copy(partial = true, measuring = true).storageLabel())
        assertEquals("10 KB · 上次统计", measured.copy(storageError = "失败").storageLabel())
    }

    @Test
    fun linuxStatsCoalesceRequestsAndExpireOnlyMatchingStorage() = runBlocking {
        var env = LinuxEnvConfig(id = "lxdemo", name = "demo")
        var time = 100L
        var marker = 1L
        val count = AtomicInteger()
        val states = MutableStateFlow<Map<String, LinuxEnvRuntimeState>>(emptyMap())
        val stats = LinuxEnvStats(this, states, { listOf(env) }, { time },
            { LinuxInstallation(1, 1, marker, emptySet()) },
            { _, _, _ -> LinuxDiskUsage(count.incrementAndGet().toLong(), 0, 0) })
        val parent = coroutineContext.job
        suspend fun verify(expected: Int, force: Boolean = false) {
            repeat(5) { stats.refresh(env.id, force) }
            while (true) {
                val tasks = parent.children.toList()
                if (tasks.isEmpty()) break
                withTimeout(5000) { tasks.joinAll() }
            }
            assertEquals(expected, count.get())
            assertEquals(expected.toLong(), states.value.getValue(env.id).diskBytes)
        }
        verify(1)
        env = env.copy(name = "renamed")
        time += 59_999L
        verify(1)
        time++
        verify(2)
        verify(3, force = true)
        marker++
        verify(4)
        env = env.copy(tuning = env.tuning.copy(defaultUser = "builder"))
        verify(5)
        env = env.copy(mounts = listOf(LinuxBindMount(hostPath = "/sdcard/a", guestPath = "/mnt/a")))
        verify(6)
        env = env.copy(backend = if (env.backend == RUNTIME_MODE_ROOT) RUNTIME_MODE_PROOT else RUNTIME_MODE_ROOT)
        verify(7)
    }

    @Test
    fun linuxStatsBoundConcurrencyAndDiscardDeletedResults() = runBlocking {
        val envs = (1..5).map { LinuxEnvConfig(id = "lxdemo$it", name = "test$it") }
        var current = envs
        val states = MutableStateFlow<Map<String, LinuxEnvRuntimeState>>(emptyMap())
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val stats = LinuxEnvStats(this, states, { current }, { 1L },
            { env ->
                if (env == envs.last()) error("probe")
                LinuxInstallation(1, 2, 3, emptySet())
            },
            { env, _, checkpoint ->
                val running = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, running) }
                calls.incrementAndGet()
                if (running == 2) started.complete(Unit)
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                    checkpoint()
                    if (env == envs[3]) error("scan")
                    LinuxDiskUsage(40, 10, 0)
                } finally { active.decrementAndGet() }
            })
        stats.refresh()
        try {
            withTimeout(5000) { started.await() }
            assertEquals(4, states.value.values.count { it.installed && it.measuring })
            assertEquals("读取失败", states.value.getValue(envs.last().id).statusLabel())
            stats.refresh(envs[1].id, force = true)
            current = envs.drop(1)
            stats.prune(current.map { it.storageKey() })
        } finally { release.countDown() }
        withTimeout(5000) { states.first { it.values.none { state -> state.measuring } } }
        assertEquals(2, peak.get())
        assertEquals(4, calls.get())
        assertFalse(states.value.containsKey(envs.first().id))
        assertEquals(40L, states.value.getValue(envs[1].id).diskBytes)
        assertTrue(states.value.getValue(envs[3].id).storageError.isNotBlank())
    }


    @Test
    fun legacyDataReadsUseCurrentIdentifiersOnExport() {
        val key = requireNotNull(ConversationKey.parseSessionLink("solbraid://session/codex/ab%20cd"))
        assertEquals("galiais://session/codex/ab%20cd", key.sessionLink)
        assertEquals(key, ConversationKey.parseSessionLink(key.sessionLink))
        assertEquals(key, ConversationKey.parseSessionLink(key.shortSessionLink))
        assertNull(ConversationKey.parseSessionLink("unknown://session/codex/thread"))
        val config = ThemeConfig.fromJson(JSONObject().put("backdropArt", "solbraid_aurora").toString())
        assertEquals("galiais_aurora", config.backdropArt)
        val env = LinuxEnvConfig(id = "lxdemo", name = "demo")
        val old = JSONObject(env.toRecipeJson()).put("schema", "solbraid.linux.recipe.v1")
        val exported = LinuxEnvConfig.fromRecipeJson(old.toString()).toRecipeJson()
        assertEquals("galiais.linux.recipe.v1", JSONObject(exported).getString("schema"))
        assertTrue(LinuxEnvOps.excludedTrees(env).containsAll(listOf("opt/solbraid-profiles", "opt/galiais-profiles")))
    }

    @Test
    fun failedBootStopsOnlyServicesLaunchedByThisAttempt() = runBlocking {
        val services = listOf("existing", "manual", "first", "second", "failure").map { id ->
            LinuxManagedService(id = id, name = id, command = "test", autoStart = id != "manual")
        }
        val active = mutableSetOf("existing")
        val stopped = mutableListOf<String>()
        val error = runCatching {
            startBootServices(services, running = active::contains, start = {
                active.add(it.id)
                if (it.id == "failure") error("failed")
            }, stop = {
                stopped.add(it)
                active.remove(it)
                if (it == "second") error("cleanup")
            })
        }.exceptionOrNull()
        assertEquals("failed", error?.message)
        assertEquals("cleanup", error?.suppressed?.single()?.message)
        assertEquals(listOf("failure", "second", "first"), stopped)
        assertEquals(setOf("existing"), active)
    }

    @Test
    fun guestHandshakeRejectsPartialOrUnboundedReplies() = runBlocking {
        val child = ProcessBuilder("sh", "-c", "printf 'READY 1234\\npartial'; exec sleep 10").start()
        try {
            val reader = child.inputStream.bufferedReader()
            assertEquals("READY 1234", awaitGuestStartLine(reader, child, 2000))
            val failure = runCatching { awaitGuestStartLine(reader, child, 150) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("超时"))
            assertTrue(child.isAlive)
            val huge = "x".repeat(129).reader().buffered()
            assertTrue(runCatching { awaitGuestStartLine(huge, child, 1000) }.isFailure)
        } finally { child.destroyForcibly().waitFor() }
    }

    @Test
    fun profileDefaultsRespectExplicitRoutingAndIsolatedHome() {
        val profile = AgentProfile(id = "cx_test", baseEngineId = "codex", name = "test", model = "m",
            effort = "high", providerId = "p", permissionMode = "on-request",
            extraEnv = mapOf("HOME" to "invalid", "CODEX_HOME" to "invalid", "A" to "1")).normalized()
        assertEquals(mapOf("A" to "1"), profile.extraEnv)
        val defaults = CreateOptions().withProfileDefaults(profile)
        assertEquals("m", defaults.model)
        assertEquals("high", defaults.effort)
        assertEquals("on-request", defaults.permissionMode)
        val official = CreateOptions(providerId = "").withProfileDefaults(profile)
        assertEquals("", official.providerId)
        assertNull(official.model)
        assertNull(official.effort)
        val override = CreateOptions(inheritConfiguration = true)
        assertEquals(override, override.withProfileDefaults(profile))
        assertNull(CreateOptions(model = "alt").withProfileDefaults(profile).effort)
    }

    @Test
    fun packageActionsAndBackupConditionsFailClosed() {
        for (pkgs in listOf(emptyList(), listOf("-y"), listOf("bash:amd64"), listOf("libc6"), listOf("valid","")))
            assertTrue(runCatching { checkedPackages("apt", "remove", pkgs) }.isFailure)
        assertTrue(runCatching { checkedPackages("apt", "install", listOf("libc6-")) }.isFailure)
        assertEquals(listOf("g++"), checkedPackages("apt", "install", listOf("g++")))
        assertNull(LinuxNetworkConfig().sshService())
        assertTrue(runCatching { LinuxNetworkConfig(sshdEnabled = true, sshdPort = 65536).sshService() }.isFailure)
        val ssh = requireNotNull(LinuxNetworkConfig(sshdEnabled = true).sshService())
        assertTrue(ssh.command.contains("ListenAddress=127.0.0.1"))
        assertTrue(ssh.command.contains("AuthenticationMethods=publickey"))
        assertTrue(isNumericDnsAddress("2001:db8::1"))
        assertFalse(isNumericDnsAddress("256.1.1.1"))
        assertFalse(isNumericDnsAddress("user.example"))
        val policy = LinuxBackupPolicy(enabled = true, intervalHours = 2, chargingOnly = true, wifiOnly = true)
        assertFalse(policy.due(7_199_999, 0, true, true))
        assertFalse(policy.due(7_200_000, 0, false, true))
        assertFalse(policy.due(7_200_000, 0, true, false))
        assertTrue(policy.due(7_200_000, 0, true, true))
        assertFalse(policy.copy(enabled = false).due(7_200_000, 0, true, true))
    }

    @Test
    fun staleEnvironmentNeverResolvesToPrimaryAndCleanupIsExact() {
        val primary = LinuxEnvConfig.defaultPrimary()
        val child = primary.copy(id = "lxother", name = "other", isDefault = true)
        val raw = org.json.JSONArray().put(child.toJson()).put(primary.toJson().put("id", "../default"))
            .put(primary.toJson()).put(child.toJson()).toString()
        val envs = normalizeEnvironments(decodeSettingsEntries(raw, LinuxEnvConfig::fromJson), RUNTIME_MODE_PROOT)
        assertEquals(listOf("default", "lxother"), envs.map { it.id })
        assertEquals(RUNTIME_MODE_PROOT, envs.first().backend)
        assertEquals("lxother", envs.single { it.isDefault }.id)
        val state = SettingsState(linuxEnvs = envs)
        assertTrue(runCatching { state.requireLinuxEnv("lxgone") }.isFailure)
        assertEquals(child, state.requireLinuxEnv(child.id))
        assertTrue(ownsProfilePreference("profile.ext.cx_a","cx_a"))
        assertTrue(ownsProfilePreference("conversation.options.root.cx_a.sid","cx_a"))
        assertFalse(ownsProfilePreference("profile.ext.cx_ab","cx_a"))
        assertFalse(ownsProfilePreference("conversation.options.root.cx_b.cx_a.sid","cx_a"))
    }

    @Test
    fun incompleteAndExternalRootFilesCannotBePublished() {
        val tmp = java.nio.file.Files.createTempDirectory("linux-guest").toFile()
        try {
            val guest = tmp.resolve("guest")
            guest.resolve("etc").mkdirs()
            guest.resolve("bin").mkdirs()
            assertTrue(runCatching { validateGuestRoot(guest) }.isFailure)
            val shell = guest.resolve("bin/sh")
            java.nio.file.Files.createSymbolicLink(shell.toPath(), tmp.resolve("outside").apply { writeText("external") }.toPath())
            assertTrue(runCatching { validateGuestRoot(guest) }.isFailure)
            java.nio.file.Files.delete(shell.toPath())
            shell.writeText("shell")
            validateGuestRoot(guest)
            val cfg = LinuxEnvConfig(id = "lxother", name = "other", mounts = listOf(
                LinuxBindMount(hostPath = "/sdcard/data", guestPath = "/mnt/files"),
            ))
            assertTrue(LinuxEnvOps.excludedTrees(cfg).containsAll(listOf("mnt/files", "shared", "opt/galiais-profiles")))
        } finally { tmp.deleteRecursively() }
    }

    @Test
    fun persistedIdsNeverChangeOwnerOrBecomePrimary() {
        val valid = AgentProfile(id = "cx_test", name = "test", baseEngineId = "codex")
        for (id in listOf("cc_test", "../cx_test", "codex", "pi", "cx_")) {
            assertNull(AgentProfile.fromJson(valid.toJson().put("id", id)))
        }
        for (id in listOf("", "../default", "lx /bad", "a".repeat(20))) {
            assertNull(LinuxEnvConfig.fromJson(LinuxEnvConfig.defaultPrimary().toJson().put("id", id)))
        }
    }

    @Test
    fun mountsRejectAliasesAndRuntimeOverlays() {
        fun validate(vararg paths: String) = LinuxEnvOps.validateMounts(LinuxEnvConfig(
            id = "lxtest1", name = "test",
            mounts = paths.map { LinuxBindMount(hostPath = "/sdcard/Projects", guestPath = it) },
        ))
        validate("/mnt/src", "/mnt/dist")
        for (path in listOf("/", "relative", "/mnt/../etc", "/opt/galiais-profiles", "/mnt/a:b", "/mnt//src", "/proc")) {
            assertTrue(path, runCatching { validate(path) }.isFailure)
        }
        assertTrue(runCatching { validate("/mnt/src", "/mnt/src") }.isFailure)
    }

    @Test
    fun recipesNeverReplayHostAccessOrCommands() {
        val env = LinuxEnvConfig(id = "lxrecipe", name = "test", autoStart = true,
            mounts = listOf(LinuxBindMount(hostPath = "/private", guestPath = "/mnt/src")),
            devices = LinuxDevicePassthrough(usb = true),
            distroOps = LinuxDistroOpsConfig(preStartHook = "secret-command", customMirrorUrl = "https://secret-user@domain",
                envVars = mapOf("LANG" to "C", "DATABASE_URL" to "https://secret-user@domain")))
        val raw = env.toRecipeJson()
        assertFalse(raw.contains("secret-"))
        val wrapper = JSONObject(raw).put("env", env.toJson())
        val parsed = LinuxEnvConfig.fromRecipeJson(wrapper.toString())
        assertFalse(parsed.autoStart)
        assertFalse(parsed.devices.usb)
        assertTrue(parsed.mounts.isEmpty())
        assertTrue(parsed.distroOps.preStartHook.isEmpty())
        assertEquals(mapOf("LANG" to "C"), parsed.distroOps.envVars)
        assertTrue(runCatching { LinuxEnvConfig.fromRecipeJson(wrapper.put("schema", "future").toString()) }.isFailure)
    }

    @Test
    fun agentProfileJsonRoundTripAndBaseProtection() {
        val original = AgentProfile(
            id = AgentProfile.newProfileId("claude"),
            baseEngineId = "claude",
            name = "审计分身",
            groupName = "安全套装",
            badgeColorHex = "#0EA5E9",
            defaultLinuxEnvId = "lx12ab34",
            defaultCwd = "/home/agent/audit",
            providerId = "prov-1",
            model = "claude-sonnet-4-6",
            effort = "high",
            permissionMode = "plan",
            systemPromptPrefix = "只读审查模式",
            extraEnv = mapOf("AUDIT_STRICT" to "1"),
            extraCliArgs = listOf("--verbose"),
            cloneOptions = AgentProfileCloneOptions(copyConfig = true, copyAuth = false),
        ).normalized()

        val decoded = AgentProfile.fromJson(original.toJson())
        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertFalse(original.isBase)
        assertTrue(original.id.startsWith("cc_"))

        // 绝不允许伪造基础三 Agent ID 覆盖基准层
        val sanitizedBase = AgentProfile.sanitizeProfileId("codex")
        assertNotEquals("codex", sanitizedBase)
        assertTrue(AgentProfile.fromJson(original.toJson().put("id", "claude")) == null)

        // AgentCatalog 动态挂载克隆同时保持基础内置 Agent 不可变
        AgentCatalog.setClonedProfiles(listOf(original))
        try {
            assertEquals(6, AgentCatalog.baseOnly().size)
            assertEquals(7, AgentCatalog.all().size)
            assertTrue(AgentCatalog.isClonedProfile(original.id))
            assertFalse(AgentCatalog.isClonedProfile("codex"))
            assertFalse(AgentCatalog.isClonedProfile("pi"))
            assertEquals("claude", AgentCatalog.baseEngineOf(original.id))
        } finally {
            AgentCatalog.setClonedProfiles(emptyList())
        }
    }

    @Test
    fun linuxEnvConfigRoundTripRecipeRedactionAndSocketPathBudget() {
        val env = LinuxEnvConfig(
            id = LinuxEnvConfig.newShortEnvId(),
            name = "Alpine 极速区",
            distroId = "alpine",
            distroVersion = "3.21",
            distroLabel = "Alpine 3.21 (musl)",
            backend = RUNTIME_MODE_ROOT,
            sourceKind = "builtin",
            isMusl = true,
            idleSleepMinutes = 15,
            mounts = listOf(LinuxBindMount(hostPath = "/sdcard/Projects", guestPath = "/mnt/projects", readOnly = true)),
            network = LinuxNetworkConfig(
                proxyMode = "custom",
                proxyUrl = "http://user:supersecret@127.0.0.1:7890",
                dnsMode = "custom",
                dnsServers = listOf("223.5.5.5", "1.1.1.1"),
                hostsEntries = listOf("127.0.0.1 dev.local"),
                hostname = "alpine-lab",
                sshdEnabled = true,
                sshdPort = 2223,
            ),
            devices = LinuxDevicePassthrough(usb = true, gpu = true, tun = true, sysMountMode = "ro", customDevNodes = listOf("/dev/net/tun")),
            tuning = LinuxRuntimeTuning(shmSizeMb = 256, hidePid = true, cpuQuotaPercent = 200, memoryMaxMb = 2048, prootNoSeccomp = false),
            distroOps = LinuxDistroOpsConfig(
                mirrorPreset = "tuna",
                envVars = mapOf("LANG" to "C.UTF-8", "API_TOKEN" to "secret-xyz", "DB_PASSWORD" to "pw123"),
            ),
        ).normalized()

        val roundTrip = LinuxEnvConfig.fromJson(env.toJson())
        assertEquals(env, roundTrip)

        // 配方 JSON 必须自动脱敏代理密码与含 TOKEN/PASSWORD 的环境变量
        val recipe = env.toRecipeJson()
        assertFalse(recipe.contains("supersecret"))
        assertFalse(recipe.contains("secret-xyz"))
        assertFalse(recipe.contains("pw123"))
        assertTrue(recipe.contains("C.UTF-8"))

        val imported = LinuxEnvConfig.fromRecipeJson(recipe)
        assertNotEquals(env.id, imported.id)
        assertFalse(imported.isDefault)
        assertEquals("alpine", imported.distroId)
        assertTrue(imported.isMusl)

        // 校验 Android AF_UNIX sun_path 108 字节硬上限安全余量
        val deepestAndroidSocket = "/data/user/999/com.galiais.agent.debug/files/lx/${env.id}/home/agent/.galiais/mux/agent-hub.sock"
        assertTrue("Unix socket path must be < 108 bytes, was ${deepestAndroidSocket.length}", deepestAndroidSocket.toByteArray().size < 108)
    }

    @Test
    fun distroCatalogCoversAllRequestedDistros() {
        val ids = LinuxDistroCatalog.FAMILIES.map { it.distroId }.toSet()
        assertTrue(
            ids.containsAll(
                setOf(
                    "ubuntu", "debian", "alpine", "arch", "fedora", "kali",
                    "rockylinux", "almalinux", "centos", "opensuse", "void",
                    "devuan", "gentoo", "oracle", "openeuler", "amazonlinux", "openwrt",
                ),
            ),
        )
        assertEquals("apk", LinuxDistroCatalog.pkgManagerFor("alpine"))
        assertEquals("apk", LinuxDistroCatalog.pkgManagerFor("openwrt"))
        assertEquals("pacman", LinuxDistroCatalog.pkgManagerFor("arch"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("fedora"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("rockylinux"))
        assertEquals("dnf", LinuxDistroCatalog.pkgManagerFor("openeuler"))
        assertEquals("zypper", LinuxDistroCatalog.pkgManagerFor("opensuse"))
        assertEquals("xbps", LinuxDistroCatalog.pkgManagerFor("void"))
        assertEquals("emerge", LinuxDistroCatalog.pkgManagerFor("gentoo"))
        assertEquals("apt", LinuxDistroCatalog.pkgManagerFor("kali"))
        assertEquals(DEFAULT_LINUX_ENV_ID, LinuxEnvConfig.defaultPrimary(RUNTIME_MODE_PROOT).id)

        // 验证多版本预设、镜像站优先级与任意自定义版本号解析
        val ubuntu = LinuxDistroCatalog.findFamily("ubuntu")!!
        assertTrue(ubuntu.versions.size >= 5)
        val u2404Tuna = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "24.04", "tuna")
        assertTrue(u2404Tuna.rootfsUrlArm64.contains("mirrors.tuna.tsinghua.edu.cn/lxc-images/images/ubuntu/noble/arm64/default/"))
        assertTrue(u2404Tuna.fallbackUrlArm64.contains("partner-images.canonical.com"))

        val u2604 = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "26.04", "tuna")
        assertEquals("resolute", u2604.lxcRelease)
        val uPatch = LinuxDistroCatalog.resolveCustomVersion(ubuntu, "24.04.5", "ustc")
        assertEquals("noble", uPatch.lxcRelease)
        assertTrue(uPatch.rootfsUrlArm64.contains("mirrors.ustc.edu.cn/lxc-images/images/ubuntu/noble/arm64/default/"))
        assertEquals("ubuntu:24.04.5", uPatch.defaultOciRef)

        val alpine = LinuxDistroCatalog.findFamily("alpine")!!
        val a316 = LinuxDistroCatalog.resolveCustomVersion(alpine, "v3.16.2", "tuna")
        assertEquals("3.16.2", a316.version)
        assertEquals("3.16", a316.lxcRelease)
        assertTrue(a316.isMusl)
        assertEquals("alpine:3.16.2", a316.defaultOciRef)

        val debian = LinuxDistroCatalog.findFamily("debian")!!
        val d12 = LinuxDistroCatalog.resolveCustomVersion(debian, "12.8", "official")
        assertEquals("bookworm", d12.lxcRelease)
        assertTrue(d12.rootfsUrlArm64.contains("images.linuxcontainers.org/images/debian/bookworm/arm64/default/"))

        val centos = LinuxDistroCatalog.findFamily("centos")!!
        val c9 = LinuxDistroCatalog.resolveCustomVersion(centos, "9", "tuna")
        assertEquals("9-Stream", c9.lxcRelease)
        assertEquals("quay.io/centos/centos:stream9", c9.defaultOciRef)

        // 验证 Void musl 与 Gentoo openrc / systemd 变体路径
        val voidFamily = LinuxDistroCatalog.findFamily("void")!!
        val voidMusl = LinuxDistroCatalog.resolveCustomVersion(voidFamily, "musl", "tuna")
        assertTrue(voidMusl.isMusl)
        assertTrue(voidMusl.rootfsUrlArm64.endsWith("/voidlinux/current/arm64/musl/"))

        val gentoo = LinuxDistroCatalog.findFamily("gentoo")!!
        val gOpenRc = LinuxDistroCatalog.resolveCustomVersion(gentoo, "openrc", "tuna")
        val gSystemd = LinuxDistroCatalog.resolveCustomVersion(gentoo, "systemd", "tuna")
        assertTrue(gOpenRc.rootfsUrlArm64.endsWith("/gentoo/current/arm64/openrc/"))
        assertTrue(gSystemd.rootfsUrlArm64.endsWith("/gentoo/current/arm64/systemd/"))
    }

    @Test
    fun jsonCleanStrAndAccountPoolNullGuards() {
        val obj = JSONObject()
            .put("nullVal", JSONObject.NULL)
            .put("literalNull", "null")
            .put("upperNull", "NULL")
            .put("undefVal", "undefined")
            .put("blankVal", "   ")
            .put("goodVal", "  pro  ")

        assertNull(obj.cleanStr("missing"))
        assertNull(obj.cleanStr("nullVal"))
        assertNull(obj.cleanStr("literalNull"))
        assertNull(obj.cleanStr("upperNull"))
        assertNull(obj.cleanStr("undefVal"))
        assertNull(obj.cleanStr("blankVal"))
        assertEquals("pro", obj.cleanStr("goodVal"))

        val disc = EngineDiscoveryState.fromJson(
            "antigravity",
            JSONObject()
                .put("loggedIn", true)
                .put("email", JSONObject.NULL)
                .put("plan", "null")
                .put("error", JSONObject.NULL),
        )
        assertEquals("", disc.email)
        assertEquals("", disc.plan)
        assertEquals("", disc.error)

        assertEquals("Google 个人", accountAuthModeLabel("consumer"))
        assertEquals("Google 个人", accountAuthModeLabel("oauth-personal"))
        assertEquals("Enterprise", accountAuthModeLabel("oauth-business"))
        assertEquals("Claude.ai", accountAuthModeLabel("claude.ai"))
        assertEquals("ChatGPT", accountAuthModeLabel("chatgpt"))
        assertEquals("API Key", accountAuthModeLabel("apiKey"))
        assertEquals("", accountAuthModeLabel("null"))
        assertEquals("", accountAuthModeLabel(null))
    }
}
