package top.wkbin.zaomeng.feature.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.*
import top.wkbin.zaomeng.data.*
import top.wkbin.zaomeng.data.api.*
import top.wkbin.zaomeng.data.preferences.AppPreferencesRepository
import top.wkbin.zaomeng.data.preferences.PendingChatSend
import top.wkbin.zaomeng.domain.chat.ChatSessionGateway
import top.wkbin.zaomeng.domain.chat.LoadChatSessionUseCase
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatFailedSendTest {
    private val dispatcher = StandardTestDispatcher()
    private val stores = mutableListOf<ViewModelStore>()
    @BeforeTest fun before() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun after() { stores.forEach { it.clear() }; Dispatchers.resetMain() }

    @Test
    fun `failed send retains message across reopen without sending automatically`() = runTest(dispatcher) {
        val f = Fixture()
        val first = viewModel(f)
        first.load("run", "session")
        advanceUntilIdle()
        first.updateDraft("不要丢掉这一句")
        first.send()
        advanceUntilIdle()
        val operationId = first.state.value.failedOperationId
        assertEquals("不要丢掉这一句", first.state.value.pendingUserMessage?.message)
        assertEquals(PendingUserMessageStatus.Failed, first.state.value.pendingUserMessage?.status)
        assertEquals(operationId, f.preferences.getPendingChatSend("run", "session")?.operationId)
        val reopened = viewModel(f)
        reopened.load("run", "session")
        advanceUntilIdle()
        assertEquals("不要丢掉这一句", reopened.state.value.pendingUserMessage?.message)
        assertEquals(operationId, reopened.state.value.failedOperationId)
        assertEquals(1, f.requests.size)
        assertEquals(f.session.transcript, reopened.state.value.session?.transcript)
        assertFalse(reopened.state.value.canSend)
    }

    @Test
    fun `delete removes only the failed send and keeps committed transcript`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("失败后删除")
        vm.send()
        advanceUntilIdle()
        val baseline = vm.state.value.session?.transcript
        vm.discardFailedSend()
        advanceUntilIdle()
        assertNull(vm.state.value.pendingUserMessage)
        assertTrue(vm.state.value.failedMessage.isEmpty())
        assertTrue(vm.state.value.draft.isEmpty())
        assertNull(f.preferences.getPendingChatSend("run", "session"))
        assertEquals(baseline, vm.state.value.session?.transcript)
        assertEquals(1, f.requests.size)
    }

    @Test
    fun `retry reuses operation and frozen controls then clears retained send on completion`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("原来的发送")
        vm.send()
        advanceUntilIdle()
        f.preferences.setShowModelReasoning(true)
        advanceUntilIdle()
        val appended = listOf(TranscriptItemDto(role = "user", message = "原来的发送", turnId = "turn"),
            TranscriptItemDto(role = "character", speaker = "角色", message = "收到", turnId = "turn"))
        f.event = DialogueStreamEvent.Complete(f.session.copy(revision = 2, transcriptCount = 3), false,
            turnId = "turn", appendedTranscript = appended, transcriptCount = 3)
        vm.retryLastSend()
        advanceUntilIdle()
        assertEquals(2, f.requests.size)
        assertEquals(f.requests[0][4], f.requests[1][4])
        assertEquals(false, f.requests[1][9], "retry must use the original model-reasoning control")
        assertEquals(3, vm.state.value.session?.transcript?.size)
        assertNull(vm.state.value.pendingUserMessage)
        assertNull(f.preferences.getPendingChatSend("run", "session"))
    }

    @Test
    fun `edit restores original kind and text while direct new sends cannot overwrite failure`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.selectMessageKind("narration")
        vm.updateDraft("原旁白")
        vm.send()
        advanceUntilIdle()
        vm.updateDraft("不能替换")
        vm.send()
        advanceUntilIdle()
        assertEquals(1, f.requests.size)
        assertEquals("原旁白", vm.state.value.failedMessage)
        vm.editFailedSend()
        advanceUntilIdle()
        assertEquals("原旁白", vm.state.value.draft)
        assertEquals("narration", vm.state.value.messageKind)
        assertNull(f.preferences.getPendingChatSend("run", "session"))
    }

    @Test
    fun `unknown outcome cannot be resent or deleted before reconciliation`() = runTest(dispatcher) {
        val f = Fixture()
        f.operationUnavailable = true
        f.event = null // EOF without a completion receipt.
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("断流仍保留")
        vm.send()
        advanceUntilIdle()
        assertFalse(vm.state.value.sending)
        assertTrue(vm.state.value.sendOutcomeUnknown)
        vm.retryLastSend()
        vm.discardFailedSend()
        advanceUntilIdle()
        assertEquals(1, f.requests.size)
        assertNotNull(f.preferences.getPendingChatSend("run", "session"))
        assertEquals("断流仍保留", vm.state.value.pendingUserMessage?.message)
    }

    @Test
    fun `local save failure prevents network send and retains original content`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        f.data.failWrites = true
        vm.updateDraft("写盘失败也不能丢")
        vm.send()
        advanceUntilIdle()
        assertTrue(f.requests.isEmpty())
        assertEquals("写盘失败也不能丢", vm.state.value.pendingUserMessage?.message)
        assertFalse(vm.state.value.sending)
    }

    @Test
    fun `failed local deletion leaves the retained message actionable`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("删除失败仍保留")
        vm.send()
        advanceUntilIdle()
        f.data.failWrites = true
        vm.discardFailedSend()
        advanceUntilIdle()
        assertEquals("删除失败仍保留", vm.state.value.pendingUserMessage?.message)
        assertNotNull(f.preferences.getPendingChatSend("run", "session"))
        assertFalse(vm.state.value.recovering)
        assertTrue(vm.state.value.error.isNotBlank())
    }

    @Test
    fun `outbox isolates sessions refuses replacement and removes only matching operation`() = runTest(dispatcher) {
        val data = MemoryPreferences()
        val preferences = AppPreferencesRepository(data)
        val a = PendingChatSend("run", "a", "op-a", "A", "dialogue")
        val b = PendingChatSend("run", "b", "op-b", "B", "dialogue")
        preferences.savePendingChatSend(a)
        preferences.savePendingChatSend(b)
        assertFailsWith<IllegalArgumentException> { preferences.savePendingChatSend(a.copy(operationId = "different", message = "替换")) }
        preferences.removePendingChatSend("run", "a", "wrong-operation")
        assertEquals(a, AppPreferencesRepository(data).getPendingChatSend("run", "a"))
        preferences.forgetSession("run", "a")
        assertNull(preferences.getPendingChatSend("run", "a"))
        assertEquals(b, preferences.getPendingChatSend("run", "b"))
        preferences.forgetRun("run")
        assertNull(preferences.getPendingChatSend("run", "b"))
    }

    private fun viewModel(f: Fixture): ChatViewModel = ChatViewModel(f.dialogue, f.sessions,
        proxy { name, _ -> if (name == "listPlugins") emptyList<Any>() else error(name) },
        proxy { name, _ -> error(name) }, f.preferences, LoadChatSessionUseCase(f.gateway))
        .also { stores += ViewModelStore().apply { put("chat", it) } }

    private class Fixture {
        val data = MemoryPreferences()
        val preferences = AppPreferencesRepository(data)
        val session = DialogueSessionDto(runId = "run", sessionId = "session", status = "ready", revision = 1,
            transcriptCount = 1, transcript = listOf(TranscriptItemDto(role = "character", speaker = "角色", message = "已有消息", turnId = "earlier")))
        val requests = mutableListOf<List<Any?>>()
        var event: DialogueStreamEvent? = DialogueStreamEvent.Failure("模型暂不可用", true)
        var operationUnavailable = false
        val sessions = proxy<SessionRepository> { name, _ -> when (name) {
            "getSessionOperation" -> {
                if (operationUnavailable) throw IllegalStateException("离线")
                DialogueOperationStatusResponse(status = "failed", retryable = true, failureMessage = "模型暂不可用")
            }
            "getSession" -> session
            else -> error(name)
        } }
        val dialogue = proxy<DialogueRepository> { name, args -> when (name) {
            "streamReply" -> {
                requests += args.toList()
                flow { event?.let { emit(it) } }
            }
            "getDialogueMemoryQuality" -> MemoryQualityReportDto()
            else -> error(name)
        } }
        val gateway = proxy<ChatSessionGateway> { name, _ -> when (name) {
            "listSessions" -> listOf(session)
            "getSession", "recoverSession" -> session
            "getDialogueMemoryQuality" -> MemoryQualityReportDto()
            else -> error(name)
        } }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        var failWrites = false
        private val values = MutableStateFlow<Preferences>(emptyPreferences())
        private val lock = Mutex()
        override val data = values
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = lock.withLock {
            check(!failWrites) { "本机存储暂时不可写" }
            transform(values.value).also { values.value = it }
        }
    }

    private companion object {
        inline fun <reified T> proxy(noinline invoke: (String, Array<out Any?>) -> Any?): T {
            val type = T::class.java
            return type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> invoke(method.name, args ?: emptyArray()) })
        }
    }
}
