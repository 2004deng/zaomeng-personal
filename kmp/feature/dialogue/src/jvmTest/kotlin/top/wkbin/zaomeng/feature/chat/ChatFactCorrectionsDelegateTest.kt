package top.wkbin.zaomeng.feature.chat

import java.lang.reflect.Proxy
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import top.wkbin.zaomeng.data.DialogueRepository
import top.wkbin.zaomeng.data.api.FactCorrectionCandidateDto
import top.wkbin.zaomeng.data.api.FactCorrectionDto
import top.wkbin.zaomeng.data.api.FactCorrectionPreviewDto
import top.wkbin.zaomeng.data.api.FactCorrectionsResponse
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.SaveFactCorrectionRequest
import top.wkbin.zaomeng.data.api.TranscriptItemDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFactCorrectionsDelegateTest {
    private val source = TranscriptItemDto(turnId = "turn-1", speaker = "甲", message = "甲知道身份")
    private fun initialState() = ChatUiState(
        runId = "run", sessionId = "session", loading = false,
        session = DialogueSessionDto(runId = "run", sessionId = "session", transcript = listOf(source)),
    )
    private fun preview() = FactCorrectionPreviewDto(source.turnId, source.speaker, source.message,
        listOf(FactCorrectionCandidateDto("fixed", "memory", "旧固定记忆"), FactCorrectionCandidateDto("auto", "automatic_memory", "旧自动记忆")))
    private fun saved(request: SaveFactCorrectionRequest) = FactCorrectionDto(
        correctionId = "fix-1", operationId = request.operationId, sourceSessionId = "session",
        sourceTurnId = request.sourceTurnId, sourceSpeaker = request.sourceSpeaker,
        sourceMessage = request.sourceMessage, text = request.text, scope = request.scope,
        replacedMemoryIds = request.replacedMemoryIds, replacedAutomaticMemoryIds = request.replacedAutomaticMemoryIds,
    )

    @Test
    fun `saving selected context preserves loaded history and does not mutate ordinary chat draft`() = runBlocking {
        var state = initialState().copy(draft = "下一句话")
        var request: SaveFactCorrectionRequest? = null
        val delegate = ChatFactCorrectionsDelegate(repository { name, args ->
            when (name) {
                "previewFactCorrection" -> preview()
                "saveFactCorrection" -> (args!![2] as SaveFactCorrectionRequest).also { request = it }.let(::saved)
                else -> error(name)
            }
        }, this, { state }, { state = it(state) })
        delegate.open(source)
        coroutineContext.job.children.toList().joinAll()
        assertTrue(state.factCorrectionDraft!!.selected.isEmpty())
        delegate.changeText("甲尚不知道身份")
        delegate.changeScope("run")
        delegate.toggleCandidate("memory:fixed")
        delegate.save()
        coroutineContext.job.children.toList().joinAll()
        assertEquals("run", request!!.scope)
        assertEquals(listOf("fixed"), request!!.replacedMemoryIds)
        assertTrue(request!!.replacedAutomaticMemoryIds.isEmpty())
        assertEquals("下一句话", state.draft)
        assertEquals(listOf(source), state.session!!.transcript)
        assertNull(state.factCorrectionDraft)
        assertEquals("甲尚不知道身份", state.factCorrections.single().text)
        assertTrue(state.toolBusy.isBlank())
    }

    @Test
    fun `lost save response recovers only matching operation receipt`() = runBlocking {
        var state = initialState()
        var receipt: FactCorrectionDto? = null
        var writes = 0
        val delegate = ChatFactCorrectionsDelegate(repository { name, args ->
            when (name) {
                "previewFactCorrection" -> preview()
                "saveFactCorrection" -> { writes++; receipt = saved(args!![2] as SaveFactCorrectionRequest); error("连接中断") }
                "listFactCorrections" -> FactCorrectionsResponse(listOf(FactCorrectionDto(operationId = "unrelated"), receipt!!))
                else -> error(name)
            }
        }, this, { state }, { state = it(state) })
        delegate.open(source)
        coroutineContext.job.children.toList().joinAll()
        delegate.changeText("正确事实")
        delegate.save()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1, writes)
        assertNull(state.factCorrectionDraft)
        assertEquals(receipt, state.factCorrections.single())
    }

    @Test
    fun `unknown save freezes payload and retries the same operation instead of making a duplicate`() = runBlocking {
        var state = initialState()
        val requests = mutableListOf<SaveFactCorrectionRequest>()
        val delegate = ChatFactCorrectionsDelegate(repository { name, args ->
            when (name) {
                "previewFactCorrection" -> preview()
                "saveFactCorrection" -> {
                    val request = args!![2] as SaveFactCorrectionRequest
                    requests += request
                    if (requests.size == 1) error("网络断开") else saved(request)
                }
                "listFactCorrections" -> FactCorrectionsResponse(listOf(FactCorrectionDto(operationId = "unrelated")))
                else -> error(name)
            }
        }, this, { state }, { state = it(state) })
        delegate.open(source)
        coroutineContext.job.children.toList().joinAll()
        delegate.changeText("正确事实")
        delegate.save()
        coroutineContext.job.children.toList().joinAll()
        assertTrue(state.factCorrectionDraft!!.saveAttempted)
        assertFalse(state.factCorrectionDraft!!.editable)
        assertTrue(state.factCorrectionDraft!!.error.isNotBlank())
        delegate.changeText("不能混入重试的新内容")
        delegate.changeScope("run")
        delegate.save()
        coroutineContext.job.children.toList().joinAll()
        assertEquals(2, requests.size)
        assertEquals(requests[0], requests[1])
        assertNull(state.factCorrectionDraft)
    }

    @Test
    fun `preview result from a replaced session cannot leak to current chat`() = runBlocking {
        var state = initialState()
        lateinit var delegate: ChatFactCorrectionsDelegate
        delegate = ChatFactCorrectionsDelegate(repository { name, _ ->
            check(name == "previewFactCorrection")
            delegate.cancel()
            state = initialState().copy(sessionId = "other-session")
            preview()
        }, this, { state }, { state = it(state) })
        delegate.open(source)
        coroutineContext.job.children.toList().joinAll()
        assertEquals("other-session", state.sessionId)
        assertNull(state.factCorrectionDraft)
        assertTrue(state.factCorrections.isEmpty())
        assertTrue(state.toolBusy.isBlank())
    }

    @Test
    fun `undo preserves later chat state and only updates matching correction record`() = runBlocking {
        val fix = FactCorrectionDto(correctionId = "fix", scope = "run", text = "正确事实")
        val other = FactCorrectionDto(correctionId = "other", text = "另一条")
        var state = initialState().copy(factCorrections = listOf(fix, other), factCorrectionsVisible = true, draft = "稍后发送")
        val delegate = ChatFactCorrectionsDelegate(repository { name, _ ->
            check(name == "undoFactCorrection")
            fix.copy(status = "undone")
        }, this, { state }, { state = it(state) })
        delegate.undo("fix")
        coroutineContext.job.children.toList().joinAll()
        assertEquals("undone", state.factCorrections.single { it.correctionId == "fix" }.status)
        assertEquals(other, state.factCorrections.single { it.correctionId == "other" })
        assertEquals("稍后发送", state.draft)
        assertEquals(listOf(source), state.session!!.transcript)
    }

    private fun repository(invoke: (String, Array<out Any?>?) -> Any): DialogueRepository =
        Proxy.newProxyInstance(DialogueRepository::class.java.classLoader, arrayOf(DialogueRepository::class.java)) { _, method, args ->
            invoke(method.name, args)
        } as DialogueRepository
}
