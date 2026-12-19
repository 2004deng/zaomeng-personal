package top.wkbin.zaomeng.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.wkbin.zaomeng.data.ModelSettingsRepository
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import top.wkbin.zaomeng.data.api.modelTitleFor
import top.wkbin.zaomeng.data.api.normalizedReasoningEffort

/** Owns the chat channel/model sheet and all model-profile updates initiated from chat. */
internal class ChatModelController(
    private val modelSettings: ModelSettingsRepository?,
    private val scope: CoroutineScope,
    private val currentState: () -> ChatUiState,
    private val updateState: (((ChatUiState) -> ChatUiState) -> Unit),
) {
    private var discoveryRequestId = 0L

    fun refreshSettings() {
        val repository = modelSettings ?: return
        if (currentState().chatModelLoading) return
        updateState { it.copy(chatModelLoading = true, chatModelError = "") }
        scope.launch {
            try {
                val settings = repository.getModelSettings()
                val selected = currentState().chatModelSheetProfileId
                    .takeIf { id -> settings.profiles.any { it.profileId == id } }
                    ?: settings.activeProfileId.takeIf { id -> settings.profiles.any { it.profileId == id } }
                    ?: settings.profiles.firstOrNull()?.profileId.orEmpty()
                updateState { current ->
                    current.copy(
                        chatModelLoading = false,
                        chatModelSettings = settings,
                        chatModelSheetProfileId = selected,
                        chatModelLabel = chatModelLabel(settings),
                    )
                }
                if (currentState().chatModelDialogVisible) discoverModels(selected)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateState { current ->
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

    fun openDialog() {
        if (currentState().session == null) return
        val settings = currentState().chatModelSettings
        val initialProfile = settings?.activeProfileId
            ?.takeIf { id -> settings.profiles.any { it.profileId == id } }
            ?: settings?.profiles?.firstOrNull()?.profileId
            ?: currentState().chatModelSheetProfileId
        updateState {
            it.copy(
                chatModelDialogVisible = true,
                chatModelSheetProfileId = initialProfile,
                chatModelError = "",
            )
        }
        if (modelSettings == null) {
            updateState { it.copy(chatModelError = "模型设置不可用。") }
            return
        }
        if (!currentState().chatModelLoading) refreshSettings()
    }

    fun dismissDialog() {
        if (currentState().chatModelSwitching) return
        discoveryRequestId += 1
        updateState {
            it.copy(
                chatModelDialogVisible = false,
                chatModelError = "",
                chatModelDiscovering = false,
                chatModelDiscoveringProfileId = "",
            )
        }
    }

    /** 切换盘里的渠道标签：激活该档案并拉取它的模型列表。 */
    fun selectProfile(profileId: String) {
        val repository = modelSettings ?: return
        val snapshot = currentState()
        if (snapshot.chatModelSwitching) return
        val settings = snapshot.chatModelSettings ?: return
        if (settings.profiles.none { it.profileId == profileId }) return
        if (profileId == settings.activeProfileId) {
            updateState { it.copy(chatModelSheetProfileId = profileId, chatModelError = "") }
            if (snapshot.chatModelOptionsByProfile[profileId] == null) discoverModels(profileId)
            return
        }
        discoveryRequestId += 1
        updateState {
            it.copy(
                chatModelSwitching = true,
                chatModelError = "",
                chatModelDiscovering = false,
                chatModelDiscoveringProfileId = "",
            )
        }
        scope.launch {
            try {
                val saved = repository.activateModelProfile(profileId)
                updateState { current ->
                    current.copy(
                        chatModelSwitching = false,
                        chatModelSettings = saved,
                        chatModelSheetProfileId = profileId,
                        chatModelLabel = chatModelLabel(saved),
                    )
                }
                if (currentState().chatModelDialogVisible) discoverModels(profileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                updateState {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换模型渠道失败。"),
                    )
                }
            }
        }
    }

    /** 拉取某个渠道的模型候选；默认拉当前抽屉标签对应的渠道。 */
    fun discoverModels(profileId: String? = null) {
        val repository = modelSettings ?: return
        val snapshot = currentState()
        val settings = snapshot.chatModelSettings ?: return
        val targetId = profileId?.takeIf { id -> settings.profiles.any { it.profileId == id } }
            ?: snapshot.chatModelSheetProfileId.takeIf(String::isNotBlank)
            ?: settings.activeProfileId
        val profile = settings.profiles.firstOrNull { it.profileId == targetId } ?: return
        val requestId = ++discoveryRequestId
        updateState {
            it.copy(
                chatModelDiscovering = true,
                chatModelDiscoveringProfileId = profile.profileId,
                chatModelError = "",
            )
        }
        scope.launch {
            try {
                val models = repository.discoverModels(
                    DiscoverModelsRequest(baseUrl = profile.baseUrl, profileId = profile.profileId),
                )
                if (requestId != discoveryRequestId) return@launch
                updateState { current ->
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
                if (requestId != discoveryRequestId) return@launch
                updateState {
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
    fun saveModel(model: String) {
        val repository = modelSettings ?: return
        val normalized = model.trim()
        val snapshot = currentState()
        if (snapshot.chatModelSwitching) return
        if (normalized.isEmpty()) {
            updateState { it.copy(chatModelError = "模型名称不能为空。") }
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
        updateState { it.copy(chatModelSwitching = true, chatModelError = "") }
        scope.launch {
            try {
                val saved = repository.saveModelSettings(chatModelSaveRequest(profile, normalized, effort))
                updateState { current ->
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
                updateState {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换模型失败。"),
                    )
                }
            }
        }
    }

    /** 调整当前渠道的思考深度，立即保存并生效。 */
    fun selectReasoningEffort(effort: String) {
        val repository = modelSettings ?: return
        val snapshot = currentState()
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
        updateState { it.copy(chatModelSwitching = true, chatModelError = "") }
        scope.launch {
            try {
                val saved = repository.saveModelSettings(
                    chatModelSaveRequest(profile, profile.model, normalized),
                )
                updateState { current ->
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
                updateState {
                    it.copy(
                        chatModelSwitching = false,
                        chatModelError = error.readableMessage("切换思考深度失败。"),
                    )
                }
            }
        }
    }
}

internal fun chatModelSaveRequest(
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

internal fun chatModelLabel(settings: ModelSettingsDto): String {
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
