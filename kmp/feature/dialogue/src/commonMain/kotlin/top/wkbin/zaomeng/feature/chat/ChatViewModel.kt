package top.wkbin.zaomeng.feature.chat

import top.wkbin.zaomeng.data.api.AuthorNoteDto

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import top.wkbin.zaomeng.data.ReusableCardKind
import top.wkbin.zaomeng.data.ApiRequestException
import top.wkbin.zaomeng.data.CardRepository
import top.wkbin.zaomeng.data.DialogueRepository
import top.wkbin.zaomeng.data.ImageRepository
import top.wkbin.zaomeng.data.ModelSettingsRepository
import top.wkbin.zaomeng.data.PluginRepository
import top.wkbin.zaomeng.data.SessionRepository
import top.wkbin.zaomeng.data.api.DialogueMemoryDto
import top.wkbin.zaomeng.data.api.MemoryQualityReportDto
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.DialogueStreamEvent
import top.wkbin.zaomeng.data.api.ChatSearchResultDto
import top.wkbin.zaomeng.data.api.ImageModelOptionDto
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.ReusableCardDto
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import top.wkbin.zaomeng.data.api.modelTitleFor
import top.wkbin.zaomeng.data.api.normalizedReasoningEffort
import top.wkbin.zaomeng.data.api.TranscriptItemDto
import top.wkbin.zaomeng.data.preferences.AppPreferencesRepository
import top.wkbin.zaomeng.data.preferences.ChatComposerDraft
import top.wkbin.zaomeng.data.preferences.ChatDisplayPreferences
import top.wkbin.zaomeng.domain.chat.LoadChatSessionUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource
import top.wkbin.zaomeng.client.platform.clientRandomUuid

class ChatViewModel(
    private val dialogue: DialogueRepository,
    private val sessions: SessionRepository,
    private val plugins: PluginRepository,
    private val cards: CardRepository,
    private val preferencesRepository: AppPreferencesRepository,
    private val loadChatSession: LoadChatSessionUseCase,
    private val images: ImageRepository? = null,
    private val modelSettings: ModelSettingsRepository? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()

    suspend fun listImportedSwipes(runId: String, sessionId: String, messageIndex: String, offset: Int) =
        sessions.listImportedSwipes(runId, sessionId, messageIndex, offset)
    private val toolsDelegate = ChatToolsDelegate(
        dialogue = dialogue,
        sessions = sessions,
        plugins = plugins,
        cardsRepository = cards,
        scope = viewModelScope,
        currentState = { state.value },
        updateState = { transform -> mutableState.update(transform) },
    )
    private val streamEngine = ChatStreamEngine(
        pendingSends = preferencesRepository,
        dialogue = dialogue,
        sessions = sessions,
        scope = viewModelScope,
        currentState = { state.value },
        updateState = { transform -> mutableState.update(transform) },
    )
    private val continuousObserveController = ContinuousObserveController(
        scope = viewModelScope,
        streamEngine = streamEngine,
        currentState = { state.value },
        updateState = { transform -> mutableState.update(transform) },
    )

    private val factCorrectionsDelegate = ChatFactCorrectionsDelegate(
        dialogue = dialogue,
        scope = viewModelScope,
        currentState = { state.value },
        updateState = { transform -> mutableState.update(transform) },
    )
    fun openFactCorrection(source: TranscriptItemDto) = factCorrectionsDelegate.open(source)
    fun retryFactCorrectionPreview() = factCorrectionsDelegate.preview()
    fun updateFactCorrectionText(text: String) = factCorrectionsDelegate.changeText(text)
    fun updateFactCorrectionScope(scope: String) = factCorrectionsDelegate.changeScope(scope)
    fun toggleFactCorrectionCandidate(key: String) = factCorrectionsDelegate.toggleCandidate(key)
    fun saveFactCorrection() = factCorrectionsDelegate.save()
    fun dismissFactCorrection() = factCorrectionsDelegate.dismissDraft()
    fun showFactCorrections() = factCorrectionsDelegate.showHistory()
    fun refreshFactCorrections() = factCorrectionsDelegate.refreshHistory()
    fun dismissFactCorrections() = factCorrectionsDelegate.dismissHistory()
    fun undoFactCorrection(id: String) = factCorrectionsDelegate.undo(id)

    private var loadJob: Job? = null
    private var pluginActionsJob: Job? = null
    private var loadRequestId = 0L
    private var earlierRequestId = 0L
    private var searchJob: Job? = null
    private var recoveryJob: Job? = null
    private var nextRecoveryRequestId = 0L
    private var sceneImageJob: Job? = null
    private var turnImagePollJob: Job? = null
    private var chatModelDiscoveryRequestId = 0L

    init {
        streamEngine.onTurnCommitted = { runId, sessionId, turnId ->
            handleTurnCommitted(runId, sessionId, turnId)
        }
        viewModelScope.launch {
            preferencesRepository.chatDisplayPreferences.collect { preferences ->
                mutableState.update { it.copy(chatDisplay = preferences) }
            }
        }
        viewModelScope.launch {
            mutableState
                .map { current ->
                    if (
                        current.session == null || current.loading || current.refreshing ||
                        current.draftPersistencePaused
                    ) {
                        null
                    } else {
                        Triple(
                            current.runId,
                            current.sessionId,
                            ChatComposerDraft(
                                text = current.draft,
                                messageKind = current.messageKind,
                                pacing = current.pacing,
                                speakerOverride = current.draftSpeakerOverride,
                            ),
                        )
                    }
                }
                .distinctUntilChanged()
                .collectLatest { request ->
                    if (request == null) return@collectLatest
                    delay(CHAT_DRAFT_SAVE_DEBOUNCE_MS)
                    try {
                        preferencesRepository.saveChatComposerDraft(request.first, request.second, request.third)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        mutableState.update { current ->
                            if (
                                current.runId == request.first && current.sessionId == request.second &&
                                current.draft == request.third.text && current.messageKind == request.third.messageKind &&
                                current.pacing == request.third.pacing && current.draftSpeakerOverride == request.third.speakerOverride
                            ) {
                                current.copy(error = error.readableMessage("聊天草稿暂未保存。"))
                            } else {
                                current
                            }
                        }
                    }
                }
        }
    }

    fun load(runId: String, sessionId: String, force: Boolean = false) {
        val normalizedRunId = runId.trim()
        val normalizedSessionId = sessionId.trim()
        val current = state.value
        if (
            !force &&
            !current.loading &&
            current.runId == normalizedRunId &&
            current.sessionId == normalizedSessionId
        ) {
            return
        }
        if (normalizedRunId.isBlank() || normalizedSessionId.isBlank()) {
            cancelLoadRequest()
            cancelToolRequest()
            streamEngine.cancel()
            stopContinuousObserve()
            searchJob?.cancel()
            cancelRecoveryRequest()
            mutableState.value = ChatUiState(
                runId = normalizedRunId,
                sessionId = normalizedSessionId,
                loading = false,
                chatDisplay = current.chatDisplay,
                error = "会话地址不完整，无法打开聊天。",
            )
            return
        }

        cancelLoadRequest()
        cancelToolRequest()
        val targetChanged = current.runId != normalizedRunId ||
            current.sessionId != normalizedSessionId
        val restoreComposerDraft = targetChanged || current.session == null
        if (targetChanged || force) {
            streamEngine.cancel()
            stopContinuousObserve()
            searchJob?.cancel()
            cancelRecoveryRequest()
            turnImagePollJob?.cancel()
            sceneImageJob?.cancel()
        }
        val requestId = ++loadRequestId
        // 刷新会换掉整段 transcript，任何在途的"更早消息"分页结果都必须作废。
        earlierRequestId += 1
        mutableState.update {
            if (targetChanged) {
                ChatUiState(
                    runId = normalizedRunId,
                    sessionId = normalizedSessionId,
                    loading = true,
                    chatDisplay = current.chatDisplay,
                )
            } else {
                it.copy(
                    loading = it.session == null,
                    refreshing = it.session != null,
                    // 刷新已作废旧分页请求；旧结果回填会被 requestId 守卫丢弃，
                    // 因此必须在这里复位标志，否则 loadingEarlier 永久为 true 锁死输入。
                    loadingEarlier = false,
                    toolBusy = "",
                    modelReasoning = "",
                    error = "",
                )
            }
        }
        loadJob = viewModelScope.launch {
            try {
                val loaded = loadChatSession(
                    runId = normalizedRunId,
                    sessionId = normalizedSessionId,
                    transcriptPageSize = INITIAL_TRANSCRIPT_PAGE,
                )
                val session = loaded.session
                // 记录真正打开过的会话，供“恢复上次浏览位置”在下次启动时使用。
                try {
                    preferencesRepository.rememberSession(normalizedRunId, normalizedSessionId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // 偏好写入失败不应阻断聊天加载。
                }
                val plugins = loadChatPlugins()
                val retained = preferencesRepository.getPendingChatSend(normalizedRunId, normalizedSessionId)
                val savedComposerDraft = if (restoreComposerDraft) {
                    preferencesRepository.getChatComposerDraft(normalizedRunId, normalizedSessionId)
                } else {
                    null
                }
                updateLoadState(requestId, normalizedRunId, normalizedSessionId) {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        session = session,
                        draft = if (restoreComposerDraft) savedComposerDraft?.text.orEmpty() else it.draft,
                        draftSpeakerOverride = if (restoreComposerDraft) {
                            savedComposerDraft?.speakerOverride.orEmpty()
                        } else {
                            it.draftSpeakerOverride
                        },
                        messageKind = if (restoreComposerDraft) {
                            savedComposerDraft?.messageKind ?: it.messageKind
                        } else {
                            it.messageKind
                        },
                        pacing = if (restoreComposerDraft) savedComposerDraft?.pacing ?: it.pacing else it.pacing,
                        draftPersistencePaused = false,
                        retainedSend = retained,
                        failedOperationId = retained?.operationId ?: it.failedOperationId,
                        failedMessage = retained?.message ?: it.failedMessage,
                        failedMessageKind = retained?.messageKind ?: it.failedMessageKind,
                        failedSpeakerOverride = retained?.speakerOverride ?: it.failedSpeakerOverride,
                        sendOutcomeUnknown = retained != null || it.sendOutcomeUnknown,
                        pendingUserMessage = retained?.let { send -> PendingUserMessage(
                            send.operationId, send.message, send.messageKind, send.speakerOverride,
                            PendingUserMessageStatus.OutcomeUnknown, "已保留上次发送，正在核对结果",
                        ) } ?: it.pendingUserMessage,
                        earlierNextOffset = session.transcript.size.takeIf { it < session.transcriptCount },
                        runSessions = loaded.runSessions,
                        avatarBytes = loaded.avatarBytes,
                        pluginActions = plugins.actions,
                        generationEnhancers = plugins.enhancers,
                        memoryQuality = loaded.memoryQuality,
                        includeInnerThoughts = plugins.enhancers.any { enhancer ->
                            enhancer.stateKey == INNER_THOUGHTS_ENHANCER_KEY &&
                                enhancer.isActive(session)
                        },
                        error = "",
                    )
                }
                syncSceneImage(normalizedRunId, normalizedSessionId, session)
                if (retained != null) reconcileUnknownSend()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateLoadState(requestId, normalizedRunId, normalizedSessionId) {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        error = error.readableMessage("会话加载失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    /** 向上加载更早的历史消息（本地 transcript 只保留尾部 + 增量，历史按需取页）。 */
    fun loadEarlierMessages() {
        val snapshot = state.value
        val session = snapshot.session ?: return
        if (
            snapshot.loadingEarlier ||
            snapshot.loading ||
            snapshot.refreshing ||
            snapshot.sending ||
            snapshot.recovering ||
            snapshot.sendOutcomeUnknown
        ) {
            return
        }
        val loaded = session.transcript.size
        val total = session.transcriptCount
        if (loaded >= total) return
        // desc offset 是已经跳过的最新条目数；首屏和后续页都使用服务端游标。
        val offset = resolveEarlierOffset(snapshot.earlierNextOffset, loaded)
        val expectedRevision = session.revision
        val requestId = ++earlierRequestId
        mutableState.update { it.copy(loadingEarlier = true, error = "") }
        viewModelScope.launch {
            try {
                val page = sessions.listSessionMessages(
                    snapshot.runId,
                    snapshot.sessionId,
                    offset = offset,
                    limit = EARLIER_TRANSCRIPT_PAGE,
                    order = "desc",
                    expectedRevision = expectedRevision,
                )
                var stale = false
                mutableState.update { current ->
                    if (earlierRequestId != requestId) return@update current
                    if (current.runId != snapshot.runId || current.sessionId != snapshot.sessionId) {
                        return@update current
                    }
                    val currentSession = current.session ?: return@update current
                    if (currentSession.revision != page.revision) {
                        stale = true
                        return@update current.copy(loadingEarlier = false)
                    }
                    val merged = mergeEarlierTranscript(
                        base = currentSession.transcript,
                        earlier = page.items.asReversed(),
                    )
                    current.copy(
                        session = currentSession.copy(
                            transcript = merged,
                            transcriptCount = page.total,
                            revision = page.revision,
                        ),
                        earlierNextOffset = page.nextOffset,
                        loadingEarlier = false,
                        error = "",
                    )
                }
                if (stale) load(snapshot.runId, snapshot.sessionId, force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (error is ApiRequestException && error.statusCode == 409) {
                    load(snapshot.runId, snapshot.sessionId, force = true)
                    return@launch
                }
                mutableState.update { current ->
                    if (earlierRequestId != requestId) current
                    else current.copy(
                        loadingEarlier = false,
                        error = error.readableMessage("更早消息加载失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    private suspend fun loadChatPlugins(): LoadedChatPlugins {
        return try {
            val plugins = plugins.listPlugins()
                .filter { plugin -> plugin.executable && plugin.enabled && plugin.status == "enabled" }
            val actions = plugins.asSequence()
                .flatMap { plugin ->
                    plugin.contributes.chatActions.asSequence()
                        .filter { action -> action.placement == "composer" }
                        .map { action ->
                            ChatPluginAction(
                                pluginId = plugin.id,
                                pluginName = plugin.name,
                                actionId = action.id,
                                title = action.title,
                                icon = action.icon,
                            )
                        }
                }
                .plus(
                    plugins.asSequence().flatMap { plugin ->
                        plugin.contributes.temporaryNpcGenerators.asSequence().map { generator ->
                            ChatPluginAction(
                                pluginId = plugin.id,
                                pluginName = plugin.name,
                                actionId = generator.id,
                                title = generator.title,
                                icon = generator.icon,
                                contribution = "temporary_npc_generator",
                            )
                        }
                    }
                )
                .filter { action -> action.pluginId.isNotBlank() && action.actionId.isNotBlank() }
                .toList()
            val enhancers = plugins.asSequence()
                .flatMap { plugin ->
                    plugin.contributes.generationEnhancers.asSequence().map { enhancer ->
                        ChatGenerationEnhancer(
                            pluginId = plugin.id,
                            pluginName = plugin.name,
                            enhancerId = enhancer.id,
                            title = enhancer.title,
                            description = enhancer.description,
                            icon = enhancer.icon,
                            defaultActive = enhancer.defaultActive,
                        )
                    }
                }
                .filter { enhancer ->
                    enhancer.pluginId.isNotBlank() && enhancer.enhancerId.isNotBlank()
                }
                .toList()
            LoadedChatPlugins(actions = actions, enhancers = enhancers)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            LoadedChatPlugins()
        }
    }

    fun refreshPluginActions() {
        pluginActionsJob?.cancel()
        pluginActionsJob = viewModelScope.launch {
            try {
                val plugins = loadChatPlugins()
                mutableState.update { current ->
                    current.copy(
                        pluginActions = plugins.actions,
                        generationEnhancers = plugins.enhancers,
                        includeInnerThoughts = plugins.enhancers.any { enhancer ->
                            enhancer.stateKey == INNER_THOUGHTS_ENHANCER_KEY &&
                                enhancer.isActive(current.session)
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Plugin availability should not prevent an existing chat from opening.
            }
        }
    }

    fun refresh() {
        val current = state.value
        if (current.canRefresh) {
            if (current.sendOutcomeUnknown) {
                reconcileUnknownSend()
            } else {
                load(current.runId, current.sessionId, force = true)
            }
        }
    }

    fun updateDraft(value: String) {
        if (!state.value.canEditDraft) return
        mutableState.update {
            it.copy(
                draft = value,
                draftSpeakerOverride = if (value.isBlank()) "" else it.draftSpeakerOverride,
                error = "",
                notice = "",
            )
        }
    }

    fun clearDraftSpeakerOverride() {
        if (!state.value.canEditDraft) return
        mutableState.update {
            it.copy(
                draftSpeakerOverride = "",
                notice = "已取消人物代发，将恢复为当前受控人物发送。",
            )
        }
    }

    fun updateSearchQuery(value: String) {
        val query = value.take(120)
        val snapshot = state.value
        searchJob?.cancel()
        mutableState.update {
            it.copy(
                searchQuery = query,
                searching = query.isNotBlank(),
                searchResults = if (query.isBlank()) emptyList() else it.searchResults,
            )
        }
        if (query.isBlank() || snapshot.runId.isBlank() || snapshot.sessionId.isBlank()) return
        searchJob = viewModelScope.launch {
            delay(250)
            try {
                val results = dialogue.searchSession(snapshot.runId, snapshot.sessionId, query)
                if (state.value.searchQuery == query) {
                    mutableState.update { it.copy(searching = false, searchResults = results) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (state.value.searchQuery == query) {
                    val fallback = snapshot.session?.transcript.orEmpty()
                        .filter { item ->
                            item.message.contains(query, ignoreCase = true) ||
                                item.speaker.contains(query, ignoreCase = true)
                        }
                        .map { item ->
                            ChatSearchResultDto(
                                speaker = item.speaker,
                                message = item.message,
                                role = item.role,
                                turnId = item.turnId,
                                timestamp = item.timestamp,
                            )
                        }
                    mutableState.update {
                        it.copy(
                            searching = false,
                            searchResults = fallback,
                            error = if (fallback.isEmpty()) {
                                error.readableMessage("聊天记录搜索失败，请稍后重试。")
                            } else {
                                ""
                            },
                        )
                    }
                }
            }
        }
    }

    fun selectMessageKind(kind: String) {
        val current = state.value
        if (
            kind !in messageKinds || !current.canEditDraft ||
            current.toolBusy.isNotBlank()
        ) return
        mutableState.update { it.copy(messageKind = kind, error = "") }
    }

    fun selectPacing(pacing: String) {
        val current = state.value
        if (
            pacing !in pacingOptions || !current.canEditDraft ||
            current.toolBusy.isNotBlank()
        ) return
        mutableState.update { it.copy(pacing = pacing, error = "") }
    }

    fun toggleGenerationEnhancer(enhancer: ChatGenerationEnhancer) {
        toolsDelegate.toggleGenerationEnhancer(enhancer)
    }

    fun togglePromptCapture() {
        mutableState.update { current ->
            if (current.canUseTools) current.copy(captureNextPrompt = !current.captureNextPrompt) else current
        }
    }

    fun send() {
        val snapshot = state.value
        if (
            snapshot.loading || snapshot.refreshing || snapshot.sending || snapshot.recovering ||
            snapshot.toolBusy.isNotBlank() || snapshot.continuousObserveEnabled
        ) return
        if (snapshot.sendOutcomeUnknown) {
            mutableState.update { it.copy(error = "先核对上一次发送结果，再继续聊天。") }
            return
        }
        if (snapshot.failedOperationId.isNotBlank()) {
            mutableState.update { it.copy(error = "请先重新发送、编辑或删除上一条失败消息。") }
            return
        }
        val message = snapshot.draft.trim()
        if (message.isBlank()) {
            mutableState.update { it.copy(error = "先写点什么，再把这一句送进故事。") }
            return
        }
        if (snapshot.session?.status != "ready") {
            mutableState.update {
                it.copy(error = "当前会话还有一轮待处理，请刷新后再发送。")
            }
            return
        }

        streamEngine.start(
            snapshot = snapshot,
            message = message,
            messageKind = snapshot.messageKind,
            speakerOverride = snapshot.draftSpeakerOverride,
            operationId = clientRandomUuid(),
        )
    }

    fun stopGeneration() {
        val snapshot = state.value
        if (!snapshot.sending || snapshot.failedOperationId.isBlank()) return
        val unpersistedSend = snapshot.draftPersistencePaused
        cancelRecoveryRequest()
        streamEngine.cancel()
        if (unpersistedSend) {
            // 发送协程可能在 outbox 落盘前就被取消：这里补写，保证这条消息仍是可重试的持久记录。
            snapshot.retainedSend?.let { retained ->
                viewModelScope.launch {
                    try {
                        preferencesRepository.savePendingChatSend(retained)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // 界面仍保留这条待处理消息；写盘失败时由发送失败路径提示。
                    }
                }
            }
        }
        mutableState.update { current ->
            if (
                current.runId != snapshot.runId || current.sessionId != snapshot.sessionId ||
                current.failedOperationId != snapshot.failedOperationId || !current.sending
            ) {
                current
            } else {
                current.copy(
                    sending = false,
                    sendOutcomeUnknown = true,
                    draftPersistencePaused = false,
                    modelReasoning = "",
                    streamingReplies = emptyList(),
                    pendingUserMessage = current.pendingUserMessage?.copy(
                        status = PendingUserMessageStatus.OutcomeUnknown,
                        statusText = "已停止接收，正在核对本轮结果",
                        retryable = false,
                    ),
                    notice = "已停止接收回复，正在核对本轮结果。",
                    error = "",
                )
            }
        }
        reconcileUnknownSend()
    }

    fun toggleContinuousObserve() = continuousObserveController.toggle()

    fun pauseContinuousObserve() = continuousObserveController.pause()

    private fun stopContinuousObserve(notice: String? = null) =
        continuousObserveController.stop(notice)

    fun retryLastSend() {
        val snapshot = state.value
        val pending = snapshot.pendingUserMessage
        if (
            snapshot.failedOperationId.isBlank() || snapshot.failedMessage.isBlank() ||
            snapshot.loading || snapshot.refreshing || snapshot.sending || snapshot.recovering || snapshot.sendOutcomeUnknown ||
            snapshot.toolBusy.isNotBlank() || snapshot.session?.status != "ready" ||
            pending?.status != PendingUserMessageStatus.Failed || !pending.retryable
        ) return
        streamEngine.start(
            snapshot = snapshot,
            message = snapshot.failedMessage,
            messageKind = snapshot.failedMessageKind,
            speakerOverride = snapshot.failedSpeakerOverride,
            operationId = snapshot.failedOperationId,
        )
    }

    fun editFailedSend() = resolveFailedSend(edit = true)

    fun discardFailedSend() = resolveFailedSend(edit = false)

    private fun resolveFailedSend(edit: Boolean) {
        val snapshot = state.value
        if (snapshot.loading || snapshot.refreshing || snapshot.sending || snapshot.recovering ||
            snapshot.sendOutcomeUnknown || snapshot.failedOperationId.isBlank() ||
            snapshot.pendingUserMessage?.status != PendingUserMessageStatus.Failed ||
            snapshot.session?.status != "ready"
        ) return
        mutableState.update { it.copy(recovering = true) }
        viewModelScope.launch {
            try {
                preferencesRepository.removePendingChatSend(snapshot.runId, snapshot.sessionId, snapshot.failedOperationId)
                mutableState.update { current ->
                    if (current.runId != snapshot.runId || current.sessionId != snapshot.sessionId ||
                        current.failedOperationId != snapshot.failedOperationId) current
                    else {
                        // 生成期间可能已经写下一条草稿；编辑失败消息时不能把它覆盖掉。
                        val preservedNextMessage = current.draft.takeIf(String::isNotBlank)
                        val restoredDraft = when {
                            !edit -> current.draft
                            preservedNextMessage == null -> snapshot.failedMessage
                            else -> snapshot.failedMessage + "\n\n" + preservedNextMessage
                        }
                        current.copy(
                            recovering = false,
                            draftPersistencePaused = false,
                            failedOperationId = "",
                            failedMessage = "",
                            retainedSend = null, sendBaselineTranscript = null, pendingUserMessage = null,
                            draft = restoredDraft,
                            draftSpeakerOverride = if (edit) snapshot.failedSpeakerOverride else current.draftSpeakerOverride,
                            messageKind = if (edit) snapshot.failedMessageKind else current.messageKind,
                            error = "",
                            notice = when {
                                !edit -> "已删除这条未发送的消息。"
                                preservedNextMessage == null -> "已保留输入，可以修改后重新发送。"
                                else -> "已把失败内容放回输入框，并保留了你写下的下一条。"
                            },
                        )
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                mutableState.update { current ->
                    if (current.runId == snapshot.runId && current.sessionId == snapshot.sessionId)
                        current.copy(recovering = false, error = "未能处理失败消息，内容已保留：${error.message}")
                    else current
                }
            }
        }
    }

    fun recoverPending() {
        val snapshot = state.value
        if (
            snapshot.loading ||
            snapshot.sending ||
            snapshot.recovering ||
            snapshot.session == null ||
            snapshot.session.status == "ready"
        ) {
            return
        }

        cancelLoadRequest()
        cancelRecoveryRequest()
        val requestId = ++nextRecoveryRequestId
        recoveryJob = viewModelScope.launch {
            updateRecoveryState(requestId, snapshot) {
                it.copy(refreshing = false, recovering = true, error = "")
            }
            try {
                val recovered = sessions.recoverSession(
                    snapshot.runId,
                    snapshot.sessionId,
                    force = true,
                )
                if (snapshot.retainedSend != null) {
                    updateRecoveryState(requestId, snapshot) { it.copy(
                        recovering = false,
                        session = recovered.copy(transcript = recovered.transcript.ifEmpty { it.session?.transcript.orEmpty() }),
                        sendOutcomeUnknown = true,
                        pendingUserMessage = it.pendingUserMessage?.copy(status = PendingUserMessageStatus.OutcomeUnknown),
                    ) }
                    reconcileUnknownSend()
                    return@launch
                }
                val baseline = snapshot.sendBaselineTranscript ?: snapshot.session?.transcript.orEmpty()
                val baselineCount = snapshot.session.transcriptCount
                val committedAppend = if (snapshot.sendBaselineTranscript != null) {
                    // recover 返回全量 transcript：以权威 count（发送前）判断是否新增
                    if (recovered.status == "ready" && recovered.transcript.size > baselineCount) {
                        committedAppend(baselineCount, recovered.transcript)
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                val responseWasCommitted = committedAppend.isNotEmpty()
                val resolved = recovered.status == "ready"
                if (responseWasCommitted) preferencesRepository.removePendingChatSend(snapshot.runId, snapshot.sessionId, snapshot.failedOperationId)
                updateRecoveryState(requestId, snapshot) {
                    it.copy(
                        recovering = false,
                        session = recovered.copy(
                            transcript = if (recovered.transcript.isNotEmpty()) {
                                recovered.transcript
                            } else {
                                mergeTranscript(baseline, committedAppend)
                            },
                            transcriptCount = recovered.transcriptCount,
                        ),
                        draftPersistencePaused = false,
                        sendOutcomeUnknown = snapshot.sendOutcomeUnknown && !resolved,
                        sendBaselineTranscript = if (resolved) null else it.sendBaselineTranscript,
                        // 未提交时保留失败操作标识：气泡已经显示为"可重试"，
                        // 清空它会让重试/编辑按钮点击后静默无反应。
                        failedOperationId = if (resolved && responseWasCommitted) "" else it.failedOperationId,
                        retainedSend = if (resolved && responseWasCommitted) null else it.retainedSend,
                        failedMessage = if (resolved && responseWasCommitted) "" else it.failedMessage,
                        failedSpeakerOverride = if (resolved && responseWasCommitted) "" else it.failedSpeakerOverride,
                        pendingUserMessage = when {
                            responseWasCommitted -> null
                            resolved -> it.pendingUserMessage?.copy(
                                status = PendingUserMessageStatus.Failed,
                                statusText = "本地未发现回复，可安全重试",
                                retryable = true,
                            )
                            else -> it.pendingUserMessage
                        },
                        error = if (responseWasCommitted) {
                            "已从本地恢复上一次发送的回复。"
                        } else {
                            ""
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateRecoveryState(requestId, snapshot) {
                    it.copy(
                        recovering = false,
                        error = error.readableMessage("会话恢复失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    fun reconcileUnknownSend() {
        val snapshot = state.value
        if (
            !snapshot.sendOutcomeUnknown ||
            snapshot.loading ||
            snapshot.sending ||
            snapshot.recovering
        ) {
            return
        }

        cancelLoadRequest()
        cancelRecoveryRequest()
        val requestId = ++nextRecoveryRequestId
        recoveryJob = viewModelScope.launch {
            updateRecoveryState(requestId, snapshot) {
                it.copy(refreshing = false, recovering = true, error = "")
            }
            try {
                val operation = if (snapshot.failedOperationId.isNotBlank()) {
                    try {
                        sessions.getSessionOperation(
                            snapshot.runId,
                            snapshot.sessionId,
                            snapshot.failedOperationId,
                        )
                    } catch (error: ApiRequestException) {
                        if (error.statusCode == 404) null else throw error
                    }
                } else {
                    null
                }
                val baseline = snapshot.sendBaselineTranscript ?: snapshot.session?.transcript.orEmpty()
                if (operation?.status == "completed" && operation.session != null) {
                    val completedSession = requireNotNull(operation.session)
                    val baseMismatch = operation.baseRevision != 0L &&
                        operation.baseRevision != snapshot.session?.revision
                    val needsResync = baseMismatch ||
                        operation.committedRevision?.let { it != completedSession.revision } == true
                    val restored = if (needsResync) {
                        val tail = sessions.listSessionMessages(
                            snapshot.runId,
                            snapshot.sessionId,
                            offset = 0,
                            limit = baseline.size.coerceIn(100, 500),
                            order = "desc",
                            expectedRevision = completedSession.revision,
                        )
                        completedSession.copy(
                            transcript = tail.items.asReversed(),
                            transcriptCount = tail.total,
                            revision = tail.revision,
                        )
                    } else {
                        completedSession.copy(
                            transcript = mergeTranscript(baseline, operation.appendedTranscript),
                            transcriptCount = operation.transcriptCount,
                        )
                    }
                    preferencesRepository.removePendingChatSend(snapshot.runId, snapshot.sessionId, snapshot.failedOperationId)
                    updateRecoveryState(requestId, snapshot) {
                        it.copy(
                            recovering = false,
                            session = restored,
                            earlierNextOffset = restored.transcript.size.takeIf { size -> size < restored.transcriptCount },
                            draftPersistencePaused = false,
                            sendOutcomeUnknown = false,
                            sendBaselineTranscript = null,
                            failedOperationId = "",
                            retainedSend = null,
                            failedMessage = "",
                            failedSpeakerOverride = "",
                            pendingUserMessage = null,
                            error = "已从本地恢复上一次发送的回复。",
                        )
                    }
                    return@launch
                }
                if (operation?.status == "failed") {
                    val refreshed = sessions.getSession(snapshot.runId, snapshot.sessionId, includeTranscript = false)
                    val baseMismatch = operation.baseRevision != 0L &&
                        operation.baseRevision != snapshot.session?.revision
                    val restored = if (baseMismatch) {
                        val tail = sessions.listSessionMessages(
                            snapshot.runId,
                            snapshot.sessionId,
                            offset = 0,
                            limit = baseline.size.coerceIn(100, 500),
                            order = "desc",
                            expectedRevision = refreshed.revision,
                        )
                        refreshed.copy(
                            transcript = tail.items.asReversed(),
                            transcriptCount = tail.total,
                            revision = tail.revision,
                        )
                    } else {
                        refreshed.copy(transcript = baseline)
                    }
                    updateRecoveryState(requestId, snapshot) {
                        it.copy(
                            recovering = false,
                            session = restored,
                            sendOutcomeUnknown = false,
                            sendBaselineTranscript = null,
                            pendingUserMessage = it.pendingUserMessage?.copy(
                                status = PendingUserMessageStatus.Failed,
                                statusText = operation.failureMessage,
                                retryable = operation.retryable,
                            ),
                            error = operation.failureMessage.ifBlank { "这次发送失败，可以重试。" },
                        )
                    }
                    return@launch
                }
                if (operation != null) {
                    val retained = snapshot.retainedSend
                    if (retained != null) {
                        updateRecoveryState(requestId, snapshot) { current ->
                            current.copy(
                                recovering = false,
                                sendOutcomeUnknown = false,
                                pendingUserMessage = current.pendingUserMessage?.copy(
                                    status = PendingUserMessageStatus.Sending,
                                    statusText = "正在恢复同一次发送",
                                    retryable = false,
                                ),
                                error = "正在恢复上一条发送，不会重复生成。",
                            )
                        }
                        val replaySnapshot = state.value
                        streamEngine.start(
                            snapshot = replaySnapshot,
                            message = retained.message,
                            messageKind = retained.messageKind,
                            speakerOverride = retained.speakerOverride,
                            operationId = retained.operationId,
                            suppressTranscriptMessage = retained.suppressTranscriptMessage,
                        )
                    } else {
                        updateRecoveryState(requestId, snapshot) { current ->
                            current.copy(
                                recovering = false,
                                sendOutcomeUnknown = true,
                                pendingUserMessage = current.pendingUserMessage?.copy(
                                    statusText = "这轮仍在处理中，可以稍后再次核对。",
                                ),
                                error = "这轮仍在处理中，可以稍后核对或恢复会话。",
                            )
                        }
                    }
                    return@launch
                }
                val refreshed = sessions.getSession(
                    snapshot.runId,
                    snapshot.sessionId,
                    includeTranscript = false,
                )
                val retained = snapshot.retainedSend
                if (retained != null) {
                    val unchanged = refreshed.status == "ready" && (
                        if (retained.baselineRevision != 0L) refreshed.revision == retained.baselineRevision
                        else refreshed.transcriptCount == retained.baselineCount
                    )
                    updateRecoveryState(requestId, snapshot) { it.copy(
                        recovering = false,
                        session = refreshed.copy(transcript = it.session?.transcript.orEmpty()),
                        sendOutcomeUnknown = !unchanged,
                        pendingUserMessage = it.pendingUserMessage?.copy(
                            status = if (unchanged) PendingUserMessageStatus.Failed else PendingUserMessageStatus.OutcomeUnknown,
                            statusText = if (unchanged) "本次发送尚未提交，可以重新发送或删除" else "未找到本次回执，结果仍需核对；内容已保留",
                            retryable = unchanged,
                        ),
                        error = if (unchanged) "" else "发送结果尚未确认，请稍后核对。",
                    ) }
                    return@launch
                }
                val baselineCount = snapshot.session?.transcriptCount ?: baseline.size
                val committedAppend = if (snapshot.sendBaselineTranscript != null) {
                    streamEngine.resolveCommittedAppend(
                        runId = snapshot.runId,
                        sessionId = snapshot.sessionId,
                        baselineCount = baselineCount,
                        current = refreshed,
                    )
                } else {
                    emptyList()
                }
                val responseWasCommitted = refreshed.status == "ready" && committedAppend.isNotEmpty()
                val resolved = refreshed.status == "ready"
                val restored = if (responseWasCommitted || refreshed.revision != snapshot.session?.revision) {
                    val tail = sessions.listSessionMessages(
                        snapshot.runId,
                        snapshot.sessionId,
                        offset = 0,
                        limit = baseline.size.coerceIn(100, 500),
                        order = "desc",
                        expectedRevision = refreshed.revision,
                    )
                    refreshed.copy(
                        transcript = tail.items.asReversed(),
                        transcriptCount = tail.total,
                        revision = tail.revision,
                    )
                } else {
                    refreshed.copy(
                        transcript = if (refreshed.transcript.isNotEmpty()) {
                            refreshed.transcript
                        } else {
                            mergeTranscript(baseline, committedAppend)
                        },
                        transcriptCount = refreshed.transcriptCount,
                    )
                }
                updateRecoveryState(requestId, snapshot) {
                    it.copy(
                        recovering = false,
                        session = restored,
                        earlierNextOffset = restored.transcript.size.takeIf { size -> size < restored.transcriptCount },
                        draftPersistencePaused = false,
                        sendOutcomeUnknown = !resolved,
                        sendBaselineTranscript = if (resolved) null else it.sendBaselineTranscript,
                        failedOperationId = if (responseWasCommitted) "" else it.failedOperationId,
                        failedMessage = if (responseWasCommitted) "" else it.failedMessage,
                        failedSpeakerOverride = if (responseWasCommitted) "" else it.failedSpeakerOverride,
                        pendingUserMessage = when {
                            responseWasCommitted -> null
                            resolved -> it.pendingUserMessage?.copy(
                                status = PendingUserMessageStatus.Failed,
                                statusText = "本地未发现回复，可安全重试",
                                retryable = true,
                            )
                            else -> it.pendingUserMessage
                        },
                        error = when {
                            responseWasCommitted -> "已从本地恢复上一次发送的回复。"
                            resolved -> "本地没有发现新回复，可以安全重试同一次发送。"
                            else -> "这轮仍在处理中，可以稍后核对或恢复会话。"
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateRecoveryState(requestId, snapshot) {
                    it.copy(
                        recovering = false,
                        pendingUserMessage = it.pendingUserMessage?.copy(
                            statusText = "暂时无法核对，点击此处重试；消息仍已保留。",
                        ),
                        error = error.readableMessage("暂时无法核对发送结果，请稍后重试。"),
                    )
                }
            }
        }
    }

    fun loadSceneCards() = toolsDelegate.loadSceneCards()

    fun suggestReply(direction: String = "") = toolsDelegate.suggestReply(direction)

    fun invokePluginAction(action: ChatPluginAction) = toolsDelegate.invokePluginAction(action)

    fun requestDirectorOptions(goal: String, action: String = "advance") =
        toolsDelegate.requestDirectorOptions(goal, action)

    fun chooseToolOption(option: ChatToolOption) = toolsDelegate.chooseToolOption(option)

    fun dismissToolOptions() = toolsDelegate.dismissToolOptions()

    fun correctLatest() = toolsDelegate.correctLatest()

    fun deepReviewLatest() = toolsDelegate.deepReviewLatest()

    fun branchFromTurn(turnId: String) = toolsDelegate.branchFromTurn(turnId)
    fun branchFromImportedSwipe(messageIndex: String, swipeIndex: Int) =
        toolsDelegate.branchFromImportedSwipe(messageIndex, swipeIndex)

    fun branchFromScene(sceneIndex: Int) = toolsDelegate.branchFromScene(sceneIndex)

    fun updateBranchMeta(label: String, isMainline: Boolean) =
        toolsDelegate.updateBranchMeta(label, isMainline)

    fun updateAuthorNote(note: AuthorNoteDto) = toolsDelegate.updateAuthorNote(note)

    fun setMainlineEventLocked(turnId: String, locked: Boolean) =
        toolsDelegate.setMainlineEventLocked(turnId, locked)

    fun recommendNextScene() = toolsDelegate.recommendNextScene()

    fun switchScene(cardId: String, transition: String = "", autoContinue: Boolean = false) =
        toolsDelegate.switchScene(cardId, transition, autoContinue)

    fun saveMemory(memory: DialogueMemoryDto) = toolsDelegate.saveMemory(memory)

    fun deleteMemory(memoryId: String) = toolsDelegate.deleteMemory(memoryId)

    fun updateAutomaticMemoryStatus(memoryId: String, status: String) =
        toolsDelegate.updateAutomaticMemoryStatus(memoryId, status)

    fun mergeDuplicateMemories() = toolsDelegate.mergeDuplicateMemories()

    fun setRelationLock(pairKey: String, locked: Boolean) =
        toolsDelegate.setRelationLock(pairKey, locked)

    fun setImagePolicy(policy: String) = toolsDelegate.setImagePolicy(policy)

    /** 刷新当前生效的对话渠道（模型档案）与模型，用于聊天页标签和模型面板。 */
    fun refreshChatModelSettings() {
        val repository = modelSettings ?: return
        if (state.value.chatModelLoading) return
        mutableState.update { it.copy(chatModelLoading = true, chatModelError = "") }
        viewModelScope.launch {
            try {
                val settings = repository.getModelSettings()
                val selected = state.value.chatModelSheetProfileId
                    .takeIf { id -> settings.profiles.any { it.profileId == id } }
                    ?: settings.activeProfileId.takeIf { id -> settings.profiles.any { it.profileId == id } }
                    ?: settings.profiles.firstOrNull()?.profileId.orEmpty()
                mutableState.update { current ->
                    current.copy(
                        chatModelLoading = false,
                        chatModelSettings = settings,
                        chatModelSheetProfileId = selected,
                        chatModelLabel = chatModelLabel(settings),
                    )
                }
                if (state.value.chatModelDialogVisible) discoverChatModels(selected)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.update { current ->
                    current.copy(
                        chatModelLoading = false,
                        chatModelError = if (current.chatModelDialogVisible) {
                            error.readableMessage("读取模型设置失败。")
                        } else {
                            current.chatModelError
                        },
                    )
                }
            }
        }
    }

    fun openChatModelDialog() {
        if (state.value.session == null) return
        val settings = state.value.chatModelSettings
        val initialProfile = settings?.activeProfileId
            ?.takeIf { id -> settings.profiles.any { it.profileId == id } }
            ?: settings?.profiles?.firstOrNull()?.profileId
            ?: state.value.chatModelSheetProfileId
        mutableState.update {
            it.copy(
                chatModelDialogVisible = true,
                chatModelSheetProfileId = initialProfile,
                chatModelError = "",
            )
        }
        if (modelSettings == null) {
            mutableState.update { it.copy(chatModelError = "模型设置不可用。") }
            return
        }
        if (!state.value.chatModelLoading) refreshChatModelSettings()
    }

    fun dismissChatModelDialog() {
        if (state.value.chatModelSwitching) return
        chatModelDiscoveryRequestId += 1
        mutableState.update {
            it.copy(
                chatModelDialogVisible = false,
                chatModelError = "",
                chatModelDiscovering = false,
                chatModelDiscoveringProfileId = "",
            )
        }
    }

    /** 切换盘里的渠道标签：激活该档案并拉取它的模型列表。 */
    fun selectChatModelProfile(profileId: String) {
        val repository = modelSettings ?: return
        val snapshot = state.value
        if (snapshot.chatModelSwitching) return
        val settings = snapshot.chatModelSettings ?: return
        if (settings.profiles.none { it.profileId == profileId }) return
        if (profileId == settings.activeProfileId) {
            mutableState.update { it.copy(chatModelSheetProfileId = profileId, chatModelError = "") }
            if (snapshot.chatModelOptionsByProfile[profileId] == null) discoverChatModels(profileId)
            return
        }
        chatModelDiscoveryRequestId += 1
        mutableState.update {
            it.copy(
                chatModelSwitching = true,
                chatModelError = "",
                chatModelDiscovering = false,
                chatModelDiscoveringProfileId = "",
            )
        }
        viewModelScope.launch {
            try {
                val saved = repository.activateModelProfile(profileId)
                mutableState.update { current ->
                    current.copy(
                        chatModelSwitching = false,
                        chatModelSettings = saved,
                        chatModelSheetProfileId = profileId,
                        chatModelLabel = chatModelLabel(saved),
                    )
                }
                if (state.value.chatModelDialogVisible) discoverChatModels(profileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.update {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换模型渠道失败。"),
                    )
                }
            }
        }
    }

    /** 拉取某个渠道的模型候选；默认拉当前抽屉标签对应的渠道。 */
    fun discoverChatModels(profileId: String? = null) {
        val repository = modelSettings ?: return
        val snapshot = state.value
        val settings = snapshot.chatModelSettings ?: return
        val targetId = profileId?.takeIf { id -> settings.profiles.any { it.profileId == id } }
            ?: snapshot.chatModelSheetProfileId.takeIf(String::isNotBlank)
            ?: settings.activeProfileId
        val profile = settings.profiles.firstOrNull { it.profileId == targetId } ?: return
        val requestId = ++chatModelDiscoveryRequestId
        mutableState.update {
            it.copy(
                chatModelDiscovering = true,
                chatModelDiscoveringProfileId = profile.profileId,
                chatModelError = "",
            )
        }
        viewModelScope.launch {
            try {
                val models = repository.discoverModels(
                    DiscoverModelsRequest(baseUrl = profile.baseUrl, profileId = profile.profileId),
                )
                if (requestId != chatModelDiscoveryRequestId) return@launch
                mutableState.update { current ->
                    current.copy(
                        chatModelDiscovering = false,
                        chatModelDiscoveringProfileId = "",
                        chatModelOptionsByProfile = current.chatModelOptionsByProfile +
                            (profile.profileId to models),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (requestId != chatModelDiscoveryRequestId) return@launch
                mutableState.update {
                    it.copy(
                        chatModelDiscovering = false,
                        chatModelDiscoveringProfileId = "",
                        chatModelError = error.readableMessage("拉取模型列表失败。"),
                    )
                }
            }
        }
    }

    /** 在当前渠道里点选模型；立即保存并生效。 */
    fun saveChatModel(model: String) {
        val repository = modelSettings ?: return
        val normalized = model.trim()
        val snapshot = state.value
        if (snapshot.chatModelSwitching) return
        if (normalized.isEmpty()) {
            mutableState.update { it.copy(chatModelError = "模型名称不能为空。") }
            return
        }
        val settings = snapshot.chatModelSettings ?: return
        val profile = settings.profiles.firstOrNull { it.profileId == snapshot.chatModelSheetProfileId }
            ?: settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
            ?: return
        if (profile.profileId == settings.activeProfileId && normalized == profile.model) return
        val effort = normalizedReasoningEffort(
            profile.provider,
            profile.baseUrl,
            normalized,
            profile.reasoningEffort,
        )
        mutableState.update { it.copy(chatModelSwitching = true, chatModelError = "") }
        viewModelScope.launch {
            try {
                val saved = repository.saveModelSettings(chatModelSaveRequest(profile, normalized, effort))
                mutableState.update { current ->
                    current.copy(
                        chatModelSwitching = false,
                        chatModelSettings = saved,
                        chatModelSheetProfileId = profile.profileId,
                        chatModelLabel = chatModelLabel(saved),
                        chatModelError = "",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.update {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换模型失败。"),
                    )
                }
            }
        }
    }

    /** 调整当前渠道的思考深度，立即保存并生效。 */
    fun selectChatReasoningEffort(effort: String) {
        val repository = modelSettings ?: return
        val snapshot = state.value
        if (snapshot.chatModelSwitching) return
        val settings = snapshot.chatModelSettings ?: return
        val profile = settings.profiles.firstOrNull { it.profileId == snapshot.chatModelSheetProfileId }
            ?: settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
            ?: return
        val normalized = normalizedReasoningEffort(
            profile.provider,
            profile.baseUrl,
            profile.model,
            effort,
        )
        if (profile.profileId == settings.activeProfileId && normalized == profile.reasoningEffort) return
        mutableState.update { it.copy(chatModelSwitching = true, chatModelError = "") }
        viewModelScope.launch {
            try {
                val saved = repository.saveModelSettings(
                    chatModelSaveRequest(profile, profile.model, normalized),
                )
                mutableState.update { current ->
                    current.copy(
                        chatModelSwitching = false,
                        chatModelSettings = saved,
                        chatModelSheetProfileId = profile.profileId,
                        chatModelLabel = chatModelLabel(saved),
                        chatModelError = "",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.update {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换思考深度失败。"),
                    )
                }
            }
        }
    }

    private fun chatModelSaveRequest(
        profile: ModelProfileDto,
        model: String,
        reasoningEffort: String,
    ): SaveModelSettingsRequest = SaveModelSettingsRequest(
        provider = profile.provider,
        model = model,
        baseUrl = profile.baseUrl,
        maxTokens = profile.maxTokens,
        temperature = profile.temperature,
        reasoningEffort = reasoningEffort,
        tokenParameter = profile.tokenParameter,
        responseFormatMode = profile.responseFormatMode,
        profileId = profile.profileId,
        profileName = profile.name,
        createProfile = false,
        activateProfile = true,
        requestTimeoutSeconds = profile.requestTimeoutSeconds,
    )

    private fun chatModelLabel(settings: ModelSettingsDto): String {
        val active = settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
        val model = settings.model.ifBlank { active?.model.orEmpty() }
        if (model.isBlank()) return ""
        val provider = active?.provider ?: settings.provider
        val baseUrl = active?.baseUrl ?: settings.baseUrl
        val title = modelTitleFor(provider, baseUrl, model)
        val effort = active?.reasoningEffort ?: settings.reasoningEffort
        return listOf(title, reasoningEffortDisplayLabel(effort))
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }

    /** 打开场景图设置：可填画面描述、切换生图模型后再生成。 */
    fun openSceneImageDialog() {
        val snapshot = state.value
        if (snapshot.session == null) return
        val repository = images ?: return
        if (snapshot.sceneImageDialogVisible) return
        mutableState.update { it.copy(sceneImageDialogVisible = true, sceneImageError = "") }
        if (snapshot.sceneImageModel.isBlank()) {
            viewModelScope.launch {
                try {
                    val model = repository.getImageModel().model
                    updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                        if (current.sceneImageModel.isBlank()) current.copy(sceneImageModel = model) else current
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                        if (current.sceneImageDialogVisible) {
                            current.copy(sceneImageError = error.readableMessage("读取生图模型失败。"))
                        } else {
                            current
                        }
                    }
                }
            }
        }
        loadSceneImageModels()
    }

    fun updateSceneImagePrompt(value: String) {
        mutableState.update { it.copy(sceneImagePromptDraft = value) }
    }

    fun updateSceneImageModel(value: String) {
        mutableState.update { it.copy(sceneImageModel = value) }
    }

    /** 拉取生图模型候选：内置推荐在前，接口返回的在后。 */
    fun loadSceneImageModels() {
        val snapshot = state.value
        val repository = images ?: return
        if (snapshot.loadingSceneImageModels) return
        mutableState.update { it.copy(loadingSceneImageModels = true, sceneImageError = "") }
        viewModelScope.launch {
            try {
                val result = repository.listImageModels()
                val options = result.recommended + result.models.map {
                    ImageModelOptionDto(id = it, label = it, note = "")
                }
                updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                    current.copy(
                        loadingSceneImageModels = false,
                        sceneImageModelOptions = options,
                        sceneImageModelNotice = result.notice,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                    current.copy(
                        loadingSceneImageModels = false,
                        sceneImageError = error.readableMessage("拉取生图模型失败。"),
                    )
                }
            }
        }
    }

    fun dismissSceneImageDialog() {
        if (state.value.generatingSceneImage) return
        mutableState.update { it.copy(sceneImageDialogVisible = false, sceneImageError = "") }
    }

    /** 用对话框里的描述和模型重新生成当前会话的场景图。 */
    fun generateSceneImage() {
        val snapshot = state.value
        if (snapshot.session == null) return
        val repository = images ?: return
        if (snapshot.generatingSceneImage) return
        val prompt = snapshot.sceneImagePromptDraft
        val model = snapshot.sceneImageModel.trim()
        mutableState.update {
            it.copy(
                generatingSceneImage = true,
                sceneImageDialogVisible = false,
                sceneImageError = "",
                error = "",
                notice = "",
            )
        }
        viewModelScope.launch {
            try {
                if (model.isNotBlank()) {
                    repository.saveImageModel(model)
                }
                val asset = repository.generate(
                    runId = snapshot.runId,
                    kind = "session",
                    id = snapshot.sessionId,
                    prompt = prompt,
                )
                val bytes = repository.loadImage(snapshot.runId, "session", snapshot.sessionId, asset.version)
                updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                    current.copy(
                        generatingSceneImage = false,
                        sceneImage = bytes,
                        sceneImageVersion = asset.version,
                        session = current.session?.copy(sceneImageVersion = asset.version) ?: current.session,
                        sceneImageDialogVisible = false,
                        sceneImageError = "",
                        notice = "场景图已更新。",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val message = error.readableMessage("生成场景图失败。")
                updateIfCurrent(snapshot.runId, snapshot.sessionId) { current ->
                    current.copy(
                        generatingSceneImage = false,
                        sceneImageError = message,
                        error = message,
                    )
                }
            }
        }
    }

    /** 由聊天记录按需拉取某轮配图（加载过后由状态缓存）。 */
    fun requestTurnImage(turnId: String, version: String) {
        val snapshot = state.value
        if (turnId.isBlank() || version.isBlank()) return
        loadTurnImage(snapshot.runId, snapshot.sessionId, turnId, version)
    }

    private fun syncSceneImage(runId: String, sessionId: String, session: DialogueSessionDto) {
        val version = session.sceneImageVersion
        val repository = images
        if (version.isBlank()) {
            if (state.value.sceneImage != null || state.value.sceneImageVersion.isNotBlank()) {
                mutableState.update { current ->
                    if (current.runId == runId && current.sessionId == sessionId) {
                        current.copy(sceneImage = null, sceneImageVersion = "")
                    } else {
                        current
                    }
                }
            }
            return
        }
        if (state.value.sceneImageVersion == version && state.value.sceneImage != null) return
        if (repository == null) return
        sceneImageJob?.cancel()
        sceneImageJob = viewModelScope.launch {
            val bytes = runCatching {
                repository.loadImage(runId, "session", sessionId, version)
            }.getOrNull()
            if (bytes == null) return@launch
            updateIfCurrent(runId, sessionId) { current ->
                current.copy(sceneImage = bytes, sceneImageVersion = version)
            }
        }
    }

    private fun handleTurnCommitted(runId: String, sessionId: String, turnId: String) {
        val snapshot = state.value
        if (snapshot.runId != runId || snapshot.sessionId != sessionId) return
        val session = snapshot.session ?: return
        val existing = session.turnImageVersions[turnId].orEmpty()
        if (existing.isNotBlank()) {
            loadTurnImage(runId, sessionId, turnId, existing)
            return
        }
        if (session.effectiveImagePolicy != "turn") return
        turnImagePollJob?.cancel()
        turnImagePollJob = viewModelScope.launch {
            repeat(TURN_IMAGE_POLL_ATTEMPTS) {
                delay(TURN_IMAGE_POLL_INTERVAL_MS)
                val refreshed = try {
                    sessions.getSession(runId, sessionId, includeTranscript = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                } ?: return@repeat
                if (state.value.runId != runId || state.value.sessionId != sessionId) return@launch
                val version = refreshed.turnImageVersions[turnId].orEmpty()
                if (version.isNotBlank()) {
                    updateIfCurrent(runId, sessionId) { current ->
                        current.copy(
                            session = current.session?.copy(
                                imagePolicy = refreshed.imagePolicy,
                                effectiveImagePolicy = refreshed.effectiveImagePolicy,
                                sceneImageVersion = refreshed.sceneImageVersion,
                                turnImageVersions = refreshed.turnImageVersions,
                            ) ?: current.session,
                        )
                    }
                    loadTurnImage(runId, sessionId, turnId, version)
                    return@launch
                }
                if (refreshed.effectiveImagePolicy != "turn") return@launch
            }
        }
    }

    private fun loadTurnImage(runId: String, sessionId: String, turnId: String, version: String) {
        val repository = images ?: return
        val key = "$turnId|$version"
        val snapshot = state.value
        if (snapshot.runId != runId || snapshot.sessionId != sessionId) return
        if (snapshot.turnImages.containsKey(key) || key in snapshot.loadingTurnImages) return
        mutableState.update { current ->
            if (current.runId != runId || current.sessionId != sessionId) current
            else current.copy(loadingTurnImages = current.loadingTurnImages + key)
        }
        viewModelScope.launch {
            val bytes = runCatching {
                repository.loadImage(runId, "turn", turnId, version)
            }.getOrNull()
            updateIfCurrent(runId, sessionId) { current ->
                current.copy(
                    loadingTurnImages = current.loadingTurnImages - key,
                    turnImages = if (bytes == null) current.turnImages else current.turnImages + (key to bytes),
                )
            }
        }
    }

    private fun updateIfCurrent(
        runId: String,
        sessionId: String,
        transform: (ChatUiState) -> ChatUiState,
    ) {
        mutableState.update { current ->
            if (current.runId == runId && current.sessionId == sessionId) transform(current) else current
        }
    }

    fun clearNotice() {
        mutableState.update { it.copy(notice = "") }
    }

    fun clearError() {
        mutableState.update { it.copy(error = "") }
    }

    fun consumeNavigationSession() {
        mutableState.update { it.copy(navigationSession = null) }
    }

    private fun updateLoadState(
        requestId: Long,
        runId: String,
        sessionId: String,
        transform: (ChatUiState) -> ChatUiState,
    ) {
        mutableState.update { current ->
            if (
                loadRequestId == requestId &&
                current.runId == runId &&
                current.sessionId == sessionId
            ) {
                transform(current)
            } else {
                current
            }
        }
    }

    private fun cancelLoadRequest() {
        loadRequestId += 1
        loadJob?.cancel()
        loadJob = null
    }

    private fun cancelToolRequest() {
        toolsDelegate.cancel()
        factCorrectionsDelegate.cancel()
    }

    private fun cancelRecoveryRequest() {
        nextRecoveryRequestId += 1
        recoveryJob?.cancel()
        recoveryJob = null
    }

    private fun updateRecoveryState(
        requestId: Long,
        snapshot: ChatUiState,
        transform: (ChatUiState) -> ChatUiState,
    ) {
        mutableState.update { current ->
            if (
                nextRecoveryRequestId == requestId &&
                current.runId == snapshot.runId &&
                current.sessionId == snapshot.sessionId
            ) {
                transform(current)
            } else {
                current
            }
        }
    }

    private companion object {
        val messageKinds = setOf("dialogue", "narration", "plot", "fourth_wall")
        val pacingOptions = setOf("brief", "normal", "detailed")
        const val INITIAL_TRANSCRIPT_PAGE = 100
        const val EARLIER_TRANSCRIPT_PAGE = 100
        const val CHAT_DRAFT_SAVE_DEBOUNCE_MS = 350L
        const val TURN_IMAGE_POLL_ATTEMPTS = 60
        const val TURN_IMAGE_POLL_INTERVAL_MS = 3_000L
    }
}
