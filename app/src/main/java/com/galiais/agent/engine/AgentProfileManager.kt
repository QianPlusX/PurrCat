package com.galiais.agent.engine

import android.app.Application
import com.galiais.agent.deleteManagedTree
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal suspend fun <T> materializeSessionBridge(
    prompt: String,
    create: suspend () -> T,
    deliver: suspend (T, String) -> Unit,
    verify: suspend (T) -> Unit,
): T {
    require(prompt.isNotBlank()) { "源会话没有可迁移的对话上下文" }
    val target = create()
    deliver(target, prompt)
    verify(target)
    return target
}

/**
 * 克隆 Agent 管理器与跨环境会话复制引擎：
 * - 基础三 Agent（codex / claude / antigravity）永久只读保护，任何克隆编辑或删除绝不污染基础层；
 * - 物理存储锚定在 Android `filesDir/ap/<profileId>/`，跨所有 Linux 发行版通用且支持彻底零残留清理；
 * - 策略 1 跨环境会话复制：同引擎原生保真复制 + 跨引擎/跨发行版通用上下文桥接。
 */
class AgentProfileManager(
    private val app: Application,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val conversations: ConversationRepository,
) {
    private val profileLock = Mutex()
    private val profilesHostRoot = File(app.filesDir, "ap")

    fun hostDirFor(profileId: String): File {
        require(AgentProfile.matchesEngine(profileId, AgentCatalog.baseEngineOf(profileId))) { "分身编号无效" }
        return File(profilesHostRoot, profileId)
    }

    /** 克隆单个 Agent（以默认基础层或另一个已有克隆为模板，按 6 个维度精细勾选复制范围）。 */
    suspend fun createClone(
        baseEngineId: String,
        name: String,
        groupName: String = "",
        sourceProfileId: String? = null,
        options: AgentProfileCloneOptions = AgentProfileCloneOptions(),
        defaultLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
        defaultCwd: String = "",
        badgeColorHex: String = "#4F46E5",
        iconEmoji: String = "",
    ): AgentProfile = createBatch {
        listOf(prepareClone(baseEngineId, name, groupName, sourceProfileId, options, defaultLinuxEnvId,
            defaultCwd, badgeColorHex, iconEmoji))
    }.single()

    private fun prepareClone(
        baseEngineId: String, name: String, groupName: String, sourceProfileId: String?,
        options: AgentProfileCloneOptions, defaultLinuxEnvId: String, defaultCwd: String,
        badgeColorHex: String, iconEmoji: String,
    ): AgentProfile {
        val base = baseEngineId.trim().lowercase()
        require(base in setOf("codex", "claude", "antigravity", "pi", "opencode2", "omp")) { "基础引擎无效" }
        val profileId = AgentProfile.newProfileId(base)
        val currentSettings = settings.state.value
        currentSettings.requireLinuxEnv(defaultLinuxEnvId)
        val sourceProfile = sourceProfileId?.takeUnless { it == base }?.let {
            currentSettings.agentProfile(it)?.takeIf { p -> p.baseEngineId == base } ?: error("来源分身不存在或引擎不匹配")
        }
        val sourceEngine = EngineKind.of(sourceProfile?.id ?: base)
        val inheritedProvider = if (options.copyProviderRouting) currentSettings.defaultProviderIdFor(sourceEngine) else null
        val inheritedModel = if (options.copyProviderRouting) currentSettings.defaultModelFor(sourceEngine) else null
        val inheritedEffort = when {
            !options.copyProviderRouting -> null
            sourceProfile != null -> sourceProfile.effort
            else -> currentSettings.defaultEffortFor(EngineKind.of(base))
        }

        return AgentProfile(
            id = profileId,
            baseEngineId = base,
            name = (if (iconEmoji.isNotBlank()) "$iconEmoji " else "") + name.ifBlank { "${AgentProfile.baseEngineLabel(base)} 克隆" },
            groupName = groupName.trim(),
            badgeColorHex = badgeColorHex,
            defaultLinuxEnvId = defaultLinuxEnvId.ifBlank { DEFAULT_LINUX_ENV_ID },
            defaultCwd = defaultCwd.trim().ifBlank { DEFAULT_WORKSPACE },
            providerId = inheritedProvider,
            model = inheritedModel,
            effort = inheritedEffort,
            permissionMode = if (options.copyConfig) sourceProfile?.permissionMode.orEmpty() else "",
            accountSlot = if (options.copyAuth) sourceProfile?.accountSlot else null,
            systemPromptPrefix = if (options.copySystemPrompt) sourceProfile?.systemPromptPrefix.orEmpty() else "",
            extraEnv = if (options.copyEnvVars) sourceProfile?.extraEnv.orEmpty() else emptyMap(),
            extraCliArgs = if (options.copyConfig) sourceProfile?.extraCliArgs.orEmpty() else emptyList(),
            cloneSourceId = sourceProfileId ?: base,
            cloneOptions = options,
            createdAt = System.currentTimeMillis(),
        ).normalized()

    }

    private suspend fun createBatch(prepare: () -> List<AgentProfile>): List<AgentProfile> = profileLock.withLock {
        val profiles = prepare()
        check(runtime.hubAvailable) { "请先启动运行环境，再创建分身" }
        withContext(Dispatchers.IO + NonCancellable) {
            check((profilesHostRoot.isDirectory || profilesHostRoot.mkdirs()) && profilesHostRoot.canWrite() &&
                !java.nio.file.Files.isSymbolicLink(profilesHostRoot.toPath())) { "分身目录不可用" }
            val created = mutableListOf<AgentProfile>()
            try {
                for (profile in profiles) {
                    val dir = hostDirFor(profile.id)
                    check(!dir.exists()) { "分身目录已存在，请重试" }
                    val result = runtime.hubRequest("profiles/clone", jsonOf(
                        "profileId" to profile.id, "baseEngineId" to profile.baseEngineId,
                        "sourceProfileId" to profile.cloneSourceId, "options" to profile.cloneOptions.toJson(),
                    ), timeoutMs = 120_000)
                    check(result.optBoolean("ok") && result.optString("profileId") == profile.id) { "创建分身失败" }
                    created += profile
                    check(File(dir, "profile.meta.json").isFile) { "分身目录未正确挂载，请重启运行环境" }
                    writeLaunchSettings(profile)
                }
                settings.publishAgentProfiles(profiles, updating = false)
            } catch (failure: Exception) {
                for (profile in created.asReversed()) {
                    runCatching { removeFiles(profile.id) }.onFailure { failure.addSuppressed(it) }
                }
                throw failure
            }
            syncCatalogAndHub()
            conversations.notify(if (profiles.size == 1) "已创建分身 ${profiles.first().name}" else "已创建 ${profiles.size} 个分身")
            profiles
        }
    }

    suspend fun createSuiteClone(
        groupName: String,
        options: AgentProfileCloneOptions = AgentProfileCloneOptions(),
        defaultLinuxEnvId: String = DEFAULT_LINUX_ENV_ID,
        defaultCwd: String = "",
        badgeColorHex: String = "#0EA5E9",
        engines: List<String> = listOf("codex", "claude", "antigravity"),
    ): List<AgentProfile> = createBatch {
        require(engines.isNotEmpty() && engines.distinct().size == engines.size) { "请选择套装成员" }
        val group = groupName.trim().ifBlank { "独立工作区" }
        engines.map { base ->
            prepareClone(base, "$group · ${AgentProfile.baseEngineLabel(base)}", group, null, options,
                defaultLinuxEnvId, defaultCwd, badgeColorHex, "")
        }
    }

    suspend fun updateProfile(profile: AgentProfile): AgentProfile = profileLock.withLock {
        require(AgentProfile.matchesEngine(profile.id, profile.baseEngineId))
        val normalized = profile.normalized()
        settings.state.value.requireLinuxEnv(normalized.defaultLinuxEnvId)
        val original = settings.state.value.agentProfile(normalized.id) ?: error("分身已删除")
        withContext(Dispatchers.IO + NonCancellable) {
            writeLaunchSettings(normalized)
            try {
                settings.publishAgentProfiles(listOf(normalized), updating = true)
            } catch (failure: Exception) {
                writeLaunchSettings(original)
                throw failure
            }
        }
        syncCatalogAndHub()
        normalized
    }

    private fun writeLaunchSettings(profile: AgentProfile) {
        val dir = hostDirFor(profile.id)
        check(dir.isDirectory && dir.canonicalFile == dir && !java.nio.file.Files.isSymbolicLink(dir.toPath())) { "分身目录无效" }
        val props = jsonOf(
            "id" to profile.id, "systemPromptPrefix" to profile.systemPromptPrefix,
            "extraEnv" to JSONObject(profile.extraEnv), "extraCliArgs" to JSONArray(profile.extraCliArgs),
            "copyConfig" to profile.cloneOptions.copyConfig,
            "copyEnvVars" to profile.cloneOptions.copyEnvVars,
            "copySystemPrompt" to profile.cloneOptions.copySystemPrompt,
        )
        val tmp = File.createTempFile(".launch-", ".tmp", dir)
        try {
            tmp.writeText(props.toString())
            android.system.Os.rename(tmp.path, File(dir, "profile.launch.json").path)
        } finally { tmp.delete() }
    }

    private suspend fun removeFiles(profileId: String) {
        if (runtime.hubAvailable) {
            val result = runtime.hubRequest("profiles/delete", jsonOf("profileId" to profileId), timeoutMs = 30_000)
            check(result.optBoolean("ok") && result.optString("profileId") == profileId) { "分身删除失败" }
        } else {
            deleteManagedTree(app.filesDir, hostDirFor(profileId))
        }
        check(!java.nio.file.Files.exists(hostDirFor(profileId).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "分身目录仍存在，请检查运行环境挂载"
        }
    }

    /**
     * 彻底零残留删除克隆 Agent：
     * 1. 停止独立 mux 通道与 hub 驱动；
     * 2. 删除宿主 `filesDir/ap/<profileId>/`（连带容器内 `/opt/galiais-profiles/<profileId>` 全部消失）；
     * 3. 清理 Android 侧快照缓存、图片清单、执行计划与 SharedPreferences；
     * 4. 绝不触碰基础三 Agent 的任何文件或配置。
     */
    suspend fun deleteProfile(profileId: String) {
        require(AgentCatalog.isClonedProfile(profileId)) { "内置基准 Agent 受保护，不允许删除" }
        profileLock.withLock {
            conversations.withEngineOperation(profileId) { withContext(NonCancellable) { deleteLocked(profileId) } }
        }
    }

    private suspend fun deleteLocked(profileId: String) {
        val target = settings.state.value.agentProfiles.firstOrNull { it.id == profileId } ?: error("分身不存在")
        check(!conversations.agentBusy(profileId)) { "请先结束分身任务并处理审批" }
        runtime.stopProfileConnection(profileId, stopDaemon = true)
        withContext(Dispatchers.IO) { removeFiles(profileId) }
        conversations.cliUpdates.forgetProfile(profileId)
        conversations.purgeEngineLocalCaches(profileId)
        settings.deleteAgentProfile(profileId)
        syncCatalogAndHub()
        conversations.notify("已删除分身 ${target.name}")
    }

    private fun localConfigFile(id: String, relative: String): File {
        require(settings.state.value.agentProfiles.any { it.id == id }) { "分身不存在" }
        check(!java.nio.file.Files.isSymbolicLink(profilesHostRoot.toPath())) { "分身目录无效" }
        val root = File(profilesHostRoot.canonicalFile, id)
        check(root.isDirectory) { "分身目录不存在" }
        val expected = when (AgentCatalog.baseEngineOf(id)) {
            "antigravity" -> "gemini"
            else -> AgentCatalog.baseEngineOf(id)
        }
        require(relative.startsWith("$expected/") && relative.split('/').none { it == ".." || it.isEmpty() })
        val file = File(root, relative)
        require(root.parentFile == profilesHostRoot.canonicalFile && file.canonicalFile == file &&
            file.path.startsWith(root.path + File.separator)) { "配置文件路径越界" }
        return file
    }

    /** 读取克隆体独立配置文件（如 config.toml / AGENTS.md / settings.json / CLAUDE.md / mcp_config.json / GEMINI.md）。 */
    suspend fun readConfigFile(profileId: String, relPath: String): String {
        require(AgentCatalog.isClonedProfile(profileId)) { "请仅通过克隆编辑器修改克隆配置文件" }
        val base = AgentCatalog.baseEngineOf(profileId)
        if (runtime.hubAvailable) {
            val res = runtime.hubRequest("profiles/readFile", jsonOf(
                "profileId" to profileId, "baseEngineId" to base, "relPath" to relPath,
            ), timeoutMs = 15_000)
            return res.optString("content", "")
        }
        return withContext(Dispatchers.IO) {
            val f = localConfigFile(profileId, relPath)
            if (f.exists()) f.readText(Charsets.UTF_8) else ""
        }
    }

    /** 写入克隆体独立配置文件（严格限定在 `filesDir/ap/<profileId>/` 内，绝不触碰基础三 Agent）。 */
    suspend fun writeConfigFile(profileId: String, relPath: String, content: String): Unit = profileLock.withLock {
        require(AgentCatalog.isClonedProfile(profileId)) { "请仅通过克隆编辑器修改克隆配置文件" }
        val base = AgentCatalog.baseEngineOf(profileId)
        if (runtime.hubAvailable) {
            runtime.hubRequest("profiles/writeFile", jsonOf(
                "profileId" to profileId, "baseEngineId" to base, "relPath" to relPath, "content" to content,
            ), timeoutMs = 15_000)
        } else {
            withContext(Dispatchers.IO) {
                val target = localConfigFile(profileId, relPath)
                target.parentFile?.mkdirs()
                val pending = File.createTempFile("profile-", ".tmp", target.parentFile)
                try {
                    pending.writeText(content, Charsets.UTF_8)
                    check(pending.renameTo(target)) { "配置写入失败" }
                } finally { pending.delete() }
            }
        }
    }

    /** 将该克隆体独立的 MCP / Rules / Skills / Hooks 配置同步到克隆专属目录。 */
    suspend fun syncProfileExtensions(profileId: String, extensionsObj: JSONObject) {
        require(AgentCatalog.isClonedProfile(profileId)) { "无效的克隆体 ID" }
        check(runtime.hubAvailable) { "请先启动运行环境" }
        profileLock.withLock {
            check(settings.state.value.agentProfile(profileId) != null) { "分身已删除" }
            runtime.hubRequest("profiles/syncExtensions", jsonOf(
                "profileId" to profileId,
                "baseEngineId" to AgentCatalog.baseEngineOf(profileId),
                "extensions" to extensionsObj,
            ), timeoutMs = 30_000)
            settings.setProfileExtensionsRegistryJson(profileId, extensionsObj.toString())
        }
    }

    /**
     * 策略 1：跨克隆 / 跨引擎 / 跨 Linux 发行版会话复制（绝不修改源会话）。
     * - 同引擎原生模式：直接复制原生会话存储并重写 sessionId 与目标 cwd；
     * - 通用上下文桥接模式：跨 Codex / Claude / Antigravity 与任意发行版无缝延续完整对话上下文。
     */
    suspend fun copySession(request: SessionCopyRequest): ConversationKey = profileLock.withLock {
        copySessionLocked(request)
    }

    private suspend fun copySessionLocked(request: SessionCopyRequest): ConversationKey {
        check(runtime.hubAvailable) { "请先启动运行环境后再复制会话" }
        val sourceKey = ConversationKey(EngineKind.of(request.sourceEngineId), request.sourceSessionId)
        val srcEngineId = request.sourceEngineId
        val srcBase = AgentCatalog.baseEngineOf(srcEngineId)
        val dstEngineId = request.targetProfileId
        val dstBase = request.targetBaseEngineId.ifBlank { AgentCatalog.baseEngineOf(dstEngineId) }
        settings.state.value.requireLinuxEnv(request.targetLinuxEnvId)
        check(AgentCatalog.find(srcEngineId) != null && AgentCatalog.find(dstEngineId) != null &&
            AgentCatalog.baseEngineOf(dstEngineId) == dstBase) { "来源或目标分身不可用" }
        val mode = if (request.mode == SessionCopyMode.NATIVE_FIDELITY && srcBase == dstBase) "native" else "context_bridge"
        val res = runtime.hubRequest("profiles/copySession", jsonOf(
            "sourceEngineId" to srcEngineId,
            "sourceBaseEngineId" to srcBase,
            "sourceSessionId" to request.sourceSessionId,
            "targetEngineId" to dstEngineId,
            "targetBaseEngineId" to dstBase,
            "targetCwd" to request.targetCwd,
            "mode" to mode,
            "includeImages" to request.includeImages,
            "titlePrefix" to request.targetTitle,
        ), timeoutMs = 60_000)
        val targetEngine = EngineKind.of(dstEngineId)
        val newKey = if (res.optString("actualMode", mode) == "context_bridge" && dstBase != "antigravity") {
            val adapter = conversations.adapter(targetEngine)
            val bridgePrompt = res.optString("bridgePrompt").trim()
            materializeSessionBridge(
                prompt = bridgePrompt,
                create = {
                    conversations.create(targetEngine, request.targetCwd, CreateOptions(
                        providerId = request.targetProviderId,
                        model = request.targetModel,
                    )).also { settings.setConversationLinuxEnvId(it.route, request.targetLinuxEnvId) }
                },
                deliver = { key, prompt -> adapter.send(key, prompt) },
                verify = { key -> adapter.load(key) },
            ).also { key ->
                // 桥接会话先落一条交接提示，避免打开页面时看不到来源与上下文；
                // 列表刷新不得把进行中刷成未进行。
                conversations.update(key) { st ->
                    st.copy(
                        summary = st.summary.copy(
                            title = request.targetTitle.ifBlank { st.summary.title },
                            preview = st.summary.preview.ifBlank { bridgePrompt.lineSequence().firstOrNull { it.isNotBlank() } ?: "" },
                        ),
                        items = st.items.filterNot { it.id == "bridge-handoff-${key.id}" } +
                            TimelineItem.Notice("bridge-handoff-${key.id}", "已从 ${sourceKey.engine.label} 会话复制上下文，正在继续处理"),
                    )
                }
            }
        } else {
            check(res.optBoolean("ok")) { "目标会话未创建" }
            val id = res.optString("newSessionId").ifBlank { error("会话复制未返回新会话 ID") }
            ConversationKey(targetEngine, id).also {
                settings.setConversationLinuxEnvId(it.route, request.targetLinuxEnvId)
            }
        }
        if (request.includeImages) {
            val srcState = conversations.state(sourceKey)
            val msgIds = srcState?.items?.filterIsInstance<TimelineItem.UserMessage>()?.map { it.id }.orEmpty()
            if (msgIds.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    conversations.messageImages.copyConversationImages(sourceKey, newKey, msgIds)
                }
            }
        }
        conversations.refresh().join()
        conversations.notify("已复制会话至 ${targetEngine.label}")
        return newKey
    }

    private fun syncCatalogAndHub() {
        AgentCatalog.setClonedProfiles(settings.state.value.agentProfiles)
        if (runtime.hubAvailable) conversations.syncAgentsToHub()
    }
}
