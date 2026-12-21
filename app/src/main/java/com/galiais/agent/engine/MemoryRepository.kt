package com.galiais.agent.engine

import org.json.JSONObject

/**
 * 长期记忆、经验法则（Standing Lessons）、离线整理（Memory Dream）与技能结晶审批独立仓库。
 * 从 [ExtensionRepository] 拆离，确保记忆域与扩展/插件域职责清晰分离。
 */
class MemoryRepository(
    private val runtime: RuntimeClient,
) {
    private fun requireRpcOk(
        raw: JSONObject,
        fallbackMessage: String,
        allowNestedOkObject: Boolean = false,
    ) {
        val okField = raw.opt("ok")
        val ok = when {
            okField is Boolean -> okField
            allowNestedOkObject && okField is JSONObject -> okField.optBoolean("ok", true)
            else -> raw.optBoolean("ok", false)
        }
        if (!ok) {
            throw IllegalStateException(
                raw.optString("error").ifBlank { raw.optString("message").ifBlank { fallbackMessage } },
            )
        }
    }

    suspend fun listPendingSkills(): List<PendingSkillCandidate> {
        if (!runtime.hubAvailable) return emptyList()
        val raw = runtime.hubRequest("skills/pendingList", JSONObject(), timeoutMs = 10_000)
        return PendingSkillCandidate.fromJsonList(raw.optJSONArray("candidates"))
    }

    suspend fun approvePendingSkill(slug: String, expectedSha256: String? = null): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val payload = jsonOf("slug" to slug.trim())
        if (!expectedSha256.isNullOrBlank()) payload.put("expectedSha256", expectedSha256)
        val raw = runtime.hubRequest("skills/pendingApprove", payload, timeoutMs = 15_000)
        requireRpcOk(raw, "批准技能失败")
        return true
    }

    suspend fun dismissPendingSkill(slug: String): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("skills/pendingDismiss", jsonOf("slug" to slug.trim()), timeoutMs = 10_000)
        requireRpcOk(raw, "忽略待审技能失败", allowNestedOkObject = true)
        return true
    }

    suspend fun listSkillVersions(slug: String): List<SkillVersionSnapshot> {
        if (!runtime.hubAvailable) return emptyList()
        val raw = runtime.hubRequest("skills/versions", jsonOf("slug" to slug.trim()), timeoutMs = 10_000)
        return SkillVersionSnapshot.fromRpcResponse(raw)
    }

    suspend fun rollbackSkillVersion(slug: String, version: Int): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("skills/rollback", jsonOf("slug" to slug.trim(), "version" to version), timeoutMs = 15_000)
        requireRpcOk(raw, "回滚技能版本失败")
        return true
    }

    suspend fun listLessons(projectDir: String? = null): List<LessonItem> {
        if (!runtime.hubAvailable) return emptyList()
        val payload = JSONObject()
        if (!projectDir.isNullOrBlank()) payload.put("projectDir", projectDir)
        val raw = runtime.hubRequest("lessons/list", payload, timeoutMs = 10_000)
        return LessonItem.fromJsonList(raw.optJSONArray("lessons"))
    }

    suspend fun addLesson(
        rule: String,
        negative: String? = null,
        category: String = "knowledge",
        applies: String = "on_topic",
        repoScope: String? = null,
    ): LessonItem {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val payload = jsonOf("rule" to rule, "category" to category, "applies" to applies, "source" to "user_explicit")
        if (!negative.isNullOrBlank()) payload.put("negative", negative)
        if (!repoScope.isNullOrBlank()) payload.put("repoScope", repoScope)
        val raw = runtime.hubRequest("lessons/add", payload, timeoutMs = 10_000)
        requireRpcOk(raw, "保存经验失败")
        return LessonItem.fromJson(raw.optJSONObject("lesson") ?: raw)
    }

    suspend fun removeLesson(id: String): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("lessons/remove", jsonOf("id" to id.trim()), timeoutMs = 10_000)
        requireRpcOk(raw, "删除经验失败")
        return true
    }

    suspend fun listDreamProposals(status: String = "pending"): List<MemoryDreamProposal> {
        if (!runtime.hubAvailable) return emptyList()
        val raw = runtime.hubRequest("memory/dreamList", jsonOf("status" to status), timeoutMs = 10_000)
        return MemoryDreamProposal.fromJsonList(raw.optJSONArray("proposals"))
    }

    suspend fun runMemoryDream(force: Boolean = true): MemoryDreamRunResult {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("memory/dreamRun", jsonOf("force" to force), timeoutMs = 30_000)
        return MemoryDreamRunResult.fromJson(raw)
    }

    suspend fun approveDreamProposal(proposalId: String): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("memory/dreamApprove", jsonOf("id" to proposalId.trim()), timeoutMs = 15_000)
        requireRpcOk(raw, "批准整理提案失败")
        return true
    }

    suspend fun dismissDreamProposal(proposalId: String): Boolean {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val raw = runtime.hubRequest("memory/dreamDismiss", jsonOf("id" to proposalId.trim()), timeoutMs = 10_000)
        requireRpcOk(raw, "忽略整理提案失败")
        return true
    }
}
