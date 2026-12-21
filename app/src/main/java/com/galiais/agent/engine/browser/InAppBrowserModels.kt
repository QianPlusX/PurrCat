package com.galiais.agent.engine.browser

import androidx.compose.runtime.Immutable

enum class BrowserInteractionMode(val wire: String, val label: String) {
    BROWSE("browse", "浏览"),
    ANNOTATE_ELEMENT("annotate_element", "点选批注"),
    ANNOTATE_REGION("annotate_region", "框选区域"),
    DESIGN("design", "样式微调"),
    PAUSED("paused", "暂停交互"),
}

enum class BrowserAnnotationKind(val wire: String, val label: String) {
    ELEMENT("element", "元素"),
    REGION("region", "区域"),
    TEXT("text", "选区文本"),
}

enum class BrowserViewportPreset(
    val wire: String,
    val label: String,
    val widthPx: Int?,
    val heightPx: Int?,
    val desktopUaDefault: Boolean = false,
) {
    ADAPTIVE("adaptive", "自适应", null, null, false),
    MOBILE("mobile", "手机", 390, 844, false),
    MOBILE_LANDSCAPE("mobile_landscape", "横屏手机", 844, 390, false),
    TABLET("tablet", "平板", 768, 1024, false),
    DESKTOP("desktop", "桌面", 1280, 800, true),
    UHD_4K("4k", "4K", 1920, 1080, true),
    CUSTOM("custom", "自定义", null, null, false);

    companion object {
        fun fromWire(raw: String?): BrowserViewportPreset? =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
    }
}

@Immutable
data class BrowserViewportConfig(
    val preset: BrowserViewportPreset = BrowserViewportPreset.ADAPTIVE,
    val customWidthPx: Int? = null,
    val customHeightPx: Int? = null,
    val desktopUa: Boolean = false,
    val showDeviceToolbar: Boolean = false,
) {
    val effectiveWidthPx: Int?
        get() = when (preset) {
            BrowserViewportPreset.ADAPTIVE -> null
            BrowserViewportPreset.CUSTOM -> customWidthPx
            else -> preset.widthPx
        }

    val effectiveHeightPx: Int?
        get() = when (preset) {
            BrowserViewportPreset.ADAPTIVE -> null
            BrowserViewportPreset.CUSTOM -> customHeightPx
            else -> preset.heightPx
        }
}

@Immutable
data class BrowserRect(
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
)

@Immutable
data class BrowserAnnotation(
    val id: String,
    val tabId: String = "",
    val number: Int,
    val kind: BrowserAnnotationKind,
    val pageUrl: String,
    val title: String,
    val comment: String,
    val selector: String = "",
    val elementPath: String = "",
    val role: String = "",
    val name: String = "",
    val tag: String = "",
    val selectedText: String = "",
    val nearbyText: String = "",
    val frameworkHint: String = "",
    val rect: BrowserRect = BrowserRect(),
    val xPercent: Double = 50.0,
    val yPercent: Double = 50.0,
    val screenshotBase64: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserDesignChange(
    val id: String,
    val tabId: String = "",
    val pageUrl: String,
    val tag: String,
    val selector: String,
    val elementPath: String,
    val frameworkHint: String = "",
    val rect: BrowserRect = BrowserRect(),
    val computedStyles: Map<String, String> = emptyMap(),
    val styles: Map<String, String> = emptyMap(),
    val originalText: String? = null,
    val editedText: String? = null,
    val canEditText: Boolean = false,
    val note: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun effectiveStyleDiffs(): Map<String, Pair<String, String>> = buildMap {
        for ((prop, nextVal) in styles) {
            val clean = nextVal.trim()
            if (clean.isEmpty()) continue
            val before = computedStyles[prop].orEmpty().trim()
            if (clean != before) put(prop, before to clean)
        }
    }

    val hasTextDiff: Boolean
        get() = editedText != null && editedText != (originalText ?: "")

    val adjustmentCount: Int
        get() = effectiveStyleDiffs().size + if (hasTextDiff) 1 else 0
}

@Immutable
data class BrowserConsoleEntry(
    val id: String,
    val level: String,
    val message: String,
    val timestamp: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserNetworkEntry(
    val id: String,
    val kind: String,
    val method: String,
    val url: String,
    val status: Int,
    val ok: Boolean,
    val durationMs: Long,
    val error: String = "",
    val requestHeaders: Map<String, String> = emptyMap(),
    val timestamp: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserWebMcpTool(
    val name: String,
    val description: String,
    val inputSchemaJson: String = "{}",
    val source: String = "imperative",
)

@Immutable
data class BrowserFindState(
    val open: Boolean = false,
    val query: String = "",
    val activeOrdinal: Int = 0,
    val totalMatches: Int = 0,
)

@Immutable
data class BrowserJsDialog(
    val id: String,
    val tabId: String,
    val kind: String, // alert | confirm | prompt
    val url: String,
    val message: String,
    val defaultPrompt: String = "",
)

@Immutable
data class BrowserPermissionPrompt(
    val id: String,
    val tabId: String,
    val origin: String,
    val resources: List<String>,
)

@Immutable
data class BrowserHistoryEntry(
    val id: String,
    val url: String,
    val title: String,
    val visitedAt: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserBookmark(
    val id: String,
    val title: String,
    val url: String,
    val folder: String = "默认书签",
    val createdAt: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserDownloadItem(
    val id: String,
    val filename: String,
    val url: String,
    val mimeType: String = "",
    val localPath: String = "",
    val bytesTotal: Long = -1L,
    val bytesDownloaded: Long = 0L,
    val status: String = "downloading", // downloading | completed | failed
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserClosedTabEntry(
    val title: String,
    val url: String,
    val vmPort: Int? = null,
    val closedAt: Long = System.currentTimeMillis(),
)

@Immutable
data class BrowserAgentControlState(
    val active: Boolean = false,
    val activeTabId: String? = null,
    val statusText: String = "",
    val takeoverRequested: Boolean = false,
    val takeoverReason: String = "",
    val takeoverMessage: String = "",
    val userTakeoverLocked: Boolean = false,
    val takeoverGeneration: Long = 0L,
    val userInterruptedGeneration: Long = -1L,
)

@Immutable
data class BrowserPreferences(
    val showBookmarksBar: Boolean = false,
    val showDeviceToolbarInNewTabs: Boolean = false,
    val showMarkers: Boolean = true,
    val defaultDesktopUa: Boolean = false,
    val followAppDarkTheme: Boolean = true,
)

@Immutable
data class BrowserTab(
    val id: String,
    val url: String = "about:blank",
    val displayUrl: String = "",
    val title: String = "新标签页",
    val loading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val pageError: String? = null,
    val rendererCrashed: Boolean = false,
    val rendererCrashCount: Int = 0,
    val suspended: Boolean = false,
    val vmPort: Int? = null,
    val localTunnelPort: Int? = null,
    val zoomPercent: Int = 100,
    val viewport: BrowserViewportConfig = BrowserViewportConfig(),
    val interactionMode: BrowserInteractionMode = BrowserInteractionMode.BROWSE,
    val originalViewEnabled: Boolean = false,
    val annotations: List<BrowserAnnotation> = emptyList(),
    val designChanges: List<BrowserDesignChange> = emptyList(),
    val consoleLogs: List<BrowserConsoleEntry> = emptyList(),
    val networkLogs: List<BrowserNetworkEntry> = emptyList(),
    val webMcpTools: List<BrowserWebMcpTool> = emptyList(),
    val findState: BrowserFindState = BrowserFindState(),
    val lastAxSnapshot: String = "",
    val lastActiveAt: Long = System.currentTimeMillis(),
) {
    val pendingAnnotationCount: Int
        get() = annotations.size + designChanges.count { it.adjustmentCount > 0 || it.note.isNotBlank() }
}

@Immutable
data class InAppBrowserState(
    val visible: Boolean = false,
    val tabs: List<BrowserTab> = emptyList(),
    val activeTabId: String? = null,
    val closedTabs: List<BrowserClosedTabEntry> = emptyList(),
    val bookmarks: List<BrowserBookmark> = emptyList(),
    val history: List<BrowserHistoryEntry> = emptyList(),
    val downloads: List<BrowserDownloadItem> = emptyList(),
    val preferences: BrowserPreferences = BrowserPreferences(),
    val agentControl: BrowserAgentControlState = BrowserAgentControlState(),
    val pendingJsDialog: BrowserJsDialog? = null,
    val pendingPermissionPrompt: BrowserPermissionPrompt? = null,
    val editingAnnotation: BrowserAnnotation? = null,
    val editingDesignChange: BrowserDesignChange? = null,
    val statusNotice: String? = null,
) {
    val activeTab: BrowserTab?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    val totalPendingAnnotations: Int
        get() = tabs.sumOf { it.pendingAnnotationCount }
}
