package com.galiais.agent.engine

import com.galiais.agent.BuildConfig.APP_NAME
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Bot 房间隔离工作树操作：复用与 Super Agent 相同的 worktree-manager / verification 契约。 */
internal object BotWorktrees {
    private val prepMutex = Mutex()

    suspend fun prepare(host: SuperAgentHost, repoCwd: String, slotId: String): BotWorktreeState =
        prepMutex.withLock {
            check(host.hubAvailable) { "运行环境未就绪，无法创建隔离工作树" }
            withContext(NonCancellable) {
                val wt = host.hubRequest("worktree/prepare", jsonOf("repoCwd" to repoCwd, "ticketId" to slotId), 100_000)
                check(wt.optBoolean("isolated")) { wt.str("warning") ?: "当前目录不是可用的 Git 仓库，无法隔离编辑" }
                fun req(name: String): String = checkNotNull(wt.str(name)?.takeIf { it.isNotBlank() }) { "隔离工作树缺少 $name" }
                BotWorktreeState(
                    repoRoot = req("repoRoot"),
                    worktreePath = req("worktreePath"),
                    targetCwd = req("targetCwd"),
                    branch = req("branch"),
                    baseBranch = req("baseBranch"),
                    baseCommit = req("baseCommit"),
                )
            }
        }

    private fun params(wt: BotWorktreeState, title: String): JSONObject = jsonOf(
        "repoRoot" to wt.repoRoot,
        "worktreePath" to wt.worktreePath,
        "cwd" to wt.targetCwd,
        "branch" to wt.branch,
        "baseBranch" to wt.baseBranch,
        "baseCommit" to wt.baseCommit,
        "previewId" to wt.previewId,
        "commitMessage" to "$APP_NAME Bot · $title",
    )

    suspend fun refreshDiff(host: SuperAgentHost, wt: BotWorktreeState, title: String): BotWorktreeState {
        return try {
            check(host.hubAvailable) { "运行环境未连接" }
            val res = host.hubRequest("worktree/diff", params(wt, title), 100_000)
            val preview = res.str("previewId")
            val changed = preview == null || preview != wt.previewId
            wt.copy(
                previewId = preview,
                diffText = res.optString("diff"),
                filesChanged = res.arr("files").strings(),
                addedLines = res.optInt("added"),
                removedLines = res.optInt("removed"),
                warning = res.str("warning"),
                verification = if (changed) wt.verification?.invalidate() else wt.verification,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (err: Exception) {
            wt.copy(warning = "变更读取失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    suspend fun verify(
        host: SuperAgentHost,
        wt: BotWorktreeState,
        title: String,
        squash: Boolean,
        testFile: String,
        now: Long = System.currentTimeMillis(),
    ): Pair<BotWorktreeState, Pair<Boolean, String>> {
        val preview = checkNotNull(wt.previewId?.takeIf { it.isNotBlank() }) { "请先刷新变更" }
        check(host.hubAvailable) { "运行环境未就绪" }
        val file = testFile.trim()
        check(file.isEmpty() || wt.repoRoot in host.settingsState.value.trustedProjects) { "请先信任此项目后再运行测试" }
        val result = host.hubRequest(
            "worktree/verify",
            params(wt, title).put("testFile", file).put("ruleFile", "").put("squash", squash),
            210_000,
        )
        val report = TicketVerification.fromJson(result)
        check(report.previewId == preview && report.squash == squash && report.testFile == file) {
            "验收内容已变化，请刷新变更后重试"
        }
        val ok = result.optBoolean("ok") && report.matches(preview, squash, file, now)
        val msg = if (ok || !result.optBoolean("ok")) report.message else "缺少有效测试报告，请重新验收"
        val updated = wt.copy(verification = if (ok) report else report.invalidate(), warning = msg.takeUnless { ok })
        return updated to (ok to msg)
    }

    suspend fun merge(
        host: SuperAgentHost,
        wt: BotWorktreeState,
        title: String,
        squash: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Pair<BotWorktreeState, Pair<Boolean, String>> {
        check(wt.active) { "工作树已合并或已丢弃" }
        check(host.hubAvailable) { "运行环境未就绪" }
        val report = checkNotNull(wt.verification) { "请先验收工作树变更" }
        check(report.matches(wt.previewId, squash, report.testFile, now)) { "验收凭据已失效，请重新验收" }
        check(report.manual || wt.repoRoot in host.settingsState.value.trustedProjects) { "项目信任已撤销" }
        val req = params(wt, title)
            .put("testFile", report.testFile)
            .put("ruleFile", "")
            .put("squash", squash)
            .put("verificationId", report.verificationId)
        val result = try {
            host.hubRequest("worktree/merge", req, 240_000)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            host.hubRequest("worktree/inspect", req, 30_000)
        }
        val commit = result.str("deliveredCommit")?.takeIf { it.isNotBlank() }
        val ok = result.optBoolean("ok") && commit != null
        val msg = result.optString("message", if (ok) "合并成功" else "合并未完成，请核对目标分支")
        val updated = if (ok) wt.copy(deliveredCommit = commit, warning = null) else wt.copy(verification = report.invalidate(), warning = msg)
        return updated to (ok to msg)
    }

    suspend fun discard(host: SuperAgentHost, wt: BotWorktreeState): BotWorktreeState {
        if (!wt.active) return wt
        check(host.hubAvailable) { "请先启动运行环境，再清理隔离工作树" }
        val res = host.hubRequest(
            "worktree/discard",
            jsonOf("repoRoot" to wt.repoRoot, "worktreePath" to wt.worktreePath, "branch" to wt.branch),
            120_000,
        )
        check(res.optBoolean("ok")) { res.str("message") ?: "清理隔离工作树失败" }
        if (wt.targetCwd != wt.repoRoot) host.untrust(wt.targetCwd)
        return wt.copy(discarded = true, warning = null)
    }
}
