package top.wkbin.zaomeng.feature.chat

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import top.wkbin.zaomeng.data.DialogueRepository
import top.wkbin.zaomeng.data.SessionRepository
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.DialogueStreamEvent
import top.wkbin.zaomeng.data.api.MemoryQualityReportDto
import top.wkbin.zaomeng.data.api.TranscriptItemDto

@OptIn(ExperimentalCoroutinesApi::class)
class ChatStreamUiBehaviorTest {
    @Test
    fun `first message is visible immediately even when inner thought arrives first`() = runTest {
        val chat = StreamingChat(this)
        try {
            chat.start()
            chat.emit(delta("先想一想", field = "inner_thought"))
            runCurrent()
            assertEquals("先想一想", chat.state.streamingReplies.single().innerThought)

            chat.emit(delta("你"))
            runCurrent()

            assertEquals("你", chat.state.streamingReplies.single().text)
            assertTrue(chat.state.sending)
            assertEquals(0L, testScheduler.currentTime)
        } finally {
            chat.cancel()
        }
    }

    @Test
    fun `reset discards queued content and immediately displays the retry first message`() = runTest {
        val chat = StreamingChat(this)
        try {
            chat.start()
            chat.emit(delta("旧正文"))
            runCurrent()
            chat.emit(delta("丢弃的心声", field = "inner_thought"))
            runCurrent()

            chat.emit(DialogueStreamEvent.Reset("重新生成"))
            runCurrent()
            assertTrue(chat.state.streamingReplies.isEmpty())
            chat.emit(delta("新心声", field = "inner_thought"))
            runCurrent()
            chat.emit(delta("新正文"))
            runCurrent()

            val reply = chat.state.streamingReplies.single()
            assertEquals("新正文", reply.text)
            assertEquals("新心声", reply.innerThought)
            assertEquals(0L, testScheduler.currentTime)
            advanceUntilIdle()
            assertEquals(reply, chat.state.streamingReplies.single())
        } finally {
            chat.cancel()
        }
    }

    @Test
    fun `lightweight completion preserves narration and history without duplicate or delayed replies`() = runTest {
        val previous = TranscriptItemDto(speaker = "林晚", message = "之前的对话", turnId = "previous")
        val chat = StreamingChat(this, baseline = listOf(previous))
        try {
            chat.start()
            chat.emit(DialogueStreamEvent.Delta(index = 3, speaker = "旁白", role = "scene", text = "夜色降临。"))
            runCurrent()
            val narration = chat.state.streamingReplies.single()
            assertEquals(3, narration.index)
            assertEquals("scene", narration.role)
            assertEquals("夜色降临。", narration.text)
            assertTrue(narration.innerThought.isEmpty())
            assertEquals(0L, testScheduler.currentTime)

            chat.emit(delta("你好").copy(index = 5))
            chat.emit(delta("终于见到你", field = "inner_thought").copy(index = 5))
            runCurrent()
            advanceUntilIdle()
            assertEquals(listOf(3, 5), chat.state.streamingReplies.map { it.index })
            assertEquals("", chat.state.streamingReplies[0].innerThought)
            assertEquals("终于见到你", chat.state.streamingReplies[1].innerThought)
            chat.emit(delta("！").copy(index = 5))
            runCurrent()

            val appended = listOf(
                TranscriptItemDto(speaker = "旁白", message = "夜色降临。", role = "scene", turnId = "turn"),
                TranscriptItemDto(speaker = "林晚", message = "你好！", innerThought = "终于见到你", turnId = "turn"),
            )
            val complete = DialogueStreamEvent.Complete(
                session = chat.state.session!!.copy(revision = 8, transcript = emptyList(), transcriptCount = 3),
                replayed = false,
                operationId = "operation",
                turnId = "turn",
                baseRevision = 7,
                committedRevision = 8,
                appendedTranscript = appended,
                transcriptCount = 3,
            )
            chat.emit(complete)
            runCurrent()

            assertFalse(chat.state.sending)
            assertEquals(listOf(previous) + appended, chat.state.session?.transcript)
            assertEquals(3, chat.state.session?.transcriptCount)
            assertTrue(chat.state.streamingReplies.isEmpty())
            assertNull(chat.state.pendingUserMessage)
            assertTrue(chat.state.error.isBlank())
            val completed = chat.state
            chat.emit(complete.copy(replayed = true))
            runCurrent()
            advanceUntilIdle()
            assertEquals(completed, chat.state)
        } finally {
            chat.cancel()
        }
    }

    private fun delta(text: String, field: String = "message") = DialogueStreamEvent.Delta(
        index = 0,
        speaker = "林晚",
        role = "character",
        text = text,
        field = field,
    )

    private class StreamingChat(scope: CoroutineScope, baseline: List<TranscriptItemDto> = emptyList()) {
        private val events = Channel<DialogueStreamEvent>(Channel.UNLIMITED)
        var state = ChatUiState(
            runId = "run",
            sessionId = "session",
            session = DialogueSessionDto(
                runId = "run", sessionId = "session", status = "ready", revision = 7,
                transcript = baseline, transcriptCount = baseline.size,
            ),
            loading = false,
            includeInnerThoughts = true,
        )
            private set
        private val engine = ChatStreamEngine(
            dialogue = repository<DialogueRepository> { method ->
                when (method) {
                    "streamReply" -> events.receiveAsFlow()
                    "getDialogueMemoryQuality" -> MemoryQualityReportDto()
                    else -> error("Unexpected call to $method")
                }
            },
            sessions = repository<SessionRepository>(),
            scope = scope,
            currentState = { state },
            updateState = { transform -> state = transform(state) },
        )

        fun start() = engine.start(state, message = "你好", messageKind = "dialogue", operationId = "operation")

        fun emit(event: DialogueStreamEvent) {
            check(events.trySend(event).isSuccess)
        }

        fun cancel() {
            engine.cancel()
            events.close()
        }
    }

    companion object {
        private inline fun <reified T> repository(
            noinline invoke: (String) -> Any = { error("Unexpected call to $it") },
        ): T {
            val type = T::class.java
            return type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                invoke(method.name)
            })
        }
    }
}
