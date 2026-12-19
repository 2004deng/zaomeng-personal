package top.wkbin.zaomeng.feature.chat

internal data class TranscriptScrollInput(
    val visibleCount: Int,
    val transcriptSize: Int,
    val firstKey: String,
    val sceneImageVersion: String,
    val sceneImageAvailable: Boolean,
    val showHistoryHeader: Boolean,
    val lastContentIndex: Int,
    val followNewMessages: Boolean,
    val onlyOpening: Boolean,
)

internal data class TranscriptScrollState(
    val previousVisibleCount: Int,
    val previousFirstKey: String = "",
    val previousSceneImageVersion: String = "",
)

internal data class TranscriptScrollDecision(
    val nextState: TranscriptScrollState,
    val revealSceneImageIndex: Int? = null,
    val scrollToBottomIndex: Int? = null,
    val addedCount: Int = 0,
)

internal fun decideTranscriptScroll(
    input: TranscriptScrollInput,
    state: TranscriptScrollState,
): TranscriptScrollDecision {
    // 向上加载历史会整体前插：首条 key 变化且数量增加视为 prepend，不纳入“新消息”计数
    val prepended = input.firstKey.isNotBlank() &&
        input.firstKey != state.previousFirstKey &&
        input.transcriptSize != state.previousVisibleCount
    val added = if (prepended) {
        0
    } else {
        (input.visibleCount - state.previousVisibleCount).coerceAtLeast(0)
    }
    val sceneImageChanged = input.sceneImageVersion != state.previousSceneImageVersion
    val revealSceneImage = sceneImageChanged &&
        input.sceneImageAvailable &&
        input.sceneImageVersion.isNotBlank()
    val nextState = state.copy(
        previousVisibleCount = input.visibleCount,
        previousFirstKey = input.firstKey,
        previousSceneImageVersion = when {
            input.sceneImageVersion.isBlank() -> ""
            sceneImageChanged && !input.sceneImageAvailable -> state.previousSceneImageVersion
            else -> input.sceneImageVersion
        },
    )
    return when {
        revealSceneImage -> TranscriptScrollDecision(
            nextState = nextState,
            revealSceneImageIndex = if (input.showHistoryHeader) 1 else 0,
        )
        input.followNewMessages && !input.onlyOpening -> TranscriptScrollDecision(
            nextState = nextState,
            scrollToBottomIndex = input.lastContentIndex,
        )
        else -> TranscriptScrollDecision(nextState = nextState, addedCount = added)
    }
}
