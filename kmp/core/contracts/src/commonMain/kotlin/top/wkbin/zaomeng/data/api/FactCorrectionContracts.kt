package top.wkbin.zaomeng.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One explicitly selectable piece of context; no semantic replacement is guessed. */
@Serializable
data class FactCorrectionCandidateDto(
    val id: String = "",
    /** memory / automatic_memory / world_fact. */
    val kind: String = "",
    val text: String = "",
    @SerialName("source_turn_id") val sourceTurnId: String = "",
    @SerialName("selected_by_default") val selectedByDefault: Boolean = false,
)

@Serializable
data class FactCorrectionPreviewDto(
    @SerialName("source_turn_id") val sourceTurnId: String = "",
    @SerialName("source_speaker") val sourceSpeaker: String = "",
    @SerialName("source_message") val sourceMessage: String = "",
    val candidates: List<FactCorrectionCandidateDto> = emptyList(),
)

@Serializable
data class PreviewFactCorrectionRequest(
    @SerialName("source_turn_id") val sourceTurnId: String,
    @SerialName("source_speaker") val sourceSpeaker: String,
    @SerialName("source_message") val sourceMessage: String,
)

@Serializable
data class SaveFactCorrectionRequest(
    @SerialName("operation_id") val operationId: String,
    @SerialName("source_turn_id") val sourceTurnId: String,
    @SerialName("source_speaker") val sourceSpeaker: String,
    @SerialName("source_message") val sourceMessage: String,
    val text: String,
    /** session = only this dialogue branch; run = every dialogue in this book. */
    val scope: String = "session",
    @SerialName("replaced_memory_ids") val replacedMemoryIds: List<String> = emptyList(),
    @SerialName("replaced_automatic_memory_ids") val replacedAutomaticMemoryIds: List<String> = emptyList(),
    @SerialName("replaced_world_fact_ids") val replacedWorldFactIds: List<String> = emptyList(),
)

@Serializable
data class FactCorrectionDto(
    @SerialName("correction_id") val correctionId: String = "",
    @SerialName("operation_id") val operationId: String = "",
    @SerialName("source_session_id") val sourceSessionId: String = "",
    @SerialName("source_turn_id") val sourceTurnId: String = "",
    @SerialName("source_speaker") val sourceSpeaker: String = "",
    @SerialName("source_message") val sourceMessage: String = "",
    val text: String = "",
    val scope: String = "session",
    /** active / undone. */
    val status: String = "active",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("undone_at") val undoneAt: String = "",
    @SerialName("replaced_memory_ids") val replacedMemoryIds: List<String> = emptyList(),
    @SerialName("replaced_automatic_memory_ids") val replacedAutomaticMemoryIds: List<String> = emptyList(),
    @SerialName("replaced_world_fact_ids") val replacedWorldFactIds: List<String> = emptyList(),
)

@Serializable
data class FactCorrectionsResponse(val items: List<FactCorrectionDto> = emptyList())
