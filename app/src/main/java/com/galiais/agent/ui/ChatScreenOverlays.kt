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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.runtime.key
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
import com.galiais.agent.engine.readMessageDocumentPayload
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

@Composable
internal fun ChatInlineSuggestions(
    visible: Boolean,
    commands: List<SlashCommand>,
    files: List<FuzzyMatch>,
    cwd: String?,
    floatingScrollControl: Boolean,
    onCommand: (SlashCommand) -> Unit,
    onFile: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var lastRenderedSlash by remember { mutableStateOf<List<SlashCommand>>(emptyList()) }
    var lastRenderedFiles by remember { mutableStateOf<List<FuzzyMatch>>(emptyList()) }
    androidx.compose.runtime.SideEffect {
        if (commands.isNotEmpty()) {
            lastRenderedSlash = commands
            lastRenderedFiles = emptyList()
        } else if (files.isNotEmpty()) {
            lastRenderedSlash = emptyList()
            lastRenderedFiles = files
        }
    }
    val renderedSlash = when {
        commands.isNotEmpty() -> commands
        files.isNotEmpty() -> emptyList()
        else -> lastRenderedSlash
    }
    val renderedFiles = when {
        commands.isNotEmpty() -> emptyList()
        files.isNotEmpty() -> files
        else -> lastRenderedFiles
    }
    AnimatedExpandable(expanded = visible) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val panelHeight = inlineSuggestionHeightDp(maxHeight.value, floatingScrollControl).dp
            val isHardware = D.cardStyle == "hardware_tactile"
            Surface(
                modifier = modifier.heightIn(max = panelHeight),
                shape = D.popupShape,
                color = G.surfaceElevated,
                border = BorderStroke(
                    if (isHardware) D.borderWidth else 0.9.dp,
                    G.borderStrong.copy(alpha = if (G.dark) 0.78f else 0.68f),
                ),
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (renderedSlash.isNotEmpty()) {
                        renderedSlash.forEach { cmd ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(D.shape(10.dp))
                                    .clickable(enabled = visible) { onCommand(cmd) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SolIcon(slashCommandIcon(cmd), contentDescription = null, tint = G.accent, modifier = Modifier.size(15.dp))
                                TagPill("/${cmd.name}", fg = G.onAccentContainer, bg = G.accentContainer)
                                Text(
                                    cmd.description.ifBlank { "执行 /${cmd.name}" },
                                    style = SolTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    } else if (cwd != null && renderedFiles.isNotEmpty()) {
                        renderedFiles.forEach { m ->
                            val rel = m.path.removePrefix(cwd.trimEnd('/') + "/")
                            val isDir = rel.endsWith("/")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(D.shape(10.dp))
                                    .clickable(enabled = visible) { onFile(rel, isDir) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SolIcon(
                                    if (isDir) GaliaisIcons.Folder else GaliaisIcons.FileLines,
                                    contentDescription = null,
                                    tint = if (isDir) G.accent else G.inkMuted,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(rel, style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatScreenSecondarySheets(
    app: GaliaisApplication,
    key: ConversationKey,
    state: com.galiais.agent.engine.ConversationState?,
    currentModelOption: ModelOption?,
    settings: com.galiais.agent.engine.SettingsState,
    ui: ChatUiOverlayState,
    sessionUi: ChatSessionUiState,
    draftUi: ChatDraftUiState,
    composer: ChatDraftSession,
    composerState: ComposerStateSnapshot,
    composerFocus: FocusRequester,
    attachments: androidx.compose.runtime.snapshots.SnapshotStateList<ImageAttachment>,
    requests: List<PendingRequest>,
    cwd: String?,
    draft: String,
    delegationOverrides: Map<ConversationKey, com.galiais.agent.engine.DelegationOverride>,
    conversationArtifacts: List<ChatArtifact>,
    inspectedArtifacts: List<ChatArtifact>,
    loadingArtifacts: Boolean,
    artifactPages: Int,
    inspectHistoryError: String?,
    scope: kotlinx.coroutines.CoroutineScope,
    onOpenConversation: (ConversationKey) -> Unit,
    onLaunchNativeTui: () -> Unit,
    onReplaceDraft: (String) -> Unit,
    onRestoreDraft: (String) -> Unit,
    onSubmitMessage: () -> Unit,
    onSubmitSteer: () -> Unit,
) {
    val latestDraft by rememberUpdatedState(draft)
    val latestOnReplaceDraft by rememberUpdatedState(onReplaceDraft)
    val chatBrowserBridge = LocalChatBrowserBridge.current
    LaunchedEffect(ui.showPreview) {
        if (ui.showPreview) {
            ui.showPreview = false
            app.openInAppBrowser()
        }
    }
    DisposableEffect(chatBrowserBridge, key) {
        val callbacks = ChatBrowserCallbacks(
            onInsertToComposer = { promptText, imgs ->
                if (promptText.isNotBlank()) {
                    val cur = latestDraft
                    latestOnReplaceDraft(if (cur.isBlank()) promptText else "$cur\n\n$promptText")
                }
                if (imgs.isNotEmpty()) {
                    imgs.forEach { img -> if (attachments.none { it.id == img.id }) attachments.add(img) }
                }
                composerFocus.requestFocus()
            },
            onSendToChat = { promptText, imgs ->
                if (promptText.isNotBlank() || imgs.isNotEmpty()) {
                    app.conversations.send(key, promptText, imgs)
                }
            },
        )
        chatBrowserBridge?.active = callbacks
        onDispose {
            if (chatBrowserBridge?.active === callbacks) {
                chatBrowserBridge.active = null
            }
        }
    }
    if (ui.showVisualTemplates) {
        VisualTemplatePickerSheet(
            app = app,
            onPickTemplate = { tpl ->
                onReplaceDraft(if (draft.isBlank()) tpl.prompt else "$draft\n\n${tpl.prompt}")
                composerFocus.requestFocus()
            },
            onOpenLatexScratchpad = { ui.showLatexScratchpad = true },
            onDismiss = { ui.showVisualTemplates = false },
        )
    }
    if (ui.showArtifactsDrawer) {
        ConversationArtifactsSheet(
            artifacts = inspectedArtifacts,
            loadingHistory = loadingArtifacts, historyPages = artifactPages, historyError = inspectHistoryError,
            onRetryHistory = { sessionUi.inspectRetry++ },
            onOpenArtifact = { art -> sessionUi.studioEntry = StudioArtifactEntry(art) },
            onOpenLatexScratchpad = { ui.showLatexScratchpad = true },
            onDismiss = { ui.showArtifactsDrawer = false },
        )
    }
    draftUi.pendingImagePreviewState?.let { (imgs, idx) ->
        MessageImagePreview(images = imgs, initialIndex = idx, onDismiss = { draftUi.pendingImagePreviewState = null })
    }
    draftUi.previewingDocument?.let { doc ->
        FileAttachmentPreviewDialog(
            name = doc.name,
            mimeType = doc.mimeType,
            sizeBytes = doc.byteSize,
            textContent = doc.data.takeIf { doc.isText },
            deliveryHint = describePendingFileDeliveryHint(doc, key.engine.isClaudeFamily),
            onRemove = {
                val idx = composer.documents.indexOf(doc)
                if (idx >= 0) {
                    composer.documents.removeAt(idx)
                    draftUi.lastRemovedAttachment = RemovedAttachmentUndo.Document(doc, idx)
                }
                draftUi.previewingDocument = null
            },
            onDismiss = { draftUi.previewingDocument = null },
        )
    }
    draftUi.previewingSentDocument?.let { (messageId, doc) ->
        var loadedPayload by remember(key, messageId, doc) { mutableStateOf<PendingClaudeDocument?>(null) }
        LaunchedEffect(key, messageId, doc) {
            loadedPayload = app.conversations.readMessageDocumentPayload(key, messageId, doc)
        }
        FileAttachmentPreviewDialog(
            name = doc.name,
            mimeType = doc.mimeType,
            sizeBytes = doc.sizeBytes.takeIf { it > 0 } ?: loadedPayload?.byteSize ?: 0,
            textContent = loadedPayload?.takeIf { it.isText }?.data,
            stagedPath = doc.stagedPath,
            deliveryHint = if (doc.stagedPath != null) "已同步至运行环境工作区，Agent 可直接使用工具读取" else null,
            onDismiss = { draftUi.previewingSentDocument = null },
        )
    }
    draftUi.previewingPastedText?.let { pasted ->
        PastedTextPreviewDialog(
            attachment = pasted,
            onKeepInComposer = {
                composer.pastedTexts.remove(pasted)
                val cur = composer.value
                val start = cur.selection.min.coerceIn(0, cur.text.length)
                val end = cur.selection.max.coerceIn(start, cur.text.length)
                val merged = cur.text.substring(0, start) + pasted.text + cur.text.substring(end)
                val nextCursor = (start + pasted.text.length).coerceIn(0, merged.length)
                composer.value = TextFieldValue(merged, TextRange(nextCursor))
                draftUi.previewingPastedText = null
            },
            onRemove = {
                val idx = composer.pastedTexts.indexOf(pasted)
                if (idx >= 0) {
                    composer.pastedTexts.removeAt(idx)
                    draftUi.lastRemovedAttachment = RemovedAttachmentUndo.PastedText(pasted, idx)
                }
                draftUi.previewingPastedText = null
            },
            onDismiss = { draftUi.previewingPastedText = null },
        )
    }
    draftUi.annotatingAttachment?.let { target ->
        ImageAnnotatorDialog(
            attachment = target,
            onSave = { updated ->
                val idx = attachments.indexOfFirst { it.id == updated.id }
                if (idx >= 0) attachments[idx] = updated
                draftUi.annotatingAttachment = null
            },
            onDismiss = { draftUi.annotatingAttachment = null },
        )
    }
    draftUi.comparingAttachments?.let { (first, second) ->
        ImageCompareDialog(
            first = first,
            second = second,
            onDismiss = { draftUi.comparingAttachments = null },
        )
    }
    if (composer.expanded && requests.isEmpty()) {
        val attachmentSummary = listOfNotNull(
            attachments.takeIf { it.isNotEmpty() }?.let { "已附带 ${it.size} 张图片" },
            composer.documents.takeIf { it.isNotEmpty() }?.let { docs ->
                if (docs.size == 1) "已附带文件：${docs.first().name}" else "已附带 ${docs.size} 个文件"
            },
            composer.pastedTexts.takeIf { it.isNotEmpty() }?.let { "已附带 ${it.size} 段粘贴文本" },
        ).takeIf { it.isNotEmpty() }?.joinToString(" · ")
        ExpandedComposerDialog(
            value = composer.value,
            settings = settings,
            canSend = composerState.canSendPrimary,
            canEdit = composerState.canEditDraft,
            primaryActionLabel = composerState.primaryLabel,
            attachmentSummary = attachmentSummary,
            onValueChange = { composer.value = it },
            onSend = { if (composerState.primaryAction == ComposerPrimaryAction.STEER) onSubmitSteer() else onSubmitMessage() },
            onOpenArtifact = { art -> sessionUi.studioEntry = StudioArtifactEntry(art) },
            onDismiss = { composer.expanded = false },
        )
    }
    if (ui.showLatexScratchpad) {
        ArtifactStudioSheet(
            app = app,
            artifacts = emptyList(),
            cwd = cwd,
            editableScratchpad = true,
            onDismiss = { ui.showLatexScratchpad = false },
        )
    }
    if (ui.showUsageSheet) {
        EngineUsageSheet(
            app = app,
            key = key,
            onOpenNativeTui = onLaunchNativeTui,
            onDismiss = { ui.showUsageSheet = false },
        )
    }
    if (ui.showContextSheet) {
        ContextBreakdownSheet(
            app = app,
            key = key,
            onCompact = { app.conversations.compact(key) },
            onOpenNativeTui = onLaunchNativeTui,
            onDismiss = { ui.showContextSheet = false },
        )
    }
    if (ui.showDiagnosticsSheet) {
        DiagnosticsSheet(
            app = app,
            key = key,
            onDismiss = { ui.showDiagnosticsSheet = false },
        )
    }
    if (ui.showQueueTasksSheet) {
        QueueAndTasksSheet(
            app = app,
            key = key,
            queued = state?.queuedSubmissions.orEmpty(),
            claudeTasks = state?.backgroundTasks.orEmpty(),
            running = state?.running == true,
            onDismiss = { ui.showQueueTasksSheet = false },
        )
    }
    if (sessionUi.showMemory) {
        CodexMemorySheet(
            app = app, key = key,
            onOpenGoal = { sessionUi.showMemory = false; sessionUi.goalArgument = "" },
            onDismiss = { sessionUi.showMemory = false },
        )
    }
    sessionUi.goalArgument?.let { argument ->
        if (state != null && key.engine.isCodexFamily) CodexGoalSheet(
            repo = app.conversations, key = key, state = state.codexGoal, argument = argument,
            model = currentModelOption, effort = state.effort,
            onSubmitted = {
                if (argument.isNotBlank() && codexGoalArgument(key.engine, composer.value.text) == argument) {
                    onReplaceDraft("")
                    app.settings.setConversationDraft(key.route, "")
                }
                sessionUi.goalArgument = null
            },
            onDismiss = { sessionUi.goalArgument = null },
        )
    }
    sessionUi.configureDelegation?.let { request ->
        DelegationApprovalSheet(app, request, onDismiss = { sessionUi.configureDelegation = null })
    }
    if (sessionUi.showDelegations) DelegationsSheet(
        app, key, onOpenConversation,
        onOpenNative = { sessionUi.subagentInitialTarget = null; sessionUi.showSubagentsSheet = true },
        onDismiss = { sessionUi.showDelegations = false },
    )
    if (sessionUi.showDelegationConfig) {
        val configParentKey = state?.summary?.parent ?: key
        val configParent = app.conversations.state(configParentKey)
        DelegationConfigSheet(
            app = app,
            title = "本会话子代理配置",
            initial = delegationOverrides[configParentKey] ?: settings.delegationDefaults(),
            parent = configParent,
            onDismiss = { sessionUi.showDelegationConfig = false },
            onSave = { override, _ ->
                app.conversations.delegation.setSessionOverride(configParentKey, override)
                sessionUi.showDelegationConfig = false
            },
        )
    }
    if (sessionUi.showSubagentsSheet) {
        SubagentsInspectorSheet(
            app = app,
            key = key,
            initialTarget = sessionUi.subagentInitialTarget,
            onOpenConversation = { target ->
                sessionUi.showSubagentsSheet = false
                sessionUi.subagentInitialTarget = null
                onOpenConversation(target)
            },
            onDismiss = {
                sessionUi.showSubagentsSheet = false
                sessionUi.subagentInitialTarget = null
            },
        )
    }
    if (ui.showClaudeReloadSheet) {
        ClaudeSessionControlSheet(
            app = app,
            key = key,
            currentStyle = state?.outputStyle,
            availableStyles = state?.availableOutputStyles.orEmpty(),
            ultracode = state?.ultracode == true,
            onDismiss = { ui.showClaudeReloadSheet = false },
        )
    }
    if (ui.showAddDirDialog) {
        AddDirectoryDialog(
            currentDirs = state?.additionalDirectories.orEmpty(),
            defaultCwd = cwd ?: settings.defaultCwd,
            onAdd = { dir ->
                scope.launch {
                    runCatching { app.conversations.addAdditionalDirectory(key, dir) }
                        .onFailure { app.conversations.notify("附加目录失败：${it.message}") }
                }
            },
            onDismiss = { ui.showAddDirDialog = false },
        )
    }
    ui.openingPluginSurface?.let { (pid, sid) ->
        PluginSduiSheet(
            app = app,
            pluginId = pid,
            surfaceId = sid,
            cwd = cwd,
            onOpenPanel = { panelPid, art ->
                ui.openingPluginSurface = null
                sessionUi.studioEntry = StudioArtifactEntry(art, panelPid)
            },
            onOpenSurface = { nextPid, nextSid ->
                ui.openingPluginSurface = nextPid to nextSid
            },
            onInjectPrompt = { text ->
                onReplaceDraft(if (draft.isBlank()) text else "$draft\n$text")
            },
            onDismiss = { ui.openingPluginSurface = null },
        )
    }
    sessionUi.studioEntry?.let { entry ->
        val active = entry.artifact
        val entries = remember(conversationArtifacts, entry) {
            val chatEntries = conversationArtifacts.map { art ->
                if (art.id == active.id) entry else StudioArtifactEntry(art)
            }
            if (chatEntries.any { it === entry }) chatEntries else chatEntries + entry
        }
        CompositionLocalProvider(
            LocalArtifactDraft provides { text -> onRestoreDraft(text) },
            LocalChatNotifier provides { msg -> if (msg.isNotBlank()) app.conversations.notify(msg) },
        ) {
            ArtifactStudioSheet(
                app = app,
                artifacts = remember(entries) { entries.map { it.artifact } },
                initialArtifactId = active.id,
                cwd = cwd,
                artifactSources = entries,
                onDismiss = {
                    sessionUi.studioEntry = null
                },
            )
        }
    }
}

internal val ImageAttachment.dataUrl: String get() = "data:$mimeType;base64,$base64"

/** Codex 风格悬浮上下文用量卡：直接展示窗口进度、输入/缓存命中/输出/推理 Token 与快速压缩入口。 */
@Composable
internal fun ContextUsagePopoverContent(
    usage: TokenUsage?,
    running: Boolean,
    onCompact: () -> Unit,
    onOpenInfo: () -> Unit,
) {
    val win = usage?.contextWindow?.takeIf { it > 0 }
    val ratio = usage?.ratio()
    val pctColor = when {
        ratio == null -> G.accent
        ratio >= 0.85f -> G.danger
        ratio >= 0.65f -> G.warning
        else -> G.accent
    }
    val pctBg = when {
        ratio == null -> G.accentContainer
        ratio >= 0.85f -> G.dangerTint
        ratio >= 0.65f -> G.warningTint
        else -> G.accentContainer
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "上下文用量",
                style = SolTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = G.ink,
                modifier = Modifier.weight(1f),
            )
            when {
                ratio != null -> TagPill("${(ratio * 100).toInt()}%", fg = pctColor, bg = pctBg)
                usage != null -> TagPill(formatCompactTokens(usage.totalTokens), fg = G.accent, bg = G.accentContainer)
                else -> TagPill("待统计", fg = G.inkMuted, bg = G.surfaceSubtle)
            }
        }

        if (usage != null) {
            if (win != null && ratio != null) {
                SolLinearProgress(
                    progress = ratio,
                    modifier = Modifier.fillMaxWidth(),
                    color = pctColor,
                    trackColor = G.surfaceSubtle,
                    height = 5.dp,
                    shape = CircleShape,
                )
                Text(
                    "当前上下文 ${formatCompactTokens(usage.totalTokens)} / ${formatCompactTokens(win)} tokens",
                    style = SolTextRole.CodeCaption.style(),
                    color = G.inkMuted,
                )
            } else {
                Text(
                    "当前上下文 ${formatCompactTokens(usage.totalTokens)} tokens",
                    style = SolTextRole.CodeCaption.style(),
                    color = G.inkMuted,
                )
            }

            val cachePct = usage.cacheHitPercent()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(D.shape(10.dp))
                    .background(G.surfaceSubtle)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                UsageStatRow("本轮输入", formatCompactTokens(usage.inputTokens))
                UsageStatRow("未缓存输入", formatCompactTokens(usage.uncachedInputTokens))
                UsageStatRow(
                    "缓存读取",
                    if (cachePct != null && usage.cachedInputTokens > 0) "${formatCompactTokens(usage.cachedInputTokens)} · ${"%.1f".format(cachePct)}%"
                    else formatCompactTokens(usage.cachedInputTokens),
                )
                if (usage.cacheWriteTokens > 0L) {
                    UsageStatRow("缓存写入", formatCompactTokens(usage.cacheWriteTokens))
                }
                UsageStatRow("本轮输出", formatCompactTokens(usage.outputTokens))
                if (usage.reasoningTokens > 0) {
                    UsageStatRow("推理", formatCompactTokens(usage.reasoningTokens))
                }
                usage.sessionTotalTokens?.takeIf { it > usage.totalTokens }?.let { cum ->
                    UsageStatRow("会话累计", formatCompactTokens(cum))
                }
            }
        } else {
            Text(
                "发送消息后将自动显示本轮上下文窗口占用、输入与缓存命中统计。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }

        Hairline()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompactActionButton(
                text = "压缩上下文", icon = GaliaisIcons.Compress,
                enabled = !running, tonal = true, modifier = Modifier.weight(1f), onClick = onCompact,
            )
            CompactActionButton(
                text = "会话详情", icon = GaliaisIcons.Info, modifier = Modifier.weight(1f), onClick = onOpenInfo,
            )
        }
    }
}

@Composable
private fun UsageStatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
        Text(value, style = SolTextRole.Code.style(), fontWeight = FontWeight.Medium, color = G.ink)
    }
}

/** The summary and controls share the same bounded viewport as the lazy model list. */
@Composable
internal fun ModelSwitcherPopoverContent(
    engine: EngineKind,
    activeProvider: CustomProvider?,
    models: List<ModelOption>,
    currentModel: String?,
    optionsContent: @Composable () -> Unit,
    onSelectModel: (String?) -> Unit,
    onOpenFullSheet: () -> Unit,
) {
    val uniqueModels = remember(models) { deduplicateModelOptions(models) }
    val selected = uniqueModels.selectedModel(currentModel)
    val alternatives = remember(uniqueModels, currentModel) {
        uniqueModels.filterNot { currentModel != null && it.id == selected?.id }
    }
    val provider = activeProvider?.name ?: engine.defaultProviderLabel()
    val showDefault = activeProvider == null && currentModel != null
    val list = rememberLazyListState()
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxWidth().testTag("model-switcher-list")
            .semantics { paneTitle = "模型与推理" }
            .solLazyListEdgeFade(list, topFadeHeight = 8.dp, bottomFadeHeight = 14.dp),
    ) {
        item(key = "active-model") {
            SolActionSurface(
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenFullSheet,
                state = SolActionState(enabled = true, loading = false),
                colors = rememberSolToneColors(SolTone.Neutral, SolButtonVariant.Tonal, true),
                shape = D.menuRowShape,
                feedback = SolActionFeedback.Tick,
                pressedScale = 0.985f,
                padding = PaddingValues(horizontal = 10.dp, vertical = 9.dp),
                gap = 10.dp,
                description = "更多模型与服务商",
            ) { foreground ->
                AgentAppIcon(engine, size = 34.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        selected?.label ?: currentModel ?: "引擎默认",
                        style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                        color = foreground.value, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (currentModel == null && selected != null) "$provider · 引擎默认" else provider,
                        style = SolTheme.typography.labelMedium, color = G.inkMuted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                SolIcon(GaliaisIcons.Gear, null, Modifier.size(19.dp), tint = G.accent)
            }
        }
        item(key = "parameters") {
            Box(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp)) { optionsContent() }
        }
        if (showDefault || alternatives.isNotEmpty()) {
            item(key = "switch-model") {
                Hairline()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    SolIcon(GaliaisIcons.SwapHoriz, null, Modifier.size(16.dp), tint = G.accent)
                    Text("切换模型", style = SolTheme.typography.labelLarge, color = G.ink, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (showDefault) {
            item(key = "engine-default") {
                GaliaisMenuRow(title = "引擎默认", icon = GaliaisIcons.Undo, onClick = { onSelectModel(null) })
            }
        }
        items(alternatives, key = { "model:" + it.id }, contentType = { "model" }) { option ->
            GaliaisMenuRow(
                title = option.label, subtitle = option.id.takeIf { it != option.label },
                icon = GaliaisIcons.Cpu, onClick = { onSelectModel(option.id) },
            )
        }
        if (uniqueModels.isEmpty() && activeProvider != null) {
            item(key = "empty-models") {
                Text(
                    "此服务商尚未配置模型", style = SolTheme.typography.bodySmall,
                    color = G.inkMuted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        item(key = "model-settings") {
            MenuDivider()
            GaliaisMenuRow(
                title = "更多模型与服务商", icon = GaliaisIcons.Gear,
                tintOverride = G.accent, onClick = onOpenFullSheet,
            )
        }
    }
}

private fun formatCompactTokens(n: Long): String = when {
    n >= 1_000_000 -> "%.2fM".format(n / 1_000_000.0)
    n >= 1_000 -> "%.1fk".format(n / 1_000.0)
    else -> n.toString()
}

/** 顶部弹性下拉 / 加载历史指示胶囊：拉动与加载复用同一 Canvas 环，全链路仅在 graphicsLayer / draw 阶段读取位移，零重组 120Hz 跟手。 */
@Composable
internal fun HistoryPullIndicator(
    pullOffsetProvider: () -> Float,
    triggerPx: Float,
    holdPx: Float,
    armed: Boolean,
    loading: Boolean,
    modifier: Modifier = Modifier,
) {
    val visible by remember(pullOffsetProvider) {
        derivedStateOf { pullOffsetProvider() > 1.5f }
    }
    if (!visible) return
    val accent = G.accent
    val track = G.border
    val borderColor by animateColorAsState(
        targetValue = if (armed && !loading) accent.copy(alpha = 0.55f) else G.border,
        animationSpec = tween(140),
        label = "pullBorder",
    )
    val labelColor by animateColorAsState(
        targetValue = if (armed && !loading) accent else G.inkMuted,
        animationSpec = tween(140),
        label = "pullLabel",
    )
    val clockMs = rememberAmbientElapsedMsState(smoothMotion = true, active = loading)
    Surface(
        modifier = modifier.graphicsLayer {
            val px = pullOffsetProvider()
            val denom = (if (loading) holdPx else triggerPx).coerceAtLeast(1f)
            val progress = (px / denom).coerceIn(0f, 1f)
            alpha = (px / (denom * 0.52f)).coerceIn(0f, 1f)
            val s = 0.90f + 0.10f * progress
            scaleX = s
            scaleY = s
            translationY = ((px - size.height) * 0.5f).coerceAtLeast(-size.height * 0.35f)
        },
        shape = D.chipShape,
        color = G.surfaceElevated,
        border = BorderStroke(D.borderWidth, borderColor),
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Canvas(modifier = Modifier.size(14.dp)) {
                val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                val pad = stroke.width / 2f
                val arcSize = androidx.compose.ui.geometry.Size(size.width - stroke.width, size.height - stroke.width)
                val topLeft = Offset(pad, pad)
                drawArc(
                    color = track.copy(alpha = 0.55f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = stroke,
                )
                if (loading) {
                    val now = clockMs.value
                    val phase = AmbientAnimationClock.phaseOf(now, 880)
                    val sweep = 100f + 56f * AmbientAnimationClock.breathOf(now, 1760)
                    drawArc(
                        color = accent,
                        startAngle = -90f + phase * 360f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = stroke,
                    )
                } else {
                    val progress = (pullOffsetProvider() / triggerPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    drawArc(
                        color = accent.copy(alpha = 0.55f + 0.45f * progress),
                        startAngle = -90f + 135f * progress,
                        sweepAngle = (280f * progress).coerceAtLeast(24f),
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = stroke,
                    )
                }
            }
            Text(
                text = when {
                    loading -> "正在加载更早历史…"
                    armed -> "松开加载更早历史"
                    else -> "下拉加载更早历史"
                },
                style = SolTheme.typography.labelSmall,
                color = labelColor,
                maxLines = 1,
            )
        }
    }
}

/** 独立隔离的聊天消息列表视口：不依赖 draftValue，打字时零重组消息气泡与代码块；支持大会话尾部 25 轮分窗加载。 */
@Composable
internal fun ChatTimelineViewport(
    conversationKey: ConversationKey,
    list: androidx.compose.foundation.lazy.LazyListState,
    listRevealAlphaProvider: () -> Float,
    pullOffsetProvider: () -> Float,
    userScrollDetector: NestedScrollConnection,
    composerBottomPadDp: androidx.compose.ui.unit.Dp,
    isEmptyConversation: Boolean,
    showAllLoadedCap: Boolean,
    searchMatch: ChatSearchMatch?,
    searchQuery: String,
    searchNavigationRevision: Int,
    engine: EngineKind,
    cwd: String?,
    starterPrompts: List<String>,
    onPickStarter: (String) -> Unit,
    turnBlocks: List<TurnBlock>,
    showLivePlan: Boolean,
    onLoadEarlierTurns: (() -> Boolean)?,
    activeTurnStartedAt: Long?,
    expandByDefault: Boolean,
    focusText: String?,
    awaitingApproval: Boolean,
    editingUserMessageId: String?,
    inPlanMode: Boolean,
    actions: ChatTimelineActions,
    dynamicBottomSpacerPx: Int = ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX,
    anchorTurnOffsetsSink: kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>? = null,
    initialTraceChoices: Map<String, Boolean> = emptyMap(),
    onTraceChoicesChanged: ((Map<String, Boolean>) -> Unit)? = null,
    expandedContentMaxHeight: Dp? = null,
    /** 定高折叠区滚动状态回报：true=在底部，false=手动滑到别处。 */
    onTraceFollowChange: ((Boolean) -> Unit)? = null,
) {
    var traceChoices by rememberSaveable(conversationKey) { mutableStateOf(initialTraceChoices) }
    val latestOnTraceChoicesChanged by rememberUpdatedState(onTraceChoicesChanged)
    val onTraceExpansionChange: (String, Boolean) -> Unit = remember(conversationKey) {
        { id, expanded ->
            val next = traceChoices + (id to expanded)
            traceChoices = next
            latestOnTraceChoicesChanged?.invoke(next)
        }
    }
    val searchItemKey = remember(searchMatch, turnBlocks, searchQuery) {
        val match = searchMatch
        val block = turnBlocks.firstOrNull { it.id == match?.turnId }
        val itemId = match?.itemId
        when {
            block == null -> null
            itemId == null -> "f-${block.id}"
            block.userMessage?.id == itemId -> "u-${block.id}-$itemId"
            block.finalMessage?.id == itemId -> {
                val message = block.finalMessage
                val position = message.text.indexOf(searchQuery.trim(), ignoreCase = true).coerceAtLeast(0)
                val chunk = block.finalMessageChunks.indexOfLast { it.first <= position }.coerceAtLeast(0)
                "m-${block.id}-$itemId-c$chunk"
            }
            block.traceItems.any { it.id == itemId } -> "trace-${block.id}-$itemId"
            block.receipts.any { it.id == itemId } -> "r-$itemId"
            block.planItems.any { it.id == itemId } -> "p-$itemId"
            block.visualToolCalls.any { it.id == itemId } -> "v-$itemId"
            block.questionMessages.any { it.id == itemId } -> "q-$itemId"
            block.trailingNotices.any { it.id == itemId } -> "n-$itemId"
            else -> null
        }
    }
    val turnOffsets = remember(turnBlocks, traceChoices, showAllLoadedCap, isEmptyConversation, showLivePlan, expandByDefault, searchItemKey) {
        mutableMapOf<String, Int>()
    }
    val itemOffsets = remember(turnBlocks, traceChoices, showAllLoadedCap, isEmptyConversation, showLivePlan, expandByDefault, searchItemKey) {
        mutableMapOf<Any, Int>()
    }
    val latestTurnOffsets by rememberUpdatedState(turnOffsets)
    val latestItemOffsets by rememberUpdatedState(itemOffsets)
    LaunchedEffect(searchMatch?.turnId, searchItemKey, searchQuery, searchNavigationRevision) {
        val target = searchMatch?.turnId ?: return@LaunchedEffect
        if (searchQuery.isBlank()) return@LaunchedEffect
        // Wait for the actual lazy content to be measured. This includes the history/welcome
        // headers, expanded tool rows, plan cards and all virtual chunks of long replies.
        val index = snapshotFlow {
            val total = list.layoutInfo.totalItemsCount
            (searchItemKey?.let { latestItemOffsets[it] } ?: latestTurnOffsets[target])?.takeIf { it < total }
        }.first { it != null } ?: return@LaunchedEffect
        list.animateScrollToItem(index)
    }
    val readingSidePad = LocalChatReadingHorizontalPadding.current
    LazyColumn(
        modifier = Modifier.testTag("chat-timeline").fillMaxSize().graphicsLayer {
            alpha = listRevealAlphaProvider()
            translationY = pullOffsetProvider()
        }
            .nestedScroll(userScrollDetector)
            .semantics {
                if (onLoadEarlierTurns != null) {
                    customActions = listOf(CustomAccessibilityAction("加载更早的对话", onLoadEarlierTurns))
                }
            }
            .onPreviewKeyEvent { event ->
                event.type == KeyEventType.KeyDown && event.key == Key.PageUp &&
                    !list.canScrollBackward && onLoadEarlierTurns?.invoke() == true
            },
        state = list,
        contentPadding = PaddingValues(
            start = readingSidePad,
            end = readingSidePad,
            top = D.space(12.dp),
            bottom = (composerBottomPadDp + D.space(8.dp)).coerceAtLeast(88.dp),
        ),
        verticalArrangement = Arrangement.spacedBy(ChatTimelineItemSpacing),
    ) {
        turnOffsets.clear()
        itemOffsets.clear()
        val indexedScope = IndexedChatTimelineScope(this, itemOffsets)
        with(indexedScope) {
        if (showAllLoadedCap && !isEmptyConversation) {
            item(key = "history-reached-top", contentType = "history_cap") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Hairline(Modifier.weight(1f))
                    Text("已显示全部对话", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                    Hairline(Modifier.weight(1f))
                }
            }
        }
        if (isEmptyConversation) {
            item(key = "empty-welcome", contentType = "welcome") {
                ChatEmptyConversationWelcome(
                    engine = engine,
                    cwd = cwd,
                    starterPrompts = starterPrompts,
                    onPickStarter = onPickStarter,
                )
            }
        }
        turnBlocks.forEachIndexed { localIdx, block ->
            turnOffsets[block.id] = nextIndex
            val isLastTurn = localIdx == turnBlocks.lastIndex
            val hasPendingPlan = (block.planItems + block.traceItems.filterIsInstance<TimelineItem.Plan>()).any { it.requestFeedback || it.status == com.galiais.agent.engine.ItemStatus.RUNNING }
            val enablePlanActions = (isLastTurn && (inPlanMode || hasPendingPlan)) || hasPendingPlan
            turnBlockItems(
                block = block,
                activeTurnStartedAt = activeTurnStartedAt,
                expandByDefault = expandByDefault,
                cwd = cwd,
                focusText = focusText,
                awaitingApproval = awaitingApproval && block.inProgress,
                editingUserMessageId = editingUserMessageId,
                enablePlanActions = enablePlanActions,
                showExecutionPlanOutput = shouldShowExecutionPlanOutput(
                    isLastTurn = isLastTurn,
                    showLivePlan = showLivePlan,
                    inProgress = block.inProgress,
                    hasFinalMessage = block.finalMessage != null,
                ),
                traceExpanded = (block.id == searchMatch?.turnId && block.traceItems.any { it.id == searchMatch.itemId }) ||
                    (traceChoices[block.id] ?: block.traceExpandedByDefault(expandByDefault)),
                onTraceExpansionChange = onTraceExpansionChange,
                actions = actions,
                expandedContentMaxHeight = expandedContentMaxHeight,
                onTraceFollowChange = onTraceFollowChange,
            )
        }
        anchorTurnOffsetsSink?.value = turnOffsets.toMap()
        item(key = "conversation-end", contentType = "sentinel") {
            val tailDp = with(LocalDensity.current) { dynamicBottomSpacerPx.coerceAtLeast(ChatAnchorSpacerMath.MIN_TAIL_SPACER_PX).toDp() }
            Spacer(Modifier.height(tailDp))
        }
        }
    }
}

/** Counts the items actually emitted by turnBlockItems, without duplicating its layout rules. */
private class IndexedChatTimelineScope(
    private val delegate: LazyListScope,
    private val itemOffsets: MutableMap<Any, Int>,
) : LazyListScope by delegate {
    var nextIndex: Int = 0
        private set

    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        if (key != null) itemOffsets[key] = nextIndex
        delegate.item(key, contentType, content)
        nextIndex++
    }

    override fun items(
        count: Int,
        key: ((Int) -> Any)?,
        contentType: (Int) -> Any?,
        itemContent: @Composable LazyItemScope.(Int) -> Unit,
    ) {
        if (key != null) repeat(count) { index -> itemOffsets[key(index)] = nextIndex + index }
        delegate.items(count, key, contentType, itemContent)
        nextIndex += count
    }
}

private val CLAUDE_BACKGROUNDABLE_TOOLS = setOf("Agent", "Task", "Bash", "BashOutput", "Subagent")

/** 仅在 Claude Code 运行中且当前活跃工具波次存在正在阻塞执行的 Bash / 子代理前景任务时才显示「转入后台 (Ctrl+B)」。 */
internal fun hasBackgroundableClaudeForegroundTask(
    items: List<TimelineItem>,
    running: Boolean,
    backgroundedToolIds: Set<String> = emptySet(),
): Boolean {
    if (!running || items.isEmpty()) return false
    for (idx in items.lastIndex downTo 0) {
        when (val item = items[idx]) {
            is TimelineItem.UserMessage -> break
            // 一旦模型在更晚阶段已继续产出正文或思考，说明此前的工具均已交还控制权（完成或已转后台），不再阻塞前景。
            is TimelineItem.AgentMessage -> if (item.text.isNotBlank() || item.streaming) break
            is TimelineItem.Reasoning -> if (item.summaryText.isNotBlank() || item.streaming) break
            is TimelineItem.CommandRun -> if (item.status == com.galiais.agent.engine.ItemStatus.RUNNING &&
                item.id !in backgroundedToolIds
            ) return true
            is TimelineItem.ToolCall -> if (item.status == com.galiais.agent.engine.ItemStatus.RUNNING &&
                item.name in CLAUDE_BACKGROUNDABLE_TOOLS &&
                item.id !in backgroundedToolIds
            ) return true
            else -> Unit
        }
    }
    return false
}

/** 输入框上方任务上下文快捷胶囊栏（活跃目标、后台任务、预测提示词；排队列表已独立停靠在 ChatQueueAndSteerDock）。 */
@Composable
internal fun ChatComposerShortcutStrip(
    goalState: CodexGoalState?,
    activeClaudeBgCount: Int,
    showClaudeBg: Boolean,
    prediction: String?,
    onOpenGoal: () -> Unit,
    onOpenQueueTasks: () -> Unit,
    onBackgroundClaudeTasks: () -> Unit,
    onApplyPrediction: (String) -> Unit,
) {
    val goal = goalState?.goal
    val hasPred = !prediction.isNullOrBlank()
    if (goal == null && activeClaudeBgCount <= 0 && !showClaudeBg && !hasPred) {
        return
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (goal != null) {
            val preview = goal.objective.take(22).substringBefore('\n')
            CompactActionButton(
                text = "${goalState.label} · $preview", tonal = true, onClick = onOpenGoal,
                modifier = Modifier.testTag("codex-goal-status"),
            )
        }
        if (activeClaudeBgCount > 0) {
            TagPill(
                text = "后台任务 $activeClaudeBgCount",
                fg = G.accent,
                bg = G.accentContainer,
                onClick = onOpenQueueTasks,
            )
        }
        if (showClaudeBg) {
            TagPill(
                text = "转入后台 · Ctrl+B",
                fg = G.accent,
                bg = G.surfaceSubtle,
                onClick = onBackgroundClaudeTasks,
            )
        }
        if (hasPred) {
            val predText = prediction.orEmpty()
            CompactActionButton(
                text = "建议：${predText.take(28)}",
                onClick = { onApplyPrediction(predText) },
            )
        }
    }
}

/** 独立读取 IME 高度的实时计划卡片包装，避免软键盘开合动画每帧触发整个 ChatScreen 重组。 */
@Composable
internal fun LivePlanDockSlot(
    conversationKey: ConversationKey,
    steps: List<com.galiais.agent.engine.PlanStep>,
    explanation: String?,
    focusText: String?,
    running: Boolean,
    awaitingApproval: Boolean,
    maxPlanHeightDp: Float?,
) {
    val density = LocalDensity.current
    val imeBottom = WindowInsets.ime.getBottom(density)
    val compact = awaitingApproval || imeBottom > 0
    androidx.compose.runtime.key(conversationKey) {
        PlanChecklistCard(
            steps = steps,
            explanation = explanation,
            focusText = focusText,
            executing = running && !awaitingApproval,
            awaitingApproval = awaitingApproval,
            compact = compact,
            modifier = Modifier
                .testTag("chat-plan")
                .then(
                    if (maxPlanHeightDp != null) {
                        Modifier
                            .heightIn(max = maxPlanHeightDp.dp)
                            .verticalScroll(rememberScrollState())
                    } else Modifier,
                )
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

/** 平滑且精确地滚动到会话真正底端：远距离先无感跃迁至末尾附近再丝滑落底，避免长回复只停在末项顶部或跨数十轮掉帧。 */
internal suspend fun scrollToTrueBottom(list: androidx.compose.foundation.lazy.LazyListState) {
    val total = list.layoutInfo.totalItemsCount
    if (total <= 0) return
    val end = total - 1
    if (end - list.firstVisibleItemIndex > 8) {
        list.scrollToItem((end - 4).coerceAtLeast(0))
    }
    list.animateScrollToItem(end)
    val info = list.layoutInfo
    val lastVis = info.visibleItemsInfo.lastOrNull()
    if (lastVis != null && lastVis.index == info.totalItemsCount - 1) {
        val visibleEnd = info.viewportEndOffset - info.afterContentPadding
        val overflow = (lastVis.offset + lastVis.size) - visibleEnd
        if (overflow > 1) {
            list.animateScrollBy(overflow.toFloat(), tween(160, easing = FastOutSlowInEasing))
        }
    }
}

/** 支持动态剩余张数上限的系统多图选择器（Android 11+/HyperOS 原生多选相册，旧版自动回退多选文档库）。 */
internal class DynamicPickMultipleImagesContract(
    private val maxItemsProvider: () -> Int,
) : ActivityResultContracts.PickMultipleVisualMedia(DraftAttachmentStore.MAX_IMAGES) {
    override fun createIntent(context: android.content.Context, input: PickVisualMediaRequest): android.content.Intent {
        val intent = super.createIntent(context, input)
        val remaining = maxItemsProvider().coerceIn(2, DraftAttachmentStore.MAX_IMAGES)
        val extraKey = "android.provider.extra.PICK_IMAGES_MAX"
        if (intent.hasExtra(extraKey)) {
            intent.putExtra(extraKey, remaining)
        }
        return intent
    }
}

internal fun mergeDraftAttachmentImages(
    localImages: List<ImageAttachment>,
    savedImages: List<ImageAttachment>,
    baselineImages: List<ImageAttachment>,
    maxImages: Int = DraftAttachmentStore.MAX_IMAGES,
): List<ImageAttachment> {
    val previousIds = baselineImages.mapTo(hashSetOf()) { it.id }
    val localIds = localImages.mapTo(hashSetOf()) { it.id }
    val removedIds = previousIds - localIds
    return (localImages.filter { it.id !in previousIds } + savedImages.filterNot { it.id in removedIds })
        .distinctBy { it.id }
        .take(maxImages.coerceAtLeast(1))
}

internal fun formatMultiImageImportNotice(
    addedCount: Int,
    overflowCount: Int,
    failedCount: Int,
    sizeSkippedCount: Int,
    maxImages: Int = DraftAttachmentStore.MAX_IMAGES,
): String? {
    if (overflowCount == 0 && failedCount == 0 && sizeSkippedCount == 0) return null
    val issues = buildList {
        if (overflowCount > 0) add("超出 $maxImages 张上限已忽略 $overflowCount 张")
        if (sizeSkippedCount > 0) add("超出单条消息总大小上限跳过 $sizeSkippedCount 张")
        if (failedCount > 0) add("$failedCount 张读取失败或单张超过 3 MB")
    }.joinToString("，")
    return if (addedCount > 0) "已添加 $addedCount 张图片 · $issues" else issues
}
