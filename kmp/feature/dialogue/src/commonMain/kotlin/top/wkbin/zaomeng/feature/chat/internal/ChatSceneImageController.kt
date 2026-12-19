package top.wkbin.zaomeng.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.wkbin.zaomeng.data.ImageRepository
import top.wkbin.zaomeng.data.SessionRepository
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.ImageModelOptionDto

/** Owns scene-image generation, cached image loading, and per-turn image polling. */
internal class ChatSceneImageController(
    private val images: ImageRepository?,
    private val sessions: SessionRepository,
    private val scope: CoroutineScope,
    private val currentState: () -> ChatUiState,
    private val updateState: (((ChatUiState) -> ChatUiState) -> Unit),
) {
    private var sceneImageJob: Job? = null
    private var turnImagePollJob: Job? = null

    fun cancelPending() {
        sceneImageJob?.cancel()
        turnImagePollJob?.cancel()
    }

    /** 打开场景图设置：可填画面描述、切换生图模型后再生成。 */
    fun openDialog() {
        val snapshot = currentState()
        if (snapshot.session == null) return
        val repository = images ?: return
        if (snapshot.sceneImageDialogVisible) return
        updateState { it.copy(sceneImageDialogVisible = true, sceneImageError = "") }
        if (snapshot.sceneImageModel.isBlank()) {
            scope.launch {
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
        loadModels()
    }

    fun updatePrompt(value: String) {
        updateState { it.copy(sceneImagePromptDraft = value) }
    }

    fun updateModel(value: String) {
        updateState { it.copy(sceneImageModel = value) }
    }

    /** 拉取生图模型候选：内置推荐在前，接口返回的在后。 */
    fun loadModels() {
        val snapshot = currentState()
        val repository = images ?: return
        if (snapshot.loadingSceneImageModels) return
        updateState { it.copy(loadingSceneImageModels = true, sceneImageError = "") }
        scope.launch {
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

    fun dismissDialog() {
        if (currentState().generatingSceneImage) return
        updateState { it.copy(sceneImageDialogVisible = false, sceneImageError = "") }
    }

    /** 用对话框里的描述和模型重新生成当前会话的场景图。 */
    fun generate() {
        val snapshot = currentState()
        if (snapshot.session == null) return
        val repository = images ?: return
        if (snapshot.generatingSceneImage) return
        val prompt = snapshot.sceneImagePromptDraft
        val model = snapshot.sceneImageModel.trim()
        updateState {
            it.copy(
                generatingSceneImage = true,
                sceneImageDialogVisible = false,
                sceneImageError = "",
                error = "",
                notice = "",
            )
        }
        scope.launch {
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
        val snapshot = currentState()
        if (turnId.isBlank() || version.isBlank()) return
        loadTurnImage(snapshot.runId, snapshot.sessionId, turnId, version)
    }

    fun syncSceneImage(runId: String, sessionId: String, session: DialogueSessionDto) {
        val version = session.sceneImageVersion
        val repository = images
        if (version.isBlank()) {
            val current = currentState()
            if (current.sceneImage != null || current.sceneImageVersion.isNotBlank()) {
                updateState { state ->
                    if (state.runId == runId && state.sessionId == sessionId) {
                        state.copy(sceneImage = null, sceneImageVersion = "")
                    } else {
                        state
                    }
                }
            }
            return
        }
        val current = currentState()
        if (current.sceneImageVersion == version && current.sceneImage != null) return
        if (repository == null) return
        sceneImageJob?.cancel()
        sceneImageJob = scope.launch {
            val bytes = runCatching {
                repository.loadImage(runId, "session", sessionId, version)
            }.getOrNull()
            if (bytes == null) return@launch
            updateIfCurrent(runId, sessionId) { state ->
                state.copy(sceneImage = bytes, sceneImageVersion = version)
            }
        }
    }

    fun handleTurnCommitted(runId: String, sessionId: String, turnId: String) {
        val snapshot = currentState()
        if (snapshot.runId != runId || snapshot.sessionId != sessionId) return
        val session = snapshot.session ?: return
        val existing = session.turnImageVersions[turnId].orEmpty()
        if (existing.isNotBlank()) {
            loadTurnImage(runId, sessionId, turnId, existing)
            return
        }
        if (session.effectiveImagePolicy != "turn") return
        turnImagePollJob?.cancel()
        turnImagePollJob = scope.launch {
            repeat(TURN_IMAGE_POLL_ATTEMPTS) {
                delay(TURN_IMAGE_POLL_INTERVAL_MS)
                val refreshed = try {
                    sessions.getSession(runId, sessionId, includeTranscript = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                } ?: return@repeat
                val current = currentState()
                if (current.runId != runId || current.sessionId != sessionId) return@launch
                val version = refreshed.turnImageVersions[turnId].orEmpty()
                if (version.isNotBlank()) {
                    updateIfCurrent(runId, sessionId) { state ->
                        state.copy(
                            session = state.session?.copy(
                                imagePolicy = refreshed.imagePolicy,
                                effectiveImagePolicy = refreshed.effectiveImagePolicy,
                                sceneImageVersion = refreshed.sceneImageVersion,
                                turnImageVersions = refreshed.turnImageVersions,
                            ) ?: state.session,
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
        val snapshot = currentState()
        if (snapshot.runId != runId || snapshot.sessionId != sessionId) return
        if (snapshot.turnImages.containsKey(key) || key in snapshot.loadingTurnImages) return
        updateState { current ->
            if (current.runId != runId || current.sessionId != sessionId) current
            else current.copy(loadingTurnImages = current.loadingTurnImages + key)
        }
        scope.launch {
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
        updateState { current ->
            if (current.runId == runId && current.sessionId == sessionId) transform(current) else current
        }
    }

    private companion object {
        const val TURN_IMAGE_POLL_ATTEMPTS = 60
        const val TURN_IMAGE_POLL_INTERVAL_MS = 3_000L
    }
}
