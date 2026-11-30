package top.wkbin.zaomeng.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.wkbin.zaomeng.client.platform.clientRandomUuid
import top.wkbin.zaomeng.data.DialogueRepository
import top.wkbin.zaomeng.data.api.FactCorrectionCandidateDto
import top.wkbin.zaomeng.data.api.FactCorrectionDto
import top.wkbin.zaomeng.data.api.FactCorrectionPreviewDto
import top.wkbin.zaomeng.data.api.PreviewFactCorrectionRequest
import top.wkbin.zaomeng.data.api.SaveFactCorrectionRequest
import top.wkbin.zaomeng.data.api.TranscriptItemDto

data class FactCorrectionDraft(
    val operationId: String,
    val source: TranscriptItemDto,
    val preview: FactCorrectionPreviewDto? = null,
    val text: String = "",
    val scope: String = "session",
    val selected: Set<String> = emptySet(),
    val loading: Boolean = true,
    val saving: Boolean = false,
    /** A failed response may follow a committed write; freeze the payload until idempotent retry. */
    val saveAttempted: Boolean = false,
    val error: String = "",
) {
    val editable: Boolean get() = !loading && !saving && !saveAttempted
    val canSave: Boolean get() = !loading && !saving && preview != null && text.isNotBlank() && text.length <= 1000

    fun request(): SaveFactCorrectionRequest {
        val candidates = preview?.candidates.orEmpty().filter { it.selectionKey() in selected }
        return SaveFactCorrectionRequest(
            operationId = operationId,
            sourceTurnId = source.turnId,
            sourceSpeaker = source.speaker,
            sourceMessage = source.message.take(2000),
            text = text.trim(),
            scope = scope,
            replacedMemoryIds = candidates.filter { it.kind == "memory" }.map { it.id },
            replacedAutomaticMemoryIds = candidates.filter { it.kind == "automatic_memory" }.map { it.id },
            replacedWorldFactIds = candidates.filter { it.kind == "world_fact" }.map { it.id },
        )
    }
}

internal fun FactCorrectionCandidateDto.selectionKey(): String = "$kind:$id"

/** Correction requests own their scope and guards, independently of ordinary chat sends. */
internal class ChatFactCorrectionsDelegate(
    private val dialogue: DialogueRepository,
    private val scope: CoroutineScope,
    private val currentState: () -> ChatUiState,
    private val updateState: (((ChatUiState) -> ChatUiState) -> Unit),
) {
    private var job: Job? = null
    private var generation = 0L

    fun cancel() {
        generation += 1
        job?.cancel()
        job = null
        updateState {
            it.copy(
                toolBusy = if (it.toolBusy.startsWith("fact_")) "" else it.toolBusy,
                factCorrectionDraft = null,
                factCorrectionsVisible = false,
                factCorrectionsError = "",
            )
        }
    }

    fun open(source: TranscriptItemDto) {
        if (!currentState().canUseTools || source.turnId.isBlank() || source.speaker.isBlank()) return
        updateState {
            it.copy(factCorrectionDraft = FactCorrectionDraft(clientRandomUuid(), source), factCorrectionsVisible = false)
        }
        preview()
    }

    fun preview() {
        val draft = currentState().factCorrectionDraft ?: return
        if (draft.saveAttempted) return
        execute("fact_preview", onFailure = { message ->
            updateDraft { it.copy(loading = false, error = message) }
        }) { snapshot, update ->
            update { it.copy(factCorrectionDraft = it.factCorrectionDraft?.copy(loading = true, error = "")) }
            val preview = dialogue.previewFactCorrection(
                snapshot.runId, snapshot.sessionId,
                PreviewFactCorrectionRequest(draft.source.turnId, draft.source.speaker, draft.source.message.take(2000)),
            )
            update { state ->
                state.copy(factCorrectionDraft = state.factCorrectionDraft?.copy(
                    loading = false,
                    preview = preview,
                    selected = preview.candidates.filter { it.selectedByDefault }.map { it.selectionKey() }.toSet(),
                    error = "",
                ))
            }
        }
    }

    fun changeText(text: String) = updateDraft { if (it.editable) it.copy(text = text.take(1000), error = "") else it }
    fun changeScope(scope: String) = updateDraft {
        if (it.editable && scope in setOf("session", "run")) it.copy(scope = scope, error = "") else it
    }
    fun toggleCandidate(key: String) = updateDraft { draft ->
        if (!draft.editable || draft.preview?.candidates.orEmpty().none { it.selectionKey() == key }) draft
        else if (key !in draft.selected && draft.selected.size >= 60) draft.copy(error = "每次最多选择60项旧内容。")
        else draft.copy(selected = if (key in draft.selected) draft.selected - key else draft.selected + key, error = "")
    }
    fun dismissDraft() {
        if (currentState().toolBusy.startsWith("fact_")) return
        updateState { it.copy(factCorrectionDraft = null) }
    }

    fun save() {
        val draft = currentState().factCorrectionDraft ?: return
        if (!draft.canSave) return
        val request = draft.request()
        execute("fact_save", onFailure = { message ->
            updateDraft { it.copy(saving = false, error = "$message\n保存结果尚未确认，请重试核对同一次纠错，或关闭后查看纠错记录。") }
        }) { snapshot, update ->
            update { it.copy(factCorrectionDraft = it.factCorrectionDraft?.copy(saving = true, saveAttempted = true, error = "")) }
            val saved = try {
                dialogue.saveFactCorrection(snapshot.runId, snapshot.sessionId, request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Only a matching operation receipt proves that an interrupted save committed.
                val recovered = runCatching {
                    dialogue.listFactCorrections(snapshot.runId, snapshot.sessionId).items
                        .singleOrNull { it.operationId == request.operationId }
                }.getOrNull()
                recovered ?: throw error
            }
            update {
                it.copy(
                    factCorrectionDraft = null,
                    factCorrections = mergeCorrection(it.factCorrections, saved),
                    notice = if (saved.status == "active") "事实纠正已保存，后续生成会优先采用；可在会话工具中撤销。" else "这次纠错已撤销，可在记录中查看。",
                )
            }
        }
    }

    fun showHistory() {
        if (!currentState().canUseTools) return
        updateState { it.copy(factCorrectionsVisible = true, factCorrectionsError = "") }
        refreshHistory()
    }

    fun refreshHistory() {
        execute("fact_history", onFailure = { message ->
            updateState { it.copy(factCorrectionsError = message) }
        }) { snapshot, update ->
            val result = dialogue.listFactCorrections(snapshot.runId, snapshot.sessionId)
            update { it.copy(factCorrections = result.items, factCorrectionsError = "") }
        }
    }

    fun dismissHistory() {
        if (!currentState().toolBusy.startsWith("fact_")) updateState { it.copy(factCorrectionsVisible = false) }
    }

    fun undo(correctionId: String) {
        if (currentState().factCorrections.none { it.correctionId == correctionId && it.status == "active" }) return
        execute("fact_undo:$correctionId", onFailure = { message ->
            updateState { it.copy(factCorrectionsError = "$message\n可刷新记录核对，或再次撤销。") }
        }) { snapshot, update ->
            val saved = dialogue.undoFactCorrection(snapshot.runId, snapshot.sessionId, correctionId)
            update {
                it.copy(
                    factCorrections = mergeCorrection(it.factCorrections, saved),
                    factCorrectionsError = "",
                    notice = "已撤销这条事实纠正，之后新增或编辑的内容仍然保留。",
                )
            }
        }
    }

    private fun updateDraft(transform: (FactCorrectionDraft) -> FactCorrectionDraft) = updateState {
        it.copy(factCorrectionDraft = it.factCorrectionDraft?.let(transform))
    }

    private fun execute(
        name: String,
        onFailure: (String) -> Unit,
        block: suspend (ChatUiState, (((ChatUiState) -> ChatUiState) -> Unit)) -> Unit,
    ) {
        val snapshot = currentState()
        if (!snapshot.canUseTools) return
        val id = ++generation
        updateState { it.copy(toolBusy = name) }
        fun guardedUpdate(transform: (ChatUiState) -> ChatUiState) = updateState {
            if (generation == id && it.matchesSession(snapshot.runId, snapshot.sessionId)) transform(it) else it
        }
        job = scope.launch {
            try {
                block(snapshot, ::guardedUpdate)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation == id && currentState().matchesSession(snapshot.runId, snapshot.sessionId)) {
                    onFailure(error.readableMessage("事实纠错操作失败，请稍后重试。"))
                }
            } finally {
                if (generation == id) {
                    guardedUpdate { it.copy(toolBusy = "") }
                    job = null
                }
            }
        }
    }
}

private fun mergeCorrection(items: List<FactCorrectionDto>, saved: FactCorrectionDto): List<FactCorrectionDto> =
    (items.filterNot { it.correctionId == saved.correctionId } + saved).sortedByDescending { it.createdAt }
