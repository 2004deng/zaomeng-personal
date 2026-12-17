package top.wkbin.zaomeng.feature.chat

import top.wkbin.zaomeng.ui.components.ChatBackgroundImage
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import io.github.suqi8.coui.kmp.basic.Scaffold
import io.github.suqi8.coui.kmp.basic.SnackbarHost
import io.github.suqi8.coui.kmp.basic.SnackbarHostState
import io.github.suqi8.coui.kmp.basic.Surface
import io.github.suqi8.coui.kmp.basic.rememberTopAppBarSearchState
import io.github.suqi8.coui.kmp.basic.topAppBarSearchContent
import io.github.suqi8.coui.kmp.basic.topAppBarSearchResults
import io.github.suqi8.coui.kmp.theme.COUITheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.ChatSearchResultDto
import top.wkbin.zaomeng.data.api.TranscriptItemDto
import top.wkbin.zaomeng.data.preferences.ChatDisplayPreferences
import top.wkbin.zaomeng.feature.chat.transcript.EmotionBadge
import top.wkbin.zaomeng.feature.chat.insights.consistencyInsight
import top.wkbin.zaomeng.platform.PlatformBackHandler
import top.wkbin.zaomeng.platform.rememberClipboardTextWriter
import top.wkbin.zaomeng.platform.rememberPlatformImage
import top.wkbin.zaomeng.ui.graphics.decodeImageBitmap
import top.wkbin.zaomeng.ui.format.toLocalDateTimeDisplay
import top.wkbin.zaomeng.ui.coui.isWideWindow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

internal data class MessageKindOption(
    val value: String,
    val label: String,
)

internal val messageKindOptions = listOf(
    MessageKindOption("dialogue", "对话"),
    MessageKindOption("narration", "旁白"),
    MessageKindOption("plot", "导演"),
    MessageKindOption("fourth_wall", "第四面墙"),
)

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    runId: String,
    sessionId: String,
    onBack: () -> Unit,
    onOpenBranch: (runId: String, sessionId: String) -> Unit,
    onOpenStoryRecap: () -> Unit,
    onSelectSession: (String) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // 用户定制过的文案规则：进入聊天页时取一次，把报错改写成用户喜欢的说法。
    val agent: top.wkbin.zaomeng.data.AgentRepository = org.koin.compose.koinInject()
    val textRules by androidx.compose.runtime.produceState(emptyList<top.wkbin.zaomeng.data.api.TextRuleDto>()) {
        value = runCatching { agent.textRules() }.getOrDefault(emptyList())
    }
    val shownError = textRules.fold(state.error) { text, rule ->
        if (rule.pattern.isBlank()) text else text.replace(rule.pattern, rule.replacement)
    }
    val wideLayout = isWideWindow()
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    var toolsOpen by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var directorOpen by rememberSaveable { mutableStateOf(false) }
    var readingLayoutOverride by rememberSaveable(runId, sessionId) { mutableStateOf<Boolean?>(null) }
    val readingLayout = readingLayoutOverride ?: state.session?.let {
        it.mode == "insert" && it.participants.size == 1
    } ?: false
    val searchState = rememberTopAppBarSearchState(searchOpen)
    val keyboardController = LocalSoftwareKeyboardController.current
    val closeSearch: () -> Unit = {
        searchOpen = false
        viewModel.updateSearchQuery("")
        keyboardController?.hide()
    }

    PlatformBackHandler(enabled = searchOpen) {
        closeSearch()
    }

    LaunchedEffect(runId, sessionId) {
        viewModel.load(runId, sessionId, force = true)
    }
    DisposableEffect(lifecycleOwner, runId, sessionId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    viewModel.refreshPluginActions()
                    viewModel.refreshChatModelSettings()
                }
                Lifecycle.Event.ON_STOP -> viewModel.pauseContinuousObserve()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.pauseContinuousObserve()
        }
    }
    // 错误由页面内的失败状态承载，Snackbar 只显示操作通知。
    LaunchedEffect(state.notice) {
        if (state.notice.isNotBlank()) {
            snackbarHostState.showSnackbar(state.notice)
            viewModel.clearNotice()
        }
    }
    LaunchedEffect(state.navigationSession?.sessionId) {
        state.navigationSession?.let { session ->
            toolsOpen = false
            viewModel.consumeNavigationSession()
            onOpenBranch(session.runId, session.sessionId)
        }
    }
    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            keyboardController?.show()
        }
    }

    val hasChatBackground = state.chatDisplay.backgroundImageUri.isNotBlank()
    val chromeMaskColor = COUITheme.colorScheme.surface.copy(
        alpha = if (hasChatBackground) 0.82f else 1f,
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(COUITheme.colorScheme.surface),
    ) {
        ChatBackgroundImage(
            imageUri = state.chatDisplay.backgroundImageUri,
            opacity = state.chatDisplay.backgroundOpacity,
            blurRadius = state.chatDisplay.backgroundBlurRadius,
        )
        Row(Modifier.fillMaxSize()) {
            if (wideLayout) {
                ChatSessionPane(
                    sessions = state.runSessions,
                    activeSessionId = sessionId,
                    onSelect = onSelectSession,
                )
            }
            Box(Modifier.weight(1f)) {
                Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            Surface(color = chromeMaskColor) {
                if (searchOpen) {
                    ChatSearchTopBar(
                        query = state.searchQuery,
                        onQueryChange = viewModel::updateSearchQuery,
                        onClose = closeSearch,
                    )
                } else {
                    ChatTopBar(
                        session = state.session,
                        refreshing = state.refreshing,
                        refreshEnabled = state.canRefresh,
                        toolsEnabled = state.canUseTools,
                        onBack = onBack,
                        onRefresh = viewModel::refresh,
                        onOpenTools = { toolsOpen = true },
                        onOpenSearch = { searchOpen = true },
                    )
                }
            }
        },
            snackbarHost = { SnackbarHost(state = snackbarHostState) },
        bottomBar = {
            if (state.session != null) {
                Surface(color = chromeMaskColor) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Box(Modifier.widthIn(max = 1000.dp).fillMaxWidth()) {
                            ChatComposer(
                                state = state,
                                avatarBytes = state.avatarBytes,
                                onDraftChange = viewModel::updateDraft,
                                onClearSpeakerOverride = viewModel::clearDraftSpeakerOverride,
                                onMessageKindChange = viewModel::selectMessageKind,
                                onPacingChange = viewModel::selectPacing,
                                onInvokePluginAction = viewModel::invokePluginAction,
                                onOpenDirector = { directorOpen = true },
                                onOpenModelDialog = viewModel::openChatModelDialog,
                                onSend = viewModel::send,
                                onStopGeneration = viewModel::stopGeneration,
                                onToggleContinuousObserve = viewModel::toggleContinuousObserve,
                                onToggleGenerationEnhancer = viewModel::toggleGenerationEnhancer,
                                onRecover = viewModel::recoverPending,
                                onReconcile = viewModel::reconcileUnknownSend,
                                onRetry = viewModel::retryLastSend,
                                onDiscardRetry = viewModel::discardFailedSend,
                            )
                        }
                    }
                }
            }
        },
        ) { innerPadding ->
            when {
                state.loading -> ChatLoading(Modifier.padding(innerPadding))
                state.session == null -> MissingChat(
                    error = shownError,
                    onRetry = viewModel::refresh,
                    modifier = Modifier.padding(innerPadding),
                )

                else -> Box(
                    Modifier
                        .padding(innerPadding)
                        .fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        Modifier
                            .fillMaxHeight()
                            .widthIn(max = 1000.dp)
                            .fillMaxWidth(),
                    ) {
                        if (showInlineError(state)) {
                            ChatErrorBanner(
                                message = shownError,
                                onDismiss = viewModel::clearError,
                            )
                        }
                        val sceneSession = state.session
                        if (!searchOpen && sceneSession != null &&
                            (sceneSession.sceneImageVersion.isNotBlank() ||
                                state.generatingSceneImage ||
                                state.sceneImage != null)
                        ) {
                            SceneImageBanner(
                                bytes = state.sceneImage,
                                generating = state.generatingSceneImage,
                                onRegenerate = viewModel::openSceneImageDialog,
                            )
                        }
                        if (searchOpen) {
                            ChatSearchResults(
                                query = state.searchQuery,
                                searching = state.searching,
                                results = state.searchResults,
                                actionsEnabled = state.canUseTools,
                                onBranch = viewModel::branchFromTurn,
                                modifier = Modifier.weight(1f).topAppBarSearchResults(searchState),
                            )
                        } else {
                            val session = requireNotNull(state.session)
                            val hasConsistencyIssue = session.consistencyMonitor.consistencyInsight()
                                ?.issueCount
                                ?.let { it > 0 } == true
                            if (hasConsistencyIssue) {
                                ChatContextStrip(
                                    session = session,
                                    onOpenTools = { toolsOpen = true },
                                )
                            }
                            Transcript(
                                session = session,
                                avatarBytes = state.avatarBytes,
                                sending = state.sending,
                                modelReasoning = state.modelReasoning.takeIf {
                                    state.chatDisplay.showModelReasoning
                                }.orEmpty(),
                                streamingReplies = state.streamingReplies,
                                pendingUserMessage = state.pendingUserMessage,
                                turnImages = state.turnImages,
                                onRequestTurnImage = viewModel::requestTurnImage,
                                displayPreferences = state.chatDisplay,
                                readingLayout = readingLayout,
                                actionsEnabled = state.canUseTools,
                                includeInnerThoughts = state.includeInnerThoughts,
                                onRegenerate = viewModel::correctLatest,
                                onBranch = viewModel::branchFromTurn,
                                onCorrectFact = viewModel::openFactCorrection,
                                onPendingRetry = viewModel::retryLastSend,
                                onPendingEdit = viewModel::editFailedSend,
                                 onPendingDelete = viewModel::discardFailedSend,
                                onPendingReconcile = viewModel::reconcileUnknownSend,
                                onPendingRecover = viewModel::recoverPending,
                                loadingEarlier = state.loadingEarlier,
                                hasMoreHistory = session.transcriptCount > session.transcript.size,
                                onLoadEarlier = viewModel::loadEarlierMessages,
                                onLoadImportedSwipes = { index, offset ->
                                    viewModel.listImportedSwipes(session.runId, session.sessionId, index, offset)
                                },
                                onBranchImportedSwipe = viewModel::branchFromImportedSwipe,
                                modifier = Modifier.weight(1f).topAppBarSearchContent(searchState),
                            )
                        }
                    }
                }
            }

        if (toolsOpen && state.session != null) {
            ChatToolsSheet(
                state = state,
                readingLayout = readingLayout,
                onToggleReadingLayout = {
                    readingLayoutOverride = !readingLayout
                    toolsOpen = false
                },
                onTogglePromptCapture = {
                    viewModel.togglePromptCapture()
                    toolsOpen = false
                },
                onDismiss = { toolsOpen = false },
                onDirector = viewModel::requestDirectorOptions,
                onCorrectLatest = viewModel::correctLatest,
                onDeepReviewLatest = viewModel::deepReviewLatest,
                onBranchTurn = viewModel::branchFromTurn,
                onBranchScene = viewModel::branchFromScene,
                onUpdateBranchMeta = viewModel::updateBranchMeta,
                onUpdateAuthorNote = viewModel::updateAuthorNote,
                onToggleMainlineEvent = viewModel::setMainlineEventLocked,
                onOpenExistingBranch = { branchSessionId ->
                    toolsOpen = false
                    onOpenBranch(runId, branchSessionId)
                },
                onLoadScenes = viewModel::loadSceneCards,
                onRecommendScene = viewModel::recommendNextScene,
                onSwitchScene = viewModel::switchScene,
                onSetImagePolicy = viewModel::setImagePolicy,
                onRegenerateSceneImage = {
                    toolsOpen = false
                    viewModel.openSceneImageDialog()
                },
                onSaveMemory = viewModel::saveMemory,
                onDeleteMemory = viewModel::deleteMemory,
                onUpdateAutomaticMemoryStatus = viewModel::updateAutomaticMemoryStatus,
                onMergeDuplicateMemories = viewModel::mergeDuplicateMemories,
                onRelationLock = viewModel::setRelationLock,
                onOpenStoryRecap = onOpenStoryRecap,
                onOpenFactCorrections = { toolsOpen = false; viewModel.showFactCorrections() },
            )
        }

        if (state.sceneImageDialogVisible) {
            SceneImageDialog(
                state = state,
                onPromptChange = viewModel::updateSceneImagePrompt,
                onModelChange = viewModel::updateSceneImageModel,
                onLoadModels = viewModel::loadSceneImageModels,
                onDismiss = viewModel::dismissSceneImageDialog,
                onConfirm = viewModel::generateSceneImage,
            )
        }

        if (state.chatModelDialogVisible) {
            ChatModelDialog(
                state = state,
                onDraftChange = viewModel::updateChatModelDraft,
                onSelectProfile = viewModel::selectChatModelProfile,
                onDiscoverModels = viewModel::discoverChatModels,
                onSelectModel = viewModel::saveChatModel,
                onDismiss = viewModel::dismissChatModelDialog,
            )
        }

        state.factCorrectionDraft?.let { draft ->
            FactCorrectionEditor(
                draft = draft,
                onTextChange = viewModel::updateFactCorrectionText,
                onScopeChange = viewModel::updateFactCorrectionScope,
                onToggleCandidate = viewModel::toggleFactCorrectionCandidate,
                onRetryPreview = viewModel::retryFactCorrectionPreview,
                onSave = viewModel::saveFactCorrection,
                onDismiss = viewModel::dismissFactCorrection,
            )
        }
        if (state.factCorrectionsVisible) {
            FactCorrectionsDialog(state, viewModel::refreshFactCorrections, viewModel::undoFactCorrection, viewModel::dismissFactCorrections)
        }

        if (state.toolOptions.isNotEmpty()) {
            ChatToolOptionsDialog(
                title = state.toolOptionsTitle,
                options = state.toolOptions,
                enabled = state.canUseTools,
                onChoose = viewModel::chooseToolOption,
                onDismiss = viewModel::dismissToolOptions,
            )
        }

        if (directorOpen) {
            DirectorDialog(
                enabled = state.canUseTools,
                onDismiss = { directorOpen = false },
                onGenerate = { goal, action ->
                    directorOpen = false
                    viewModel.requestDirectorOptions(goal, action)
                },
            )
        }
        }
            }
        }
    }
}
