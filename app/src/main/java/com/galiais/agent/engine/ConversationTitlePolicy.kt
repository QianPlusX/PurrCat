package com.galiais.agent.engine

import com.galiais.agent.engine.browser.InAppBrowserPromptFormatter

/**
 * 全引擎统一的会话标题净化、首次定名与防漂移策略：
 * - 过滤占位标题、内部桥接前缀、UTF-8 替换乱码与 `<in-app-browser-context>` 环境块；
 * - 仅允许在首轮尚未定名（占位标题或原始首条消息预览）时采用一次自动生成标题；
 * - 一旦会话完成首次定名或用户手动重命名，后续轮次的 `session_info_update` / `session_title_update`
 *   / `info.summary` 漂移与列表合并均不得再改写标题。
 */
internal object ConversationTitlePolicy {
    private val PLACEHOLDER_TITLES = setOf(
        "新会话",
        "未命名会话",
        "new session",
        "new chat",
        "untitled",
        "untitled session",
        "untitled chat",
    )
    private val INTERNAL_BRIDGE_PREFIX_RE = Regex("""^\[以下为此会话此前的对话上下文""")
    private val MOJIBAKE_TAIL_RE = Regex("""\uFFFD+(\.{3}|…)?$""")
    private val MOJIBAKE_ANY_RE = Regex("""\uFFFD+""")

    fun isPlaceholderTitle(raw: String?): Boolean {
        val norm = raw?.trim()?.lowercase().orEmpty()
        return norm.isEmpty() || norm in PLACEHOLDER_TITLES
    }

    fun sanitizeTitle(raw: String?, maxLength: Int = 120): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = InAppBrowserPromptFormatter.stripAmbientContext(raw)
        val firstLine = stripped.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (firstLine.isEmpty() || INTERNAL_BRIDGE_PREFIX_RE.containsMatchIn(firstLine)) return null
        val cleaned = firstLine
            .replace(MOJIBAKE_TAIL_RE) { m -> if (m.groupValues[1].isNotEmpty()) "…" else "" }
            .replace(MOJIBAKE_ANY_RE, "")
            .trim()
        if (cleaned.isEmpty() || INTERNAL_BRIDGE_PREFIX_RE.containsMatchIn(cleaned)) return null
        return cleaned.take(maxLength)
    }

    /**
     * 列表刷新或历史加载合并标题：
     * - 保留本次刷新期间已在内存中变更的非占位标题；
     * - 绝不用占位标题覆盖已有有效标题。
     */
    fun mergeTitle(listedTitle: String, previousTitle: String?, currentTitle: String): String {
        val cleanCurrent = sanitizeTitle(currentTitle)
        val cleanListed = sanitizeTitle(listedTitle)
        if (currentTitle != previousTitle && cleanCurrent != null && !isPlaceholderTitle(cleanCurrent)) {
            return cleanCurrent
        }
        if ((cleanListed == null || isPlaceholderTitle(cleanListed)) && cleanCurrent != null && !isPlaceholderTitle(cleanCurrent)) {
            return cleanCurrent
        }
        return cleanListed ?: cleanCurrent ?: listedTitle.ifBlank { "新会话" }
    }

    private fun matchesRawFirstPrompt(currentTitle: String, preview: String?, items: List<TimelineItem>): Boolean {
        val normTitle = currentTitle.trim()
        val cleanPreview = sanitizeTitle(preview, 80)
        if (cleanPreview != null && (normTitle == cleanPreview || cleanPreview.startsWith(normTitle) || normTitle.startsWith(cleanPreview.take(60)))) {
            return true
        }
        val firstUserText = items
            .firstOrNull { it is TimelineItem.UserMessage && !isSyntheticNonUserTimelineMessage(it.text) }
            ?.let { (it as TimelineItem.UserMessage).text }
        val firstLine = sanitizeTitle(firstUserText, 80) ?: return false
        return normTitle == firstLine || firstLine.startsWith(normTitle) || normTitle.startsWith(firstLine.take(60))
    }

    /**
     * 仅在以下两种场景允许自动标题事件更新会话标题：
     * 1. 当前标题仍为空或占位符（如「新会话」「未命名会话」）；
     * 2. 仍处于首轮（可见用户消息数 <= 1）且当前标题只是原始首条消息预览。
     */
    fun canAdoptAutoTitle(currentTitle: String?, preview: String?, items: List<TimelineItem>): Boolean {
        val cur = currentTitle?.trim().orEmpty()
        if (isPlaceholderTitle(cur)) return true
        val visibleUserTurns = items.count { it is TimelineItem.UserMessage && !isSyntheticNonUserTimelineMessage(it.text) }
        if (visibleUserTurns > 1) return false
        return matchesRawFirstPrompt(cur, preview, items)
    }

    fun resolveIncomingAcpTitle(current: ConversationState, rawTitle: String?, explicit: Boolean): String? {
        val clean = sanitizeTitle(rawTitle) ?: return null
        if (isPlaceholderTitle(clean)) return null
        if (explicit) return clean
        return if (canAdoptAutoTitle(current.summary.title, current.summary.preview, current.items)) clean else null
    }

    data class ClaudeRefreshDecision(
        val updatedTitle: String?,
        val titleToPin: String?,
        val preview: String?,
    )

    fun decideClaudeRefresh(
        previousTitle: String,
        infoCustomTitle: String?,
        resolvedInfoTitle: String?,
        infoFirstPrompt: String?,
        pinIfMissing: Boolean,
        alreadyPinned: Boolean,
    ): ClaudeRefreshDecision {
        val cleanCustom = sanitizeTitle(infoCustomTitle)
        val cleanResolved = sanitizeTitle(resolvedInfoTitle)
        val cleanPreview = sanitizeTitle(infoFirstPrompt, 80)
        if (cleanCustom != null && !isPlaceholderTitle(cleanCustom)) {
            return ClaudeRefreshDecision(updatedTitle = cleanCustom, titleToPin = null, preview = cleanPreview)
        }
        val prevClean = sanitizeTitle(previousTitle)
        if (pinIfMissing || prevClean == null || isPlaceholderTitle(prevClean)) {
            val chosen = cleanResolved?.takeUnless(::isPlaceholderTitle)
            return ClaudeRefreshDecision(
                updatedTitle = chosen,
                titleToPin = if (!alreadyPinned) chosen else null,
                preview = cleanPreview,
            )
        }
        // 已有稳定标题且无 customTitle：绝不让后续漂移的 info.summary 覆盖，同时将其锁定为 customTitle。
        return ClaudeRefreshDecision(
            updatedTitle = null,
            titleToPin = if (!alreadyPinned) prevClean else null,
            preview = cleanPreview,
        )
    }
}
