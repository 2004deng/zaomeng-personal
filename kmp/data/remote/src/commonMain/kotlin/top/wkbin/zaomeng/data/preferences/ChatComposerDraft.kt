package top.wkbin.zaomeng.data.preferences

import kotlinx.serialization.Serializable

/** One session's unsent composer contents and controls. */
@Serializable
data class ChatComposerDraft(
    val text: String = "",
    val messageKind: String = "dialogue",
    val pacing: String = "normal",
    val speakerOverride: String = "",
) {
    val isDefault: Boolean
        get() = text.isBlank() && messageKind == "dialogue" && pacing == "normal" && speakerOverride.isBlank()
}
