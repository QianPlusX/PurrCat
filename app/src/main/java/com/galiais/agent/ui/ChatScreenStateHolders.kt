package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolActionFeedback
import com.galiais.agent.ui.ds.SolActionState
import com.galiais.agent.ui.ds.SolActionSurface
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.rememberSolToneColors
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import androidx.compose.ui.semantics.paneTitle
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import com.galiais.agent.engine.numberArtifactVersions
import com.galiais.agent.engine.ArtifactHistoryCache
import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.CodexGoalState
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.delegationDefaults
import com.galiais.agent.engine.formatDelegationRouteSummary
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.DiffHistoryCache
import com.galiais.agent.engine.DraftAttachmentStore
import com.galiais.agent.engine.DraftAttachmentSnapshot
import com.galiais.agent.engine.DraftAttachments
import com.galiais.agent.engine.PendingClaudeDocument
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.FuzzyMatch
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.RewindPreviewResult
import com.galiais.agent.engine.SlashCommand
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.hasLiveExecutionPlan
import com.galiais.agent.engine.TokenUsage
import com.galiais.agent.engine.WorkspaceFiles
import com.galiais.agent.engine.effectiveCodexCollaborationMode
import com.galiais.agent.engine.extractArtifactsFromItems
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.normalizeVfsPath
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.engine.selectedModel
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.files.CodeEditorDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class PendingEditResend(
    val target: TimelineItem.UserMessage,
    val newText: String,
    val attachments: List<ImageAttachment>,
    val laterTurnCount: Int,
    val hasFileEdits: Boolean,
    val isRegenerate: Boolean,
    val missingImageCount: Int = 0,
    val documents: List<PendingClaudeDocument>? = null,
)

internal var lastKnownChatDockHeightPx: Int = 0
internal var lastKnownChatLivePlanDockHeightPx: Int = 0

// Share viewport-derived padding without changing the isolated timeline's parameters.
internal val LocalChatReadingHorizontalPadding = compositionLocalOf { 14.dp }

/**
 * 聚合聊天页未按 key 重置的浮层/弹窗/菜单开关状态：
 * 将 31 个分散 MutableState 收敛为单一 @Stable 对象引用，彻底压低 ChatScreen 嵌套 Lambda 的
 * 捕获参数与 DEX 寄存器数量（远低于 256 寄存器阈值，根除 AGP/D8 8-bit 寄存器截断缺陷）。
 */
@Stable
internal class ChatUiOverlayState {
    var renaming by mutableStateOf(false)
    var deleting by mutableStateOf(false)
    var showDiffs by mutableStateOf(false)
    var inspectedDiffs by mutableStateOf<List<FileDiff>?>(null)
    var diffEditorTarget by mutableStateOf<Pair<FileRef, Int>?>(null)
    var pendingRevertFile by mutableStateOf<String?>(null)
    var revertingSingleFile by mutableStateOf(false)
    var showPreview by mutableStateOf(false)
    var showInfo by mutableStateOf(false)
    var showMentions by mutableStateOf(false)
    var showSlash by mutableStateOf(false)
    var showModelPopover by mutableStateOf(false)
    var showUsagePopover by mutableStateOf(false)
    var showModelSheet by mutableStateOf(false)
    var customModelDialog by mutableStateOf(false)
    var claudeRewindTarget by mutableStateOf<Pair<String, RewindPreviewResult>?>(null)
    var inlineFileMatches by mutableStateOf<List<FuzzyMatch>>(emptyList())
    var permissionMenu by mutableStateOf(false)
    var attachMenu by mutableStateOf(false)
    var showArtifactsDrawer by mutableStateOf(false)
    var showVisualTemplates by mutableStateOf(false)
    var showLatexScratchpad by mutableStateOf(false)
    var showUsageSheet by mutableStateOf(false)
    var showContextSheet by mutableStateOf(false)
    var showDiagnosticsSheet by mutableStateOf(false)
    var showQueueTasksSheet by mutableStateOf(false)
    var showClaudeReloadSheet by mutableStateOf(false)
    var showAddDirDialog by mutableStateOf(false)
    var showReviewDialog by mutableStateOf(false)
    var showCopyCrossEnv by mutableStateOf(false)
    var showSuperAgentBoard by mutableStateOf(false)
    var openingPluginSurface by mutableStateOf<Pair<String, String>?>(null)
}

/** 聚合按会话 `key` 生命周期重置的聊天页交互状态（20 个字段收敛为单一 @Stable 引用）。 */
@Stable
internal class ChatSessionUiState {
    var showMemory by mutableStateOf(false)
    var goalArgument by mutableStateOf<String?>(null)
    var showDelegations by mutableStateOf(false)
    var showDelegationConfig by mutableStateOf(false)
    var configureDelegation by mutableStateOf<PendingRequest.Delegation?>(null)
    var showMessageSearch by mutableStateOf(false)
    var messageSearchQuery by mutableStateOf("")
    var activeSearchMatchIdx by mutableIntStateOf(0)
    var searchNavigationRevision by mutableIntStateOf(0)
    var switchingProvider by mutableStateOf(false)
    var providerSwitchError by mutableStateOf<String?>(null)
    var revertTarget by mutableStateOf<TimelineItem.UserMessage?>(null)
    var pendingEditConfirm by mutableStateOf<PendingEditResend?>(null)
    var editRewindClaudeFiles by mutableStateOf(false)
    var editSubmitting by mutableStateOf(false)
    var dynamicCommands by mutableStateOf<List<SlashCommand>>(emptyList())
    var showSubagentsSheet by mutableStateOf(false)
    var subagentInitialTarget by mutableStateOf<com.galiais.agent.engine.SubagentInspectTarget?>(null)
    var stopHoldProgress by mutableFloatStateOf(0f)
    var revertRewindClaudeFiles by mutableStateOf(false)
    var studioEntry by mutableStateOf<StudioArtifactEntry?>(null)
    var followLatest by mutableStateOf(true)
    var inspectRetry by mutableIntStateOf(0)
}

/** 聚合按会话 `key.route` 生命周期重置的草稿附件与发送状态（收敛为单一 @Stable 引用）。 */
@Stable
internal class ChatDraftUiState(initialCachedDraft: DraftAttachmentSnapshot?) {
    var pendingImagePreviewState by mutableStateOf<Pair<List<MessageImage>, Int>?>(null)
    var annotatingAttachment by mutableStateOf<ImageAttachment?>(null)
    var comparingAttachments by mutableStateOf<Pair<ImageAttachment, ImageAttachment>?>(null)
    var importingImageCount by mutableIntStateOf(0)
    var importingFileCount by mutableIntStateOf(0)
    var lastRemovedAttachment by mutableStateOf<RemovedAttachmentUndo?>(null)
    var previewingPastedText by mutableStateOf<PastedTextAttachment?>(null)
    var previewingDocument by mutableStateOf<PendingClaudeDocument?>(null)
    var previewingSentDocument by mutableStateOf<Pair<String, com.galiais.agent.engine.MessageDocument>?>(null)
    var draftAttachmentsLoaded by mutableStateOf(initialCachedDraft != null)
    var sendingMessage by mutableStateOf(false)
    var sendingDoc by mutableStateOf(false)
    var draftAttachmentSnapshot by mutableStateOf<DraftAttachmentSnapshot?>(initialCachedDraft)
    var attachmentRouteMigrated by mutableStateOf(false)
    var attachmentScreenActive by mutableStateOf(true)
}

/** 聚合按会话 `key` 生命周期重置的时间线/下拉加载/贴底定位状态，避免 ChatScreen 主方法寄存器超 255 上限。 */
@Stable
internal class ChatTimelineUiState(
    initialPositioned: Boolean,
    initialSyncedLoad: Boolean,
    initialDockMeasured: Boolean,
    initialTransitionElapsed: Boolean,
    initialAccountVersion: Long,
) {
    var visibleTurnLimit by mutableIntStateOf(com.galiais.agent.engine.HISTORY_PAGE_TURNS)
    var initialPositioned by mutableStateOf(initialPositioned)
    var transitionFallbackElapsed by mutableStateOf(initialTransitionElapsed)
    var timelineMounted by mutableStateOf(false)
    var timelineMountedInitialized: Boolean = false
    var pullArmed by mutableStateOf(false)
    var loadedEarlierOnce by mutableStateOf(false)
    var waitingAtTopForHistory by mutableStateOf(false)
    var anchoredTurnId by mutableStateOf<String?>(null)
    var dynamicBottomSpacerPx by mutableIntStateOf(ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX)
    var prevHeadTurnId by mutableStateOf<String?>(null)
    var prevTurnCount by mutableIntStateOf(0)
    var syncedAuthoritativeLoad by mutableStateOf(initialSyncedLoad)
    var dockMeasured by mutableStateOf(initialDockMeasured)
    var livePreviewHeightPx by mutableIntStateOf(0)
    var showPositionRetry by mutableStateOf(false)
    var lastModelAccountVersion by mutableLongStateOf(initialAccountVersion)
    val pullOffsetState = mutableFloatStateOf(0f)
    val anchorRequests = ChatAnchorRequests()
    val anchorOffsets = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val retainedTurnBlocks = mutableStateOf<List<TurnBlock>>(emptyList())
    val retainedTurnBlocksSource = mutableStateOf<List<TimelineItem>?>(null)
}

@Stable
internal class ChatHistoryInspectState<T> {
    var items by mutableStateOf<List<T>>(emptyList())
    var pages by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

@Stable
internal class ChatCwdFileCache {
    var rootFiles by mutableStateOf<List<FuzzyMatch>>(emptyList())
    var rootAtMs by mutableLongStateOf(0L)
    val queryCache = LinkedHashMap<String, List<FuzzyMatch>>()
}

internal class ChatPullMetrics(density: androidx.compose.ui.unit.Density) {
    val triggerPx: Float = with(density) { 52.dp.toPx() }
    val maxPx: Float = with(density) { 88.dp.toPx() }
    val holdPx: Float = with(density) { 48.dp.toPx() }
    val peekExtraPx: Float = with(density) { 42.dp.toPx() }
    val minPeekPx: Float = with(density) { 64.dp.toPx() }
    val imeDismissDragPx: Float = with(density) { 28.dp.toPx() }
}

internal data class ChatPluginSlots(
    val commands: List<SlashCommand>,
    val composerActions: List<com.galiais.agent.engine.HostPluginComposerAction>,
    val topBarSlots: List<com.galiais.agent.engine.HostPluginUiSlot>,
    val messageFooterSlots: List<com.galiais.agent.engine.HostPluginUiSlot>,
)
