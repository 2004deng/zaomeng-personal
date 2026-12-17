package top.wkbin.zaomeng.feature.persona

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import top.wkbin.zaomeng.data.PersonaRepository
import top.wkbin.zaomeng.data.api.ImageModelOptionDto
import top.wkbin.zaomeng.data.api.PersonaEvolutionChangeDto
import top.wkbin.zaomeng.data.api.PersonaEvolutionProposalDto
import top.wkbin.zaomeng.data.api.PersonaIssueDto
import top.wkbin.zaomeng.data.api.PersonaQualityReportDto
import top.wkbin.zaomeng.data.api.PersonaRepairChangeDto
import top.wkbin.zaomeng.data.api.PersonaRepairProposalDto
import top.wkbin.zaomeng.data.api.StoryRecapDto
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PersonaFieldSpec(
    val key: String,
    val label: String,
    val supportsSuggestion: Boolean = false,
)

data class PersonaFieldGroup(
    val key: String,
    val title: String,
    val description: String,
    val fields: List<PersonaFieldSpec>,
)

enum class PersonaFeedbackKind {
    Loading,
    Success,
    Error,
}

data class PersonaFieldFeedback(
    val kind: PersonaFeedbackKind,
    val message: String,
)

data class PersonaNotice(
    val id: Long,
    val message: String,
)

/** 一张立绘候选：id 用于回传采用，bytes 用于界面预览。 */
data class PortraitCandidate(
    val id: String,
    val bytes: ByteArray,
)

data class PersonaUiState(
    val runId: String = "",
    val character: String = "",
    val fields: Map<String, String> = emptyMap(),
    val editableProfilePath: String = "",
    val generatedProfilePath: String = "",
    val reviewNote: String = "",
    val quality: PersonaQualityReportDto? = null,
    val qualityError: String = "",
    val isSillyTavernCard: Boolean = false,
    val repairProposal: PersonaRepairProposalDto? = null,
    val repairError: String = "",
    val appliedRepairFields: Set<String> = emptySet(),
    val fieldFeedback: Map<String, PersonaFieldFeedback> = emptyMap(),
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val suggestingField: String? = null,
    /** 立绘对话框是否打开。 */
    val showPortraitDialog: Boolean = false,
    /** 正在用生图模型生成人物立绘。 */
    val generatingPortrait: Boolean = false,
    /** 已取回的候选立绘，用户点选后才写入头像。 */
    val portraitCandidates: List<PortraitCandidate> = emptyList(),
    /** 正在采用的候选 id；为空表示未在采用。 */
    val selectingPortraitCandidateId: String = "",
    /** 服务端实际使用的画面描述，留空自动生成时用于展示。 */
    val portraitPromptUsed: String = "",
    val imageModel: String = "",
    /** 生图模型候选：内置推荐在前，接口返回的在后。 */
    val imageModelOptions: List<ImageModelOptionDto> = emptyList(),
    val imageModelNotice: String = "",
    val loadingImageModels: Boolean = false,
    val portraitError: String = "",
    val hasLoaded: Boolean = false,
    val hasUnsavedChanges: Boolean = false,
    val deleted: Boolean = false,
    val loadError: String = "",
    val notice: PersonaNotice? = null,
    val evolutionProposal: PersonaEvolutionProposalDto? = null,
    val isGeneratingEvolution: Boolean = false,
    val isApplyingEvolution: Boolean = false,
    val showEvolutionDialog: Boolean = false,
) {
    val isBusy: Boolean
        get() = isLoading || isSaving || isDeleting || suggestingField != null || isGeneratingEvolution || isApplyingEvolution

    fun issueFor(field: String): PersonaIssueDto? = quality?.issues
        ?.firstOrNull { field in it.fields }
}

class PersonaViewModel(
    private val repository: PersonaRepository,
) : ViewModel() {
    private var noticeSequence = 0L
    private val _uiState = MutableStateFlow(PersonaUiState())
    val uiState: StateFlow<PersonaUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    /** 拉取可用模型列表；失败只写 portraitError。 */
    fun loadImageModels() {
        if (_uiState.value.loadingImageModels) return
        _uiState.update { it.copy(loadingImageModels = true, portraitError = "") }
        viewModelScope.launch {
            try {
                val result = repository.listImageModels()
                val options = result.recommended + result.models
                    .map { ImageModelOptionDto(id = it, label = it, note = "") }
                _uiState.update {
                    it.copy(
                        loadingImageModels = false,
                        imageModelOptions = options,
                        imageModelNotice = result.notice,
                        portraitError = if (options.isEmpty() && result.notice.isBlank()) {
                            "接口没有返回任何模型。"
                        } else {
                            ""
                        },
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(loadingImageModels = false, portraitError = error.message ?: "拉取模型列表失败。")
                }
            }
        }
    }

    fun openPortraitDialog() {
        _uiState.update {
            it.copy(
                showPortraitDialog = true,
                portraitError = "",
                portraitCandidates = emptyList(),
                selectingPortraitCandidateId = "",
                portraitPromptUsed = "",
            )
        }
    }

    /** 关闭立绘对话框；生成或采用进行中时不关，避免状态跑到看不见的地方。 */
    fun dismissPortraitDialog() {
        val snapshot = _uiState.value
        if (snapshot.generatingPortrait || snapshot.selectingPortraitCandidateId.isNotBlank()) return
        _uiState.update {
            it.copy(
                showPortraitDialog = false,
                portraitError = "",
                portraitCandidates = emptyList(),
                portraitPromptUsed = "",
            )
        }
    }

    /**
     * 生成一批立绘候选，等用户点选后再写回头像。
     *
     * [prompt] 留空时服务端按人物档案自动拼画面描述；[model] 非空时先保存模型名，
     * 方便第一次使用；失败只写 [PersonaUiState.portraitError]，不弹窗。
     */
    fun generatePortraitCandidates(prompt: String, model: String, size: String, count: Int) {
        val snapshot = _uiState.value
        if (snapshot.generatingPortrait || snapshot.selectingPortraitCandidateId.isNotBlank()) return
        if (snapshot.runId.isBlank() || snapshot.character.isBlank()) return
        if (count !in 1..4) {
            _uiState.update { it.copy(portraitError = "候选张数需在 1–4 之间。") }
            return
        }
        _uiState.update {
            it.copy(
                generatingPortrait = true,
                portraitError = "",
                portraitCandidates = emptyList(),
                portraitPromptUsed = "",
            )
        }
        viewModelScope.launch {
            try {
                if (model.isNotBlank()) {
                    repository.saveImageModel(model)
                    _uiState.update { it.copy(imageModel = model.trim()) }
                }
                val batch = repository.generatePersonaAvatarCandidates(
                    runId = snapshot.runId,
                    character = snapshot.character,
                    prompt = prompt,
                    size = size,
                    count = count,
                )
                val candidates = batch.candidates.mapNotNull { candidate ->
                    val bytes = runCatching {
                        repository.getPortraitCandidate(snapshot.runId, snapshot.character, candidate.id)
                    }.getOrNull()
                    bytes?.takeIf { it.isNotEmpty() }?.let { PortraitCandidate(candidate.id, it) }
                }
                if (candidates.isEmpty()) {
                    _uiState.update { current ->
                        if (!current.matches(snapshot.runId, snapshot.character)) return@update current
                        current.copy(
                            generatingPortrait = false,
                            portraitError = "候选立绘下载失败，请稍后重试。",
                        )
                    }
                } else {
                    _uiState.update { current ->
                        if (!current.matches(snapshot.runId, snapshot.character)) return@update current
                        current.copy(
                            generatingPortrait = false,
                            portraitCandidates = candidates,
                            portraitPromptUsed = batch.prompt,
                            portraitError = batch.notice,
                        )
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { current ->
                    if (!current.matches(snapshot.runId, snapshot.character)) return@update current
                    current.copy(
                        generatingPortrait = false,
                        portraitError = readableError(error, "生图失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    /** 采用某张候选作为头像；成功后关闭对话框并提示。 */
    fun selectPortraitCandidate(candidateId: String) {
        val snapshot = _uiState.value
        if (snapshot.selectingPortraitCandidateId.isNotBlank() || snapshot.generatingPortrait) return
        if (snapshot.runId.isBlank() || snapshot.character.isBlank()) return
        _uiState.update {
            it.copy(selectingPortraitCandidateId = candidateId, portraitError = "")
        }
        viewModelScope.launch {
            try {
                repository.selectPersonaAvatarCandidate(snapshot.runId, snapshot.character, candidateId)
                _uiState.update { current ->
                    if (!current.matches(snapshot.runId, snapshot.character)) return@update current
                    current.copy(
                        selectingPortraitCandidateId = "",
                        portraitCandidates = emptyList(),
                        portraitPromptUsed = "",
                        showPortraitDialog = false,
                        notice = notice("立绘已更新。"),
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { current ->
                    if (!current.matches(snapshot.runId, snapshot.character)) return@update current
                    current.copy(
                        selectingPortraitCandidateId = "",
                        portraitError = readableError(error, "采用立绘失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    fun load(runId: String, character: String) {
        val normalizedRunId = runId.trim()
        val normalizedCharacter = character.trim()
        if (normalizedRunId.isEmpty() || normalizedCharacter.isEmpty()) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    hasLoaded = false,
                    loadError = "缺少书卷或人物信息，暂时无法打开人物资料。",
                )
            }
            return
        }

        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update {
                PersonaUiState(
                    runId = normalizedRunId,
                    character = normalizedCharacter,
                    isLoading = true,
                )
            }
            try {
                val review = repository.getPersona(normalizedRunId, normalizedCharacter)
                val completeFields = review.cardFields ?: completePersonaFields(review.fields)
                _uiState.update { current ->
                    if (!current.matches(normalizedRunId, normalizedCharacter)) return@update current
                    current.copy(
                        // Keep the route character as the stable API identity. The payload name is
                        // display data and can be normalized differently by imported packages.
                        character = normalizedCharacter,
                        fields = completeFields,
                        isSillyTavernCard = review.cardFields != null,
                        editableProfilePath = review.editableProfilePath,
                        generatedProfilePath = review.generatedProfilePath,
                        isLoading = false,
                        hasLoaded = true,
                        loadError = "",
                    )
                }
                if (review.cardFields == null) {
                    refreshQuality(normalizedRunId, normalizedCharacter, announceFailure = false)
                    refreshRepairProposal(normalizedRunId, normalizedCharacter)
                }
            } catch (error: Throwable) {
                _uiState.update { current ->
                    if (!current.matches(normalizedRunId, normalizedCharacter)) return@update current
                    current.copy(
                        isLoading = false,
                        hasLoaded = false,
                        loadError = readableError(error, "人物资料载入失败，请稍后重试。"),
                    )
                }
            }
        }
    }

    fun updateField(field: String, value: String) {
        _uiState.update { current ->
            val allowed = if (current.isSillyTavernCard) SILLYTAVERN_CARD_FIELDS.any { it.key == field } else field in PERSONA_FIELD_KEYS
            if (!allowed) return@update current
            val nextFields = current.fields.toMutableMap().apply { put(field, value) }
            current.copy(
                fields = nextFields,
                fieldFeedback = current.fieldFeedback - field,
                hasUnsavedChanges = true,
            )
        }
    }

    fun updateReviewNote(value: String) {
        _uiState.update { it.copy(reviewNote = value, hasUnsavedChanges = true) }
    }

    fun applyRepairChange(change: PersonaRepairChangeDto) {
        val snapshot = _uiState.value
        val proposal = snapshot.repairProposal ?: return
        if (change.field !in PERSONA_FIELD_KEYS || change !in proposal.changes) return
        _uiState.update { current ->
            current.copy(
                fields = current.fields.toMutableMap().apply { put(change.field, change.after) },
                appliedRepairFields = current.appliedRepairFields + change.field,
                fieldFeedback = current.fieldFeedback + (
                    change.field to PersonaFieldFeedback(PersonaFeedbackKind.Success, "已应用有原文依据的修复建议，保存前仍可编辑。")
                    ),
                hasUnsavedChanges = true,
            )
        }
    }

    fun applyAllRepairChanges() {
        val proposal = _uiState.value.repairProposal ?: return
        proposal.changes.forEach(::applyRepairChange)
    }

    fun save() {
        val snapshot = _uiState.value
        if (!snapshot.hasLoaded || snapshot.isSaving || snapshot.runId.isBlank() || snapshot.character.isBlank()) return

        val runId = snapshot.runId
        val character = snapshot.character
        val completeFields = if (snapshot.isSillyTavernCard) snapshot.fields else completePersonaFields(snapshot.fields)
        val reviewNote = snapshot.reviewNote.trim()
        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true) }
            try {
                val saved = repository.savePersona(
                    runId = runId,
                    character = character,
                    completeFields = completeFields,
                    reviewNote = reviewNote,
                )
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        character = character,
                        fields = saved.cardFields ?: completePersonaFields(saved.fields),
                        editableProfilePath = saved.editableProfilePath,
                        generatedProfilePath = saved.generatedProfilePath,
                        reviewNote = "",
                        fieldFeedback = emptyMap(),
                        isSaving = false,
                        hasUnsavedChanges = false,
                        notice = notice(if (snapshot.isSillyTavernCard) "角色卡已保存。" else "人物资料已保存，正在刷新质量报告。"),
                    )
                }
                if (!snapshot.isSillyTavernCard) refreshQuality(runId, character, announceFailure = true)
            } catch (error: Throwable) {
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        isSaving = false,
                        notice = notice(readableError(error, "人物资料保存失败，请稍后重试。")),
                    )
                }
            }
        }
    }

    fun delete() {
        val snapshot = _uiState.value
        if (!snapshot.hasLoaded || snapshot.isDeleting || snapshot.isSaving || snapshot.suggestingField != null) return
        val runId = snapshot.runId
        val character = snapshot.character
        viewModelScope.launch {
            _uiState.update { it.copy(isDeleting = true) }
            try {
                repository.deletePersona(runId, character)
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(isDeleting = false, deleted = true)
                }
            } catch (error: Throwable) {
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        isDeleting = false,
                        notice = notice(readableError(error, "人物删除失败，请稍后重试。")),
                    )
                }
            }
        }
    }

    fun suggestField(field: String) {
        val snapshot = _uiState.value
        val spec = PERSONA_FIELD_GROUPS.asSequence()
            .flatMap { it.fields.asSequence() }
            .firstOrNull { it.key == field }
        if (spec?.supportsSuggestion != true) {
            _uiState.update { it.copy(notice = notice("这个字段暂时不支持 AI 补全。")) }
            return
        }
        if (!snapshot.hasLoaded || snapshot.isSaving || snapshot.suggestingField != null) return

        val runId = snapshot.runId
        val character = snapshot.character
        viewModelScope.launch {
            _uiState.update { current ->
                current.copy(
                    suggestingField = field,
                    fieldFeedback = current.fieldFeedback + (
                        field to PersonaFieldFeedback(PersonaFeedbackKind.Loading, "正在生成补全内容…")
                        ),
                )
            }
            try {
                val result = repository.suggestPersonaField(runId, character, field)
                val filled = result.status == "filled" && result.value.isNotBlank()
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    if (filled) {
                        current.copy(
                            fields = current.fields.toMutableMap().apply { put(field, result.value) },
                            suggestingField = null,
                            hasUnsavedChanges = true,
                            fieldFeedback = current.fieldFeedback + (
                                field to PersonaFieldFeedback(
                                    PersonaFeedbackKind.Success,
                                    result.message.ifBlank { "补全内容已填入，确认后请保存。" },
                                )
                                ),
                        )
                    } else {
                        val message = result.message.ifBlank {
                            result.reason.ifBlank { "现有资料不足，暂时无法可靠补全。" }
                        }
                        current.copy(
                            suggestingField = null,
                            fieldFeedback = current.fieldFeedback + (
                                field to PersonaFieldFeedback(PersonaFeedbackKind.Error, message)
                                ),
                            notice = notice(message),
                        )
                    }
                }
            } catch (error: Throwable) {
                val message = readableError(error, "AI 补全失败，请稍后重试或手动填写。")
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        suggestingField = null,
                        fieldFeedback = current.fieldFeedback + (
                            field to PersonaFieldFeedback(PersonaFeedbackKind.Error, message)
                            ),
                        notice = notice(message),
                    )
                }
            }
        }
    }

    fun requestEvolutionProposal(recap: StoryRecapDto? = null) {
        val snapshot = _uiState.value
        if (!snapshot.hasLoaded || snapshot.isBusy) return
        val runId = snapshot.runId
        val character = snapshot.character

        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingEvolution = true) }
            try {
                val proposal = repository.getEvolutionProposal(runId, character, recap)
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        isGeneratingEvolution = false,
                        evolutionProposal = proposal,
                        showEvolutionDialog = true,
                    )
                }
            } catch (error: Throwable) {
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        isGeneratingEvolution = false,
                        notice = notice(readableError(error, "提炼角色成长提案失败，请稍后重试。")),
                    )
                }
            }
        }
    }

    fun applyEvolution(changes: List<PersonaEvolutionChangeDto>) {
        val snapshot = _uiState.value
        if (!snapshot.hasLoaded || snapshot.isBusy || changes.isEmpty()) return
        val runId = snapshot.runId
        val character = snapshot.character

        viewModelScope.launch {
            _uiState.update { it.copy(isApplyingEvolution = true) }
            try {
                val updated = repository.applyEvolution(runId, character, changes)
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        fields = updated.fields,
                        isApplyingEvolution = false,
                        showEvolutionDialog = false,
                        hasUnsavedChanges = false,
                        notice = notice("成功将 ${changes.size} 项角色成长演化合并回人物档案！"),
                    )
                }
                refreshQuality(runId, character, announceFailure = false)
            } catch (error: Throwable) {
                _uiState.update { current ->
                    if (!current.matches(runId, character)) return@update current
                    current.copy(
                        isApplyingEvolution = false,
                        notice = notice(readableError(error, "应用角色成长失败，请重试。")),
                    )
                }
            }
        }
    }

    fun dismissEvolutionDialog() {
        _uiState.update { it.copy(showEvolutionDialog = false) }
    }

    fun dismissNotice(id: Long) {
        _uiState.update { current ->
            if (current.notice?.id == id) current.copy(notice = null) else current
        }
    }

    private suspend fun refreshQuality(
        runId: String,
        character: String,
        announceFailure: Boolean,
    ) {
        try {
            val report = repository.getPersonaQuality(runId, character)
            _uiState.update { current ->
                if (!current.matches(runId, character)) return@update current
                current.copy(quality = report, qualityError = "")
            }
        } catch (error: Throwable) {
            val message = readableError(error, "质量报告暂时不可用。")
            _uiState.update { current ->
                if (!current.matches(runId, character)) return@update current
                current.copy(
                    qualityError = message,
                    notice = if (announceFailure) notice("资料已保存，但$message") else current.notice,
                )
            }
        }
    }

    private suspend fun refreshRepairProposal(runId: String, character: String) {
        try {
            val proposal = repository.getPersonaRepairProposal(runId, character)
            _uiState.update { current ->
                if (!current.matches(runId, character)) return@update current
                val alreadyApplied = proposal.changes.filter { change ->
                    current.fields[change.field].orEmpty().trim() == change.after.trim()
                }.map(PersonaRepairChangeDto::field).toSet()
                current.copy(
                    repairProposal = proposal,
                    repairError = "",
                    appliedRepairFields = alreadyApplied,
                )
            }
        } catch (error: Throwable) {
            _uiState.update { current ->
                if (!current.matches(runId, character)) return@update current
                current.copy(repairError = readableError(error, "自动修复建议暂时不可用。"))
            }
        }
    }

    private fun PersonaUiState.matches(runId: String, character: String): Boolean =
        this.runId == runId && this.character == character

    private fun notice(message: String): PersonaNotice = PersonaNotice(
        id = ++noticeSequence,
        message = message,
    )

    private fun readableError(error: Throwable, fallback: String): String =
        generateSequence(error) { it.cause }
            .mapNotNull { it.message?.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: fallback

}

private fun completePersonaFields(source: Map<String, String>): Map<String, String> =
    LinkedHashMap<String, String>().apply {
        PERSONA_FIELD_KEYS.forEach { key -> put(key, source[key].orEmpty()) }
        source.forEach { (key, value) -> if (key !in this) put(key, value) }
    }

private val SILLYTAVERN_SETTING_FIELDS = listOf(
    PersonaFieldSpec("description", "角色描述"),
    PersonaFieldSpec("personality", "性格摘要"),
    PersonaFieldSpec("scenario", "场景"),
    PersonaFieldSpec("mes_example", "对话示例"),
)

internal val SILLYTAVERN_CARD_FIELDS = SILLYTAVERN_SETTING_FIELDS + listOf(
    PersonaFieldSpec("system_prompt", "系统提示词"),
    PersonaFieldSpec("post_history_instructions", "聊天历史后置指令"),
)

val PERSONA_FIELD_GROUPS: List<PersonaFieldGroup> = listOf(
    PersonaFieldGroup(
        key = "sillytavern",
        title = "SillyTavern 角色卡",
        description = "编辑导出到 SillyTavern 的角色设定和开场。",
        fields = SILLYTAVERN_SETTING_FIELDS.map { it.copy(key = "card_${it.key}") } +
            PersonaFieldSpec("card_first_mes", "开场白"),
    ),
    PersonaFieldGroup(
        key = "identity",
        title = "身份与外在",
        description = "人物是谁、如何看待自己，以及别人第一眼如何认识他。",
        fields = listOf(
            PersonaFieldSpec("core_identity", "核心身份", true),
            PersonaFieldSpec("story_role", "故事位置", true),
            PersonaFieldSpec("identity_anchor", "身份锚点", true),
            PersonaFieldSpec("temperament_type", "气质底色", true),
            PersonaFieldSpec("gender", "性别", true),
            PersonaFieldSpec("age_stage", "年龄阶段", true),
            PersonaFieldSpec("appearance_feature", "外貌辨识", true),
            PersonaFieldSpec("habit_action", "习惯动作", true),
            PersonaFieldSpec("self_cognition", "自我认知", true),
            PersonaFieldSpec("private_self", "私下的一面", true),
            PersonaFieldSpec("others_impression", "他人观感", true),
        ),
    ),
    PersonaFieldGroup(
        key = "motivation",
        title = "动机与判断",
        description = "人物真正想要什么，以及在关键选择前遵循怎样的内在规则。",
        fields = listOf(
            PersonaFieldSpec("soul_goal", "灵魂目标", true),
            PersonaFieldSpec("hidden_desire", "隐秘渴望", true),
            PersonaFieldSpec("inner_conflict", "内在冲突", true),
            PersonaFieldSpec("thinking_style", "思考方式", true),
            PersonaFieldSpec("decision_rules", "决策规则"),
            PersonaFieldSpec("reward_logic", "回报逻辑"),
            PersonaFieldSpec("worldview", "世界观", true),
            PersonaFieldSpec("belief_anchor", "信念支点", true),
            PersonaFieldSpec("moral_bottom_line", "道德底线", true),
        ),
    ),
    PersonaFieldGroup(
        key = "voice",
        title = "对白声音",
        description = "约束人物说话的口气、节奏和反复出现的语言习惯。",
        fields = listOf(
            PersonaFieldSpec("speech_style", "说话方式", true),
            PersonaFieldSpec("cadence", "语句节奏"),
            PersonaFieldSpec("typical_lines", "代表句"),
            PersonaFieldSpec("signature_phrases", "口头禅"),
            PersonaFieldSpec("sentence_openers", "起句习惯"),
            PersonaFieldSpec("sentence_endings", "句尾习惯"),
            PersonaFieldSpec("voice_name", "声线音色"),
            PersonaFieldSpec("voice_pitch", "音调倍率"),
            PersonaFieldSpec("voice_speed", "语速倍率"),
            PersonaFieldSpec("voice_desc", "声线听感描述", true),
        ),
    ),
    PersonaFieldGroup(
        key = "behavior",
        title = "关系、行为与情绪",
        description = "人物如何靠近或排斥他人，以及在压力与情绪中会变成什么样。",
        fields = listOf(
            PersonaFieldSpec("social_mode", "社交模式", true),
            PersonaFieldSpec("restraint_threshold", "失控阈值"),
            PersonaFieldSpec("core_traits", "核心特质", true),
            PersonaFieldSpec("key_bonds", "重要牵系", true),
            PersonaFieldSpec("preference_like", "偏好喜好", true),
            PersonaFieldSpec("dislike_hate", "明显厌恶", true),
            PersonaFieldSpec("forbidden_behaviors", "不会做的事"),
            PersonaFieldSpec("stress_response", "应激反应"),
            PersonaFieldSpec("emotion_model", "情绪底模"),
            PersonaFieldSpec("anger_style", "发怒方式"),
            PersonaFieldSpec("joy_style", "开心方式"),
            PersonaFieldSpec("grievance_style", "委屈方式"),
        ),
    ),
)

val PERSONA_FIELD_KEYS: List<String> = PERSONA_FIELD_GROUPS.flatMap { group ->
    group.fields.map(PersonaFieldSpec::key)
}
