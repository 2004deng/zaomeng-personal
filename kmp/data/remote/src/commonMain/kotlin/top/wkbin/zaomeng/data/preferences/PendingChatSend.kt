package top.wkbin.zaomeng.data.preferences

import kotlinx.serialization.Serializable

/** Only an attempted send is retained; ordinary composer drafts are not stored here. */
@Serializable
data class PendingChatSend(
    val runId: String,
    val sessionId: String,
    val operationId: String,
    val message: String,
    val messageKind: String,
    val speakerOverride: String = "",
    val pacing: String = "normal",
    val includeInnerThoughts: Boolean = false,
    val includeModelReasoning: Boolean = false,
    val suppressTranscriptMessage: Boolean = messageKind == "plot",
    val baselineRevision: Long = 0,
    val baselineCount: Int = 0,
)
