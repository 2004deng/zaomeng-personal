package top.wkbin.zaomeng.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.wkbin.zaomeng.data.ApiRequestException
import top.wkbin.zaomeng.data.SessionRepository
import top.wkbin.zaomeng.data.preferences.AppPreferencesRepository

/** Reconciles an unknown send result with the local server without duplicating generation. */
internal class ChatRecoveryController(
    private val sessions: SessionRepository,
    private val preferencesRepository: AppPreferencesRepository,
    private val streamEngine: ChatStreamEngine,
    private val scope: CoroutineScope,
    private val currentState: () -> ChatUiState,
    private val updateState: (((ChatUiState) -> ChatUiState) -> Unit),
    private val cancelLoadRequest: () -> Unit,
) {
    private var recoveryJob: Job? = null
    private var nextRecoveryRequestId = 0L

    fun cancel() {
        nextRecoveryRequestId += 1
        recoveryJob?.cancel()
        recoveryJob = null
    }

    fun recoverPending() {
        val snapshot = currentState()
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
        cancel()
        val requestId = ++nextRecoveryRequestId
        recoveryJob = scope.launch {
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
        val snapshot = currentState()
        if (
            !snapshot.sendOutcomeUnknown ||
            snapshot.loading ||
            snapshot.sending ||
            snapshot.recovering
        ) {
            return
        }

        cancelLoadRequest()
        cancel()
        val requestId = ++nextRecoveryRequestId
        recoveryJob = scope.launch {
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
                        val replaySnapshot = currentState()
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

    private fun updateRecoveryState(
        requestId: Long,
        snapshot: ChatUiState,
        transform: (ChatUiState) -> ChatUiState,
    ) {
        updateState { current ->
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
}
