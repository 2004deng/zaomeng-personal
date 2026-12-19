package top.wkbin.zaomeng.feature.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TranscriptScrollPolicyTest {
    private val state = TranscriptScrollState(
        previousVisibleCount = 20,
        previousFirstKey = "turn-1",
        previousSceneImageVersion = "",
    )

    private fun input(
        visibleCount: Int = 20,
        transcriptSize: Int = 20,
        firstKey: String = "turn-1",
        sceneImageVersion: String = "scene-v1",
        sceneImageAvailable: Boolean = true,
        showHistoryHeader: Boolean = false,
        lastContentIndex: Int = 20,
        followNewMessages: Boolean = true,
        onlyOpening: Boolean = false,
    ) = TranscriptScrollInput(
        visibleCount = visibleCount,
        transcriptSize = transcriptSize,
        firstKey = firstKey,
        sceneImageVersion = sceneImageVersion,
        sceneImageAvailable = sceneImageAvailable,
        showHistoryHeader = showHistoryHeader,
        lastContentIndex = lastContentIndex,
        followNewMessages = followNewMessages,
        onlyOpening = onlyOpening,
    )

    @Test
    fun `a newly generated scene image is revealed instead of staying below the fold`() {
        val decision = decideTranscriptScroll(input(), state)

        assertEquals(0, decision.revealSceneImageIndex)
        assertNull(decision.scrollToBottomIndex)
        assertEquals("scene-v1", decision.nextState.previousSceneImageVersion)
    }

    @Test
    fun `an existing scene image does not steal the initial scroll position`() {
        val decision = decideTranscriptScroll(
            input(sceneImageVersion = "scene-v1"),
            state.copy(previousSceneImageVersion = "scene-v1"),
        )

        assertNull(decision.revealSceneImageIndex)
        assertEquals(20, decision.scrollToBottomIndex)
    }

    @Test
    fun `scene image reveal accounts for the history header`() {
        val decision = decideTranscriptScroll(
            input(showHistoryHeader = true, lastContentIndex = 21),
            state,
        )

        assertEquals(1, decision.revealSceneImageIndex)
    }

    @Test
    fun `ordinary messages keep their existing scroll and unseen behavior`() {
        val added = decideTranscriptScroll(
            input(
                visibleCount = 22,
                lastContentIndex = 21,
                followNewMessages = false,
                sceneImageVersion = "",
                sceneImageAvailable = false,
            ),
            state,
        )
        assertEquals(2, added.addedCount)
        assertNull(added.scrollToBottomIndex)

        val bottom = decideTranscriptScroll(
            input(
                visibleCount = 22,
                lastContentIndex = 21,
                sceneImageVersion = "",
                sceneImageAvailable = false,
            ),
            state,
        )
        assertEquals(21, bottom.scrollToBottomIndex)
        assertEquals(0, bottom.addedCount)
    }

    @Test
    fun `prepending earlier history is not counted as unseen messages`() {
        val decision = decideTranscriptScroll(
            input(
                visibleCount = 22,
                transcriptSize = 22,
                firstKey = "turn-0",
                followNewMessages = false,
                sceneImageVersion = "",
                sceneImageAvailable = false,
            ),
            state.copy(previousVisibleCount = 20, previousFirstKey = "turn-1"),
        )

        assertEquals(0, decision.addedCount)
    }
}
