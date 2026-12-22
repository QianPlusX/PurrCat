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
import kotlin.math.roundToInt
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
import com.galiais.agent.engine.restoreMessageDocumentsSafe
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

private val AT_MENTION_RE = Regex("(?:^|\\s)@([^\\s@]*)$")
private val AT_REPLACE_RE = Regex("@[^\\s@]*$")

private val claudeFallbackModels = listOf(
    ModelOption("sonnet", "Sonnet"),
    ModelOption("opus", "Opus"),
    ModelOption("haiku", "Haiku"),
)

internal val starterPrompts = listOf(
    "梳理当前目录结构与主要模块",
    "检查 Git 状态与未提交改动",
    "排查当前项目的构建或运行问题",
)



@Composable
fun ChatScreen(
    app: GaliaisApplication,
    key: ConversationKey,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenConversation: (ConversationKey) -> Unit,
    onReplaceConversation: (ConversationKey) -> Unit = onOpenConversation,
    onOpenDirectory: (String) -> Unit = {},
    onRevealFile: (FileRevealRequest) -> Unit = {},
    onOpenEnvTerminal: ((String) -> Unit)? = null,
    onOpenNativeTui: (cwd: String, onClosed: () -> Unit) -> Unit = { _, _ -> },
    onOpenSuperAgentSettings: (() -> Unit)? = null,
    navTransitionSettled: Boolean = true,
) {
    val stateHolder = remember(key) { app.conversations.observeConversation(key) }.collectAsStateWithLifecycle(initialValue = app.conversations.state(key))
    val state = stateHolder.value
    val arenaGroups by app.conversations.arenaGroups.collectAsStateWithLifecycle()
    val requests by remember(key) { app.conversations.observeRequests(key) }.collectAsStateWithLifecycle(
        initialValue = remember(key) { app.conversations.requests.value.filter { it.conversation == key } },
    )
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val settings by app.settings.state.collectAsStateWithLifecycle()
    val activeDelegations by app.conversations.delegation.activeDelegations.collectAsStateWithLifecycle()
    val delegationOverrides by app.conversations.delegation.sessionOverrides.collectAsStateWithLifecycle()
    val agentsDrawerState = rememberRightAgentsDrawerState()
    val ui = remember { ChatUiOverlayState() }
    val sessionUi = remember(key) { ChatSessionUiState() }
    LaunchedEffect(key) { agentsDrawerState.snapProgress(0f) }
    val extRegistry by app.extensions.registry.collectAsStateWithLifecycle()
    val hostPlugins by app.extensions.hostPlugins.collectAsStateWithLifecycle()
    val accountVersion by app.conversations.hub.accountSwitchVersion.collectAsStateWithLifecycle()
    val draftMemory = androidx.lifecycle.viewmodel.compose.viewModel<ChatDraftMemory>()
    val draftSaver = remember(key.route, draftMemory) {
        draftMemory.saver(key.route, app.settings::checkpointChatDraft,
            app.settings::conversationDraft, app.settings::editDraftCheckpoint)
    }
    val composer = rememberSaveable(key.route, saver = draftSaver) {
        ChatDraftSession(key.route).apply {
            val text = app.conversations.consumeInitialDraft(key)?.takeIf { it.isNotEmpty() }
                ?: app.settings.conversationDraft(key.route)
            value = TextFieldValue(text, TextRange(text.length))
        }
    }
    val editingId = composer.editingMessageId
    val editingTarget = if (editingId == null) null else remember(editingId, state?.items) {
        state?.items?.firstOrNull { it.id == editingId } as? TimelineItem.UserMessage
    }
    val draft = composer.value.text
    val composerFocus = remember(key) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val draftAttachmentStore = app.conversations.composerDrafts
    val initialCachedDraft = remember(key.route, settings.keepUnsentDrafts) {
        draftAttachmentStore.peekCached(key.route, settings.keepUnsentDrafts)
    }
    val attachments = remember(key.route) {
        composer.images ?: mutableStateListOf<ImageAttachment>().apply {
            if (editingId == null) initialCachedDraft?.attachments?.images?.let(::addAll)
            if (editingId != null) {
                composer.stashedImages = initialCachedDraft?.attachments?.images.orEmpty()
                composer.stashedDocuments = initialCachedDraft?.attachments?.documents.orEmpty()
            }
            composer.images = this
            composer.documents.clear()
            if (editingId == null) initialCachedDraft?.attachments?.documents?.let(composer.documents::addAll)
        }
    }
    val draftUi = remember(key.route) { ChatDraftUiState(initialCachedDraft) }
    var models by remember(key, state?.providerId) { mutableStateOf<List<ModelOption>>(emptyList()) }
    LaunchedEffect(requests.isNotEmpty()) {
        if (requests.isNotEmpty()) composer.expanded = false
    }
    val initialSnapshot = remember(key) { app.conversations.state(key) }
    val migratedHandoff = remember(key) { ChatTimelinePrepCache.consumeMigratedHandoff(key) }
    val isMigratedRoute = migratedHandoff != null
    val latestTraceChoices = remember(key) { mutableStateOf(migratedHandoff?.traceChoices ?: emptyMap()) }
    val wasInitiallyLoaded = remember(key) { initialSnapshot?.loaded == true }
    // 非空会话等待真实尾行落位并贴齐底端后再揭示，彻底消除“先闪顶部再猛拉到底部”的跳动；
    // Claude 分支迁移（重发/回退）已在迁移前预填充缓存并定位尾行，首帧直接保持可见（alpha=1f）杜绝全屏黑/白闪帧。
    val timelineUi = remember(key) {
        ChatTimelineUiState(
            initialPositioned = isMigratedRoute ||
                (initialSnapshot != null && initialSnapshot.loaded && initialSnapshot.items.isEmpty()),
            initialSyncedLoad = wasInitiallyLoaded,
            initialDockMeasured = lastKnownChatDockHeightPx > 0,
            initialTransitionElapsed = navTransitionSettled,
            initialAccountVersion = accountVersion,
        )
    }
    val scope = rememberCoroutineScope()
    val files = remember { WorkspaceFiles(app.runtime, app.envSsh) }
    val draftPersistenceMutex = remember(key.route) { Mutex() }
    val draftRevision = draftUi.draftAttachmentSnapshot?.revision
    androidx.compose.runtime.DisposableEffect(key.route) {
        draftUi.attachmentScreenActive = true
        onDispose { draftUi.attachmentScreenActive = false }
    }

    fun editableAttachments() = if (composer.editingMessageId != null) {
        DraftAttachments.of(composer.stashedImages, composer.stashedDocuments)
    } else DraftAttachments.of(attachments.toList(), composer.documents.toList())

    fun applyAttachmentSnapshot(saved: DraftAttachmentSnapshot, baseline: DraftAttachments = draftUi.draftAttachmentSnapshot?.attachments ?: DraftAttachments()) {
        if (!draftUi.attachmentScreenActive || draftUi.attachmentRouteMigrated) return
        // Preserve picker/removal changes made while IO was suspended, including during hydration.
        val local = editableAttachments()
        val images = mergeDraftAttachmentImages(
            localImages = local.images,
            savedImages = saved.attachments.images,
            baselineImages = baseline.images,
        )
        val docs = mergeDraftAttachmentDocuments(local.documents, saved.attachments.documents, baseline.documents)
        if (composer.editingMessageId != null) {
            composer.stashedImages = images
            composer.stashedDocuments = docs
        } else {
            attachments.clear()
            attachments.addAll(images)
            composer.documents.clear()
            composer.documents.addAll(docs)
        }
        draftUi.draftAttachmentSnapshot = saved
    }

    suspend fun persistDraftAttachments() = withContext(NonCancellable) {
        draftPersistenceMutex.withLock {
            while (draftUi.draftAttachmentsLoaded && draftUi.attachmentScreenActive && !draftUi.attachmentRouteMigrated) {
                val baseline = draftUi.draftAttachmentSnapshot ?: return@withLock
                val local = editableAttachments()
                if (local == baseline.attachments) return@withLock
                val saved = withContext(Dispatchers.IO) {
                    draftAttachmentStore.setPersistenceEnabled(key.route, app.settings.state.value.keepUnsentDrafts)
                    draftAttachmentStore.saveFiles(key.route, local.images, local.documents, expectedRevision = baseline.revision)
                }
                applyAttachmentSnapshot(saved, if (saved.attachments == local) local else baseline.attachments)
                if (saved.revision == baseline.revision && saved.attachments != local) return@withLock
            }
        }
    }

    LaunchedEffect(key.route, settings.keepUnsentDrafts) {
        draftPersistenceMutex.withLock {
            val cached = draftAttachmentStore.peekCached(key.route, app.settings.state.value.keepUnsentDrafts)
            if (cached != null) {
                if (draftUi.draftAttachmentSnapshot == null) applyAttachmentSnapshot(cached)
                draftUi.draftAttachmentsLoaded = true
            } else {
                val saved = withContext(Dispatchers.IO) {
                    draftAttachmentStore.setPersistenceEnabled(key.route, app.settings.state.value.keepUnsentDrafts)
                }
                applyAttachmentSnapshot(saved)
                draftUi.draftAttachmentsLoaded = true
            }
        }
        draftAttachmentStore.revisions(key.route).collect { revision ->
            draftPersistenceMutex.withLock {
                if (!draftUi.attachmentRouteMigrated && revision > (draftUi.draftAttachmentSnapshot?.revision ?: -1L)) {
                    val saved = withContext(Dispatchers.IO) { draftAttachmentStore.snapshot(key.route) }
                    applyAttachmentSnapshot(saved)
                }
            }
        }
    }
    LaunchedEffect(key.route, draftUi.draftAttachmentsLoaded, attachments.toList(), composer.documents.toList(), composer.stashedImages, composer.stashedDocuments, draftRevision) {
        if (!draftUi.draftAttachmentsLoaded) return@LaunchedEffect
        try { persistDraftAttachments() }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { app.conversations.notify("保存附件草稿失败：${error.message ?: "请重试"}") }
    }

    suspend fun migrateDraftAttachments(replacementKey: ConversationKey) = withContext(NonCancellable) {
        if (replacementKey == key) return@withContext
        persistDraftAttachments()
        draftPersistenceMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                draftAttachmentStore.setPersistenceEnabled(replacementKey.route, app.settings.state.value.keepUnsentDrafts)
                draftAttachmentStore.migrateRoute(key.route, replacementKey.route)
            }
            draftUi.attachmentRouteMigrated = true
        }
    }

    fun replaceDraft(text: String) {
        composer.value = TextFieldValue(text, selection = TextRange(text.length))
    }

    fun restoreDraft(text: String) {
        val existing = composer.value.text
        replaceDraft(when {
            existing.isBlank() -> text
            text.isBlank() || existing == text -> existing
            else -> "$text\n\n$existing"
        })
    }

    fun recoverSubmittedText(original: TextFieldValue) {
        if (!draftUi.attachmentScreenActive) {
            val pending = app.conversations.state(key)?.unsentMessage
            val recovered = listOf(original.text, pending?.text.orEmpty()).filter { it.isNotBlank() }.distinct().joinToString("\n\n")
            app.conversations.keepComposerForSwitch(key, recovered, pending?.attachments.orEmpty())
        } else if (composer.editingMessageId != null) {
            val existing = composer.stash?.text.orEmpty()
            val recovered = listOf(original.text, existing).filter { it.isNotBlank() }.distinct().joinToString("\n\n")
            composer.stash = TextFieldValue(recovered, TextRange(recovered.length))
            app.settings.setConversationDraft(key.route, recovered)
        } else {
            if (composer.value.text.isEmpty()) composer.value = original else restoreDraft(original.text)
            app.settings.setConversationDraft(key.route, composer.value.text)
        }
    }

    fun importSelectedImageUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val maxImages = DraftAttachmentStore.MAX_IMAGES
        val initialRemaining = (maxImages - attachments.size).coerceAtLeast(0)
        if (initialRemaining <= 0) {
            app.conversations.notify("单条消息最多附带 $maxImages 张图片")
            return
        }
        val toLoad = uris.take(initialRemaining)
        val overflowCount = (uris.size - toLoad.size).coerceAtLeast(0)
        scope.launch {
            var remainingPending = toLoad.size
            draftUi.importingImageCount += remainingPending
            var failedCount = 0
            var sizeSkippedCount = 0
            var addedCount = 0
            try {
                for (uri in toLoad) {
                    if (attachments.size >= maxImages) break
                    val currentBase64Chars = attachments.sumOf { it.base64.length.toLong() }
                    val targetBytes = computeAdaptiveImageTargetBytes(currentBase64Chars)
                    if (targetBytes < MIN_ADAPTIVE_IMAGE_TARGET_BYTES) {
                        sizeSkippedCount++
                        remainingPending--
                        draftUi.importingImageCount = (draftUi.importingImageCount - 1).coerceAtLeast(0)
                        continue
                    }
                    val loaded = try {
                        loadScaledImageAttachment(context, uri, targetBytes)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    } finally {
                        remainingPending--
                        draftUi.importingImageCount = (draftUi.importingImageCount - 1).coerceAtLeast(0)
                    }
                    if (loaded == null) {
                        failedCount++
                        continue
                    }
                    val latestBase64Chars = attachments.sumOf { it.base64.length.toLong() }
                    if (latestBase64Chars + loaded.base64.length.toLong() >= MAX_COMPOSER_TOTAL_BASE64_CHARS) {
                        sizeSkippedCount++
                        continue
                    }
                    if (attachments.size < maxImages) {
                        attachments.add(loaded)
                        addedCount++
                    }
                }
            } finally {
                if (remainingPending > 0) {
                    draftUi.importingImageCount = (draftUi.importingImageCount - remainingPending).coerceAtLeast(0)
                }
            }
            val notice = formatMultiImageImportNotice(
                addedCount = addedCount,
                overflowCount = overflowCount,
                failedCount = failedCount,
                sizeSkippedCount = sizeSkippedCount,
                maxImages = maxImages,
            )
            if (notice != null) app.conversations.notify(notice)
        }
    }

    val multiImagePicker = rememberLauncherForActivityResult(
        contract = remember {
            DynamicPickMultipleImagesContract {
                (DraftAttachmentStore.MAX_IMAGES - attachments.size).coerceIn(2, DraftAttachmentStore.MAX_IMAGES)
            }
        },
    ) { uris ->
        importSelectedImageUris(uris)
    }

    val singleImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) importSelectedImageUris(listOf(uri))
    }

    fun launchImagePicker(visionUnsupported: Boolean = false) {
        if (visionUnsupported) {
            app.conversations.notify("当前模型不支持图片输入，请先切换支持视觉的模型")
            return
        }
        val remaining = (DraftAttachmentStore.MAX_IMAGES - attachments.size).coerceAtLeast(0)
        when {
            remaining <= 0 -> app.conversations.notify("单条消息最多附带 ${DraftAttachmentStore.MAX_IMAGES} 张图片")
            remaining == 1 -> singleImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            else -> multiImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    var latestVisionUnsupported by remember { mutableStateOf(false) }
    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            importComposerFileUris(context, uris, attachments.toList(), composer.documents, latestVisionUnsupported,
                { d -> draftUi.importingFileCount = (draftUi.importingFileCount + d).coerceAtLeast(0) },
                ::importSelectedImageUris, app.conversations::notify)
        }
    }

    val activeProvider = settings.provider(state?.providerId)
    val providerDeleted = state?.providerId != null && activeProvider == null
    val providerDisabled = activeProvider?.enabled == false
    val topBarStatus = computeChatTopBarStatus(state?.running == true, requests.isNotEmpty(), providerDeleted, providerDisabled)
    val latestNavTransitionSettled by rememberUpdatedState(navTransitionSettled)
    val latestShowDiffs by rememberUpdatedState(ui.showDiffs)
    val fileEditsHolder = remember(key) { arrayOf<List<FileDiff>>(emptyList()) }
    val fileEdits by produceState<List<FileDiff>>(
        initialValue = remember(key) {
            val listItems = initialSnapshot?.items.orEmpty()
            if (listItems.size <= 32) {
                listItems.asSequence()
                    .filterIsInstance<TimelineItem.FileEdit>()
                    .filter { it.status == com.galiais.agent.engine.ItemStatus.COMPLETED }
                    .flatMap { it.changes.asSequence() }
                    .toList()
                    .also { fileEditsHolder[0] = it }
            } else {
                fileEditsHolder[0]
            }
        },
        key1 = state?.items,
        key2 = key,
    ) {
        val snapshotItems = state?.items.orEmpty()
        val next = if (snapshotItems.size <= 32) {
            snapshotItems.asSequence()
                .filterIsInstance<TimelineItem.FileEdit>()
                .filter { it.status == com.galiais.agent.engine.ItemStatus.COMPLETED }
                .flatMap { it.changes.asSequence() }
                .toList()
        } else {
            if (!latestShowDiffs && !latestNavTransitionSettled) {
                withTimeoutOrNull(320L) {
                    snapshotFlow { latestNavTransitionSettled || latestShowDiffs }.first { it }
                }
            }
            withContext(Dispatchers.Default) {
                snapshotItems.asSequence()
                    .filterIsInstance<TimelineItem.FileEdit>()
                    .filter { it.status == com.galiais.agent.engine.ItemStatus.COMPLETED }
                    .flatMap { it.changes.asSequence() }
                    .toList()
            }
        }
        if (next != fileEditsHolder[0]) {
            fileEditsHolder[0] = next
        }
        value = fileEditsHolder[0]
    }
    // 异步在后台线程提取会话产物；转场期间或未展开产物抽屉时跟随真实转场落稳门控，杜绝进入首帧与流式期间争抢 CPU 触发整页二次重组。
    val conversationArtifacts by produceState<List<ChatArtifact>>(
        initialValue = emptyList(),
        key1 = state?.items,
        key2 = key,
        key3 = Pair(state?.running == true, ui.showArtifactsDrawer),
    ) {
        val snapshotItems = state?.items.orEmpty()
        if (snapshotItems.isEmpty()) {
            value = emptyList()
        } else {
            if (!ui.showArtifactsDrawer) {
                if (!latestNavTransitionSettled) {
                    withTimeoutOrNull(320L) {
                        snapshotFlow { latestNavTransitionSettled }.first { it }
                    }
                }
                if (state?.running == true) {
                    kotlinx.coroutines.delay(1200L)
                }
            }
            value = withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                extractArtifactsFromItems(snapshotItems, checkCancelled = { context.ensureActive() })
            }
        }
    }
    val hasEarlierHistory = state?.historyCursor != null
    // 只反映当前已加载的改动；更早历史中的改动由各入口通过 hasEarlierHistory 单独判断。
    val hasDiffs = !state?.turnDiff.isNullOrBlank() || fileEdits.isNotEmpty()
    val editedFileCount = remember(fileEdits) { fileEdits.map { it.path }.distinct().size }
    val diffHistoryCache = remember(key, state?.historyCursor) { DiffHistoryCache() }
    val diffHist = remember(diffHistoryCache) { ChatHistoryInspectState<FileDiff>() }
    val artifactHistoryCache = remember(key, state?.historyCursor) { ArtifactHistoryCache() }
    val artHist = remember(artifactHistoryCache) { ChatHistoryInspectState<ChatArtifact>() }
    val inspectedArtifacts by rememberRetainedBackgroundValue(conversationArtifacts, key, artHist.items, conversationArtifacts) {
        numberArtifactVersions(artHist.items + conversationArtifacts)
    }
    LaunchedEffect(ui.showArtifactsDrawer, artifactHistoryCache, sessionUi.inspectRetry) {
        val snapshot = state
        val cursor = snapshot?.historyCursor
        if (!ui.showArtifactsDrawer || cursor == null || snapshot.reverting) return@LaunchedEffect
        artHist.loading = true
        artHist.error = null
        try {
            artifactHistoryCache.read(cursor, snapshot.items.mapTo(hashSetOf()) { it.id },
                load = { app.conversations.inspectEarlierPage(key, it) },
                onPage = { artifacts, count -> artHist.items = artifacts; artHist.pages = count })
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { artHist.error = error.localizedMessage ?: "读取更早产物失败" }
        finally { artHist.loading = false }
    }
    LaunchedEffect(ui.showDiffs, diffHistoryCache, sessionUi.inspectRetry) {
        val snapshot = state
        val cursor = snapshot?.historyCursor
        if (!ui.showDiffs || cursor == null || snapshot.reverting) return@LaunchedEffect
        diffHist.loading = true
        diffHist.error = null
        try {
            diffHistoryCache.read(cursor, snapshot.items.mapTo(hashSetOf()) { it.id },
                load = { app.conversations.inspectEarlierPage(key, it) },
                onPage = { edits, count -> diffHist.items = edits; diffHist.pages = count })
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { diffHist.error = error.localizedMessage ?: "读取更早改动失败" }
        finally { diffHist.loading = false }
    }
    val overviewEdits = remember(diffHist.items, fileEdits) { diffHist.items + fileEdits }
    val cwd = state?.summary?.cwd
    val needsTrust = key.engine.isClaudeFamily && cwd != null && !settings.claudeAlwaysTrust && cwd !in settings.trustedProjects
    val pluginDriverMissing = remember(key.engine.id, hostPlugins) {
        AgentCatalog.find(key.engine.id) == null && !app.conversations.hub.isInstalled(key.engine.id)
    }
    val isRunning = state?.running == true
    val canSteerMode = isRunning &&
        AgentCatalog.capabilitiesOf(key.engine).steer &&
        (!key.engine.isCodexFamily || state.activeTurnId != null)
    val effectiveModels = when {
        models.isNotEmpty() -> models
        state?.providerId != null -> activeProvider?.takeIf { it.enabled }?.configuredModels().orEmpty()
        key.engine.isClaudeFamily -> claudeFallbackModels
        else -> emptyList()
    }
    val currentModelOption = effectiveModels.selectedModel(state?.model)
    val composerState = computeComposerState(
        pluginDriverMissing = pluginDriverMissing,
        runtimeReady = runtime.ready,
        sessionLoaded = state?.loaded == true && draftUi.draftAttachmentsLoaded && (editingId == null || editingTarget != null && !composer.editBodyMissing),
        needsTrust = needsTrust,
        providerDeleted = providerDeleted,
        providerDisabled = providerDisabled,
        awaitingApproval = requests.isNotEmpty(),
        reverting = state?.reverting == true,
        running = isRunning,
        canSteerMode = canSteerMode,
        editingPreviousMessage = composer.editingMessageId != null,
        hasText = draft.isNotBlank(),
        hasImages = attachments.isNotEmpty(),
        hasDocument = composer.documents.isNotEmpty(),
        submitting = sessionUi.editSubmitting || draftUi.sendingDoc || draftUi.sendingMessage,
        hasPastedText = composer.pastedTexts.isNotEmpty(),
        preparingImages = draftUi.importingImageCount > 0 || draftUi.importingFileCount > 0,
        visionUnsupported = isModelVisionUnsupported(currentModelOption).also { latestVisionUnsupported = it },
    )

    LaunchedEffect(key.route, draft, settings.keepUnsentDrafts, editingId) {
        if (!settings.keepUnsentDrafts || composer.editingMessageId != null) return@LaunchedEffect
        delay(280)
        app.settings.setConversationDraft(key.route, draft)
    }
    LaunchedEffect(key, state?.unsentMessage?.id, draftUi.sendingMessage, sessionUi.editSubmitting, draftUi.draftAttachmentsLoaded) {
        if (draftUi.sendingMessage || sessionUi.editSubmitting || !draftUi.draftAttachmentsLoaded) return@LaunchedEffect
        val failed = state?.unsentMessage ?: return@LaunchedEffect
        recoverSubmittedText(TextFieldValue(failed.text))
        if (composer.editingMessageId != null) {
            composer.stashedImages = (composer.stashedImages + failed.attachments).distinctBy { it.id }.take(DraftAttachmentStore.MAX_IMAGES)
        } else {
            val existingIds = attachments.map { it.id }.toSet()
            attachments.addAll(failed.attachments.filter { it.id !in existingIds }.take((DraftAttachmentStore.MAX_IMAGES - attachments.size).coerceAtLeast(0)))
        }
        try {
            persistDraftAttachments()
            app.conversations.clearUnsentMessage(key, failed.id)
        } catch (error: Exception) {
            app.conversations.notify("恢复附件草稿失败：${error.message ?: "请重试"}")
        }
    }
    androidx.compose.runtime.DisposableEffect(key) {
        app.conversations.setActiveConversation(key)
        onDispose { app.conversations.clearActiveConversation(key) }
    }
    LaunchedEffect(key, runtime.ready) { if (runtime.ready) app.conversations.open(key) }
    LaunchedEffect(key, runtime.ready, state?.loaded) {
        if (runtime.ready && state?.loaded == true && key.engine.isCodexFamily) {
            app.conversations.codexFor(key.engine).refreshGoal(key)
        }
    }
    LaunchedEffect(key, runtime.ready, state?.loaded, state?.providerId, activeProvider, ui.showModelPopover, ui.showModelSheet, accountVersion) {
        if (!runtime.ready || state?.loaded != true || (state.providerId != null && activeProvider?.enabled != true)) {
            models = emptyList()
            return@LaunchedEffect
        }
        val acctChanged = accountVersion != timelineUi.lastModelAccountVersion
        if (acctChanged) {
            timelineUi.lastModelAccountVersion = accountVersion
            if (state.providerId == null) models = emptyList()
        }
        if (models.isEmpty() && !acctChanged && !ui.showModelPopover && !ui.showModelSheet) kotlinx.coroutines.delay(360L)
        models = try { app.conversations.adapter(key.engine).models(key) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            if (ui.showModelPopover || ui.showModelSheet) app.conversations.notify("读取模型选项失败：${error.message}")
            models
        }
    }
    LaunchedEffect(key, runtime.ready, state?.loaded, state?.commandsRevision) {
        if (!runtime.ready || state?.loaded != true) return@LaunchedEffect
        kotlinx.coroutines.delay(if (state?.commandsRevision != 0) 0L else 440L)
        sessionUi.dynamicCommands = try { app.conversations.adapter(key.engine).commands(key) } catch (_: Exception) { emptyList() }
        if (hostPlugins.generationId.isEmpty()) {
            runCatching { app.extensions.refreshHostPlugins() }
        }
    }
    LaunchedEffect(ui.showUsagePopover, key) {
        if (ui.showUsagePopover && key.engine.isClaudeFamily) {
            app.conversations.claudeFor(key.engine).refreshContextUsage(key)
        }
    }

    val items = state?.items.orEmpty()
    val firstVisible = remember(items, timelineUi.visibleTurnLimit, sessionUi.showMessageSearch) {
        ChatTimelinePrepCache.computeFirstVisibleIndex(items, timelineUi.visibleTurnLimit, sessionUi.showMessageSearch)
    }
    val visibleSlice = remember(items, firstVisible) {
        if (firstVisible == 0) items else items.subList(firstVisible, items.size)
    }
    val turnDurations = state?.turnDurations.orEmpty()
    val turnRunning = state?.running == true
    val prepCodePalette = D.code
    val prepRenderMath = settings.renderMathFormulas
    val syncTurnBlocks = remember(key, visibleSlice, turnDurations, turnRunning) {
        ChatTimelinePrepCache.peek(key, visibleSlice, turnDurations, turnRunning)
            ?: if (!ChatTimelinePrepCache.hasActiveInFlight(key) && ChatTimelinePrepCache.shouldComputeSync(visibleSlice)) {
                ChatTimelinePrepCache.computeSyncAndCache(key, visibleSlice, turnDurations, turnRunning)
            } else null
    }
    androidx.compose.runtime.SideEffect {
        if (syncTurnBlocks != null) {
            if (timelineUi.retainedTurnBlocks.value !== syncTurnBlocks) timelineUi.retainedTurnBlocks.value = syncTurnBlocks
            if (timelineUi.retainedTurnBlocksSource.value !== visibleSlice) timelineUi.retainedTurnBlocksSource.value = visibleSlice
        }
    }
    // 进程级可复用后台分组与尾屏 AST/高亮预热：冷分组绝不阻塞首帧，且保留上一帧完整 turnBlocks 杜绝白屏闪帧。
    LaunchedEffect(key, visibleSlice, turnDurations, turnRunning, syncTurnBlocks == null, prepRenderMath, prepCodePalette) {
        if (syncTurnBlocks == null) {
            val computed = ChatTimelinePrepCache.prepare(
                key = key,
                slice = visibleSlice,
                turnDurations = turnDurations,
                running = turnRunning,
                renderMath = prepRenderMath,
                codePalette = prepCodePalette,
            )
            timelineUi.retainedTurnBlocks.value = computed
            timelineUi.retainedTurnBlocksSource.value = visibleSlice
        }
    }
    val turnBlocks = syncTurnBlocks ?: timelineUi.retainedTurnBlocks.value
    val turnBlocksUpToDate = syncTurnBlocks != null ||
        (visibleSlice.isEmpty() && turnBlocks.isEmpty()) ||
        timelineUi.retainedTurnBlocksSource.value === visibleSlice
    val latestTurnBlocks by rememberUpdatedState(turnBlocks)
    val showLivePlan = state?.hasLiveExecutionPlan == true
    val wasWarmLoadedOnEntry = remember(key) {
        wasInitiallyLoaded && (initialSnapshot?.items.isNullOrEmpty() || syncTurnBlocks != null)
    }
    LaunchedEffect(key, navTransitionSettled) {
        if (navTransitionSettled) {
            timelineUi.transitionFallbackElapsed = true
        } else {
            delay(300L)
            timelineUi.transitionFallbackElapsed = true
        }
    }
    val hasConfirmedEmpty = state?.loaded == true && items.isEmpty() && state.reverting != true && !sessionUi.editSubmitting
    val hasReadyInitialTimeline = hasConfirmedEmpty || (turnBlocksUpToDate && turnBlocks.isNotEmpty())
    if (!timelineUi.timelineMountedInitialized) {
        timelineUi.timelineMountedInitialized = true
        timelineUi.timelineMounted = shouldMountChatTimeline(
            alreadyMounted = false,
            hasReadyTimeline = hasReadyInitialTimeline,
            wasWarmLoadedOnEntry = wasWarmLoadedOnEntry,
            isMigratedRoute = isMigratedRoute,
            navTransitionSettled = navTransitionSettled,
            transitionFallbackElapsed = false,
        )
    }
    if (!timelineUi.timelineMounted && shouldMountChatTimeline(
            alreadyMounted = false,
            hasReadyTimeline = hasReadyInitialTimeline,
            wasWarmLoadedOnEntry = wasWarmLoadedOnEntry,
            isMigratedRoute = isMigratedRoute,
            navTransitionSettled = navTransitionSettled,
            transitionFallbackElapsed = timelineUi.transitionFallbackElapsed,
        )
    ) {
        timelineUi.timelineMounted = true
    }
    val exactInitialTailIndex = remember(key, timelineUi.timelineMounted) {
        if (!timelineUi.timelineMounted || turnBlocks.isEmpty()) {
            0
        } else {
            val isEmptyNow = state?.loaded == true && state.historyCursor == null && items.isEmpty() && requests.isEmpty() &&
                state.reverting != true && !sessionUi.editSubmitting
            val showAllCapNow = state?.loaded == true && firstVisible == 0 && !hasEarlierHistory &&
                turnBlocks.size >= com.galiais.agent.engine.INITIAL_HISTORY_TURNS
            val canEditNow = state?.running != true
            countChatTimelineRows(
                turnBlocks = turnBlocks,
                showAllLoadedCap = showAllCapNow,
                isEmptyConversation = isEmptyNow,
                showLivePlan = showLivePlan,
                expandByDefault = settings.expandThinking,
                traceChoices = latestTraceChoices.value,
                canEditResend = canEditNow,
                canRegenerate = canEditNow,
            )
        }
    }
    val list = androidx.compose.runtime.key(key, timelineUi.timelineMounted) {
        rememberLazyListState(initialFirstVisibleItemIndex = exactInitialTailIndex)
    }
    val messageSearchMatches by produceState<List<ChatSearchMatch>>(emptyList(), turnBlocks, sessionUi.messageSearchQuery, sessionUi.showMessageSearch) {
        value = if (!sessionUi.showMessageSearch || sessionUi.messageSearchQuery.isBlank()) emptyList()
        else withContext(Dispatchers.Default) { findTurnSearchMatches(turnBlocks, sessionUi.messageSearchQuery) }
    }
    LaunchedEffect(messageSearchMatches.size) {
        sessionUi.activeSearchMatchIdx = sessionUi.activeSearchMatchIdx.coerceIn(0, (messageSearchMatches.size - 1).coerceAtLeast(0))
    }
    val searchingMessages by rememberUpdatedState(sessionUi.showMessageSearch && sessionUi.messageSearchQuery.isNotBlank())
    BackHandler(enabled = sessionUi.showMessageSearch) { sessionUi.showMessageSearch = false }
    val hasLocalHistory by rememberUpdatedState(firstVisible > 0)
    val hasMoreHistory = hasLocalHistory || hasEarlierHistory
    val latestHasMoreHistory by rememberUpdatedState(hasMoreHistory)
    val isLoadingEarlier = state?.loadingEarlier == true
    val latestLoadingEarlier by rememberUpdatedState(isLoadingEarlier)

    val pullDensity = LocalDensity.current
    val haptics = rememberGaliaisHaptics()
    val pull = remember(pullDensity) { ChatPullMetrics(pullDensity) }
    val isPreparingEarlier = isLoadingEarlier || (timelineUi.waitingAtTopForHistory && !turnBlocksUpToDate)
    val latestPreparingEarlier by rememberUpdatedState(isPreparingEarlier)
    val scrollMotionHolder = remember(key) {
        object {
            var movingToHistory = false
            var animatingPeek = false
            var draggingPull = false
            var pullAnimJob: Job? = null
        }
    }
    val cancelPullAnimation: () -> Unit = remember(key) {
        {
            scrollMotionHolder.pullAnimJob?.cancel()
            scrollMotionHolder.pullAnimJob = null
        }
    }
    val animatePullOffsetTo: (Float, Float) -> Unit = remember(key) {
        { target, initialVelocity ->
            cancelPullAnimation()
            val start = timelineUi.pullOffsetState.floatValue
            if (kotlin.math.abs(start - target) < 0.5f) {
                timelineUi.pullOffsetState.floatValue = target
            } else {
                scrollMotionHolder.pullAnimJob = scope.launch {
                    try {
                        animate(
                            initialValue = start,
                            targetValue = target,
                            initialVelocity = initialVelocity,
                            animationSpec = spring(dampingRatio = 0.88f, stiffness = 460f),
                        ) { value, _ ->
                            timelineUi.pullOffsetState.floatValue = value
                        }
                    } finally {
                        if (scrollMotionHolder.pullAnimJob === currentCoroutineContext()[Job]) {
                            scrollMotionHolder.pullAnimJob = null
                        }
                    }
                }
            }
        }
    }

    val loadEarlier: (Boolean) -> Boolean = remember(key, list) {
        load@{ fromPrefetch ->
            val current = app.conversations.state(key) ?: return@load false
            if (!timelineUi.initialPositioned || current.reverting || current.loadingEarlier) return@load false
            val hadLocal = hasLocalHistory
            if (!hadLocal && !app.conversations.loadEarlier(key)) return@load false
            sessionUi.followLatest = false
            timelineUi.loadedEarlierOnce = true
            if (!fromPrefetch) timelineUi.waitingAtTopForHistory = true
            timelineUi.visibleTurnLimit = minOf(timelineUi.visibleTurnLimit, latestTurnBlocks.size) + com.galiais.agent.engine.HISTORY_PAGE_TURNS
            true
        }
    }
    // Claude 式「提问置顶 + 动态 BottomSpacer」流式阅读状态：
    // 发消息时将新提问平滑锚定至视口顶部，回复增长时 1:1 收缩底部留白，消除流式前半屏追字疲劳。
    val latestAnchorTurnOffsets by timelineUi.anchorOffsets.collectAsState()

    fun clearAnchor() {
        timelineUi.anchorRequests.consume()
        timelineUi.anchoredTurnId = null
        timelineUi.dynamicBottomSpacerPx = ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX
    }

    LaunchedEffect(key, state?.revertedMessage?.id, state?.loaded, runtime.ready) {
        val restored = state?.revertedMessage ?: return@LaunchedEffect
        if (!runtime.ready || !state.loaded) return@LaunchedEffect
        val restoredPics = state.revertedAttachments
        clearAnchor()
        restoreDraft(restored.text)
        if (restoredPics.isNotEmpty()) {
            val existingIds = attachments.mapTo(HashSet()) { it.id }
            val slots = (DraftAttachmentStore.MAX_IMAGES - attachments.size).coerceAtLeast(0)
            attachments.addAll(restoredPics.filter { it.id !in existingIds }.take(slots))
        }
        app.conversations.clearRevertedMessage(key, restored.id)
        composerFocus.requestFocus()
        keyboard?.show()
    }

    // 只有用户主动脱离底部且下方确实还有真实对话内容（排除空底部留白）时才显示回底按钮。
    val showScrollDown by remember(list) {
        derivedStateOf {
            !sessionUi.followLatest && ChatAnchorSpacerMath.hasRealContentBelowViewport(
                layoutInfo = list.layoutInfo,
                canScrollForward = list.canScrollForward,
                dynamicSpacerPx = timelineUi.dynamicBottomSpacerPx,
            )
        }
    }
    val userScrollDetector = remember(key, list, pull.triggerPx, pull.maxPx, pull.holdPx, pull.imeDismissDragPx) {
        object : NestedScrollConnection {
            private var rawPullPx = 0f
            private var requestedDuringPull = false
            private var crossedHaptic = false
            private var upwardDragPx = 0f
            private var dismissedImeForDrag = false

            private fun updatePullVisual(newRaw: Float) {
                rawPullPx = newRaw.coerceAtLeast(0f)
                val visual = ChatHistoryPullMath.dampedPullPx(rawPullPx, pull.maxPx)
                timelineUi.pullOffsetState.floatValue = visual
                val armedNow = visual >= pull.triggerPx
                if (armedNow != timelineUi.pullArmed) {
                    timelineUi.pullArmed = armedNow
                    if (armedNow && !crossedHaptic) {
                        crossedHaptic = true
                        haptics.threshold()
                    }
                }
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    if (timelineUi.anchorRequests.pending != null) clearAnchor()
                    val towardHistory = available.y > 0f
                    scrollMotionHolder.movingToHistory = towardHistory
                    if (towardHistory && list.canScrollBackward) {
                        sessionUi.followLatest = false
                        upwardDragPx += available.y
                        if (!dismissedImeForDrag && upwardDragPx >= pull.imeDismissDragPx) {
                            dismissedImeForDrag = true
                            keyboard?.hide()
                        }
                    } else if (!towardHistory) {
                        upwardDragPx = 0f
                        dismissedImeForDrag = false
                    }
                }
                if (source == NestedScrollSource.UserInput) {
                    // 加载托架展开或弹性区内反向推回：无论是否正在加载，优先 1:1 收回顶部偏移，向下浏览更跟手。
                    if (available.y < 0f && (rawPullPx > 0f || timelineUi.pullOffsetState.floatValue > 0.5f)) {
                        cancelPullAnimation()
                        if (latestPreparingEarlier) {
                            val before = timelineUi.pullOffsetState.floatValue
                            val after = (before + available.y).coerceAtLeast(0f)
                            timelineUi.pullOffsetState.floatValue = after
                            rawPullPx = 0f
                            timelineUi.pullArmed = false
                            scrollMotionHolder.draggingPull = after > 0f
                            timelineUi.waitingAtTopForHistory = false
                            return Offset(0f, after - before)
                        }
                        if (rawPullPx <= 0f) {
                            rawPullPx = ChatHistoryPullMath.inverseDampedPullPx(timelineUi.pullOffsetState.floatValue, pull.maxPx)
                        }
                        val consumedY = maxOf(available.y, -rawPullPx)
                        scrollMotionHolder.draggingPull = (rawPullPx + consumedY) > 0f
                        updatePullVisual(rawPullPx + consumedY)
                        return Offset(0f, consumedY)
                    }
                    // 已到顶继续下拉：平滑橡胶弹性位移（中途二次接住回弹自动反算初值，零跳变）。
                    if (latestHasMoreHistory && !latestPreparingEarlier && !list.canScrollBackward && available.y > 0f && timelineUi.initialPositioned) {
                        cancelPullAnimation()
                        if (rawPullPx <= 0f && timelineUi.pullOffsetState.floatValue > 0.5f) {
                            rawPullPx = ChatHistoryPullMath.inverseDampedPullPx(timelineUi.pullOffsetState.floatValue, pull.maxPx)
                        }
                        sessionUi.followLatest = false
                        scrollMotionHolder.draggingPull = true
                        updatePullVisual(rawPullPx + available.y)
                        return Offset(0f, available.y)
                    }
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.SideEffect &&
                    scrollMotionHolder.movingToHistory &&
                    !scrollMotionHolder.animatingPeek &&
                    !requestedDuringPull &&
                    !list.canScrollBackward &&
                    (available.y > 0f || consumed.y > 0f)
                ) {
                    if (latestPreparingEarlier) {
                        timelineUi.waitingAtTopForHistory = true
                    } else if (loadEarlier(false)) {
                        requestedDuringPull = true
                    }
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val pulled = rawPullPx > 0f || scrollMotionHolder.draggingPull
                val shouldTrigger = timelineUi.pullArmed && !requestedDuringPull && latestHasMoreHistory && !latestPreparingEarlier
                rawPullPx = 0f
                timelineUi.pullArmed = false
                crossedHaptic = false
                scrollMotionHolder.draggingPull = false
                if (shouldTrigger) {
                    val started = loadEarlier(false)
                    if (started) {
                        requestedDuringPull = true
                        animatePullOffsetTo(pull.holdPx, 0f)
                    } else {
                        animatePullOffsetTo(0f, 0f)
                    }
                } else if (pulled && !latestPreparingEarlier) {
                    animatePullOffsetTo(0f, 0f)
                }
                return if (pulled) Velocity(0f, available.y.coerceAtLeast(0f)) else Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                scrollMotionHolder.movingToHistory = false
                requestedDuringPull = false
                upwardDragPx = 0f
                dismissedImeForDrag = false
                val hadPull = rawPullPx > 0f || scrollMotionHolder.draggingPull
                scrollMotionHolder.draggingPull = false
                if (hadPull) {
                    rawPullPx = 0f
                    timelineUi.pullArmed = false
                    crossedHaptic = false
                    if (!latestPreparingEarlier) {
                        animatePullOffsetTo(0f, 0f)
                    }
                }
                return Velocity.Zero
            }
        }
    }

    // 临近顶部静默预加载：动态阈值（6..14 项）提前分页，连续上滑几乎无感撞顶。
    LaunchedEffect(key, list, hasMoreHistory, state?.historyError) {
        if (!hasMoreHistory || state?.historyError != null) return@LaunchedEffect
        snapshotFlow {
            if (!timelineUi.initialPositioned || !list.isScrollInProgress || sessionUi.followLatest) Int.MAX_VALUE
            else list.firstVisibleItemIndex
        }.distinctUntilChanged().collect { firstIdx ->
            val total = list.layoutInfo.totalItemsCount
            val threshold = ChatHistoryPullMath.prefetchTriggerIndex(total)
            if (firstIdx <= threshold && scrollMotionHolder.movingToHistory && total > 0) {
                loadEarlier(true)
            }
        }
    }

    // 若预加载/后台分组尚未完成而用户已滑至最顶部，自动柔和展开顶部加载托架，杜绝撞顶无反馈。
    LaunchedEffect(key, isPreparingEarlier, list, pull.holdPx) {
        if (!isPreparingEarlier) return@LaunchedEffect
        snapshotFlow { !list.canScrollBackward && timelineUi.initialPositioned }
            .distinctUntilChanged()
            .collect { blockedAtTop ->
                if (blockedAtTop) {
                    timelineUi.waitingAtTopForHistory = true
                    if (!scrollMotionHolder.draggingPull && !timelineUi.pullArmed && timelineUi.pullOffsetState.floatValue < pull.holdPx - 0.5f) {
                        animatePullOffsetTo(pull.holdPx, 0f)
                    }
                }
            }
    }

    // 顶部历史页到达后的真实布局等待 + 单帧锁步同步露头：
    // 1) 后台分组（>320 条）完成前绝不提前清零 waitingAtTopForHistory；
    // 2) 等待 LazyColumn 真正提交前置项（firstVisibleItemIndex > 0）并跨越 1 帧后，在单个 animate 循环内同步驱动
    //    pullOffsetState(currentPull -> 0) 与 list.scrollBy(-totalPeek)，实现零回弹、单调丝滑露头。
    val headTurnId = turnBlocks.firstOrNull()?.id
    LaunchedEffect(key, headTurnId, turnBlocks.size, isLoadingEarlier, turnBlocksUpToDate) {
        val count = turnBlocks.size
        val prepended = timelineUi.prevHeadTurnId != null && headTurnId != null && headTurnId != timelineUi.prevHeadTurnId && count > timelineUi.prevTurnCount
        val wasWaiting = timelineUi.waitingAtTopForHistory
        timelineUi.prevHeadTurnId = headTurnId
        timelineUi.prevTurnCount = count
        if (prepended) {
            timelineUi.waitingAtTopForHistory = false
            if (wasWaiting) {
                val layoutReady = withTimeoutOrNull(320L) {
                    snapshotFlow { list.firstVisibleItemIndex > 0 }.first { it }
                } == true
                if (layoutReady) withFrameNanos { }
                cancelPullAnimation()
                val currentPull = timelineUi.pullOffsetState.floatValue
                val canPeek = layoutReady && !list.isScrollInProgress && !scrollMotionHolder.draggingPull && list.firstVisibleItemIndex > 0
                if (canPeek) {
                    val totalPeek = ChatHistoryPullMath.computePeekScrollPx(currentPull, pull.peekExtraPx, pull.minPeekPx)
                    scrollMotionHolder.animatingPeek = true
                    try {
                        var lastProgress = 0f
                        list.scroll(MutatePriority.Default) {
                            animate(
                                initialValue = 0f,
                                targetValue = 1f,
                                animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing),
                            ) { progress, _ ->
                                val delta = progress - lastProgress
                                lastProgress = progress
                                timelineUi.pullOffsetState.floatValue = currentPull * (1f - progress)
                                if (delta > 0f) {
                                    scrollBy(-totalPeek * delta)
                                }
                            }
                        }
                        timelineUi.pullOffsetState.floatValue = 0f
                    } finally {
                        scrollMotionHolder.animatingPeek = false
                        if (!scrollMotionHolder.draggingPull && timelineUi.pullOffsetState.floatValue > 0.5f) {
                            animatePullOffsetTo(0f, 0f)
                        }
                    }
                } else if (currentPull > 0.5f) {
                    animatePullOffsetTo(0f, 0f)
                }
            }
        } else if (!isLoadingEarlier && turnBlocksUpToDate && !timelineUi.pullArmed && !scrollMotionHolder.draggingPull) {
            timelineUi.waitingAtTopForHistory = false
            if (timelineUi.pullOffsetState.floatValue > 0.5f) {
                animatePullOffsetTo(0f, 0f)
            }
        }
    }

    // 当用户手动滑回底部时自动恢复跟随（拉取历史与提问置顶留白阶段不抢占，避免误拉回底部）
    LaunchedEffect(key, list) {
        snapshotFlow { !list.isScrollInProgress && !list.canScrollForward && list.canScrollBackward }
            .distinctUntilChanged()
            .collect { atBottom ->
                if (atBottom && !latestLoadingEarlier && !searchingMessages &&
                    timelineUi.anchoredTurnId == null && timelineUi.anchorRequests.pending == null &&
                    timelineUi.dynamicBottomSpacerPx <= ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX + 2
                ) {
                    sessionUi.followLatest = true
                }
            }
    }

    val latestDockMeasured by rememberUpdatedState(timelineUi.dockMeasured)

    suspend fun alignTimelineToBottom(
        expectedFirstTurnId: String?,
        expectedLastTurnId: String?,
        onlyIfOffBottom: Boolean = false,
    ): Boolean {
        // 必须等待当前 turnBlocks 的首尾轮次真正进入 LazyColumn 布局，并核验真实尾行 "conversation-end" 已入屏，杜绝用陈旧索引误判。
        snapshotFlow {
            val info = list.layoutInfo
            val total = info.totalItemsCount
            val firstTurnReady = expectedFirstTurnId == null ||
                latestAnchorTurnOffsets[expectedFirstTurnId]?.let { it < total } == true
            val lastTurnReady = expectedLastTurnId == null ||
                latestAnchorTurnOffsets[expectedLastTurnId]?.let { it < total } == true
            total > 1 && firstTurnReady && lastTurnReady
        }.first { it }
        withFrameNanos { }

        fun isSentinelAligned(): Boolean {
            val info = list.layoutInfo
            val total = info.totalItemsCount
            if (total <= 0) return false
            val visibleEnd = info.viewportEndOffset - info.afterContentPadding
            val sentinel = info.visibleItemsInfo.firstOrNull { it.key == "conversation-end" }
                ?: info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == total - 1 }
                ?: return false
            // 短会话无法向上滚动时保持自然顶部排版，不强行拉到底边
            if (!list.canScrollBackward && !list.canScrollForward) return true
            val overflow = (sentinel.offset + sentinel.size) - visibleEnd
            return overflow <= 2
        }

        if (isSentinelAligned()) return true

        val freshLastIdx = (list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
        val info0 = list.layoutInfo
        val sentinel0 = info0.visibleItemsInfo.firstOrNull { it.key == "conversation-end" }
        if (onlyIfOffBottom && sentinel0 != null) {
            val visibleEnd = info0.viewportEndOffset - info0.afterContentPadding
            val overflow = (sentinel0.offset + sentinel0.size) - visibleEnd
            if (overflow > 2) {
                list.scrollBy(overflow.toFloat())
                withFrameNanos { }
            }
            return isSentinelAligned()
        }

        if (sentinel0 == null) {
            list.scrollToItem(freshLastIdx)
            withFrameNanos { }
        }
        repeat(2) {
            val info = list.layoutInfo
            val lastIdx = (info.totalItemsCount - 1).coerceAtLeast(0)
            val sentinel = info.visibleItemsInfo.firstOrNull { it.key == "conversation-end" }
                ?: info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == lastIdx }
            if (sentinel == null) {
                list.scrollToItem(lastIdx)
                withFrameNanos { }
            } else {
                if (!list.canScrollBackward && !list.canScrollForward) return true
                val visibleEnd = info.viewportEndOffset - info.afterContentPadding
                val overflow = (sentinel.offset + sentinel.size) - visibleEnd
                if (overflow > 2) {
                    list.scrollBy(overflow.toFloat())
                    withFrameNanos { }
                } else {
                    return true
                }
            }
        }
        return isSentinelAligned()
    }

    // 首屏无闪贴底：
    // 1) 等待 timelineMounted + turnBlocks 与当前 items 对齐、输入区完成首次实测；
    // 2) 通过可验证几何条件（真实 "conversation-end" 尾行入屏且底边误差 <= 2px 或短列表）后立即揭示；
    // 3) 仅在确认有真实布局且已触发贴底后才置 initialPositioned=true，杜绝超时后展示未定位顶部。
    LaunchedEffect(key, timelineUi.timelineMounted, hasConfirmedEmpty, list) {
        if (!timelineUi.timelineMounted || timelineUi.initialPositioned) return@LaunchedEffect
        if (!hasConfirmedEmpty) {
            withTimeoutOrNull(220L) { snapshotFlow { latestDockMeasured }.first { it } }
            val layouts = snapshotFlow {
                val info = list.layoutInfo
                val sentinel = info.visibleItemsInfo.lastOrNull()?.takeIf {
                    it.key == "conversation-end" && it.index == info.totalItemsCount - 1
                }
                ChatTailLayout(info.totalItemsCount, sentinel?.let {
                    it.offset + it.size - (info.viewportEndOffset - info.afterContentPadding)
                }, !list.canScrollBackward && !list.canScrollForward)
            }
            traceChatEntry("ChatEntry.alignBottom") {
                awaitChatTail(layouts, position = { list.requestScrollToItem(it) }) {
                    // Force a fresh tail measurement if an identical layout suppressed further emissions.
                    val total = layouts.first { it.count > 0 }.count
                    list.requestScrollToItem(total - 1)
                    withFrameNanos { }
                    withFrameNanos { }
                    val recovered = layouts.first { it.count > 0 }
                    timelineUi.showPositionRetry = !recovered.aligned
                }
            }
        }
        traceChatEntry("ChatEntry.reveal") { timelineUi.initialPositioned = true }
        if (stateHolder.value?.loaded == true) timelineUi.syncedAuthoritativeLoad = true
    }

    // 路由迁移（Claude 分支替换）首帧已可见，仅在底端有像素偏移时静默对齐，零黑屏闪断。
    LaunchedEffect(key, isMigratedRoute, timelineUi.timelineMounted) {
        if (!isMigratedRoute || !timelineUi.timelineMounted) return@LaunchedEffect
        val expectedFirstId = turnBlocks.firstOrNull()?.id
        val expectedLastId = turnBlocks.lastOrNull()?.id ?: return@LaunchedEffect
        withTimeoutOrNull(300L) {
            alignTimelineToBottom(
                expectedFirstTurnId = expectedFirstId,
                expectedLastTurnId = expectedLastId,
                onlyIfOffBottom = true,
            )
        }
    }

    // 快照预水合转权威历史加载完成时的无感重锚：
    // 等待新 turnBlocks 首尾轮次真实布局提交后，若 LazyColumn 已按 key 稳定停在底端则零操作；仅在确实偏离底端时增量补齐像素，杜绝整屏跳闪。
    LaunchedEffect(key, state?.loaded, turnBlocksUpToDate, turnBlocks.firstOrNull()?.id, turnBlocks.lastOrNull()?.id, turnBlocks.size, timelineUi.initialPositioned) {
        if (timelineUi.syncedAuthoritativeLoad || !timelineUi.initialPositioned) return@LaunchedEffect
        val cur = state ?: return@LaunchedEffect
        if (!cur.loaded || !turnBlocksUpToDate) return@LaunchedEffect
        timelineUi.syncedAuthoritativeLoad = true
        val expectedFirstId = turnBlocks.firstOrNull()?.id
        val expectedLastId = turnBlocks.lastOrNull()?.id ?: return@LaunchedEffect
        if (cur.items.isEmpty() || !sessionUi.followLatest || list.isScrollInProgress || searchingMessages || timelineUi.anchoredTurnId != null || timelineUi.loadedEarlierOnce) {
            return@LaunchedEffect
        }
        withTimeoutOrNull(450L) {
            alignTimelineToBottom(
                expectedFirstTurnId = expectedFirstId,
                expectedLastTurnId = expectedLastId,
                onlyIfOffBottom = true,
            )
        }
    }

    // Claude 式「提问置顶 + 动态 BottomSpacer 收缩」协程驱动器：
    // 1) 发送后检测到新尾部轮次挂载，先撑开足够留白并平滑将新提问置顶；
    // 2) 流式回复增长期间实时按本轮实际高度 1:1 扣减底部留白，撑满视口后自然归零。
    LaunchedEffect(key, settings.anchorTopStreaming, timelineUi.anchorRequests.pending?.id) {
        if (!settings.anchorTopStreaming) {
            clearAnchor()
            return@LaunchedEffect
        }
        val request = timelineUi.anchorRequests.pending ?: return@LaunchedEffect
        timelineUi.anchorRequests.position(request, onInterrupted = {
            timelineUi.anchoredTurnId = null
            timelineUi.dynamicBottomSpacerPx = ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX
        }) {
            val lastBlock = snapshotFlow {
                latestTurnBlocks.lastOrNull()?.takeIf { request.accepts(it.userMessage?.id) }
            }.first { it != null } ?: return@position false
            val info = list.layoutInfo
            val viewportH = info.viewportEndOffset - info.afterContentPadding - info.beforeContentPadding
            timelineUi.dynamicBottomSpacerPx = viewportH.coerceAtLeast(ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX)
            val targetIdx = snapshotFlow {
                if (latestTurnBlocks.lastOrNull()?.id != lastBlock.id) return@snapshotFlow -1
                val total = list.layoutInfo.totalItemsCount
                latestAnchorTurnOffsets[lastBlock.id]?.takeIf { it < total }
            }.first { it != null }
            if (targetIdx == null || targetIdx < 0) return@position false
            // 对标 Claude `ClaudeRespondingScrollAndSpacerEffect`：等待完整 2 帧完成 BottomSpacer 与 IME 测量落稳
            repeat(2) { withFrameNanos { } }
            val preInfo = list.layoutInfo
            val vpH = (preInfo.viewportEndOffset - preInfo.afterContentPadding - preInfo.beforeContentPadding).coerceAtLeast(0)
            val initialAnchorH = preInfo.visibleItemsInfo.firstOrNull { it.index == targetIdx }?.size ?: 0
            val initialOffset = ChatAnchorSpacerMath.computeAnchorScrollOffsetPx(initialAnchorH, vpH)
            list.animateScrollToItem(index = targetIdx, scrollOffset = initialOffset)
            // 二次精校：若动画期间超长提问首次进入可视区导致真实高度改变，按 20% 视口留白上限补齐精确落位
            withFrameNanos { }
            val postInfo = list.layoutInfo
            val postVpH = (postInfo.viewportEndOffset - postInfo.afterContentPadding - postInfo.beforeContentPadding).coerceAtLeast(0)
            val measuredAnchorH = postInfo.visibleItemsInfo.firstOrNull { it.index == targetIdx }?.size ?: 0
            val refinedOffset = ChatAnchorSpacerMath.computeAnchorScrollOffsetPx(measuredAnchorH, postVpH)
            if (measuredAnchorH > 0 && kotlin.math.abs(refinedOffset - initialOffset) > 12) {
                list.animateScrollToItem(index = targetIdx, scrollOffset = refinedOffset)
            }
            if (timelineUi.anchorRequests.pending != request) return@position false
            timelineUi.anchoredTurnId = lastBlock.id
            true
        }
    }
    LaunchedEffect(key, list, timelineUi.anchoredTurnId, settings.anchorTopStreaming) {
        val activeAnchor = timelineUi.anchoredTurnId
        if (!settings.anchorTopStreaming || activeAnchor == null) return@LaunchedEffect
        snapshotFlow {
            val info = list.layoutInfo
            val total = info.totalItemsCount
            val anchorIdx = latestAnchorTurnOffsets[activeAnchor] ?: return@snapshotFlow null
            val viewportH = (info.viewportEndOffset - info.afterContentPadding - info.beforeContentPadding).coerceAtLeast(0)
            if (viewportH <= 0 || total <= 1) return@snapshotFlow null
            val lastRealIdx = (total - 2).coerceAtLeast(0)
            val vis = info.visibleItemsInfo
            val firstAnchorItem = vis.firstOrNull { it.index == anchorIdx }
            val lastRealItem = vis.firstOrNull { it.index == lastRealIdx }
            val overflowed = vis.lastOrNull()?.let { it.index < lastRealIdx && firstAnchorItem != null } == true
            Triple(viewportH, firstAnchorItem?.offset, if (overflowed) Int.MAX_VALUE else lastRealItem?.let { it.offset + it.size })
        }.distinctUntilChanged().collect { snap ->
            if (snap == null) return@collect
            val (viewportH, anchorTop, lastRealBottom) = snap
            if (lastRealBottom == Int.MAX_VALUE) {
                timelineUi.dynamicBottomSpacerPx = ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX
                timelineUi.anchoredTurnId = null
                return@collect
            }
            if (anchorTop != null && lastRealBottom != null) {
                val span = (lastRealBottom - anchorTop).coerceAtLeast(0)
                val target = ChatAnchorSpacerMath.computeSpacerHeightPx(viewportH, span)
                if (kotlin.math.abs(target - timelineUi.dynamicBottomSpacerPx) > 2) {
                    timelineUi.dynamicBottomSpacerPx = target
                }
                if (target <= ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX) {
                    timelineUi.anchoredTurnId = null
                }
            }
        }
    }

    // 帧率自适应平滑贴底：
    // 1) 按末尾项 ID 识别真正的尾部新增（头部补历史绝不触发自动滚底）；
    // 2) 软键盘弹出或输入区增高导致视口收窄时，若当前贴底则 1:1 紧跟底端，避免遮挡末条回复；
    // 3) 流式期间换行增量采用 VSync 对齐的指数阻尼滑移，消除逐行硬跳与掉帧，用户手指触碰立即让出控制权；
    // 4) 轮次刚结束保留 480ms 收尾宽限窗，让最后几个缓动字符与底部操作栏完整滑入视野。
    val currentRunning by rememberUpdatedState(state?.running == true)
    val latestTailItemId by rememberUpdatedState(items.lastOrNull()?.id)
    LaunchedEffect(key, list, settings.autoScroll) {
        var lastTotalCount = 0
        var lastTailId: String? = null
        var lastTailItemSize = 0
        var lastViewportEnd = 0
        var wasRunning = false
        var settleUntilMs = 0L
        snapshotFlow {
            // 用户手动滚动或脱离贴底时短路，不订阅 layoutInfo，消除 120Hz 滚动逐像素唤醒主线程。
            if (!timelineUi.initialPositioned || !settings.autoScroll || !sessionUi.followLatest || list.isScrollInProgress) return@snapshotFlow null
            val info = list.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()
            // capped（最大高度）把整段 trace 收进单个 lazy item，流式新增不再增加 totalItemsCount，
            // 因此额外携带尾项尺寸：尾项变高 = 新内容进了尾项。
            val tailSize = if (lastVisible != null && lastVisible.index == info.totalItemsCount - 1) lastVisible.size else -1
            Pair(
                Triple(
                    info.totalItemsCount,
                    lastVisible?.let { Triple(it.index, it.offset, it.size) },
                    info.viewportEndOffset - info.afterContentPadding,
                ),
                tailSize,
            )
        }.distinctUntilChanged().collectLatest { snap ->
            if (snap == null) return@collectLatest
            val (triple, tailSize) = snap
            val (totalCount, lastVis, viewportEnd) = triple
            val viewportShrunk = lastViewportEnd > 0 && viewportEnd < lastViewportEnd - 1
            lastViewportEnd = viewportEnd
            val nowMs = android.os.SystemClock.uptimeMillis()
            if (currentRunning) {
                wasRunning = true
                settleUntilMs = nowMs + 480L
            } else if (wasRunning && nowMs > settleUntilMs) {
                wasRunning = false
            }
            val inSettleWindow = nowMs <= settleUntilMs
            val tailId = latestTailItemId
            val addedAtTail = totalCount > lastTotalCount && tailId != null && tailId != lastTailId
            // 尾项尺寸增长同样算尾部新增：capped 模式 totalItemsCount 恒定，只能靠尺寸变化识别。
            val tailGrew = tailSize >= 0 && tailSize > lastTailItemSize
            lastTotalCount = totalCount
            lastTailId = tailId
            if (tailSize >= 0) lastTailItemSize = tailSize
            if (searchingMessages || totalCount <= 0) return@collectLatest
            if (!currentRunning && !addedAtTail && !tailGrew && !inSettleWindow && !viewportShrunk) return@collectLatest
            val lastIdx = totalCount - 1
            if (lastVis == null || lastVis.first < lastIdx) {
                list.scrollToItem(lastIdx)
                return@collectLatest
            }
            val initialOverflow = (lastVis.second + lastVis.third) - viewportEnd
            if (initialOverflow <= 1) return@collectLatest
            // 视口收窄（键盘滑出 / 输入区增高）或极大跨度时 1:1 瞬时紧跟，避免滞后遮挡末条消息
            if (viewportShrunk || initialOverflow > 320 || initialOverflow <= 4) {
                list.scrollBy(initialOverflow.toFloat())
                return@collectLatest
            }
            var prevNanos = withFrameNanos { it }
            repeat(18) {
                if (!sessionUi.followLatest || list.isScrollInProgress || searchingMessages) return@collectLatest
                val info = list.layoutInfo
                val vis = info.visibleItemsInfo.lastOrNull() ?: return@collectLatest
                if (vis.index < info.totalItemsCount - 1) {
                    list.scrollToItem((info.totalItemsCount - 1).coerceAtLeast(0))
                    return@collectLatest
                }
                val rem = (vis.offset + vis.size) - (info.viewportEndOffset - info.afterContentPadding)
                if (rem <= 1) return@collectLatest
                val nowNanos = withFrameNanos { it }
                val dtSec = ((nowNanos - prevNanos) / 1_000_000_000.0).coerceIn(0.004, 0.04)
                prevNanos = nowNanos
                val step = if (rem <= 4) {
                    rem.toFloat()
                } else {
                    val factor = (1.0 - kotlin.math.exp(-dtSec * 24.0)).toFloat().coerceIn(0.20f, 0.56f)
                    (rem * factor).coerceIn(2.5f, rem.toFloat())
                }
                list.scrollBy(step)
            }
        }
    }

    val pluginSlots = remember(extRegistry, hostPlugins) {
        ChatPluginSlots(
            commands = app.extensions.activePluginSlashCommands(),
            composerActions = app.extensions.activePluginComposerActions(),
            topBarSlots = app.extensions.activePluginUiSlots("chat.topbar"),
            messageFooterSlots = app.extensions.activePluginUiSlots("chat.messageFooter"),
        )
    }

    fun triggerPluginUiSlot(slot: com.galiais.agent.engine.HostPluginUiSlot, extraArg: String = "") {
        scope.launch {
            try {
                when {
                    !slot.surfaceId.isNullOrBlank() -> ui.openingPluginSurface = slot.pluginId to slot.surfaceId
                    !slot.panelId.isNullOrBlank() -> {
                        val art = app.extensions.renderHostPluginPanel(slot.pluginId, slot.panelId, cwd)
                        sessionUi.studioEntry = StudioArtifactEntry(art, slot.pluginId)
                    }
                    !slot.command.isNullOrBlank() -> {
                        val res = app.extensions.runHostPluginCommand(slot.pluginId, slot.command, args = extraArg, cwd = cwd, sessionId = key.id)
                        when (res.kind) {
                            "prompt" -> if (res.prompt.isNotBlank()) replaceDraft("${res.prompt} ")
                            "artifact" -> if (res.content.isNotBlank()) {
                                val artKind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                                sessionUi.studioEntry = StudioArtifactEntry(ChatArtifact(
                                    id = "hostcmd:${slot.pluginId}:${slot.command}",
                                    identifier = "hostcmd-${slot.pluginId}-${slot.command}",
                                    title = res.title.ifBlank { slot.label.ifBlank { "/${slot.command}" } },
                                    kind = artKind,
                                    language = artKind.extension,
                                    content = res.content,
                                ), slot.pluginId)
                            }
                            else -> app.conversations.notify(res.message.ifBlank { "${slot.label.ifBlank { slot.id }} 已执行" })
                        }
                    }
                    else -> app.conversations.notify("插件槽位未绑定页面、面板或命令")
                }
            } catch (e: Exception) {
                app.conversations.notify("执行插件槽位动作失败：${e.message}")
            }
        }
    }
    val allSlashCommands = remember(key.engine, sessionUi.dynamicCommands, pluginSlots.commands) {
        val builtIn = builtInSlashCommands(key.engine)
        val seen = builtIn.map { it.name }.toMutableSet()
        buildList {
            addAll(builtIn)
            pluginSlots.commands.forEach { if (seen.add(it.name)) add(it) }
            sessionUi.dynamicCommands.forEach { if (seen.add(it.name)) add(it) }
        }
    }
    val inlineSlashMatches = remember(draft, allSlashCommands, state?.running) {
        filterInlineSlashCommands(draft, allSlashCommands, state?.running == true)
    }
    val atToken = remember(draft, cwd, state?.running) {
        if (cwd == null || state.running) null
        else AT_MENTION_RE.find(draft)?.groupValues?.getOrNull(1)
    }
    // 预热与缓存目录列表及模糊查询结果，让 @ 悬浮窗实现 0ms 首帧即时响应并避免高频键入叠加 IPC 阻塞。
    val cwdCache = remember(cwd) { ChatCwdFileCache() }
    LaunchedEffect(cwd, runtime.ready) {
        if (cwd == null || !runtime.ready) return@LaunchedEffect
        kotlinx.coroutines.delay(360L)
        val loaded = runCatching {
            withContext(Dispatchers.IO) {
                files.list(cwd).take(40).map { FuzzyMatch(it.name + if (it.directory) "/" else "", it.name) }
            }
        }.getOrNull()
        if (loaded != null) {
            cwdCache.rootFiles = loaded
            cwdCache.rootAtMs = System.currentTimeMillis()
        }
    }
    LaunchedEffect(atToken, cwd, runtime.ready) {
        if (atToken == null || cwd == null || !runtime.ready) {
            ui.inlineFileMatches = emptyList()
            return@LaunchedEffect
        }
        val query = atToken.trim()
        if (query.isEmpty()) {
            if (cwdCache.rootFiles.isNotEmpty()) {
                ui.inlineFileMatches = cwdCache.rootFiles.take(8)
            }
            if (cwdCache.rootFiles.isEmpty() || System.currentTimeMillis() - cwdCache.rootAtMs > 15_000L) {
                val fresh = runCatching {
                    withContext(Dispatchers.IO) {
                        files.list(cwd).take(40).map { FuzzyMatch(it.name + if (it.directory) "/" else "", it.name) }
                    }
                }.getOrNull()
                if (fresh != null) {
                    cwdCache.rootFiles = fresh
                    cwdCache.rootAtMs = System.currentTimeMillis()
                    ui.inlineFileMatches = fresh.take(8)
                }
            }
            return@LaunchedEffect
        }
        cwdCache.queryCache[query]?.let { hit ->
            ui.inlineFileMatches = hit
            return@LaunchedEffect
        }
        // 本地瞬时过滤已有缓存作为零延迟预览，85ms 去抖后再补齐跨目录精确模糊搜索。
        val qLower = query.lowercase()
        val localHit = (cwdCache.rootFiles + ui.inlineFileMatches)
            .distinctBy { it.path }
            .filter { it.path.lowercase().contains(qLower) || it.fileName.lowercase().contains(qLower) }
            .take(8)
        if (localHit.isNotEmpty()) ui.inlineFileMatches = localHit
        delay(85)
        val remote = try {
            withContext(Dispatchers.IO) { files.fuzzySearch(query, cwd).take(8) }
        } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { localHit }
        if (cwdCache.queryCache.size > 48) cwdCache.queryCache.clear()
        cwdCache.queryCache[query] = remote
        ui.inlineFileMatches = remote
    }

    fun computeEditImpact(target: TimelineItem.UserMessage): Triple<Int, Int, Boolean> {
        val currentBlocks = latestTurnBlocks
        val blockIdx = currentBlocks.indexOfFirst { it.userMessage?.id == target.id }
        val turnNumber = if (blockIdx >= 0) blockIdx + 1 else 1
        val laterTurnCount = if (blockIdx >= 0) (currentBlocks.lastIndex - blockIdx).coerceAtLeast(0) else 0
        val hasFileEdits = if (blockIdx >= 0) currentBlocks.drop(blockIdx).any { it.editedFiles.isNotEmpty() } else false
        return Triple(turnNumber, laterTurnCount, hasFileEdits)
    }

    fun beginEditMessage(target: TimelineItem.UserMessage) {
        if (draftUi.sendingMessage || draftUi.sendingDoc || sessionUi.editSubmitting) return
        if (composer.editingMessageId == null) {
            composer.stash = composer.value
            composer.stashedImages = attachments.toList()
            composer.stashedDocuments = composer.documents.toList()
            composer.stashedPastedTexts = composer.pastedTexts.toList()
        }
        composer.editingMessageId = target.id
        sessionUi.pendingEditConfirm = null
        sessionUi.editRewindClaudeFiles = false
        composer.missingImages = 0
        attachments.clear()
        composer.documents.clear()
        composer.pastedTexts.clear()
        replaceDraft(com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(target.text))
        composerFocus.requestFocus()
        keyboard?.show()
        if (target.imageCount > 0 || target.images.isNotEmpty() || target.documents.isNotEmpty()) {
            scope.launch {
                val restored = if (target.imageCount > 0 || target.images.isNotEmpty()) {
                    runCatching { app.conversations.loadMessageImageAttachments(key, target) }
                        .getOrElse { com.galiais.agent.engine.RestoredImageAttachments(emptyList(), target.imageCount) }
                } else com.galiais.agent.engine.RestoredImageAttachments(emptyList(), 0)
                val restoredDocs = if (target.documents.isNotEmpty()) app.conversations.restoreMessageDocumentsSafe(key, target) else emptyList()
                if (composer.editingMessageId == target.id) {
                    composer.missingImages = restored.missingCount
                    if (restored.attachments.isNotEmpty() && attachments.isEmpty()) attachments.addAll(restored.attachments)
                    if (restoredDocs.isNotEmpty() && composer.documents.isEmpty()) composer.documents.addAll(restoredDocs)
                }
            }
        }
    }

    fun cancelEditMode() {
        val restorePics = composer.stashedImages
        val restoreDocs = composer.stashedDocuments
        val restorePasted = composer.stashedPastedTexts
        composer.documents.clear()
        composer.documents.addAll(restoreDocs)
        composer.stashedDocuments = emptyList()
        composer.exitEdit()
        sessionUi.pendingEditConfirm = null
        sessionUi.editRewindClaudeFiles = false
        composer.missingImages = 0
        composer.stashedImages = emptyList()
        composer.stashedPastedTexts = emptyList()
        attachments.clear()
        attachments.addAll(restorePics)
        composer.pastedTexts.clear()
        composer.pastedTexts.addAll(restorePasted)
    }

    LaunchedEffect(key, editingId, editingTarget?.id, state?.loaded) {
        if (composer.shouldExitEdit(state?.loaded == true, editingTarget)) {
            cancelEditMode()
            app.conversations.notify("原消息已不存在，已退出编辑并恢复普通草稿")
        } else if (editingTarget != null && composer.editBodyMissing) {
            replaceDraft(com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(editingTarget.text))
            composer.editBodyMissing = false
            app.conversations.notify("编辑草稿未保留，已重新载入原消息，可继续编辑")
        }
    }
    BackHandler(enabled = composer.editingMessageId != null) { cancelEditMode() }

    suspend fun handleConversationMigrated(nextKey: ConversationKey, carryDraftText: String) {
        if (nextKey == key) return
        val nextState = app.conversations.state(nextKey)
        val idRemap = app.conversations.consumeMigratedUserIdMap(nextKey)
        val prepared = withContext(Dispatchers.Default) {
            ChatTimelinePrepCache.prepareMigration(
                nextState?.items.orEmpty(), nextState?.turnDurations.orEmpty(), nextState?.running == true,
            )
        }
        migrateDraftAttachments(nextKey)
        if (!draftUi.attachmentScreenActive) return
        ChatTimelinePrepCache.publishMigration(
            oldKey = key, newKey = nextKey, prepared = prepared,
            traceChoices = latestTraceChoices.value,
            oldToNewUserId = idRemap,
        )
        app.settings.setConversationDraft(key.route, "")
        app.settings.setConversationDraft(nextKey.route, carryDraftText)
        app.conversations.putInitialDraft(nextKey, carryDraftText)
        onReplaceConversation(nextKey)
    }

    fun executeEditAndResend(req: PendingEditResend, rewindFiles: Boolean) {
        val retainedDraft = if (composer.editingMessageId != null) composer.stash ?: TextFieldValue() else composer.value
        val retainedAttachments = editableAttachments()
        val retainedPasted = if (composer.editingMessageId != null) composer.stashedPastedTexts else composer.pastedTexts.toList()
        composer.documents.clear()
        composer.documents.addAll(retainedAttachments.documents)
        composer.stashedDocuments = emptyList()
        composer.editingMessageId = null
        sessionUi.pendingEditConfirm = null
        sessionUi.editRewindClaudeFiles = false
        composer.missingImages = 0
        composer.stash = null
        composer.stashedImages = emptyList()
        composer.stashedPastedTexts = emptyList()
        if (!req.isRegenerate && settings.anchorTopStreaming && timelineUi.initialPositioned) {
            clearAnchor()
            timelineUi.anchorRequests.arm(latestTurnBlocks.mapNotNull { it.userMessage?.id }.toSet())
            sessionUi.followLatest = false
        } else {
            clearAnchor()
            sessionUi.followLatest = true
        }
        composer.value = retainedDraft
        app.settings.setConversationDraft(key.route, retainedDraft.text)
        attachments.clear()
        attachments.addAll(retainedAttachments.images)
        composer.pastedTexts.clear()
        composer.pastedTexts.addAll(retainedPasted)
        val resendAnchor = timelineUi.anchorRequests.pending
        sessionUi.editSubmitting = true
        app.conversations.editAndResend(
            key = key,
            userMessageId = req.target.id,
            newText = req.newText,
            attachments = req.attachments,
            rewindClaudeFiles = rewindFiles,
            editedDocuments = req.documents,
            onMigrated = { nextKey ->
                if (draftUi.attachmentScreenActive && nextKey != key) handleConversationMigrated(nextKey, retainedDraft.text)
            },
            onFailedBeforeSend = {
                if (draftUi.attachmentScreenActive && !req.isRegenerate) {
                    clearAnchor()
                    composer.stash = composer.value
                    composer.stashedImages = attachments.toList()
                    composer.stashedDocuments = composer.documents.toList()
                    composer.stashedPastedTexts = composer.pastedTexts.toList()
                    composer.documents.clear()
                    req.documents?.let(composer.documents::addAll)
                    composer.pastedTexts.clear()
                    composer.editingMessageId = req.target.id
                    composer.missingImages = req.missingImageCount
                    replaceDraft(req.newText)
                    attachments.clear()
                    attachments.addAll(req.attachments)
                }
            },
            onFinished = {
                sessionUi.editSubmitting = false
                if (resendAnchor != null && timelineUi.anchorRequests.pending == resendAnchor) {
                    val tail = app.conversations.state(key)?.items?.lastOrNull { it is TimelineItem.UserMessage }
                    if (!resendAnchor.accepts(tail?.id)) {
                        clearAnchor()
                        sessionUi.followLatest = true
                    }
                }
            },
        )
    }

    fun triggerRegenerate(target: TimelineItem.UserMessage) {
        if (draftUi.sendingMessage || draftUi.sendingDoc || sessionUi.editSubmitting) return
        val text = target.text.trim()
        val hasImages = target.imageCount > 0 || target.images.isNotEmpty()
        if (text.isEmpty() && !hasImages) {
            beginEditMessage(target)
            return
        }
        fun launchWithAttachments(restoredPics: List<ImageAttachment>, missingCount: Int) {
            if (text.isEmpty() && restoredPics.isEmpty()) {
                beginEditMessage(target)
                return
            }
            val (_, laterTurnCount, hasFileEdits) = computeEditImpact(target)
            val req = PendingEditResend(
                target = target,
                newText = text,
                attachments = restoredPics,
                laterTurnCount = laterTurnCount,
                hasFileEdits = hasFileEdits,
                isRegenerate = true,
                missingImageCount = missingCount,
            )
            if (laterTurnCount > 0 || hasFileEdits || missingCount > 0) {
                sessionUi.editRewindClaudeFiles = false
                sessionUi.pendingEditConfirm = req
            } else {
                executeEditAndResend(req, rewindFiles = false)
            }
        }
        if (hasImages) {
            scope.launch {
                val restored = runCatching { app.conversations.loadMessageImageAttachments(key, target) }
                    .getOrElse { com.galiais.agent.engine.RestoredImageAttachments(emptyList(), target.imageCount) }
                launchWithAttachments(restored.attachments, restored.missingCount)
            }
        } else {
            launchWithAttachments(emptyList(), 0)
        }
    }

    fun sendComposerDraft(docs: List<PendingClaudeDocument> = emptyList(), steerTurnId: String? = null) {
        val originalDraft = composer.value
        val pastedSnapshot = composer.pastedTexts.toList()
        val text = mergePromptWithPastedTexts(originalDraft.text.trim(), pastedSnapshot)
        val deferImagesForNoVision = docs.isNotEmpty() && isModelVisionUnsupported(currentModelOption)
        val pics = if (deferImagesForNoVision) emptyList() else attachments.toList()
        val operationId = UUID.randomUUID().toString()
        draftUi.sendingDoc = docs.isNotEmpty()
        draftUi.sendingMessage = docs.isEmpty()
        if (settings.anchorTopStreaming && steerTurnId == null && timelineUi.initialPositioned) {
            clearAnchor()
            val target = when {
                key.engine.isCodexFamily -> "local-$operationId"
                key.engine.isClaudeFamily -> operationId
                else -> "user-$operationId"
            }
            timelineUi.anchorRequests.arm(emptySet(), target)
            sessionUi.followLatest = false
        } else {
            clearAnchor()
            sessionUi.followLatest = true
        }
        val sendAnchor = timelineUi.anchorRequests.pending
        val baseline = editableAttachments()
        val operation = app.conversations.sendComposer(key, operationId, text, pics, docs, steerTurnId) { saved ->
            applyAttachmentSnapshot(saved, baseline)
            if (draftUi.attachmentScreenActive && pastedSnapshot.isNotEmpty()) {
                val sentIds = pastedSnapshot.mapTo(HashSet()) { it.id }
                composer.pastedTexts.removeAll { it.id in sentIds }
            }
            if (draftUi.attachmentScreenActive && composer.value == originalDraft) replaceDraft("")
            if (app.settings.conversationDraft(key.route) == originalDraft.text.take(com.galiais.agent.engine.CHAT_DRAFT_MAX_CHARS)) app.settings.setConversationDraft(key.route, "")
        }
        scope.launch {
            try {
                operation.join()
                if (sendAnchor != null && timelineUi.anchorRequests.pending == sendAnchor) {
                    val tail = app.conversations.state(key)?.items?.lastOrNull { it is TimelineItem.UserMessage }
                    if (!sendAnchor.accepts(tail?.id)) {
                        clearAnchor()
                        sessionUi.followLatest = true
                    }
                }
            }
            finally {
                draftUi.sendingMessage = false
                draftUi.sendingDoc = false
            }
        }
    }

    fun openGoalCommand(): Boolean {
        if (editingId != null) return false
        val argument = codexGoalArgument(key.engine, composer.value.text) ?: return false
        if (attachments.isNotEmpty() || composer.documents.isNotEmpty() || composer.pastedTexts.isNotEmpty()) {
            app.conversations.notify("持续模式只接受文字目标，请单独发送附件")
            return true
        }
        sessionUi.goalArgument = argument
        if (argument.isEmpty()) replaceDraft("")
        return true
    }

    fun submitSteer() {
        if (!composerState.canSendPrimary || composerState.primaryAction != ComposerPrimaryAction.STEER || draftUi.sendingMessage) return
        haptics.confirm()
        if (openGoalCommand()) return
        val expectedTurnId = state?.activeTurnId ?: if (key.engine.isCodexFamily) return else "active"
        sendComposerDraft(steerTurnId = expectedTurnId)
    }

    fun submitQueue() {
        val queuedDocs = composer.documents.toList()
        val queuedPasted = composer.pastedTexts.toList()
        val queuedText = mergePromptWithPastedTexts(composer.value.text.trim(), queuedPasted)
        val deferImagesForNoVision = queuedDocs.isNotEmpty() && isModelVisionUnsupported(currentModelOption)
        val queuedPics = if (deferImagesForNoVision) emptyList() else attachments.toList()
        if ((queuedText.isEmpty() && queuedPics.isEmpty() && queuedDocs.isEmpty()) || !composerState.canQueue) return
        haptics.confirm()
        if (openGoalCommand()) return
        replaceDraft("")
        app.settings.setConversationDraft(key.route, "")
        if (queuedDocs.isNotEmpty()) composer.documents.clear()
        if (queuedPics.isNotEmpty()) attachments.clear()
        if (queuedPasted.isNotEmpty()) composer.pastedTexts.clear()
        app.conversations.enqueue(key, queuedText, queuedPics, documents = queuedDocs)
    }

    fun copyMarkdownArchive() {
        scope.launch {
            try {
                val md = app.conversations.exportMarkdown(key)
                if (md.isBlank()) { app.conversations.notify("暂无可导出的会话内容"); return@launch }
                clipboard.setClipEntry(ClipData.newPlainText("conversation.md", md).toClipEntry())
                app.conversations.notify("已复制会话 Markdown")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                app.conversations.notify("导出失败：${error.message}")
            }
        }
    }
    val createCopy = rememberConversationFork(app, onOpenConversation)
    fun forkConversation(upToMessageId: String? = null) {
        createCopy {
            if (upToMessageId != null) app.conversations.forkAtMessage(key, upToMessageId)
            else app.conversations.fork(key)
        }
    }

    fun launchNativeTui() {
        onOpenNativeTui(cwd ?: settings.defaultCwd) {
            if (app.conversations.state(key) != null) app.conversations.open(key, reload = true)
        }
    }
    fun runSlashCommand(cmd: SlashCommand, args: String = "") {
        if (cmd.localAction == "goal") {
            if (!openGoalCommand()) {
                if (parseInlineSlashQuery(composer.value.text) != null) replaceDraft("")
                sessionUi.goalArgument = ""
            }
            return
        }
        replaceDraft("")
        when (cmd.localAction) {
            "usage" -> ui.showUsageSheet = true
            "context" -> ui.showContextSheet = true
            "compact" -> app.conversations.compact(key)
            "fork" -> forkConversation()
            "queue", "tasks" -> ui.showQueueTasksSheet = true
            "memory" -> sessionUi.showMemory = true
            "agents" -> {
                sessionUi.subagentInitialTarget = null
                sessionUi.showSubagentsSheet = true
            }
            "reload-tools" -> {
                app.conversations.cliUpdates.schedule(com.galiais.agent.engine.ReloadRequest(
                    key.engine.id, com.galiais.agent.engine.ReloadAction.Tools, key, cwd,
                ))
            }
            "reload" -> ui.showClaudeReloadSheet = true
            "fast" -> {
                if (key.engine.isCodexFamily) {
                    val next = if (state?.serviceTier == "fast") null else "fast"
                    app.conversations.setServiceTier(key, next)
                    app.conversations.notify(if (next == "fast") "已开启快速服务档位" else "已切回默认服务档位")
                } else if (key.engine.isClaudeFamily) {
                    val next = state?.fastMode != true
                    app.conversations.setFastMode(key, next)
                    app.conversations.notify(if (next) "已开启快速模式" else "已关闭快速模式")
                }
            }
            "rewind" -> {
                val lastUser = state?.items.orEmpty()
                    .filterIsInstance<TimelineItem.UserMessage>()
                    .lastOrNull { app.conversations.isEditableUserMessage(it) }
                if (lastUser == null) {
                    app.conversations.notify("当前会话暂无可回退的消息")
                } else {
                    sessionUi.revertRewindClaudeFiles = false
                    sessionUi.revertTarget = lastUser
                }
            }
            "artifact" -> {
                if (conversationArtifacts.isNotEmpty() || hasEarlierHistory) ui.showArtifactsDrawer = true
                else app.conversations.notify("当前会话暂无产物")
            }
            "clear" -> {
                val targetCwd = cwd ?: settings.defaultCwd
                scope.launch {
                    runCatching { app.conversations.create(key.engine, targetCwd) }
                        .onSuccess { newKey -> onReplaceConversation(newKey) }
                        .onFailure { app.conversations.notify("开启新会话失败：${it.message}") }
                }
            }
            "add-dir" -> ui.showAddDirDialog = true
            "doctor" -> ui.showDiagnosticsSheet = true
            "tui" -> {
                app.settings.setConversationDraft(key.route, "")
                launchNativeTui()
            }
            "plan" -> {
                if (key.engine.isCodexFamily) {
                    val next = if (effectiveCodexCollaborationMode(state?.collaborationMode, settings.codexCollaborationMode) == "plan") "default" else "plan"
                    app.conversations.setCollaborationMode(key, next)
                } else {
                    val exitMode = if (key.engine.isOpenCodeFamily) "build" else "default"
                    val next = if (state?.permissionMode == "plan") exitMode else "plan"
                    app.conversations.setPermissionMode(key, next)
                }
            }
            "archive" -> {
                app.conversations.archive(key)
                onBack()
            }
            "review" -> ui.showReviewDialog = true
            "diff" -> if (hasDiffs || hasEarlierHistory) ui.showDiffs = true else app.conversations.notify("当前会话还没有文件改动")
            "preview" -> if (args.isNotBlank()) app.openInAppBrowser(url = args) else app.openInAppBrowser()
            "export" -> copyMarkdownArchive()
            else -> {
                val action = cmd.localAction
                if (action != null && action.startsWith("hostplugin:")) {
                    val parts = action.removePrefix("hostplugin:").split(':', limit = 2)
                    if (parts.size == 2) {
                        scope.launch {
                            try {
                                val res = app.extensions.runHostPluginCommand(parts[0], parts[1], args = args, cwd = cwd, sessionId = key.id)
                                when (res.kind) {
                                    "prompt" -> if (res.prompt.isNotBlank()) replaceDraft("${res.prompt} ")
                                    "artifact" -> if (res.content.isNotBlank()) {
                                        val artKind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                                        sessionUi.studioEntry = StudioArtifactEntry(ChatArtifact(
                                            id = "hostcmd:${parts[0]}:${parts[1]}",
                                            identifier = "hostcmd-${parts[0]}-${parts[1]}",
                                            title = res.title.ifBlank { "/${cmd.name}" },
                                            kind = artKind,
                                            language = artKind.extension,
                                            content = res.content,
                                        ), parts[0])
                                    }
                                    else -> app.conversations.notify(res.message.ifBlank { "命令 /${cmd.name} 已执行" })
                                }
                            } catch (e: Exception) {
                                app.conversations.notify("执行插件命令失败：${e.message}")
                            }
                        }
                    }
                } else {
                    val pluginPrompt = action?.let { app.extensions.resolvePluginCommandPrompt(it) }
                    replaceDraft(if (pluginPrompt != null) "$pluginPrompt " else "/${cmd.name} ")
                }
            }
        }
    }

    fun submitMessage() {
        if (!composerState.canSendPrimary || draftUi.sendingDoc || draftUi.sendingMessage || sessionUi.editSubmitting) return
        haptics.confirm()
        val text = draft.trim()
        val pics = attachments.toList()
        if (editingId != composer.editingMessageId || composer.editBodyMissing) return
        val activeEdit = editingId?.let { id ->
            app.conversations.state(key)?.items?.firstOrNull { it.id == id } as? TimelineItem.UserMessage ?: return
        }
        if (activeEdit != null) {
            val (_, laterTurnCount, hasFileEdits) = computeEditImpact(activeEdit)
            val editText = mergePromptWithPastedTexts(text, composer.pastedTexts.toList())
            val req = PendingEditResend(
                target = activeEdit,
                newText = editText,
                attachments = pics,
                laterTurnCount = laterTurnCount,
                hasFileEdits = hasFileEdits,
                isRegenerate = false,
                missingImageCount = composer.missingImages,
                documents = composer.documents.toList(),
            )
            if (laterTurnCount > 0 || hasFileEdits) {
                sessionUi.editRewindClaudeFiles = false
                sessionUi.pendingEditConfirm = req
            } else {
                executeEditAndResend(req, rewindFiles = false)
            }
            return
        }
        if (openGoalCommand()) return
        val normalizedSlashText = if (text.startsWith('／')) "/" + text.substring(1) else text
        if (pics.isEmpty() && composer.documents.isEmpty() && composer.pastedTexts.isEmpty() && normalizedSlashText.startsWith("/") && !normalizedSlashText.contains('\n')) {
            val parts = normalizedSlashText.removePrefix("/").trim().split(Regex("\\s+"), limit = 2)
            val cmdName = parts.firstOrNull().orEmpty().lowercase()
            val cmdArg = parts.getOrNull(1)?.trim().orEmpty()
            val pluginMatch = matchTypedHostPluginSlashCommand(cmdName, pluginSlots.commands)
            if (pluginMatch != null) {
                replaceDraft("")
                runSlashCommand(pluginMatch, cmdArg)
                return
            }
            val builtInMatch = builtInSlashCommands(key.engine).firstOrNull { it.localAction != null && it.name.equals(cmdName, ignoreCase = true) }
            if (builtInMatch != null) {
                when {
                    builtInMatch.localAction == "review" && cmdArg.isNotEmpty() -> { replaceDraft(""); app.conversations.startReview(key, cmdArg); return }
                    builtInMatch.localAction == "add-dir" && cmdArg.isNotEmpty() -> {
                        replaceDraft("")
                        scope.launch { runCatching { app.conversations.addAdditionalDirectory(key, cmdArg) }.onFailure { app.conversations.notify("附加目录失败：${it.message}") } }
                        return
                    }
                    builtInMatch.localAction == "preview" && cmdArg.isNotEmpty() -> {
                        replaceDraft("")
                        runSlashCommand(builtInMatch, cmdArg)
                        return
                    }
                    cmdArg.isEmpty() -> { runSlashCommand(builtInMatch); return }
                }
            }
        }
        sendComposerDraft(docs = composer.documents.toList())
    }

    InWindowPopoverHost(Modifier.fillMaxSize()) {
    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.fillMaxSize().galiaisCanvasBackground(),
        snackbarHost = { GaliaisSnackbarHost(snackbar) },
        topBar = {
            Surface(color = G.canvas) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    val windowWidth = LocalWindowInfo.current.containerSize.width
                    val headerWidth = with(LocalDensity.current) { windowWidth.toDp() / fontScale.coerceAtLeast(1f) }
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 4.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(onClick = onBack) {
                            SolIcon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
                        }
                        Column(
                            Modifier.weight(1f).clip(D.shape(8.dp))
                                .clickable(role = Role.Button, onClickLabel = "查看会话详情") { ui.showInfo = true }
                                .padding(vertical = 3.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                state?.summary?.title ?: "会话",
                                style = SolTheme.typography.titleMedium,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            ChatTopBarStatusRowWithDesktop(
                                app = app,
                                key = key,
                                cwd = cwd,
                                status = topBarStatus,
                                running = state?.running,
                                turnStartedAt = state?.turnStartedAt,
                            )
                        }
                        val runningNativeSubagentCount = remember(key.engine, state?.running, state?.items) {
                            countRunningNativeSubagents(
                                items = state?.items.orEmpty(),
                                sessionRunning = state?.running == true,
                                engine = key.engine,
                            )
                        }
                        val activeAgentsBadgeCount = activeDelegations.size + runningNativeSubagentCount
                        if (activeAgentsBadgeCount > 0) {
                            val badgeRequests by app.conversations.requests.collectAsStateWithLifecycle()
                            val hasWaitingDelegation = activeDelegations.any { it.awaitingApproval } ||
                                badgeRequests.any { it is PendingRequest.Delegation && (it.conversation == key || it.conversation == state?.summary?.parent) }
                            Row(
                                modifier = Modifier
                                    .testTag("chat-agents-drawer-trigger")
                                    .clip(D.chipShape)
                                    .background(if (hasWaitingDelegation) G.warningTint else G.claudeTint)
                                    .semantics { contentDescription = "打开运行中的委派与子代理侧边栏" }
                                    .clickable(role = Role.Button) { agentsDrawerState.open() }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                PulsingDot(if (hasWaitingDelegation) G.warning else G.claude, size = 6.dp)
                                Text(
                                    "$activeAgentsBadgeCount",
                                    style = SolTheme.typography.labelSmall,
                                    color = if (hasWaitingDelegation) G.warning else G.claude,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                        if (headerWidth >= 600.dp) pluginSlots.topBarSlots.take(2).forEach { slot ->
                            CompactActionButton(text = slot.badge.ifBlank { slot.label.ifBlank { slot.id } }, tonal = true, onClick = { triggerPluginUiSlot(slot) })
                        }
                        IconButton(onClick = { ui.showInfo = true }) {
                            SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "更多操作", tint = G.inkMuted, modifier = Modifier.size(20.dp))
                        }
                    }
                    if (sessionUi.showMessageSearch) {
                        ChatMessageSearchBar(
                            query = sessionUi.messageSearchQuery,
                            matchCount = messageSearchMatches.size,
                            snippet = messageSearchMatches.getOrNull(sessionUi.activeSearchMatchIdx)?.snippet,
                            activeIndex = sessionUi.activeSearchMatchIdx,
                            onQueryChange = {
                                sessionUi.messageSearchQuery = it
                                sessionUi.activeSearchMatchIdx = 0
                                if (it.isNotBlank()) sessionUi.followLatest = false
                            },
                            onPrevious = {
                                if (messageSearchMatches.isNotEmpty()) {
                                    sessionUi.followLatest = false
                                    sessionUi.activeSearchMatchIdx = (sessionUi.activeSearchMatchIdx - 1 + messageSearchMatches.size) % messageSearchMatches.size
                                    sessionUi.searchNavigationRevision++
                                }
                            },
                            onNext = {
                                if (messageSearchMatches.isNotEmpty()) {
                                    sessionUi.followLatest = false
                                    sessionUi.activeSearchMatchIdx = (sessionUi.activeSearchMatchIdx + 1) % messageSearchMatches.size
                                    sessionUi.searchNavigationRevision++
                                }
                            },
                            onClose = { sessionUi.showMessageSearch = false },
                        )
                    }
                    val readingHistory = state == null || (!state.loaded && state.historyError == null)
                    HeaderProgressSlot(runtime.ready && (readingHistory || state.reverting || sessionUi.editSubmitting))
                    ChatAgentReloadNotice(app, key, cwd, runtime.ready && !readingHistory, state?.running == true) { ui.showInfo = true }
                    val arenaSiblings = state?.arenaGroupId?.let { arenaGroups[it] }.orEmpty()
                    if (arenaSiblings.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(G.surfaceSubtle)
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("并行对比", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                            arenaSiblings.forEach { sib ->
                                val active = sib == key
                                val sibRunning = app.conversations.state(sib)?.running == true
                                Row(
                                    modifier = Modifier
                                        .clip(D.chipShape)
                                        .background(if (active) G.accent else G.surface)
                                        .border(0.75.dp, if (active) G.accent else G.border, D.chipShape)
                                        .clickable(enabled = !active) { onReplaceConversation(sib) }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    AgentAppIcon(engine = sib.engine, size = 15.dp)
                                    if (sibRunning) PulsingDot(if (active) G.onAccent else G.warning, size = 6.dp)
                                    Text(
                                        sib.engine.label,
                                        style = SolTheme.typography.labelSmall,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (active) G.onAccent else G.ink,
                                    )
                                }
                            }
                        }
                        HeaderDivider()
                    }
                }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            val sessionDelegationRuns = remember(activeDelegations, key) { activeDelegations.filter { it.parent == key } }
            val delegationRouteSummary = remember(delegationOverrides, key, settings, state?.model) {
                formatDelegationRouteSummary(delegationOverrides[key], settings, key.engine, state?.model)
            }
            if (shouldShowDelegationNavigationBar(state?.summary?.parent, sessionDelegationRuns.size)) {
                DelegationNavigationBar(
                    parent = state?.summary?.parent,
                    runs = sessionDelegationRuns,
                    summary = delegationRouteSummary,
                    onOpenParent = { parent ->
                        if (app.conversations.state(parent) != null) onOpenConversation(parent)
                        else app.conversations.notify("父会话已删除或尚未加载")
                    },
                    onManage = { agentsDrawerState.open() },
                )
            }
            if (!runtime.ready) {
                Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), shape = D.shape(10.dp), color = G.dangerTint) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.danger, modifier = Modifier.size(16.dp))
                        Text("运行环境未就绪：${runtime.message}", style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                        if (!runtime.busy && runtime.bound) {
                            TagPill("启动", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                        } else if (runtime.busy && runtime.progress != null) {
                            TagPill("${(runtime.progress!!.coerceIn(0f, 1f) * 100).toInt()}%", fg = G.danger, bg = G.surface)
                        }
                    }
                }
            }
            if (state?.providerId != null && (activeProvider == null || !activeProvider.enabled)) {
                val deleted = activeProvider == null
                Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), shape = D.shape(10.dp), color = G.warningTint) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(16.dp))
                        Text(
                            if (deleted) "此会话的服务商不可用，请重新选择。" else "服务商「${activeProvider.name}」已停用。",
                            style = SolTheme.typography.bodySmall,
                            color = G.ink,
                            modifier = Modifier.weight(1f),
                        )
                        CompactActionButton(text = "切换服务商", tonal = true, onClick = { ui.showModelSheet = true })
                    }
                }
            }
            if (needsTrust) {
                CrispCard(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    background = G.warningTint,
                    borderColor = G.warning.copy(alpha = 0.4f),
                    padding = PaddingValues(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SolIcon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = G.warning, modifier = Modifier.size(18.dp))
                        Text("恢复 Claude Code 会话需信任此项目，并允许加载项目配置与钩子。", style = SolTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                        PrimaryPillButton("信任", onClick = { app.settings.trust(cwd) })
                    }
                }
            }
            val latestOpenConversation by rememberUpdatedState(onOpenConversation)
            val stableOpenConversation: (ConversationKey) -> Unit = remember(app) {
                { target ->
                    val resolved = app.conversations.resolveSessionLinkTarget(target)
                    // 链接可能带残缺 id：确认会话存在再跳转，避免推进一个注定失败的空页（返回也会丢原会话）。
                    val known = app.conversations.state(resolved) != null ||
                        app.conversations.summaries.value.any { it.key == resolved }
                    if (known) latestOpenConversation(resolved)
                    else app.conversations.notify("未找到该会话，可能已被删除或尚未加载")
                }
            }
            val sessionTitleResolver: (ConversationKey) -> String? = remember(app) {
                { target -> app.conversations.findSessionTitleForLink(target) }
            }
            val openFileLink: (String, String?) -> Unit = remember(cwd, settings.defaultCwd, onRevealFile) {
                { rawPath, lineSpec ->
                    onRevealFile(resolveChatFileLink(rawPath, lineSpec, cwd.orEmpty().ifBlank { settings.defaultCwd }))
                }
            }

            val density = LocalDensity.current
            val initialDockGuess = remember(key, density) {
                if (initialSnapshot?.hasLiveExecutionPlan == true) {
                    if (lastKnownChatLivePlanDockHeightPx > 0) lastKnownChatLivePlanDockHeightPx
                    else with(density) { 204.dp.roundToPx() }
                } else {
                    if (lastKnownChatDockHeightPx > 0) lastKnownChatDockHeightPx
                    else with(density) { 128.dp.roundToPx() }
                }
            }
            var dockHeightPx by remember(key) { mutableIntStateOf(initialDockGuess) }
            var suggestionHeightPx by remember(key) { mutableIntStateOf(0) }
            val composerBottomPadDp = with(density) { (dockHeightPx + timelineUi.livePreviewHeightPx).toDp() }
            // Clip above the whole dock (including live preview), but keep temporary suggestions out of the list's scroll range.
            val timelineBottomPadDp = with(density) { (dockHeightPx + timelineUi.livePreviewHeightPx - suggestionHeightPx).coerceAtLeast(0).toDp() }
            val reducedMotion = LocalReducedMotion.current
            val revealAlpha by animateFloatAsState(
                targetValue = if (timelineUi.initialPositioned) 1f else 0f,
                animationSpec = tween(
                    durationMillis = if (reducedMotion || isMigratedRoute || wasWarmLoadedOnEntry) 0 else 85,
                    easing = FastOutSlowInEasing,
                ),
                label = "chat-timeline-reveal",
            )
            val listRevealAlphaProvider = remember(key) { { revealAlpha } }
            val pullOffsetProvider = remember(timelineUi.pullOffsetState) { { timelineUi.pullOffsetState.floatValue } }
            val latestDraft by rememberUpdatedState(draft)
            val latestKey by rememberUpdatedState(key)
            val stableInjectPrompt: (String) -> Unit = remember {
                { txt ->
                    val cur = latestDraft
                    replaceDraft(if (cur.isBlank()) txt else "$cur\n$txt")
                    composerFocus.requestFocus()
                }
            }
            // 聊天页顶部原生 SDUI 槽位（无插件挂载时零占位）
            PluginSlotBannerColumn(
                app = app,
                slotName = "chat.banner",
                cwd = cwd,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                onOpenSurface = { pid, sid -> ui.openingPluginSurface = pid to sid },
                onOpenPanel = { pid, art -> sessionUi.studioEntry = StudioArtifactEntry(art, pid) },
                onInjectPrompt = stableInjectPrompt,
            )
            val resolveDiffAbsPath: (String) -> String = remember(cwd) {
                { rawPath ->
                    val trimmed = rawPath.trim()
                    val joined = when {
                        trimmed.startsWith("/") -> trimmed
                        !cwd.isNullOrBlank() -> cwd.trimEnd('/') + "/" + trimmed.trimStart('/')
                        else -> "/home/agent/workspace/" + trimmed.trimStart('/')
                    }
                    normalizeVfsPath(joined)
                }
            }
            val diffActions = remember(key, cwd) {
                DiffActionCallbacks(
                    onOpenInEditor = { rawPath, lineNo ->
                        val absPath = resolveDiffAbsPath(rawPath)
                        ui.diffEditorTarget = FileRef(FileScope.LINUX_WORKSPACE, absPath) to lineNo.coerceAtLeast(1)
                    },
                    onRevertFile = { rawPath ->
                        ui.pendingRevertFile = resolveDiffAbsPath(rawPath)
                    },
                )
            }
            val stableQuoteAction: (String) -> Unit = remember(composerFocus) {
                { quote ->
                    val cur = latestDraft
                    replaceDraft(if (cur.isBlank()) quote else "$cur\n$quote")
                    composerFocus.requestFocus()
                    keyboard?.show()
                }
            }
            // 回退/重发提交瞬态不卸载底部操作栏与气泡按钮，防止整屏列表在点击重试瞬间发生两次垂直跳动；点击回调内部门控互斥即可。
            val latestMutatingTurn by rememberUpdatedState(state?.reverting == true || sessionUi.editSubmitting)
            val allowUndo = state?.running != true
            val allowFork = AgentCatalog.capabilitiesOf(key.engine).fork
            val inPlanMode = when {
                key.engine.isCodexFamily -> effectiveCodexCollaborationMode(state?.collaborationMode, settings.codexCollaborationMode) == "plan"
                else -> state?.permissionMode == "plan"
            }
            val canReviewPlan = state?.running != true && requests.isEmpty()
            val approvePlanAction: ((TimelineItem.Plan) -> Unit)? = remember(key, canReviewPlan, inPlanMode, settings.claudePermissionMode, settings.antigravityPermissionMode) {
                if (canReviewPlan) ({ plan: TimelineItem.Plan ->
                    app.conversations.update(key) { st ->
                        st.copy(
                            items = st.items.map { item ->
                                if (item is TimelineItem.Plan && item.id == plan.id) {
                                    item.copy(requestFeedback = false, status = com.galiais.agent.engine.ItemStatus.COMPLETED, streaming = false)
                                } else item
                            },
                        )
                    }
                    if (inPlanMode) {
                        when {
                            key.engine.isCodexFamily -> app.conversations.setCollaborationMode(key, "default")
                            key.engine.isClaudeFamily -> app.conversations.setPermissionMode(
                                key,
                                settings.claudePermissionMode.takeUnless { it == "plan" } ?: "acceptEdits",
                            )
                            key.engine.isAntigravityFamily -> app.conversations.setPermissionMode(
                                key,
                                settings.antigravityPermissionMode.takeUnless { it == "plan" } ?: "default",
                            )
                            key.engine.isOpenCodeFamily -> app.conversations.setPermissionMode(
                                key,
                                settings.defaultModeFor(key.engine).takeUnless { it == "plan" } ?: "build",
                            )
                            else -> app.conversations.setPermissionMode(
                                key,
                                settings.defaultModeFor(key.engine).takeUnless { it == "plan" } ?: "default",
                            )
                        }
                    }
                    val defaultApprovalMsg = "批准以上执行计划《${plan.title.ifBlank { "执行计划" }}》，请开始按方案实施。"
                    if (key.engine.isCodexFamily) {
                        scope.launch {
                            val serverPrompt = runCatching { app.conversations.codexFor(key.engine).prepareApprovedPlan(key, plan.text) }.getOrNull()
                            app.conversations.send(key, serverPrompt?.takeIf { it.isNotBlank() } ?: defaultApprovalMsg)
                        }
                    } else {
                        app.conversations.send(key, defaultApprovalMsg)
                    }
                    Unit
                }) else null
            }
            val revisePlanAction: ((TimelineItem.Plan, String) -> Unit)? = remember(key, canReviewPlan) {
                if (canReviewPlan) ({ plan: TimelineItem.Plan, feedback: String ->
                    app.conversations.update(key) { st ->
                        st.copy(
                            items = st.items.map { item ->
                                if (item is TimelineItem.Plan && item.id == plan.id) {
                                    item.copy(requestFeedback = false, status = com.galiais.agent.engine.ItemStatus.DECLINED, streaming = false)
                                } else item
                            },
                        )
                    }
                    app.conversations.send(key, "针对执行计划《${plan.title.ifBlank { "执行计划" }}》的修改建议：\n$feedback")
                    Unit
                }) else null
            }
            val timelineActions = remember(key, allowUndo, allowFork, approvePlanAction, revisePlanAction, onOpenConversation) {
                ChatTimelineActions(
                    onOpenConversation = onOpenConversation,
                    onCancelDelegation = { itemId -> app.conversations.cancelDelegation(latestKey, itemId) },
                    onQuote = stableQuoteAction,
                    onEditResend = if (allowUndo) ({ user -> if (!latestMutatingTurn) beginEditMessage(user) }) else null,
                    onRegenerate = if (allowUndo) ({ user -> if (!latestMutatingTurn) triggerRegenerate(user) }) else null,
                    onUndoTurn = if (allowUndo) ({ user -> if (!latestMutatingTurn) { sessionUi.revertRewindClaudeFiles = false; sessionUi.revertTarget = user } }) else null,
                    onRewindFiles = if (allowUndo && key.engine.isClaudeFamily) ({ user ->
                        if (!latestMutatingTurn) {
                            scope.launch {
                                try {
                                    val preview = app.conversations.rewindClaudeFiles(key, user.id, dryRun = true)
                                    if (!preview.canRewind) {
                                        app.conversations.notify(preview.error ?: "此轮暂无可回滚的文件检查点")
                                    } else {
                                        ui.claudeRewindTarget = user.id to preview
                                    }
                                } catch (e: Exception) {
                                    app.conversations.notify("读取检查点失败：${e.message}")
                                }
                            }
                        }
                    }) else null,
                    onForkAt = if (allowFork) ({ user -> if (!latestMutatingTurn) forkConversation(user.id) }) else null,
                    onInspectDiffs = { diffs -> ui.inspectedDiffs = diffs },
                    onOpenArtifact = { art -> sessionUi.studioEntry = StudioArtifactEntry(art) },
                    onInspectSubagent = { target ->
                        sessionUi.subagentInitialTarget = target
                        sessionUi.showSubagentsSheet = true
                    },
                    onApprovePlan = approvePlanAction,
                    onRevisePlan = revisePlanAction,
                )
            }
            val rememberedPluginFooter = remember(pluginSlots.messageFooterSlots, key, cwd) {
                pluginSlots.messageFooterSlots to { slot: com.galiais.agent.engine.HostPluginUiSlot, msg: TimelineItem.AgentMessage ->
                    triggerPluginUiSlot(slot, msg.text)
                }
            }
            val stablePickStarter: (String) -> Unit = remember(composerFocus) {
                { hint ->
                    replaceDraft(hint)
                    composerFocus.requestFocus()
                }
            }
            val answerAsyncQuestion = remember(key) {
                { itemId: String, answers: Map<String, List<String>> ->
                    app.conversations.answerAsyncQuestion(key, itemId, answers)
                    Unit
                }
            }
            val sendWidgetPrompt = remember(key, composerFocus) {
                { text: String ->
                    if (text.isNotBlank()) {
                        replaceDraft(text)
                        composerFocus.requestFocus()
                        app.conversations.notify("已填入输入框，请确认后发送")
                    }
                }
            }
            val notifyChat = remember {
                { msg: String ->
                    if (msg.isNotBlank()) app.conversations.notify(msg)
                }
            }
            // 列表按完整窗口计算滚动锚点，实际绘制与触控止于输入区上沿。
            // 会话内容区挂接无冲突左滑手势，支持随时跟手拉出右侧「委派与子代理」边栏。
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .chatRightDrawerOpenGesture(agentsDrawerState),
            ) {
                val readingSidePad = computeChatReadingHorizontalPaddingDp(maxWidth.value).dp
                // 展开内容高度上限：null = 全部展开；百分比模式以聊天页实际高度为基准。
                val expandedContentMaxHeight = chatExpandedMaxHeight(
                    settings = settings,
                    pageHeightDp = if (maxHeight != Dp.Unspecified && maxHeight.value.isFinite()) maxHeight.value.roundToInt() else 0,
                )
                val isTurnRunning = state?.running == true
                LaunchedEffect(state?.items, isTurnRunning) {
                    if (isTurnRunning) {
                        SmartRefreshRateController.notifyStreamingBurst(SmartRefreshRateController.CONTENT_ACTIVITY_COOLDOWN_MS)
                    }
                }
                val listScrolling by remember(list) { derivedStateOf { list.isScrollInProgress } }
                val pullMotionActive by remember(timelineUi.pullOffsetState) { derivedStateOf { timelineUi.pullOffsetState.floatValue > 0.5f } }
                KeepHighRefreshWhile(listScrolling || pullMotionActive)
                CompositionLocalProvider(
                    LocalChatReadingHorizontalPadding provides readingSidePad,
                    LocalFileLinkHandler provides openFileLink,
                    LocalSessionLinkHandler provides stableOpenConversation,
                    LocalSessionTitleResolver provides sessionTitleResolver,
                    LocalImageDirectory provides cwd.orEmpty().ifBlank { settings.defaultCwd },
                    LocalDocumentPreviewHandler provides remember(draftUi) { { msgId, doc -> draftUi.previewingSentDocument = msgId to doc } },
                    LocalDiffActions provides diffActions,
                    LocalPluginMessageFooter provides rememberedPluginFooter,
                    LocalAsyncQuestionAnswer provides answerAsyncQuestion,
                    LocalChatPromptSender provides sendWidgetPrompt,
                    LocalArtifactDraft provides remember(key.route, composer) { { text: String -> restoreDraft(text) } },
                    LocalChatNotifier provides notifyChat,
                ) {
                if (timelineUi.timelineMounted && (!runtime.ready || state == null || state.loaded || state.items.isNotEmpty())) {
                    val showAllLoadedCap = state?.loaded == true && !hasMoreHistory &&
                        (timelineUi.loadedEarlierOnce || turnBlocks.size >= com.galiais.agent.engine.INITIAL_HISTORY_TURNS)
                    val triggerLoadAction = remember(loadEarlier) { { loadEarlier(false) } }
                    val isEmptyConv = state?.loaded == true &&
                        state.historyCursor == null &&
                        state.items.isEmpty() &&
                        requests.isEmpty() &&
                        state.reverting != true &&
                        !sessionUi.editSubmitting
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(bottom = composerBottomPadDp)
                            .clipToBounds()
                            // Keep LazyColumn's original height and content padding for scroll anchoring.
                            .wrapContentHeight(align = Alignment.Top, unbounded = true)
                            .height(maxHeight),
                    ) {
                        ChatTimelineViewport(
                            conversationKey = key,
                            list = list,
                            listRevealAlphaProvider = listRevealAlphaProvider,
                            pullOffsetProvider = pullOffsetProvider,
                            userScrollDetector = userScrollDetector,
                            composerBottomPadDp = timelineBottomPadDp,
                            isEmptyConversation = isEmptyConv,
                            showAllLoadedCap = showAllLoadedCap,
                            searchMatch = if (sessionUi.showMessageSearch && timelineUi.initialPositioned) messageSearchMatches.getOrNull(sessionUi.activeSearchMatchIdx) else null,
                            searchQuery = sessionUi.messageSearchQuery,
                            searchNavigationRevision = sessionUi.searchNavigationRevision,
                            engine = key.engine,
                            cwd = cwd,
                            starterPrompts = starterPrompts,
                            onPickStarter = stablePickStarter,
                            turnBlocks = turnBlocks,
                            showLivePlan = showLivePlan,
                            onLoadEarlierTurns = triggerLoadAction.takeIf {
                                hasMoreHistory && !isLoadingEarlier && state?.reverting != true
                            },
                            activeTurnStartedAt = state?.turnStartedAt,
                            expandByDefault = settings.expandThinking,
                            focusText = state?.focusText,
                            awaitingApproval = requests.isNotEmpty(),
                            editingUserMessageId = editingTarget?.id,
                            inPlanMode = inPlanMode,
                            actions = timelineActions,
                            dynamicBottomSpacerPx = timelineUi.dynamicBottomSpacerPx,
                            anchorTurnOffsetsSink = timelineUi.anchorOffsets,
                            initialTraceChoices = migratedHandoff?.traceChoices ?: emptyMap(),
                            onTraceChoicesChanged = remember(latestTraceChoices) { { latestTraceChoices.value = it } },
                            expandedContentMaxHeight = expandedContentMaxHeight,
                            // 定高折叠区：手动滑离底部即暂停整页跟随，滑回底部自动恢复。
                            onTraceFollowChange = { atBottom ->
                                if (settings.autoScroll) sessionUi.followLatest = atBottom
                            },
                        )
                    }
                }

                if (state?.loaded == false && state.historyError != null) {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Sm)),
                    ) {
                        Text(state.historyError, color = G.danger)
                        CompactActionButton("重新加载", onClick = { app.conversations.open(key) })
                    }
                }
                if (hasMoreHistory || isPreparingEarlier) {
                    HistoryPullIndicator(
                        pullOffsetProvider = pullOffsetProvider,
                        triggerPx = pull.triggerPx,
                        holdPx = pull.holdPx,
                        armed = timelineUi.pullArmed,
                        loading = isPreparingEarlier,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
                val hasTopHistoryError = state?.loaded == true && hasEarlierHistory &&
                    state.historyError != null && !isLoadingEarlier
                val showTopHistoryError by remember(list, hasTopHistoryError) {
                    derivedStateOf { hasTopHistoryError && !list.canScrollBackward }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showTopHistoryError,
                    enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { -it / 2 },
                    exit = fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 2 },
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                ) {
                    TagPill(
                        text = "历史加载失败，下拉重试",
                        fg = G.danger,
                        bg = G.surface,
                        border = G.danger.copy(alpha = 0.35f),
                        onClick = { loadEarlier(false) },
                    )
                }
                val canSteer = composerState.canSendPrimary && composerState.primaryAction == ComposerPrimaryAction.STEER
                val showDeliveryBar = canSteer || composerState.canQueue
                val showInlinePopup = requests.isEmpty() && (inlineSlashMatches.isNotEmpty() || ui.inlineFileMatches.isNotEmpty())
                val showLatest = showScrollDown || timelineUi.showPositionRetry
                val scrollToLatest: () -> Unit = {
                    clearAnchor()
                    sessionUi.followLatest = true
                    scope.launch {
                        scrollToTrueBottom(list)
                        timelineUi.showPositionRetry = false
                    }
                }
                // 非纯文本模式下：检测到公式/图表/代码块/Markdown 结构时自动展示实时渲染预览条
                val fallbackLimit = settings.editorPlainFallbackThreshold
                val overPlainLimit = fallbackLimit > 0 && draft.length > fallbackLimit
                val showAutoPreviewStrip = requests.isEmpty() && !settings.plainTextEditor &&
                    settings.editorAutoPreview &&
                    !overPlainLimit &&
                    inlineSlashMatches.isEmpty() &&
                    ui.inlineFileMatches.isEmpty() &&
                    remember(draft, settings.renderMathFormulas) { hasRichRenderableContent(draft, settings.renderMathFormulas) }
                LaunchedEffect(showAutoPreviewStrip) {
                    if (!showAutoPreviewStrip) timelineUi.livePreviewHeightPx = 0
                }
                val queuedSubmissions = state?.queuedSubmissions.orEmpty()
                val activeClaudeBgCount = if (key.engine.isClaudeFamily) {
                    state?.backgroundTasks?.count { it.status == "running" || it.status == "in_progress" } ?: 0
                } else 0
                val showClaudeBg = remember(key.engine, items, state?.running, state?.claudeBackgroundedToolIds) {
                    key.engine.isClaudeFamily && hasBackgroundableClaudeForegroundTask(items = items, running = state?.running == true, backgroundedToolIds = state?.claudeBackgroundedToolIds.orEmpty())
                }
                val prediction = if (draft.isBlank() && state?.running != true) state?.nextPromptPrediction else null
                val hasContentAboveDeliveryBar = requests.isNotEmpty() ||
                    (state != null && showLivePlan) ||
                    showAutoPreviewStrip ||
                    state?.guardianDenied != null ||
                    !state?.safetyBufferingMessage.isNullOrBlank() ||
                    (isRunning && sessionUi.stopHoldProgress >= 0.08f) ||
                    (state?.paused == true && !isRunning) ||
                    (state?.codexGoal?.goal != null || activeClaudeBgCount > 0 || showClaudeBg || !prediction.isNullOrBlank())
                val embedScrollInDelivery = shouldEmbedScrollControlInDeliveryBar(showDeliveryBar, hasContentAboveDeliveryBar)
                if (!embedScrollInDelivery) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showLatest && hasFloatingScrollControlRoom(maxHeight.value, composerBottomPadDp.value),
                        enter = GaliaisMotion.fabEnter,
                        exit = GaliaisMotion.fabExit,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = composerBottomPadDp + 10.dp),
                    ) {
                        ScrollToBottomFab(running = isTurnRunning, onClick = scrollToLatest)
                    }
                }

                // 实时预览与底栏共同构成底部停靠区，均计入 composerBottomPadDp 防止时间线或悬浮按钮重叠。
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = (readingSidePad - 14.dp).coerceAtLeast(0.dp)),
                ) {
                    AnimatedVisibility(
                        visible = showAutoPreviewStrip,
                        enter = GaliaisMotion.popoverEnter,
                        exit = GaliaisMotion.popoverExit,
                        modifier = Modifier.onSizeChanged {
                            timelineUi.livePreviewHeightPx = if (showAutoPreviewStrip) it.height else 0
                        },
                    ) {
                        ComposerLivePreviewStrip(
                            draft = draft,
                            onExpandEditor = { composer.expanded = true },
                            onOpenArtifact = { art -> sessionUi.studioEntry = StudioArtifactEntry(art) },
                        )
                    }

                    // Measure approvals, plan and composer together so messages remain above the dock.
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val dockBudget = remember(maxHeight, requests.isNotEmpty(), state != null && showLivePlan) {
                            computeApprovalDockBudget(
                                availableHeightDp = if (maxHeight != Dp.Unspecified && maxHeight.value.isFinite()) maxHeight.value else 0f,
                                hasRequests = requests.isNotEmpty(),
                                hasLivePlan = state != null && showLivePlan,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged {
                                    if (kotlin.math.abs(it.height - dockHeightPx) > 1) dockHeightPx = it.height
                                    if (it.height > 0) {
                                        timelineUi.dockMeasured = true
                                        if (requests.isEmpty() && suggestionHeightPx == 0 && !showDeliveryBar &&
                                            queuedSubmissions.isEmpty() && state?.guardianDenied == null &&
                                            state?.safetyBufferingMessage.isNullOrBlank() && state?.paused != true
                                        ) {
                                            if (showLivePlan) lastKnownChatLivePlanDockHeightPx = it.height
                                            else lastKnownChatDockHeightPx = it.height
                                        }
                                    }
                                },
                        ) {
                            AnimatedVisibility(
                                visible = requests.isNotEmpty(),
                                modifier = Modifier.weight(1f, fill = false),
                                enter = GaliaisMotion.popoverEnter,
                                exit = GaliaisMotion.popoverExit,
                            ) {
                                DockedApprovalPanel(
                                    requests = requests,
                                    modifier = Modifier.testTag("chat-approval"),
                                    onDecision = { req, dec -> app.conversations.resolve(req, dec) },
                                    onConfigureDelegation = { sessionUi.configureDelegation = it },
                                    onOpenArtifact = { art -> sessionUi.studioEntry = StudioArtifactEntry(art) },
                                )
                            }

                            if (state != null && showLivePlan) {
                                LivePlanDockSlot(
                                    conversationKey = key,
                                    steps = state.plan,
                                    explanation = state.planExplanation,
                                    focusText = state.focusText,
                                    running = state.running,
                                    awaitingApproval = requests.isNotEmpty(),
                                    maxPlanHeightDp = dockBudget.maxPlanHeightDp,
                                )
                            }

                            // 输入区的透明间隙只透出背景。
                            val composerColors = G
                            val composerVisualTransformation = remember(
                                settings.plainTextEditor,
                                settings.editorSyntaxHighlight,
                                settings.renderMathFormulas,
                                settings.editorPlainFallbackThreshold,
                                composerColors,
                            ) {
                                if (!settings.plainTextEditor && settings.editorSyntaxHighlight) {
                                    ComposerRichVisualTransformation(
                                        colors = composerColors,
                                        renderMath = settings.renderMathFormulas,
                                        fallbackThreshold = settings.editorPlainFallbackThreshold,
                                    )
                                } else VisualTransformation.None
                            }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("chat-composer"),
                            ) {
                                // Codex Guardian 自动审校拦截一键单次放行横幅
                                state?.guardianDenied?.let { denied ->
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                                        shape = D.shape(10.dp),
                                        color = G.warningTint,
                                        border = BorderStroke(0.75.dp, G.warning.copy(alpha = 0.45f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    "Guardian 拦截：${denied.summary}",
                                                    style = SolTheme.typography.labelMedium,
                                                    color = G.warning,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                denied.rationale?.let { rat ->
                                                    Text(rat, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                            TagPill("单次放行", fg = G.onWarning, bg = G.warning, onClick = {
                                                scope.launch {
                                                    runCatching { app.conversations.codexFor(key.engine).approveGuardianDeniedAction(key, denied.reviewId) }
                                                        .onSuccess { app.conversations.notify("已单次放行被 Guardian 拦截的操作") }
                                                        .onFailure { app.conversations.notify("放行失败：${it.message}") }
                                                }
                                            })
                                            CompactActionButton(text = "忽略", onClick = {
                                                app.conversations.update(key) { it.copy(guardianDenied = null) }
                                            })
                                        }
                                    }
                                }
                                state?.safetyBufferingMessage?.takeIf { it.isNotBlank() }?.let { safeMsg ->
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                                        shape = D.shape(10.dp),
                                        color = G.surfaceSubtle,
                                        border = BorderStroke(0.75.dp, G.border),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SolIcon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = G.accent, modifier = Modifier.size(14.dp))
                                            Text(safeMsg, style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                                // 长按 3 秒停止倒计时提示条（按住按钮 > 0.25s 时浮出，清晰告知松开即暂停、持续按住将停止）
                                if (isRunning && sessionUi.stopHoldProgress >= 0.08f) {
                                    val remainSec = kotlin.math.ceil((1f - sessionUi.stopHoldProgress) * (COMPOSER_STOP_HOLD_DURATION_MS / 1000f)).toInt().coerceIn(1, 3)
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                                        shape = D.shape(10.dp),
                                        color = G.dangerTint,
                                        border = BorderStroke(0.75.dp, G.danger.copy(alpha = 0.45f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SolIcon(GaliaisIcons.Stop, contentDescription = null, tint = G.danger, modifier = Modifier.size(12.dp))
                                            Text(
                                                "再按住 ${remainSec} 秒强制停止，松开暂停",
                                                style = SolTheme.typography.labelSmall,
                                                color = G.danger,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                                // 全 Agent 通用暂停续跑条：支持一键继续或附带草稿补充说明续跑
                                if (state?.paused == true && !isRunning) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                                        shape = D.shape(10.dp),
                                        color = G.warningTint,
                                        border = BorderStroke(0.75.dp, G.warning.copy(alpha = 0.45f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SolIcon(GaliaisIcons.Pause, contentDescription = null, tint = G.warning, modifier = Modifier.size(13.dp))
                                            Text(
                                                if (draft.isNotBlank()) "继续任务时将发送当前输入" else "任务已暂停，可继续或补充指令",
                                                style = SolTheme.typography.labelSmall,
                                                color = G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            CompactActionButton(
                                                text = "继续",
                                                primary = true,
                                                onClick = {
                                                    val extra = draft.trim().takeIf { it.isNotEmpty() }
                                                    if (extra != null) replaceDraft("")
                                                    app.conversations.resumePaused(key, extra)
                                                },
                                            )
                                            CompactActionButton(
                                                text = "结束",
                                                ghost = true,
                                                onClick = { app.conversations.clearPaused(key) },
                                            )
                                        }
                                    }
                                }
                                // 活跃目标 / Claude 后台任务与 Ctrl+B / 下一条提示词预测快捷栏
                                ChatComposerShortcutStrip(
                                    goalState = state?.codexGoal,
                                    activeClaudeBgCount = activeClaudeBgCount,
                                    showClaudeBg = showClaudeBg,
                                    prediction = prediction,
                                    onOpenGoal = { sessionUi.goalArgument = "" },
                                    onOpenQueueTasks = { ui.showQueueTasksSheet = true },
                                    onBackgroundClaudeTasks = {
                                        scope.launch {
                                            runCatching { app.conversations.claudeFor(key.engine).backgroundTasks(key) }
                                                .onSuccess { moved ->
                                                    app.conversations.notify(if (moved) "已将前景任务转入后台" else "当前无阻塞前景任务")
                                                }
                                                .onFailure { app.conversations.notify("转入后台失败：${it.message}") }
                                        }
                                    },
                                    onApplyPrediction = { predText ->
                                        replaceDraft(predText)
                                        composerFocus.requestFocus()
                                    },
                                )
                                // 外置排队托盘 + 运行中投递条（严格位于输入框外部上方，对标 Codex Desktop / Claude Code Desktop）
                                ChatQueueAndSteerDock(
                                    queuedSubmissions = queuedSubmissions,
                                    isRunning = isRunning,
                                    canSteerMode = canSteerMode,
                                    canSteer = canSteer,
                                    canQueue = composerState.canQueue,
                                    onQueue = ::submitQueue,
                                    onSteer = ::submitSteer,
                                    onScrollToLatest = scrollToLatest.takeIf { showLatest && embedScrollInDelivery },
                                    onRecallQueued = { item ->
                                        val canRestoreLocally = item.editable && draft.isBlank() && attachments.isEmpty() &&
                                            composer.documents.isEmpty() && composer.pastedTexts.isEmpty() &&
                                            (item.imageCount == 0 || item.attachments.isNotEmpty())
                                        if (canRestoreLocally) {
                                            scope.launch {
                                                runCatching { app.conversations.deleteQueuedMessage(key, item.id) }
                                                    .onSuccess {
                                                        replaceDraft(item.text)
                                                        if (item.attachments.isNotEmpty()) { attachments.clear(); attachments.addAll(item.attachments) }
                                                        if (item.documents.isNotEmpty()) { composer.documents.clear(); composer.documents.addAll(item.documents) }
                                                        composerFocus.requestFocus()
                                                    }
                                                    .onFailure { app.conversations.notify("回填排队消息失败：${it.message}") }
                                            }
                                        } else {
                                            ui.showQueueTasksSheet = true
                                        }
                                    },
                                    onSteerQueued = { id ->
                                        scope.launch {
                                            runCatching { app.conversations.steerQueuedNow(key, id) }
                                                .onFailure { app.conversations.notify("立即引导失败：${it.message}") }
                                        }
                                    },
                                    onStartQueued = { id ->
                                        scope.launch {
                                            runCatching { app.conversations.startQueuedNow(key, id) }
                                                .onFailure { app.conversations.notify("立即发送失败：${it.message}") }
                                        }
                                    },
                                    onDeleteQueued = { id ->
                                        scope.launch {
                                            runCatching { app.conversations.deleteQueuedMessage(key, id) }
                                                .onFailure { app.conversations.notify("移除失败：${it.message}") }
                                        }
                                    },
                                    onOpenQueueManager = { ui.showQueueTasksSheet = true },
                                )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // Keep the card's shadow inside the composer, away from the last line.
                                    .clipToBounds()
                                    .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 6.dp),
                            ) {
                    val fieldEnabled = composerState.canEditDraft
                    val hasPayload = draft.isNotBlank() || attachments.isNotEmpty() || composer.documents.isNotEmpty() || composer.pastedTexts.isNotEmpty()
                    val canSend = composerState.canSendPrimary && composerState.primaryAction != ComposerPrimaryAction.STEER
                    val isEditingMode = editingId != null
                    val composerBorderColor by animateColorAsState(
                        targetValue = when {
                            isEditingMode -> G.accent
                            hasPayload -> G.accent.copy(alpha = 0.58f)
                            else -> G.borderStrong
                        },
                        animationSpec = tween(180),
                        label = "composerBorder",
                    )
                    Column(Modifier.fillMaxWidth()) {
                    PluginSlotActionBar(
                        app = app,
                        slotName = "chat.composerBar",
                        cwd = cwd,
                        sessionId = key.id,
                        scrollable = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        onOpenSurface = { pid, sid -> ui.openingPluginSurface = pid to sid },
                        onOpenPanel = { pid, art -> sessionUi.studioEntry = StudioArtifactEntry(art, pid) },
                        onInjectPrompt = { txt -> replaceDraft(if (draft.isBlank()) txt else "$draft\n$txt") },
                    )
                    // Measure the input and controls first. Only the candidates shrink with the keyboard.
                    Box(
                        Modifier.fillMaxWidth().weight(1f, fill = false).clipToBounds()
                            .onSizeChanged { suggestionHeightPx = it.height },
                    ) {
                        ChatInlineSuggestions(
                            visible = showInlinePopup,
                            commands = inlineSlashMatches,
                            files = ui.inlineFileMatches,
                            cwd = cwd,
                            floatingScrollControl = showLatest && !embedScrollInDelivery,
                            onCommand = ::runSlashCommand,
                            onFile = { rel, isDir ->
                                val suffix = if (isDir) "" else " "
                                replaceDraft(draft.replace(AT_REPLACE_RE, "@$rel$suffix"))
                                if (!isDir) ui.inlineFileMatches = emptyList()
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = INLINE_SUGGESTION_GAP_DP.dp)
                                .testTag("chat-inline-slash-popup"),
                        )
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("chat-editor-card")
                            .analyticalGlassShadow(
                                cornerRadius = D.radius(22.dp),
                                blurRadius = 14.dp,
                                offsetY = 4.dp,
                                enabled = settings.progressiveGlassChrome && navTransitionSettled,
                            ),
                        shape = D.composerShape,
                        color = G.surface,
                        border = BorderStroke(if (isEditingMode) 1.5.dp else 1.dp, composerBorderColor),
                        shadowElevation = 0.dp,
                    ) {
                        Column(Modifier.padding(start = 15.dp, end = 11.dp, top = 12.dp, bottom = 9.dp)) {
                            AnimatedVisibility(visible = isEditingMode) {
                                editingTarget?.let { target ->
                                    val (turnNum, laterCount, _) = remember(target.id, turnBlocks.size) { computeEditImpact(target) }
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                        shape = D.shape(10.dp),
                                        color = G.accentContainer.copy(alpha = 0.72f),
                                        border = BorderStroke(0.75.dp, G.accent.copy(alpha = 0.35f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SolIcon(GaliaisIcons.Edit, contentDescription = null, tint = G.accent, modifier = Modifier.size(14.dp))
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    Text(
                                                        if (!hasEarlierHistory && !hasLocalHistory) "编辑第 $turnNum 轮并重发" else "编辑此轮并重发",
                                                        style = SolTheme.typography.labelMedium,
                                                        color = G.accent,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                    )
                                                    if (laterCount > 0) {
                                                        Text(
                                                            "将重置后续 $laterCount 轮",
                                                            style = SolTheme.typography.labelSmall,
                                                            color = G.warning,
                                                            maxLines = 1,
                                                        )
                                                    } else if (composer.missingImages > 0) {
                                                        Text(
                                                            "${composer.missingImages} 张原图未缓存",
                                                            style = SolTheme.typography.labelSmall,
                                                            color = G.inkMuted,
                                                            maxLines = 1,
                                                        )
                                                    }
                                                }
                                                if (target.text.isNotBlank()) {
                                                    Text(
                                                        target.text.replace('\n', ' '),
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .size(28.dp)
                                                    .clip(CircleShape)
                                                    .semantics { contentDescription = "取消编辑" }
                                                    .clickable(role = Role.Button) { cancelEditMode() },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                SolIcon(GaliaisIcons.Close, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                            }
                                        }
                                    }
                                }
                            }
                            if (pluginDriverMissing) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                    shape = D.shape(10.dp),
                                    color = G.warningTint,
                                ) {
                                    Text(
                                        "插件驱动「${key.engine.label}」不可用，当前仅只读，可浏览、导出或删除。",
                                        style = SolTheme.typography.bodySmall,
                                        color = G.warning,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    )
                                }
                            }
                            ComposerAttachmentStrip(
                                images = attachments,
                                importingImageCount = draftUi.importingImageCount,
                                documents = composer.documents,
                                importingFileCount = draftUi.importingFileCount,
                                pastedTexts = composer.pastedTexts,
                                visionUnsupported = isModelVisionUnsupported(currentModelOption),
                                onPreviewImageAt = { idx ->
                                    draftUi.pendingImagePreviewState = attachments.map { MessageImage(it.dataUrl, it.mimeType, it.name) } to idx
                                },
                                onAnnotateImage = { att -> draftUi.annotatingAttachment = att },
                                onRemoveImage = { att ->
                                    val idx = attachments.indexOf(att)
                                    if (idx >= 0) {
                                        attachments.removeAt(idx)
                                        draftUi.lastRemovedAttachment = RemovedAttachmentUndo.Image(att, idx)
                                    }
                                },
                                onCompareImages = {
                                    if (attachments.size >= 2) draftUi.comparingAttachments = attachments[0] to attachments[1]
                                },
                                onPreviewDocument = { doc -> draftUi.previewingDocument = doc },
                                onRemoveDocument = { doc ->
                                    val idx = composer.documents.indexOf(doc)
                                    if (idx >= 0) {
                                        composer.documents.removeAt(idx)
                                        draftUi.lastRemovedAttachment = RemovedAttachmentUndo.Document(doc, idx)
                                    }
                                },
                                onPreviewPastedText = { pasted -> draftUi.previewingPastedText = pasted },
                                onRemovePastedText = { pasted ->
                                    val idx = composer.pastedTexts.indexOf(pasted)
                                    if (idx >= 0) {
                                        composer.pastedTexts.removeAt(idx)
                                        draftUi.lastRemovedAttachment = RemovedAttachmentUndo.PastedText(pasted, idx)
                                    }
                                },
                            )
                            AttachmentUndoBar(
                                undo = draftUi.lastRemovedAttachment,
                                onUndo = {
                                    when (val item = draftUi.lastRemovedAttachment) {
                                        is RemovedAttachmentUndo.Image -> if (attachments.size < DraftAttachmentStore.MAX_IMAGES && attachments.none { it.id == item.attachment.id }) attachments.add(item.index.coerceIn(0, attachments.size), item.attachment)
                                        is RemovedAttachmentUndo.Document -> if (composer.documents.size < DraftAttachmentStore.MAX_FILES) composer.documents.add(item.index.coerceIn(0, composer.documents.size), item.document)
                                        is RemovedAttachmentUndo.PastedText -> if (composer.pastedTexts.none { it.id == item.attachment.id }) composer.pastedTexts.add(item.index.coerceIn(0, composer.pastedTexts.size), item.attachment)
                                        null -> Unit
                                    }
                                    draftUi.lastRemovedAttachment = null
                                },
                                onDismiss = { draftUi.lastRemovedAttachment = null },
                            )
                            if (shouldShowInlineBlockBanner(pluginDriverMissing, hasPayload, composerState)) composerState.blockBannerText?.let { banner ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = banner,
                                        style = SolTheme.typography.labelSmall,
                                        color = if (composerState.blockReason == SendBlockReason.VISION_UNSUPPORTED) G.warning else G.inkMuted,
                                        modifier = Modifier.weight(1f),
                                    )
                                    when (composerState.blockReason) {
                                        SendBlockReason.PROVIDER_DELETED, SendBlockReason.PROVIDER_DISABLED ->
                                            CompactActionButton(text = "切换服务商", tonal = true, onClick = { ui.showModelSheet = true })
                                        SendBlockReason.VISION_UNSUPPORTED -> {
                                            CompactActionButton(text = "切换模型", tonal = true, onClick = { ui.showModelSheet = true })
                                            CompactActionButton(text = "移除图片", onClick = {
                                                val single = attachments.singleOrNull()
                                                attachments.clear()
                                                if (single != null) draftUi.lastRemovedAttachment = RemovedAttachmentUndo.Image(single, 0)
                                            })
                                        }
                                        SendBlockReason.NEEDS_TRUST ->
                                            CompactActionButton(text = "信任项目", tonal = true, onClick = { cwd?.let { app.settings.trust(it) } })
                                        SendBlockReason.RUNTIME_NOT_READY -> if (!runtime.busy && runtime.bound)
                                            TagPill("启动", fg = G.accent, bg = G.accentContainer, onClick = app.runtime::start)
                                        else -> Unit
                                    }
                                }
                            }

                            if (!settings.plainTextEditor && settings.editorFormatToolbar && fieldEnabled) {
                                ComposerFormatToolbar(
                                    value = composer.value,
                                    indentStr = settings.tabIndentString(),
                                    onValueChange = { composer.value = it },
                                    onInsertMention = if (cwd != null && !isRunning) ({ ui.showMentions = true }) else null,
                                    onExpandEditor = { composer.expanded = true },
                                )
                            }

                            val draftMetrics = remember(draft) {
                                val nl = draft.count { it == '\n' }
                                Triple(nl, nl + 1, if (draft.isNotEmpty()) estimatePromptTokens(draft) else 0)
                            }
                            if ((settings.showComposerWordCount && draft.isNotEmpty()) || draft.length >= 120 || draftMetrics.first >= 3) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (settings.showComposerWordCount && draft.isNotEmpty()) {
                                        Text("${draft.length} 字 · ${draftMetrics.second} 行 · ≈${draftMetrics.third} tok", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                                    }
                                    if (!settings.plainTextEditor && overPlainLimit) {
                                        TagPill("超长纯文本保护", fg = G.warning, bg = G.warningTint)
                                    }
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        "全屏编辑",
                                        style = SolTheme.typography.labelSmall,
                                        color = G.accent,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier
                                            .clip(D.shape(6.dp))
                                            .clickable { composer.expanded = true }
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }

                            Box(Modifier.fillMaxWidth().heightIn(min = 28.dp, max = if (requests.isNotEmpty()) 72.dp else 160.dp)) {
                                if (draft.isEmpty()) {
                                    Text(
                                        when {
                                            pluginDriverMissing -> "插件未加载，仅可查看历史记录"
                                            isEditingMode -> "修改后重新发送"
                                            canSteerMode -> "补充当前任务的指令"
                                            isRunning -> if (fieldEnabled) "输入下一条消息" else "${key.engine.label} 正在运行"
                                            else -> "和 ${key.engine.label} 一起工作"
                                        },
                                        style = SolTheme.typography.bodyLarge,
                                        color = G.inkSubtle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                BasicTextField(
                                    value = composer.value,
                                    onValueChange = { next ->
                                        val adjusted = if (!settings.plainTextEditor && settings.editorAutoPair) {
                                            applyAutoPairEdit(composer.value, next)
                                        } else next
                                        val largePaste = detectLargePasteInsertion(
                                            previous = composer.value,
                                            next = adjusted,
                                            existingCount = composer.pastedTexts.size,
                                        )
                                        if (largePaste != null) {
                                            composer.pastedTexts.add(largePaste.attachment)
                                            composer.value = largePaste.restoredValue
                                            app.conversations.notify("已折叠 ${largePaste.attachment.charCount} 字文本为附件，点击可预览或展开")
                                        } else {
                                            composer.value = adjusted
                                        }
                                    },
                                    enabled = fieldEnabled,
                                    visualTransformation = composerVisualTransformation,
                                    textStyle = SolTheme.typography.bodyLarge.copy(
                                        color = G.ink,
                                        fontFamily = if (settings.editorMonospace) Mono else SolTheme.typography.bodyLarge.fontFamily,
                                    ),
                                    cursorBrush = SolidColor(G.accent),
                                    maxLines = if (requests.isNotEmpty()) 2 else 6,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(composerFocus)
                                        .onPreviewKeyEvent { ev ->
                                            if (settings.enterToSend && ev.type == KeyEventType.KeyDown && ev.key == Key.Enter && !ev.isShiftPressed) {
                                                when {
                                                    canSend -> { submitMessage(); true }
                                                    ev.isAltPressed && composerState.canQueue -> { submitQueue(); true }
                                                    canSteer -> { submitSteer(); true }
                                                    composerState.canQueue -> { submitQueue(); true }
                                                    else -> false
                                                }
                                            } else false
                                        },
                                )
                            }

                            Spacer(Modifier.height(6.dp))
                            // Keep the primary action reachable when the model label is long.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    run {
                                        val idle = !isRunning
                                        val canOpenAttach = fieldEnabled && draftUi.draftAttachmentsLoaded && !draftUi.sendingDoc && !draftUi.sendingMessage
                                        Box {
                                            ComposerBorderlessIconButton(
                                                icon = GaliaisIcons.Add,
                                                tint = G.ink,
                                                contentDescription = "添加附件或快捷指令",
                                                enabled = canOpenAttach,
                                                expanded = ui.attachMenu,
                                                iconSize = 19.dp,
                                                rotationDegrees = if (ui.attachMenu) 45f else 0f,
                                                onClick = { ui.attachMenu = true },
                                            )
                                            GaliaisAnchoredPopover(
                                                expanded = ui.attachMenu,
                                                onDismissRequest = { ui.attachMenu = false },
                                                preferAbove = true,
                                                alignEnd = false,
                                                minWidth = 196.dp,
                                                maxWidth = 240.dp,
                                            ) {
                                                GaliaisMenuRow(
                                                    title = "添加图片",
                                                    subtitle = when {
                                                        isModelVisionUnsupported(currentModelOption) -> "当前模型不支持图片输入"
                                                        attachments.isEmpty() -> "支持相册多选，最多 ${DraftAttachmentStore.MAX_IMAGES} 张"
                                                        else -> "已选 ${attachments.size}/${DraftAttachmentStore.MAX_IMAGES} 张"
                                                    },
                                                    icon = GaliaisIcons.Image,
                                                    onClick = { ui.attachMenu = false; launchImagePicker(isModelVisionUnsupported(currentModelOption)) },
                                                )
                                                GaliaisMenuRow(
                                                    title = "添加文件",
                                                    subtitle = if (composer.documents.isEmpty()) "支持 PDF、代码、文档、压缩包、音视频等，最多 ${DraftAttachmentStore.MAX_FILES} 个" else "已选 ${composer.documents.size}/${DraftAttachmentStore.MAX_FILES} 个文件",
                                                    icon = GaliaisIcons.Paperclip,
                                                    onClick = {
                                                        ui.attachMenu = false
                                                        if (composer.documents.size >= DraftAttachmentStore.MAX_FILES) {
                                                            app.conversations.notify("单条消息最多附带 ${DraftAttachmentStore.MAX_FILES} 个文件")
                                                        } else {
                                                            documentPicker.launch(arrayOf("*/*"))
                                                        }
                                                    },
                                                )
                                                if (cwd != null && idle) {
                                                    GaliaisMenuRow(title = "引用工作区文件", subtitle = "输入 @ 模糊搜索项目文件", icon = GaliaisIcons.AtSign, onClick = { ui.attachMenu = false; ui.showMentions = true })
                                                }
                                                if (key.engine.isCodexFamily) {
                                                    GaliaisMenuRow(title = "持续模式", subtitle = state?.codexGoal?.label.orEmpty().ifBlank { "设置目标与预算" }, icon = GaliaisIcons.Refresh, onClick = { ui.attachMenu = false; sessionUi.goalArgument = "" })
                                                }
                                                GaliaisMenuRow(title = "快捷指令", subtitle = "输入 / 执行会话与工具指令", icon = GaliaisIcons.Slash, onClick = { ui.attachMenu = false; ui.showSlash = true })
                                                GaliaisMenuRow(title = "内置浏览器", subtitle = "网页浏览、本地服务、视觉批注与样式微调", icon = GaliaisIcons.Globe, onClick = { ui.attachMenu = false; ui.showPreview = true })
                                                if (idle) {
                                                    GaliaisMenuRow(title = "可视化与产物模板", subtitle = "架构图、原型、SVG 与 LaTeX 模板", icon = GaliaisIcons.Sparkles, onClick = { ui.attachMenu = false; ui.showVisualTemplates = true })
                                                    GaliaisMenuRow(title = "离线 LaTeX 编译器", subtitle = "编辑、实时渲染公式/论文并导出 PDF", icon = GaliaisIcons.FileLines, onClick = { ui.attachMenu = false; ui.showLatexScratchpad = true })
                                                }
                                                if (conversationArtifacts.isNotEmpty() || hasEarlierHistory) {
                                                    GaliaisMenuRow(
                                                        title = when {
                                                            conversationArtifacts.isEmpty() -> "会话产物"
                                                            hasEarlierHistory -> "会话产物 · ${conversationArtifacts.size}+"
                                                            else -> "会话产物 · ${conversationArtifacts.size}"
                                                        },
                                                        subtitle = "打开离线产物工作台查看全部结果",
                                                        icon = GaliaisIcons.Layers,
                                                        onClick = { ui.attachMenu = false; ui.showArtifactsDrawer = true },
                                                    )
                                                }
                                                if (hasDiffs || hasEarlierHistory) {
                                                    GaliaisMenuRow(
                                                        title = when {
                                                            editedFileCount > 0 && hasEarlierHistory -> "文件改动 · $editedFileCount+"
                                                            editedFileCount > 0 -> "文件改动 · $editedFileCount"
                                                            else -> "文件改动"
                                                        },
                                                        subtitle = "查看本次会话的文件修改与差异",
                                                        icon = GaliaisIcons.FileDiff,
                                                        onClick = { ui.attachMenu = false; ui.showDiffs = true },
                                                    )
                                                }
                                                if (idle && pluginSlots.composerActions.isNotEmpty()) {
                                                    Hairline(Modifier.padding(vertical = 2.dp))
                                                    Text(
                                                        "插件快捷动作",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                                    )
                                                    pluginSlots.composerActions.take(6).forEach { act ->
                                                        GaliaisMenuRow(
                                                            title = act.label,
                                                            subtitle = act.description.ifBlank { "来自插件 ${act.pluginId}" },
                                                            icon = GaliaisIcons.Sparkles,
                                                            onClick = {
                                                                ui.attachMenu = false
                                                                scope.launch {
                                                                    try {
                                                                        when {
                                                                            !act.panelId.isNullOrBlank() -> {
                                                                                val art = app.extensions.renderHostPluginPanel(act.pluginId, act.panelId, cwd)
                                                                                sessionUi.studioEntry = StudioArtifactEntry(art, act.pluginId)
                                                                            }
                                                                            !act.command.isNullOrBlank() -> {
                                                                                val res = app.extensions.runHostPluginCommand(act.pluginId, act.command, cwd = cwd, sessionId = key.id)
                                                                                when (res.kind) {
                                                                                    "prompt" -> if (res.prompt.isNotBlank()) replaceDraft("${res.prompt} ")
                                                                                    "artifact" -> if (res.content.isNotBlank()) {
                                                                                        val artKind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                                                                                        sessionUi.studioEntry = StudioArtifactEntry(ChatArtifact(
                                                                                            id = "hostcmd:${act.pluginId}:${act.command}",
                                                                                            identifier = "hostcmd-${act.pluginId}-${act.command}",
                                                                                            title = res.title.ifBlank { act.label },
                                                                                            kind = artKind,
                                                                                            language = artKind.extension,
                                                                                            content = res.content,
                                                                                        ), act.pluginId)
                                                                                    }
                                                                                    else -> app.conversations.notify(res.message.ifBlank { "${act.label} 已执行" })
                                                                                }
                                                                            }
                                                                            else -> app.conversations.notify("插件动作未绑定面板或命令")
                                                                        }
                                                                    } catch (e: Exception) {
                                                                        app.conversations.notify("执行插件动作失败：${e.message}")
                                                                    }
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                                MenuDivider()
                                                GaliaisMenuRow(
                                                    title = "全屏编辑器",
                                                    subtitle = if (settings.plainTextEditor) "当前：纯文本无渲染模式" else "当前：自动渲染预览模式",
                                                    icon = GaliaisIcons.FilePen,
                                                    onClick = { ui.attachMenu = false; composer.expanded = true },
                                                )
                                                GaliaisMenuRow(
                                                    title = if (settings.plainTextEditor) "切回自动渲染编辑" else "切换纯文本编辑器",
                                                    subtitle = if (settings.plainTextEditor) "恢复语法高亮与实时预览" else "关闭一切输入渲染",
                                                    icon = GaliaisIcons.Gear,
                                                    onClick = {
                                                        ui.attachMenu = false
                                                        val nextPlain = !settings.plainTextEditor
                                                        app.settings.setPlainTextEditor(nextPlain)
                                                        app.conversations.notify(if (nextPlain) "已切换为纯文本编辑器" else "已切换为自动渲染编辑器")
                                                    },
                                                )
                                            }
                                        }
                                    }

                                    if (runtime.ready) {
                                        if (key.engine.isCodexFamily) {
                                            var codexCollabModes by remember(key) { mutableStateOf<List<com.galiais.agent.engine.CollaborationModeItem>>(emptyList()) }
                                            LaunchedEffect(key, runtime.ready) {
                                                if (runtime.ready) {
                                                    codexCollabModes = runCatching { app.conversations.codexFor(key.engine).collaborationModes() }.getOrDefault(emptyList())
                                                }
                                            }
                                            val effPolicy = state?.approvalPolicy ?: settings.approvalPolicy
                                            val effReviewer = state?.approvalsReviewer ?: settings.approvalsReviewer
                                            val effMode = effectiveCodexCollaborationMode(state?.collaborationMode, settings.codexCollaborationMode)
                                            val isPlan = effMode == "plan"
                                            val restricted = state?.codexSandboxMode?.let { it != "danger-full-access" } == true
                                            val isFullAccess = effPolicy == "never" && !restricted
                                            val isAuto = (effReviewer == "auto_review" || effReviewer == "guardian_subagent") && !isFullAccess
                                            val permText = codexPermissionModeLabel(effPolicy, effReviewer, state?.codexSandboxMode)
                                            val permIcon = when {
                                                isPlan -> GaliaisIcons.ListCheck
                                                isFullAccess -> GaliaisIcons.AlertTriangle
                                                isAuto -> GaliaisIcons.Sparkles
                                                else -> GaliaisIcons.ShieldCheck
                                            }
                                            val permTint = when {
                                                isPlan -> G.codex
                                                isFullAccess -> G.warning
                                                isAuto -> G.codex
                                                else -> G.inkMuted
                                            }
                                            Box {
                                                ComposerBorderlessIconButton(
                                                    icon = permIcon,
                                                    tint = permTint,
                                                    contentDescription = if (isPlan) "计划模式，审批：$permText" else "权限模式：$permText",
                                                    expanded = ui.permissionMenu,
                                                    iconSize = 18.dp,
                                                    badgeDotColor = if (isPlan && isFullAccess) G.warning else null,
                                                    onClick = { ui.permissionMenu = true },
                                                )
                                                GaliaisAnchoredPopover(
                                                    expanded = ui.permissionMenu,
                                                    onDismissRequest = { ui.permissionMenu = false },
                                                    preferAbove = true,
                                                    alignEnd = false,
                                                    minWidth = 232.dp,
                                                    maxWidth = 272.dp,
                                                ) {
                                                    Text(
                                                        if (state?.running == true) "工作模式 · 下轮生效" else "工作模式",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    )
                                                    val dynamicModes = remember(codexCollabModes) {
                                                        val base = linkedMapOf(
                                                            "default" to ("执行模式" to "按当前审批策略执行任务"),
                                                            "plan" to ("计划模式" to "先制定方案，审批后执行"),
                                                        )
                                                        codexCollabModes.forEach { m ->
                                                            if (m.id.isNotBlank() && m.id !in base) {
                                                                base[m.id] = m.name.ifBlank { m.id } to m.description.ifBlank { "Codex 协作模式" }
                                                            }
                                                        }
                                                        base.entries.toList()
                                                    }
                                                    dynamicModes.forEach { (modeId, titleDesc) ->
                                                        GaliaisMenuRow(
                                                            title = titleDesc.first,
                                                            subtitle = titleDesc.second,
                                                            icon = when (modeId) {
                                                                "plan" -> GaliaisIcons.ListCheck
                                                                "default" -> GaliaisIcons.Play
                                                                else -> GaliaisIcons.Sparkles
                                                            },
                                                            selected = effMode == modeId,
                                                            onClick = {
                                                                app.conversations.setCollaborationMode(key, modeId)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                    }
                                                    Text(
                                                        "执行审批策略",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    )
                                                    listOf(
                                                        Triple("on-request" to "user", "按需审批", "默认，高风险前询问"),
                                                        Triple("untrusted" to "user", "严格审批", "除只读命令外均询问"),
                                                        Triple("on-request" to "auto_review", "AI 自动审校", "自动分类判定风险"),
                                                        Triple("on-request" to "guardian_subagent", "Guardian 子代理", "Codex 独立安全子代理审校（不影响电脑操控护栏）"),
                                                        if (restricted) Triple("never" to "user", "仅自动放行", "仅执行沙箱内已授权的操作")
                                                        else Triple("never" to "user", "完全访问", "跳过询问直接执行"),
                                                    ).forEach { (pair, label, desc) ->
                                                        val active = effPolicy == pair.first && effReviewer == pair.second
                                                        val rowIcon = when {
                                                            pair.first == "never" && !restricted -> GaliaisIcons.AlertTriangle
                                                            pair.second == "auto_review" || pair.second == "guardian_subagent" -> GaliaisIcons.Sparkles
                                                            else -> GaliaisIcons.ShieldCheck
                                                        }
                                                        GaliaisMenuRow(
                                                            title = label,
                                                            subtitle = desc,
                                                            icon = rowIcon,
                                                            selected = active,
                                                            tintOverride = if (pair.first == "never" && !restricted) G.warning else Color.Unspecified,
                                                            onClick = {
                                                                app.conversations.setCodexApproval(key, pair.first, pair.second)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        } else if (key.engine.isClaudeFamily) {
                                            val pm = state?.permissionMode ?: settings.claudePermissionMode
                                            val isFullAccess = pm == "bypassPermissions"
                                            val isAccent = pm == "plan" || pm == "auto"
                                            val permIcon = when (pm) {
                                                "bypassPermissions" -> GaliaisIcons.AlertTriangle
                                                "plan" -> GaliaisIcons.ListCheck
                                                "auto" -> GaliaisIcons.Sparkles
                                                "acceptEdits" -> GaliaisIcons.FilePen
                                                else -> GaliaisIcons.ShieldCheck
                                            }
                                            val permLabel = claudePermissionModeLabel(pm)
                                            val permTint = when {
                                                isFullAccess -> G.warning
                                                isAccent || pm == "acceptEdits" -> G.claude
                                                else -> G.inkMuted
                                            }
                                            Box {
                                                ComposerBorderlessIconButton(
                                                    icon = permIcon,
                                                    tint = permTint,
                                                    contentDescription = "权限模式：$permLabel",
                                                    expanded = ui.permissionMenu,
                                                    iconSize = 18.dp,
                                                    onClick = { ui.permissionMenu = true },
                                                )
                                                GaliaisAnchoredPopover(
                                                    expanded = ui.permissionMenu,
                                                    onDismissRequest = { ui.permissionMenu = false },
                                                    preferAbove = true,
                                                    alignEnd = false,
                                                    minWidth = 232.dp,
                                                    maxWidth = 272.dp,
                                                ) {
                                                    Text(
                                                        "权限模式",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    )
                                                    listOf(
                                                        Triple("default", "默认询问", "写入与命令逐次确认"),
                                                        Triple("acceptEdits", "自动允许编辑", "文件修改自动放行"),
                                                        Triple("plan", "计划模式", "分析与方案规划"),
                                                        Triple("dontAsk", "仅自动放行", "已预授权放行，其余拒绝"),
                                                        Triple("auto", "AI 自动审校", "安全分类器自动判定"),
                                                        Triple("bypassPermissions", "完全访问", "跳过全部权限确认"),
                                                    ).filter { (id, _, _) -> id != "auto" || currentModelOption?.supportsAutoMode == true }.forEach { (id, label, desc) ->
                                                        val active = pm == id
                                                        val rowIcon = when (id) {
                                                            "bypassPermissions" -> GaliaisIcons.AlertTriangle
                                                            "plan" -> GaliaisIcons.ListCheck
                                                            "auto" -> GaliaisIcons.Sparkles
                                                            "acceptEdits" -> GaliaisIcons.FilePen
                                                            else -> GaliaisIcons.ShieldCheck
                                                        }
                                                        GaliaisMenuRow(
                                                            title = label,
                                                            subtitle = desc,
                                                            icon = rowIcon,
                                                            selected = active,
                                                            tintOverride = if (id == "bypassPermissions") G.warning else Color.Unspecified,
                                                            onClick = {
                                                                app.conversations.setPermissionMode(key, id)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        } else if (key.engine.isAntigravityFamily) {
                                            val pm = com.galiais.agent.engine.resolveAntigravityPermissionMode(key.engine, state?.permissionMode, state?.bypassPermissions == true, settings.antigravityPermissionMode)
                                            val isBypass = pm == "bypass"
                                            val isAccent = pm in setOf("plan", "auto", "accept-edits")
                                            val permIcon = when (pm) {
                                                "bypass" -> GaliaisIcons.AlertTriangle
                                                "plan" -> GaliaisIcons.ListCheck
                                                "auto" -> GaliaisIcons.Sparkles
                                                "accept-edits" -> GaliaisIcons.FilePen
                                                else -> GaliaisIcons.ShieldCheck
                                            }
                                            val permLabel = antigravityPermissionModeLabel(pm)
                                            val permTint = if (isBypass) G.warning else if (isAccent) G.accent else G.inkMuted
                                            val agyAutoAllowed = (app.conversations.hub.availableModesState.collectAsState().value[key] ?: app.conversations.hub.modesOf(key)).let { it.isEmpty() || it.any { m -> m.first == "auto" } }
                                            Box {
                                                ComposerBorderlessIconButton(
                                                    icon = permIcon,
                                                    tint = permTint,
                                                    contentDescription = "权限模式：$permLabel",
                                                    expanded = ui.permissionMenu,
                                                    iconSize = 18.dp,
                                                    onClick = { ui.permissionMenu = true },
                                                )
                                                GaliaisAnchoredPopover(
                                                    expanded = ui.permissionMenu,
                                                    onDismissRequest = { ui.permissionMenu = false },
                                                    preferAbove = true,
                                                    alignEnd = false,
                                                    minWidth = 236.dp,
                                                    maxWidth = 276.dp,
                                                ) {
                                                    Text(
                                                        "Antigravity 执行权限模式",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = G.inkMuted,
                                                        fontWeight = FontWeight.SemiBold,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    )
                                                    listOf(
                                                        Triple("default", "默认询问", "编辑文件与终端命令均先确认"),
                                                        Triple("accept-edits", "自动允许编辑", "自动放行工作区改动，命令询问"),
                                                        Triple("auto", "自动审批", "编辑与安全命令自动放行"),
                                                        Triple("plan", "计划模式", "先分析规划再执行修改"),
                                                        Triple("bypass", "完全访问", "跳过全部工具权限确认"),
                                                    ).filter { (id, _, _) -> id != "auto" || pm == "auto" || agyAutoAllowed }.forEach { (id, label, desc) ->
                                                        val active = pm == id
                                                        val rowIcon = when (id) {
                                                            "bypass" -> GaliaisIcons.AlertTriangle
                                                            "plan" -> GaliaisIcons.ListCheck
                                                            "auto" -> GaliaisIcons.Sparkles
                                                            "accept-edits" -> GaliaisIcons.FilePen
                                                            else -> GaliaisIcons.ShieldCheck
                                                        }
                                                        GaliaisMenuRow(
                                                            title = label,
                                                            subtitle = desc,
                                                            icon = rowIcon,
                                                            selected = active,
                                                            tintOverride = if (id == "bypass") G.warning else Color.Unspecified,
                                                            onClick = {
                                                                app.conversations.setPermissionMode(key, id)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        } else if (AgentCatalog.capabilitiesOf(key.engine).modes || AgentCatalog.capabilitiesOf(key.engine).approval) {
                                            val caps = AgentCatalog.capabilitiesOf(key.engine)
                                            val acpModesMap by app.conversations.hub.availableModesState.collectAsState()
                                            val acpModes = remember(key, acpModesMap, state?.permissionMode, state?.loaded, caps.modes) {
                                                if (caps.modes) acpModesMap[key] ?: app.conversations.hub.modesOf(key) else emptyList()
                                            }
                                            val currentModeId = state?.permissionMode?.ifBlank {
                                                acpModes.firstOrNull()?.first ?: "default"
                                            } ?: (acpModes.firstOrNull()?.first ?: "default")
                                            val currentModeName = acpModes.firstOrNull { it.first == currentModeId }?.second ?: currentModeId
                                            val bypass = state?.bypassPermissions == true
                                            val permissionName = if (bypass) "完全访问" else "Agent 默认"
                                            val label = if (acpModes.isNotEmpty()) currentModeName else permissionName
                                            Box {
                                                ComposerBorderlessIconButton(
                                                    icon = when {
                                                        bypass -> GaliaisIcons.AlertTriangle
                                                        currentModeId.contains("plan", ignoreCase = true) -> GaliaisIcons.ListCheck
                                                        acpModes.isEmpty() -> GaliaisIcons.ShieldCheck
                                                        else -> GaliaisIcons.Sparkles
                                                    },
                                                    tint = when {
                                                        bypass -> G.warning
                                                        currentModeId != "default" -> G.accent
                                                        else -> G.inkMuted
                                                    },
                                                    contentDescription = if (acpModes.isNotEmpty()) "会话模式：$currentModeName" else "执行权限：$permissionName",
                                                    expanded = ui.permissionMenu,
                                                    iconSize = 18.dp,
                                                    onClick = { ui.permissionMenu = true },
                                                )
                                                GaliaisAnchoredPopover(
                                                    expanded = ui.permissionMenu,
                                                    onDismissRequest = { ui.permissionMenu = false },
                                                    preferAbove = true,
                                                    alignEnd = false,
                                                    minWidth = 216.dp,
                                                    maxWidth = 264.dp,
                                                ) {
                                                    if (acpModes.isNotEmpty()) {
                                                        Text(
                                                            "${key.engine.label} 会话模式",
                                                            style = SolTheme.typography.labelSmall,
                                                            color = G.inkMuted,
                                                            fontWeight = FontWeight.SemiBold,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                        )
                                                        acpModes.forEach { (id, modeLabel) ->
                                                            GaliaisMenuRow(
                                                                title = modeLabel,
                                                                subtitle = id,
                                                                icon = if (id.contains("plan", ignoreCase = true)) GaliaisIcons.ListCheck else GaliaisIcons.Sparkles,
                                                                selected = currentModeId == id,
                                                                onClick = {
                                                                    app.conversations.setPermissionMode(key, id)
                                                                    ui.permissionMenu = false
                                                                },
                                                            )
                                                        }
                                                    }
                                                    if (caps.approval) {
                                                        Text(
                                                            "执行权限",
                                                            style = SolTheme.typography.labelSmall,
                                                            color = G.inkMuted,
                                                            fontWeight = FontWeight.SemiBold,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                        )
                                                        GaliaisMenuRow(
                                                            title = "Agent 默认",
                                                            subtitle = "跟随 Agent 自身的权限配置",
                                                            icon = GaliaisIcons.ShieldCheck,
                                                            selected = !bypass,
                                                            onClick = {
                                                                app.conversations.setBypassPermissions(key, false)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                        GaliaisMenuRow(
                                                            title = "完全访问",
                                                            subtitle = "跳过全部工具权限确认",
                                                            icon = GaliaisIcons.AlertTriangle,
                                                            selected = bypass,
                                                            tintOverride = G.warning,
                                                            onClick = {
                                                                app.conversations.setBypassPermissions(key, true)
                                                                ui.permissionMenu = false
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            val pmFallback = state?.permissionMode
                                            if (!pmFallback.isNullOrBlank() && pmFallback != "default") {
                                                TagPill(
                                                    text = pmFallback,
                                                    fg = G.accent,
                                                    bg = G.accentContainer,
                                                )
                                            }
                                        }
                                    }
                                }

                                // 右侧：纯文字「模型 档位」+ 无框上下文环（紧贴右侧，空态自然舒展，有输入时平滑让位给主发送按钮）
                                Row(
                                    modifier = Modifier.weight(1f),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (runtime.ready) {
                                        val modelShort = currentModelOption?.label ?: state?.model ?: "默认模型"
                                        val tierShort = if (key.engine.isCodexFamily) state?.serviceTier?.let { serviceTierLabel(it) } else null
                                        val effortShort = listOfNotNull(state?.effort?.let { effortLabel(it) }, tierShort)
                                            .joinToString(" · ")
                                            .ifBlank { null }
                                        val fastTierActive = key.engine.isClaudeFamily && state?.fastMode == true
                                        Box(Modifier.weight(1f, fill = false)) {
                                            ComposerModelTextTrigger(
                                                modelLabel = modelShort,
                                                effortLabel = effortShort,
                                                fastTierActive = fastTierActive,
                                                enabled = (!isRunning || key.engine.isCodexFamily || key.engine.isPiFamily) && state?.loaded == true,
                                                expanded = ui.showModelPopover,
                                                onClick = { ui.showModelPopover = true },
                                            )
                                            GaliaisAnchoredPopover(
                                                expanded = ui.showModelPopover,
                                                onDismissRequest = { ui.showModelPopover = false },
                                                preferAbove = true,
                                                alignEnd = true,
                                                minWidth = 264.dp,
                                                maxWidth = 344.dp,
                                                maxHeight = 536.dp,
                                                contentPadding = PaddingValues(8.dp),
                                                scrollContent = false,
                                            ) {
                                                ModelSwitcherPopoverContent(
                                                    engine = key.engine,
                                                    activeProvider = activeProvider,
                                                    models = effectiveModels,
                                                    currentModel = state?.model,
                                                    optionsContent = { ConversationModelOptions(app, key, state, currentModelOption, compact = true) },
                                                    onSelectModel = { m ->
                                                        app.conversations.setModel(key, m)
                                                        ui.showModelPopover = false
                                                        val picked = effectiveModels.selectedModel(m)
                                                        if (attachments.isNotEmpty() && isModelVisionUnsupported(picked)) {
                                                            app.conversations.notify("已切换至「${picked?.label ?: m}」，该模型不支持图片输入，请先移除图片或切换视觉模型")
                                                        }
                                                    },
                                                    onOpenFullSheet = {
                                                        ui.showModelPopover = false
                                                        ui.showModelSheet = true
                                                    },
                                                )
                                            }
                                        }
                                    }

                                    if (settings.showTokenUsage) {
                                        Box {
                                            ComposerBorderlessContextRing(
                                                ratio = state?.tokenUsage?.ratio(),
                                                hasData = state?.tokenUsage != null,
                                                expanded = ui.showUsagePopover,
                                                onClick = { ui.showUsagePopover = true },
                                            )
                                            GaliaisAnchoredPopover(
                                                expanded = ui.showUsagePopover,
                                                onDismissRequest = { ui.showUsagePopover = false },
                                                preferAbove = true,
                                                alignEnd = true,
                                                minWidth = 244.dp,
                                                maxWidth = 288.dp,
                                                contentPadding = PaddingValues(12.dp),
                                            ) {
                                                ContextUsagePopoverContent(
                                                    usage = state?.tokenUsage,
                                                    running = isRunning,
                                                    onCompact = {
                                                        ui.showUsagePopover = false
                                                        app.conversations.compact(key)
                                                    },
                                                    onOpenInfo = {
                                                        ui.showUsagePopover = false
                                                        ui.showInfo = true
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }

                                ComposerPrimaryActionSlot(
                                    visible = isRunning || isEditingMode || hasPayload || state?.paused == true,
                                    isRunning = isRunning,
                                    isEditingMode = isEditingMode,
                                    canSend = canSend,
                                    isPaused = state?.paused == true,
                                    onSend = { submitMessage() },
                                    onPause = {
                                        app.conversations.pause(key)
                                    },
                                    onResume = {
                                        app.conversations.resumePaused(key)
                                    },
                                    onInterrupt = {
                                        app.conversations.interrupt(key)
                                    },
                                    onHoldStopProgress = { p -> sessionUi.stopHoldProgress = p },
                                )
                            }
                        }
                    }
                    }
                    }
                }
                        }
                    }
                }
                }
            }
        }
    }
    if (agentsDrawerState.isVisible) {
        val allConversations by app.conversations.conversations.collectAsState()
        val drawerRequests by app.conversations.requests.collectAsStateWithLifecycle()
        val drawerSnapshot = remember(key, allConversations, activeDelegations, drawerRequests) {
            buildSessionAgentsDrawerSnapshot(key, allConversations, activeDelegations, drawerRequests)
        }
        val drawerRouteSummary = remember(delegationOverrides, drawerSnapshot.rootKey, settings, allConversations[drawerSnapshot.rootKey]?.model) {
            formatDelegationRouteSummary(
                delegationOverrides[drawerSnapshot.rootKey],
                settings,
                drawerSnapshot.rootKey.engine,
                allConversations[drawerSnapshot.rootKey]?.model,
            )
        }
        ChatAgentsDrawerOverlay(
            drawerState = agentsDrawerState,
            snapshot = drawerSnapshot,
            allConversations = allConversations,
            routeSummary = drawerRouteSummary,
            delegationEnabled = settings.delegationEnabled,
            onOpenConversation = { target ->
                if (app.conversations.state(target) != null) onOpenConversation(target)
                else app.conversations.notify("目标会话已删除或尚未加载")
            },
            onCancelDelegation = { parentKey, itemId -> app.conversations.cancelDelegation(parentKey, itemId) },
            onConfigurePendingDelegation = { req -> sessionUi.configureDelegation = req },
            onOpenDelegationConfig = { sessionUi.showDelegationConfig = true },
            onOpenClaudeSubagents = { target ->
                sessionUi.subagentInitialTarget = target
                sessionUi.showSubagentsSheet = true
            },
        )
    }
    }

    if (ui.showInfo) {
        SessionInfoSheet(
            app = app,
            key = key,
            state = state,
            provider = activeProvider,
            onCopyCrossEnv = if (state?.summary != null) ({ ui.showCopyCrossEnv = true }) else null,
            onOrchestrate = if (runtime.ready && !cwd.isNullOrBlank()) ({ ui.showSuperAgentBoard = true }) else null,
            onViewDiffs = if (hasDiffs || hasEarlierHistory) ({ ui.showDiffs = true }) else null,
            diffsSubtitle = when {
                editedFileCount > 0 && hasEarlierHistory -> "已加载 $editedFileCount 个文件，含历史改动"
                editedFileCount > 0 -> "共 $editedFileCount 个改动文件"
                hasDiffs -> "查看会话中的文件差异"
                else -> "查看更早历史中的文件改动"
            },
            onViewArtifacts = if (conversationArtifacts.isNotEmpty() || hasEarlierHistory) ({ ui.showArtifactsDrawer = true }) else null,
            artifactsSubtitle = when {
                conversationArtifacts.isNotEmpty() && hasEarlierHistory -> "已加载 ${conversationArtifacts.size} 项，含历史记录"
                conversationArtifacts.isNotEmpty() -> "共 ${conversationArtifacts.size} 项产物"
                else -> "查看更早历史中的会话产物"
            },
            pluginActions = pluginSlots.topBarSlots,
            onPluginAction = { slot -> triggerPluginUiSlot(slot) },
            onSwitchProviderModel = { ui.showModelSheet = true },
            onOpenQueue = { ui.showQueueTasksSheet = true },
            queueCount = state?.queuedSubmissions?.size ?: 0,
            onSearchMessages = { ui.showInfo = false; sessionUi.showMessageSearch = true; sessionUi.followLatest = false },
            onDelegations = if (state?.summary?.parent == null) ({ sessionUi.showDelegations = true }) else null,
            delegationSubtitle = remember(activeDelegations, delegationOverrides, key, settings, state?.model) {
                val activeCount = activeDelegations.count { it.parent == key }
                val summary = formatDelegationRouteSummary(delegationOverrides[key], settings, key.engine, state?.model)
                if (activeCount > 0) "运行中 $activeCount 个 · $summary" else summary
            },
            onRename = { ui.renaming = true },
            onCompact = { app.conversations.compact(key) },
            onFork = if (AgentCatalog.capabilitiesOf(key.engine).fork) ({ forkConversation() }) else null,
            onArchive = if (AgentCatalog.capabilitiesOf(key.engine).archive) ({ app.conversations.archive(key); onBack() }) else null,
            onReview = { app.conversations.startReview(key) },
            onExportCopy = { copyMarkdownArchive() },
            onExportSave = {
                val targetDir = cwd ?: return@SessionInfoSheet
                val fileName = "$APP_NAME-${key.engine.id}-${key.id.take(8)}.md"
                scope.launch {
                    try {
                        val md = app.conversations.exportMarkdown(key)
                        if (md.isBlank()) { app.conversations.notify("暂无可导出内容"); return@launch }
                        files.write(targetDir.trimEnd('/') + "/" + fileName, md)
                        app.conversations.notify("已导出到 $fileName")
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (e: Exception) { app.conversations.notify("导出失败：${e.message}") }
                }
            },
            onOpenEnvTerminal = onOpenEnvTerminal,
            onOpenDirectory = cwd?.let { dir -> { onOpenDirectory(dir) } },
            onDelete = { ui.deleting = true },
            onDismiss = { ui.showInfo = false },
        )
    }

    if (ui.showSuperAgentBoard) {
        SuperAgentBoardSheet(
            app = app,
            defaultCwd = cwd ?: settings.defaultCwd,
            onOpenConversation = { targetKey ->
                ui.showSuperAgentBoard = false
                onOpenConversation(targetKey)
            },
            onDismiss = { ui.showSuperAgentBoard = false },
            onOpenSettings = onOpenSuperAgentSettings,
        )
    }

    if (ui.showModelSheet) {
        ModelPickerSheet(
            engine = key.engine,
            providers = settings.allSelectableProviders(),
            activeProvider = activeProvider,
            currentProviderId = state?.providerId,
            providerSwitchBlocked = when {
                sessionUi.switchingProvider -> "正在切换服务商"
                requests.isNotEmpty() -> "请先处理待办请求再切换服务商"
                isRunning -> "本轮结束后可切换服务商"
                state?.reverting == true -> "会话回退完成后可切换服务商"
                else -> null
            },
            providerSwitchError = sessionUi.providerSwitchError,
            models = effectiveModels,
            currentModel = state?.model,
            supportsAutoMode = if (key.engine.isAntigravityFamily) (app.conversations.hub.availableModesState.collectAsState().value[key] ?: app.conversations.hub.modesOf(key)).let { it.isEmpty() || it.any { m -> m.first == "auto" } } else currentModelOption?.supportsAutoMode == true,
            optionsContent = { ConversationModelOptions(app, key, state, currentModelOption) },
            permissionMode = com.galiais.agent.engine.resolveAntigravityPermissionMode(key.engine, state?.permissionMode, state?.bypassPermissions == true, "default"),
            bypassPermissions = state?.bypassPermissions == true,
            codexApprovalPolicy = state?.approvalPolicy ?: settings.approvalPolicy,
            codexApprovalsReviewer = state?.approvalsReviewer ?: settings.approvalsReviewer,
            codexSandboxMode = state?.codexSandboxMode,
            onSelectProvider = select@{ pid, m ->
                if (sessionUi.switchingProvider) return@select
                sessionUi.switchingProvider = true
                sessionUi.providerSwitchError = null
                app.conversations.setProvider(
                    key = key,
                    providerId = pid,
                    model = m,
                    onMigrated = { nextKey ->
                        val text = composer.value.text
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            withContext(NonCancellable) {
                                try {
                                    migrateDraftAttachments(nextKey)
                                    app.conversations.keepComposerForSwitch(nextKey, text, emptyList())
                                    ui.showModelSheet = false
                                    onReplaceConversation(nextKey)
                                } catch (error: Exception) {
                                    app.conversations.notify("转移附件草稿失败：${error.message ?: "请重试"}")
                                }
                            }
                        }
                    },
                    onFailure = { message ->
                        if (ui.showModelSheet) sessionUi.providerSwitchError = message
                        else app.conversations.notify(message)
                    },
                    onFinished = { sessionUi.switchingProvider = false },
                )
            },
            onSelectModel = { m ->
                app.conversations.setModel(key, m)
                val picked = effectiveModels.selectedModel(m)
                if (attachments.isNotEmpty() && isModelVisionUnsupported(picked)) {
                    app.conversations.notify("已切换至「${picked?.label ?: m}」，该模型不支持图片输入，请先移除图片或切换视觉模型")
                }
            },
            onManualModel = { ui.customModelDialog = true },
            onSelectPermissionMode = { m -> app.conversations.setPermissionMode(key, m) },
            onSelectBypassPermissions = { enabled -> app.conversations.setBypassPermissions(key, enabled) },
            onSelectCodexApproval = { pol, rev -> app.conversations.setCodexApproval(key, pol, rev) },
            onDismiss = {
                ui.showModelSheet = false
                sessionUi.providerSwitchError = null
            },
        )
    }

    if (ui.showMentions && cwd != null) {
        FileMentionSheet(
            files = files,
            cwd = cwd,
            onSelect = { rel ->
                replaceDraft(if (draft.isBlank() || draft.endsWith(" ") || draft.endsWith("\n")) "$draft@$rel " else "$draft @$rel ")
                ui.showMentions = false
            },
            onDismiss = { ui.showMentions = false },
        )
    }

    if (ui.showSlash) {
        SlashCommandSheet(
            engine = key.engine,
            dynamicCommands = pluginSlots.commands + sessionUi.dynamicCommands,
            onPick = { cmd ->
                ui.showSlash = false
                runSlashCommand(cmd)
            },
            onDismiss = { ui.showSlash = false },
            running = state?.running == true,
        )
    }

    sessionUi.pendingEditConfirm?.let { req ->
        val title = if (req.isRegenerate) "重新生成此轮回复？" else "确认编辑并重发？"
        val scopeHint = if (req.laterTurnCount > 0) {
            "将移除此轮及后续 ${req.laterTurnCount} 轮对话记录，并以${if (req.isRegenerate) "原消息" else "修改后的消息"}重新发送。"
        } else {
            "将重置本轮回复，并以${if (req.isRegenerate) "原消息" else "修改后的消息"}重新发送。"
        }
        val fileHint = if (key.engine.isClaudeFamily && req.hasFileEdits && sessionUi.editRewindClaudeFiles) {
            "已勾选同时回滚工作区磁盘文件变更。"
        } else {
            "本地工作区文件不会被修改。"
        }
        val imageHint = if (req.isRegenerate && req.missingImageCount > 0) {
            "\n${req.missingImageCount} 张原图无本地缓存，直接重发将略过，补传请编辑重选。"
        } else ""
        GaliaisAlertDialog(
            onDismissRequest = { sessionUi.pendingEditConfirm = null },
            title = title,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(scopeHint + fileHint + imageHint, style = SolTheme.typography.bodyMedium, color = G.inkMuted)
                    if (key.engine.isClaudeFamily && req.hasFileEdits) {
                        Surface(
                            shape = D.shape(10.dp),
                            color = G.surfaceSubtle,
                            border = BorderStroke(0.75.dp, G.border),
                        ) {
                            Box(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                SettingsToggleRow(
                                    title = "同时回滚磁盘文件改动",
                                    subtitle = "基于 Claude 检查点恢复此轮之后修改的文件",
                                    checked = sessionUi.editRewindClaudeFiles,
                                    onCheckedChange = { sessionUi.editRewindClaudeFiles = it },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                CompactActionButton(text = if (req.isRegenerate) "重新生成" else "确认重发", primary = true, onClick = {
                    val rewind = key.engine.isClaudeFamily && req.hasFileEdits && sessionUi.editRewindClaudeFiles
                    executeEditAndResend(req, rewindFiles = rewind)
                })
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (req.isRegenerate && req.missingImageCount > 0) {
                        CompactActionButton(text = "去编辑", ghost = true, onClick = {
                            sessionUi.pendingEditConfirm = null
                            beginEditMessage(req.target)
                        })
                    }
                    CompactActionButton(text = "取消", ghost = true, onClick = { sessionUi.pendingEditConfirm = null })
                }
            },
        )
    }

    sessionUi.revertTarget?.let { target ->
        val (_, _, targetHasFileEdits) = remember(target.id, state?.items) { computeEditImpact(target) }
        val showRewindOpt = key.engine.isClaudeFamily && targetHasFileEdits
        GaliaisAlertDialog(
            onDismissRequest = { sessionUi.revertTarget = null },
            title = "回退到此轮前？",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "将移除此轮及之后的会话记录，并将这条消息的内容放回输入框。" +
                            (if (showRewindOpt && sessionUi.revertRewindClaudeFiles) "已勾选同时恢复磁盘文件检查点。" else "本地工作区文件不会还原。") +
                            if (target.imageCount > 0) "已缓存的原消息图片将一并恢复。" else "",
                        style = SolTheme.typography.bodyMedium,
                        color = G.inkMuted,
                    )
                    if (showRewindOpt) {
                        Surface(
                            shape = D.shape(10.dp),
                            color = G.surfaceSubtle,
                            border = BorderStroke(0.75.dp, G.border),
                        ) {
                            Box(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                SettingsToggleRow(
                                    title = "同时回滚磁盘文件改动",
                                    subtitle = "基于 Claude 检查点恢复此轮之后修改的文件",
                                    checked = sessionUi.revertRewindClaudeFiles,
                                    onCheckedChange = { sessionUi.revertRewindClaudeFiles = it },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                CompactActionButton(text = "确认回退", primary = true, onClick = {
                    val doRewind = showRewindOpt && sessionUi.revertRewindClaudeFiles
                    sessionUi.revertTarget = null
                    if (composer.editingMessageId == target.id) cancelEditMode()
                    clearAnchor()
                    sessionUi.followLatest = true
                    val currentDraftText = composer.value.text
                    app.conversations.revertBeforeTurn(
                        key = key,
                        userMessageId = target.id,
                        rewindClaudeFiles = doRewind,
                        onMigrated = { nextKey -> handleConversationMigrated(nextKey, currentDraftText) },
                    )
                })
            },
            dismissButton = {
                CompactActionButton(text = "取消", ghost = true, onClick = { sessionUi.revertTarget = null })
            },
        )
    }

    if (ui.showReviewDialog) {
        var reviewMode by remember { mutableStateOf("uncommitted") }
        var reviewArg by remember { mutableStateOf("") }
        GaliaisAlertDialog(
            onDismissRequest = { ui.showReviewDialog = false },
            title = "代码审查",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            "uncommitted" to "未提交改动",
                            "base" to "对比分支",
                            "commit" to "指定提交",
                            "custom" to "自定义要求",
                        ).forEach { (id, label) ->
                            SelectableChip(
                                text = label,
                                selected = reviewMode == id,
                                onClick = { reviewMode = id },
                            )
                        }
                    }
                    if (reviewMode != "uncommitted") {
                        GaliaisTextField(
                            value = reviewArg,
                            onValueChange = { reviewArg = it },
                            placeholder = {
                                Text(
                                    when (reviewMode) {
                                        "base" -> "输入基准分支名，如 main"
                                        "commit" -> "输入提交 SHA，如 HEAD~1"
                                        else -> "输入审查重点或说明"
                                    },
                                )
                            },
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                CompactActionButton(
                    text = "开始审查",
                    primary = true,
                    enabled = reviewMode == "uncommitted" || reviewArg.isNotBlank(),
                    onClick = {
                        val arg = reviewArg.trim()
                        val instructions = when (reviewMode) {
                            "base" -> "baseBranch:$arg"
                            "commit" -> "commit:$arg"
                            "custom" -> arg
                            else -> null
                        }
                        ui.showReviewDialog = false
                        app.conversations.startReview(key, instructions)
                    },
                )
            },
            dismissButton = {
                CompactActionButton(text = "取消", ghost = true, onClick = { ui.showReviewDialog = false })
            },
        )
    }

    if (ui.showCopyCrossEnv) {
        state?.summary?.let { sum ->
            SessionCopyDialog(
                app = app,
                source = sum,
                onDismiss = { ui.showCopyCrossEnv = false },
                onCopied = { copiedKey ->
                    ui.showCopyCrossEnv = false
                    onOpenConversation(copiedKey)
                },
            )
        }
    }
    if (ui.renaming) {
        TextInputDialog("重命名会话", state?.summary?.title ?: "", onDismiss = { ui.renaming = false }) {
            app.conversations.rename(key, it)
            ui.renaming = false
        }
    }
    if (ui.customModelDialog) {
        TextInputDialog("指定模型 ID", state?.model ?: "", onDismiss = { ui.customModelDialog = false }) {
            app.conversations.setModel(key, it)
            ui.customModelDialog = false
        }
    }
    if (ui.deleting) {
        GaliaisConfirmDialog(
            title = "删除会话？",
            message = "将删除当前 ${key.engine.label} 会话记录，不会删除工作区文件。此操作不能撤销。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                ui.deleting = false
                app.conversations.delete(key)
                onBack()
            },
            onDismiss = { ui.deleting = false },
        )
    }
    ui.claudeRewindTarget?.let { (userMsgId, preview) ->
        GaliaisAlertDialog(
            title = "撤销本轮文件修改？",
            onDismissRequest = { ui.claudeRewindTarget = null },
            confirmButton = {
                CompactActionButton(text = "确认撤销", danger = true, onClick = {
                    ui.claudeRewindTarget = null
                    scope.launch {
                        try {
                            val res = app.conversations.rewindClaudeFiles(key, userMsgId, dryRun = false)
                            if (res.canRewind) app.conversations.notify("已撤销 ${res.filesChanged.size} 个文件的磁盘改动")
                            else app.conversations.notify(res.error ?: "撤销失败")
                        } catch (e: Exception) {
                            app.conversations.notify("撤销失败：${e.message}")
                        }
                    }
                })
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { ui.claudeRewindTarget = null }) },
        ) {
            val count = preview.filesChanged.size
            val listPreview = preview.filesChanged.take(4).joinToString("\n") { "• ${it.substringAfterLast('/')}" }
            val more = if (count > 4) "\n… 等共 $count 个文件" else ""
            Text(
                "将按 Claude 检查点恢复以下文件，新增 ${preview.insertions} 行，删除 ${preview.deletions} 行。\n\n$listPreview$more",
                style = SolTheme.typography.bodyMedium,
                color = G.inkMuted,
            )
        }
    }
    val sheetDiffActions = remember(key, cwd) {
        DiffActionCallbacks(
            onOpenInEditor = { rawPath, lineNo ->
                val trimmed = rawPath.trim()
                val joined = when {
                    trimmed.startsWith("/") -> trimmed
                    !cwd.isNullOrBlank() -> cwd.trimEnd('/') + "/" + trimmed.trimStart('/')
                    else -> "/home/agent/workspace/" + trimmed.trimStart('/')
                }
                ui.inspectedDiffs = null
                ui.showDiffs = false
                ui.diffEditorTarget = FileRef(FileScope.LINUX_WORKSPACE, normalizeVfsPath(joined)) to lineNo.coerceAtLeast(1)
            },
            onRevertFile = { rawPath ->
                val trimmed = rawPath.trim()
                val joined = when {
                    trimmed.startsWith("/") -> trimmed
                    !cwd.isNullOrBlank() -> cwd.trimEnd('/') + "/" + trimmed.trimStart('/')
                    else -> "/home/agent/workspace/" + trimmed.trimStart('/')
                }
                ui.pendingRevertFile = normalizeVfsPath(joined)
            },
        )
    }
    ui.inspectedDiffs?.let { diffs ->
        CompositionLocalProvider(LocalDiffActions provides sheetDiffActions) {
            DiffOverviewSheet(null, diffs, cwd = cwd, onDismiss = { ui.inspectedDiffs = null })
        }
    }
    if (ui.showDiffs) {
        CompositionLocalProvider(LocalDiffActions provides sheetDiffActions) {
            DiffOverviewSheet(state?.turnDiff, overviewEdits, cwd = cwd, onDismiss = { ui.showDiffs = false },
                loadingHistory = diffHist.loading, historyPages = diffHist.pages, historyError = diffHist.error,
                onRetryHistory = { sessionUi.inspectRetry++ })
        }
    }
    ui.diffEditorTarget?.let { (ref, lineNo) ->
        CodeEditorDialog(
            app = app,
            fileRef = ref,
            initialLine = lineNo,
            onDismiss = { ui.diffEditorTarget = null },
            onSendToAgent = { _, mention ->
                ui.diffEditorTarget = null
                replaceDraft(if (draft.isBlank()) "@$mention " else "$draft @$mention ")
                composerFocus.requestFocus()
            },
        )
    }
    ui.pendingRevertFile?.let { targetAbsPath ->
        val displayName = targetAbsPath.substringAfterLast('/').ifBlank { targetAbsPath }
        GaliaisConfirmDialog(
            title = "撤回单文件修改？",
            message = "将先备份「$displayName」，再恢复至本轮修改前的版本。",
            confirmText = if (ui.revertingSingleFile) "回滚中…" else "确认撤回",
            danger = true,
            onConfirm = {
                if (ui.revertingSingleFile) return@GaliaisConfirmDialog
                ui.revertingSingleFile = true
                scope.launch {
                    try {
                        val res = app.hostOps.revertFileCheckpoint(
                            sessionId = key.id,
                            filePath = targetAbsPath,
                            cwd = cwd ?: "/home/agent/workspace",
                        )
                        val action = res.optString("action")
                        val note = when (action) {
                            "deleted" -> "已撤回新建文件：$displayName"
                            "git_restored" -> "已通过 Git 还原 $displayName，原文件已备份"
                            else -> "已还原 $displayName，原文件已备份"
                        }
                        app.conversations.notify(note)
                    } catch (e: Exception) {
                        app.conversations.notify("单文件撤回失败：${e.message}")
                    } finally {
                        ui.revertingSingleFile = false
                        ui.pendingRevertFile = null
                    }
                }
            },
            onDismiss = { if (!ui.revertingSingleFile) ui.pendingRevertFile = null },
        )
    }
    ChatScreenSecondarySheets(
        app = app,
        key = key,
        state = state,
        currentModelOption = currentModelOption,
        settings = settings,
        ui = ui,
        sessionUi = sessionUi,
        draftUi = draftUi,
        composer = composer,
        composerState = composerState,
        composerFocus = composerFocus,
        attachments = attachments,
        requests = requests,
        cwd = cwd,
        draft = draft,
        delegationOverrides = delegationOverrides,
        conversationArtifacts = conversationArtifacts,
        inspectedArtifacts = inspectedArtifacts,
        loadingArtifacts = artHist.loading,
        artifactPages = artHist.pages,
        inspectHistoryError = artHist.error,
        scope = scope,
        onOpenConversation = onOpenConversation,
        onLaunchNativeTui = ::launchNativeTui,
        onReplaceDraft = ::replaceDraft,
        onRestoreDraft = ::restoreDraft,
        onSubmitMessage = ::submitMessage,
        onSubmitSteer = ::submitSteer,
    )
}
