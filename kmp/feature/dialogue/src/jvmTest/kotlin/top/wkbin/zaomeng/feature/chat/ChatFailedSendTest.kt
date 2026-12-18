package top.wkbin.zaomeng.feature.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.*
import top.wkbin.zaomeng.data.*
import top.wkbin.zaomeng.data.api.*
import top.wkbin.zaomeng.data.preferences.AppPreferencesRepository
import top.wkbin.zaomeng.data.preferences.ChatComposerDraft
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
    fun `model errors retain inline failure and retry state without creating notices`() = runTest(dispatcher) {
        for (message in listOf("模型服务限流（429）：请稍后重试", "模型服务错误（503）：请稍后重试")) {
            val f = Fixture().apply {
                event = DialogueStreamEvent.Failure(message, true)
                operationFailureMessage = message
            }
            val vm = viewModel(f)
            vm.load("run", "session")
            advanceUntilIdle()
            vm.updateDraft("失败后仍然保留的消息")
            vm.send()
            advanceUntilIdle()

            val state = vm.state.value
            val pending = assertNotNull(state.pendingUserMessage)
            assertContains(state.error, message)
            assertContains(pending.statusText, message)
            assertEquals(PendingUserMessageStatus.Failed, pending.status)
            assertTrue(pending.retryable)
            assertTrue(state.notice.isBlank(), "模型错误不能转成会弹出的操作通知")
            assertFalse(state.sending)
            assertEquals("失败后仍然保留的消息", pending.message)
            val operationId = state.failedOperationId

            vm.retryLastSend()
            advanceUntilIdle()
            assertEquals(2, f.requests.size)
            assertEquals(operationId, vm.state.value.failedOperationId)
            assertTrue(vm.state.value.notice.isBlank())
        }
    }

    @Test
    fun `continuous observe model failure pauses without creating popup notice`() = runTest(dispatcher) {
        for (message in listOf("模型服务限流（429）", "模型服务错误（503）")) {
            val gate = CompletableDeferred<DialogueStreamEvent?>()
            val f = Fixture(mode = "observe").apply {
                gatedEvent = gate
                operationFailureMessage = message
            }
            val vm = viewModel(f)
            vm.load("run", "session")
            advanceUntilIdle()
            vm.toggleContinuousObserve()
            advanceUntilIdle()
            assertTrue(vm.state.value.continuousObserveEnabled)
            vm.clearNotice()

            gate.complete(DialogueStreamEvent.Failure(message, true))
            advanceUntilIdle()

            assertFalse(vm.state.value.continuousObserveEnabled)
            assertFalse(vm.state.value.sending)
            assertContains(vm.state.value.error, message)
            assertTrue(vm.state.value.notice.isBlank(), "连续旁观失败不能产生弹出通知")
            assertTrue(showInlineError(vm.state.value), "连续旁观失败必须留在页面内错误提示里")
            assertNull(vm.state.value.pendingUserMessage)
            assertEquals(1, f.requests.size, "生成失败应暂停，不自动继续请求")
        }
    }

    @Test
    fun `page keeps non-send errors visible until the user dismisses them`() = runTest(dispatcher) {
        val f = Fixture()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("会失败的这句")
        vm.send()
        advanceUntilIdle()
        val failedOperationId = vm.state.value.failedOperationId

        // 失败待重发时再次发送：原先只有 Snackbar 会提示，现在必须留在页面上。
        vm.send()
        advanceUntilIdle()
        assertTrue(showInlineError(vm.state.value), "非发送失败的报错也必须可见")
        assertContains(vm.state.value.error, "重新发送")
        assertEquals(failedOperationId, vm.state.value.failedOperationId, "错误提示不能清掉待重发的发送")

        vm.clearError()
        advanceUntilIdle()
        assertFalse(showInlineError(vm.state.value))
    }

    @Test
    fun `scene image dialog saves chosen model and sends custom prompt`() = runTest(dispatcher) {
        val f = Fixture()
        val images = FakeImageRepository()
        val vm = viewModel(f, images)
        vm.load("run", "session")
        advanceUntilIdle()

        vm.openSceneImageDialog()
        advanceUntilIdle()
        assertTrue(vm.state.value.sceneImageDialogVisible)
        assertEquals("sensenova-u1.6-lite", vm.state.value.sceneImageModel)
        assertTrue(vm.state.value.sceneImageModelOptions.any { it.id == "sensenova-u1.6-lite" })

        vm.updateSceneImagePrompt("雨夜旧宅，两个人隔着门槛对望")
        vm.updateSceneImageModel("sensenova-u1.5-lite")
        vm.generateSceneImage()
        assertFalse(vm.state.value.sceneImageDialogVisible, "开始生成后应立即释放聊天输入区")
        assertTrue(vm.state.value.generatingSceneImage)
        advanceUntilIdle()

        assertEquals("sensenova-u1.5-lite", images.savedModel)
        assertEquals("雨夜旧宅，两个人隔着门槛对望", images.lastPrompt)
        assertEquals("run", images.lastRunId)
        assertEquals("session", images.lastKind)
        assertEquals("session", images.lastId)
        assertFalse(vm.state.value.sceneImageDialogVisible)
        assertEquals("scene-v1", vm.state.value.sceneImageVersion)
        assertTrue(vm.state.value.sceneImage!!.contentEquals(byteArrayOf(9, 8, 7)))
    }

    @Test
    fun `chat model dialog switches channel and saves chosen model`() = runTest(dispatcher) {
        val f = Fixture()
        val models = FakeModelSettingsRepository()
        val vm = viewModel(f, modelSettings = models)
        vm.load("run", "session")
        advanceUntilIdle()

        vm.openChatModelDialog()
        advanceUntilIdle()
        assertTrue(vm.state.value.chatModelDialogVisible)
        assertEquals("GLM-5.3 高", vm.state.value.chatModelLabel)
        assertTrue(vm.state.value.chatModelOptionsByProfile["profile-a"].orEmpty().contains("kimi-k3"))

        vm.selectChatModelProfile("profile-b")
        advanceUntilIdle()
        assertEquals("profile-b", models.activeId)
        assertEquals("日日新 6.8 Flash-Lite 不思考", vm.state.value.chatModelLabel)

        vm.saveChatModel("kimi-k3")
        advanceUntilIdle()
        assertEquals("kimi-k3", models.lastSavedModel)
        assertEquals("profile-b", models.lastSavedProfileId)
        assertEquals("Kimi K3 不思考", vm.state.value.chatModelLabel)
        assertTrue(vm.state.value.chatModelDialogVisible)

        vm.selectChatReasoningEffort("auto")
        advanceUntilIdle()
        assertEquals("auto", models.lastSavedReasoningEffort)
        assertEquals("Kimi K3 自动", vm.state.value.chatModelLabel)
    }

    @Test
    fun `chat model choices hide image-only models and use friendly titles`() {
        val profile = ModelProfileDto(
            profileId = "profile-a",
            name = "渠道A",
            provider = "openai-compatible",
            model = "sensenova-6.8-flash-lite",
            baseUrl = "https://token.sensenova.cn/v1",
        )
        val choices = chatModelChoices(
            profile,
            listOf("glm-5.3", "kimi-k3", "sensenova-u1.6-lite", "unknown-model"),
        )
        assertTrue(choices.any { it.id == "glm-5.3" && it.title == "GLM-5.3" })
        assertTrue(choices.any { it.id == "unknown-model" && it.title == "unknown-model" })
        assertFalse(choices.any { it.id == "sensenova-u1.6-lite" })
    }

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
    fun `reconciliation replays the same operation when its receipt is still generating`() = runTest(dispatcher) {
        val f = Fixture()
        f.operationStatus = "generating"
        val appended = listOf(
            TranscriptItemDto(role = "user", message = "核对中的消息", turnId = "op-retained"),
            TranscriptItemDto(role = "character", speaker = "角色", message = "已恢复的回复", turnId = "op-retained"),
        )
        f.event = DialogueStreamEvent.Complete(
            session = f.session.copy(revision = 2, transcriptCount = 3),
            replayed = true,
            operationId = "op-retained",
            turnId = "op-retained",
            baseRevision = f.session.revision,
            committedRevision = 2,
            appendedTranscript = appended,
            transcriptCount = 3,
        )
        f.preferences.savePendingChatSend(
            PendingChatSend(
                runId = "run",
                sessionId = "session",
                operationId = "op-retained",
                message = "核对中的消息",
                messageKind = "dialogue",
                baselineRevision = f.session.revision,
                baselineCount = f.session.transcriptCount,
            ),
        )
        val vm = viewModel(f)

        vm.load("run", "session")
        advanceUntilIdle()

        assertFalse(vm.state.value.sending)
        assertFalse(vm.state.value.sendOutcomeUnknown)
        assertNull(vm.state.value.pendingUserMessage)
        assertEquals(3, vm.state.value.session?.transcript?.size)
        assertNull(f.preferences.getPendingChatSend("run", "session"))
        assertEquals(1, f.requests.size)
        assertEquals("op-retained", f.requests.single()[4])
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
    fun `composer draft survives reopen and is removed with its session`() = runTest(dispatcher) {
        val f = Fixture()
        f.preferences.saveChatComposerDraft(
            "run",
            "session",
            ChatComposerDraft(
                text = "生成时先写下一句",
                messageKind = "narration",
                pacing = "detailed",
                speakerOverride = "旁白",
            ),
        )
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        assertEquals("生成时先写下一句", vm.state.value.draft)
        assertEquals("narration", vm.state.value.messageKind)
        assertEquals("detailed", vm.state.value.pacing)
        assertEquals("旁白", vm.state.value.draftSpeakerOverride)

        f.preferences.forgetSession("run", "session")
        assertNull(f.preferences.getChatComposerDraft("run", "session"))
    }

    @Test
    fun `editing while generating keeps the next message after the turn completes`() = runTest(dispatcher) {
        val f = Fixture()
        val gate = CompletableDeferred<DialogueStreamEvent?>()
        f.gatedEvent = gate
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("第一句")
        vm.send()
        advanceUntilIdle()
        assertTrue(vm.state.value.sending, "流式响应尚未到达时应保持生成中")
        assertEquals("第一句", f.preferences.getPendingChatSend("run", "session")?.message, "发送内容必须先持久化")

        vm.updateDraft("生成中写下的下一句")
        assertEquals("生成中写下的下一句", vm.state.value.draft)
        val appended = listOf(
            TranscriptItemDto(role = "user", message = "第一句", turnId = "turn"),
            TranscriptItemDto(role = "character", speaker = "角色", message = "收到", turnId = "turn"),
        )
        gate.complete(
            DialogueStreamEvent.Complete(
                session = f.session.copy(revision = 2, transcriptCount = 3),
                replayed = false,
                turnId = "turn",
                appendedTranscript = appended,
                transcriptCount = 3,
            ),
        )
        advanceUntilIdle()
        assertFalse(vm.state.value.sending, "完成后应结束生成状态")
        assertEquals(3, vm.state.value.session?.transcript?.size, "完成事件应合入本轮回复")
        assertEquals("生成中写下的下一句", vm.state.value.draft, "完成后不能清空下一条草稿")
        assertNull(f.preferences.getPendingChatSend("run", "session"))
        assertEquals("生成中写下的下一句", f.preferences.getChatComposerDraft("run", "session")?.text)
    }

    @Test
    fun `stopping generation reconciles an uncommitted turn and keeps the next draft`() = runTest(dispatcher) {
        val f = Fixture()
        f.gatedEvent = CompletableDeferred()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("这句要停")
        vm.send()
        advanceUntilIdle()
        vm.updateDraft("停之前写下的下一句")
        vm.stopGeneration()
        advanceUntilIdle()
        assertFalse(vm.state.value.sending)
        assertFalse(vm.state.value.sendOutcomeUnknown, "服务器回执为失败时应结束未知状态")
        assertEquals(PendingUserMessageStatus.Failed, vm.state.value.pendingUserMessage?.status)
        assertEquals("这句要停", vm.state.value.failedMessage)
        assertTrue(vm.state.value.failedOperationId.isNotBlank())
        assertEquals("停之前写下的下一句", vm.state.value.draft)
        assertNotNull(f.preferences.getPendingChatSend("run", "session"), "停止后仍应保留可重试记录")

        vm.discardFailedSend()
        advanceUntilIdle()
        assertNull(vm.state.value.pendingUserMessage)
        assertEquals("停之前写下的下一句", vm.state.value.draft)
    }

    @Test
    fun `stopping generation restores a reply the server had already committed`() = runTest(dispatcher) {
        val f = Fixture()
        val gate = CompletableDeferred<DialogueStreamEvent?>()
        f.gatedEvent = gate
        f.operationStatus = "completed"
        f.operationResultSession = f.session.copy(revision = 2, transcriptCount = 3)
        f.operationTranscriptCount = 3
        f.operationAppended = listOf(
            TranscriptItemDto(role = "user", message = "已完成的一句", turnId = "turn"),
            TranscriptItemDto(role = "character", speaker = "角色", message = "已经收到", turnId = "turn"),
        )
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("已完成的一句")
        vm.send()
        advanceUntilIdle()
        vm.updateDraft("下一句还没发")
        vm.stopGeneration()
        advanceUntilIdle()
        assertFalse(vm.state.value.sending)
        assertFalse(vm.state.value.sendOutcomeUnknown)
        assertNull(vm.state.value.pendingUserMessage, "已提交的回执应清空待处理消息")
        assertEquals(3, vm.state.value.session?.transcript?.size)
        assertEquals("下一句还没发", vm.state.value.draft)
        assertNull(f.preferences.getPendingChatSend("run", "session"))
    }

    @Test
    fun `editing a failed send preserves the next message typed during generation`() = runTest(dispatcher) {
        val f = Fixture()
        val gate = CompletableDeferred<DialogueStreamEvent?>()
        f.gatedEvent = gate
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("会失败的这句")
        vm.send()
        advanceUntilIdle()
        vm.updateDraft("生成中写下的下一句")
        gate.complete(DialogueStreamEvent.Failure("模型暂不可用", true))
        advanceUntilIdle()
        assertEquals(PendingUserMessageStatus.Failed, vm.state.value.pendingUserMessage?.status)
        assertEquals("生成中写下的下一句", vm.state.value.draft, "失败收尾不能清掉下一条草稿")
        vm.editFailedSend()
        advanceUntilIdle()
        assertEquals("会失败的这句\n\n生成中写下的下一句", vm.state.value.draft, "编辑失败消息应保留下一条草稿")
    }

    @Test
    fun `stopping before the outbox write still keeps the message durable`() = runTest(dispatcher) {
        val f = Fixture()
        f.gatedEvent = CompletableDeferred()
        val vm = viewModel(f)
        vm.load("run", "session")
        advanceUntilIdle()
        vm.updateDraft("抢在落盘前停止")
        vm.send()
        // 不推进调度：发送协程还没机会写 outbox 就被停止。
        vm.stopGeneration()
        advanceUntilIdle()
        assertFalse(vm.state.value.sending)
        assertNotNull(f.preferences.getPendingChatSend("run", "session"), "停止不应丢掉这条待发送消息")
        assertEquals("抢在落盘前停止", f.preferences.getPendingChatSend("run", "session")?.message)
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

    private fun viewModel(
        f: Fixture,
        images: ImageRepository? = null,
        modelSettings: ModelSettingsRepository? = null,
    ): ChatViewModel = ChatViewModel(f.dialogue, f.sessions,
        proxy { name, _ -> if (name == "listPlugins") emptyList<Any>() else error(name) },
        proxy { name, _ -> error(name) }, f.preferences, LoadChatSessionUseCase(f.gateway), images, modelSettings)
        .also { stores += ViewModelStore().apply { put("chat", it) } }

    private class FakeModelSettingsRepository : ModelSettingsRepository {
        private val profiles = mutableListOf(
            ModelProfileDto(
                profileId = "profile-a",
                name = "渠道A",
                provider = "openai-compatible",
                model = "glm-5.3",
                baseUrl = "https://token.sensenova.cn/v1",
                reasoningEffort = "high",
                configured = true,
                apiKeyConfigured = true,
            ),
            ModelProfileDto(
                profileId = "profile-b",
                name = "渠道B",
                provider = "openai-compatible",
                model = "sensenova-6.8-flash-lite",
                baseUrl = "https://token.sensenova.cn/v1",
                configured = true,
                apiKeyConfigured = true,
            ),
        )
        var activeId: String = "profile-a"
        var lastSavedModel: String = ""
        var lastSavedProfileId: String = ""
        var lastSavedReasoningEffort: String = ""

        private fun settings(): ModelSettingsDto {
            val active = profiles.first { it.profileId == activeId }
            return ModelSettingsDto(
                provider = active.provider,
                model = active.model,
                baseUrl = active.baseUrl,
                reasoningEffort = active.reasoningEffort,
                configured = true,
                activeProfileId = activeId,
                profiles = profiles.toList(),
            )
        }

        override suspend fun discoverModels(request: DiscoverModelsRequest): List<String> =
            listOf("glm-5.3", "kimi-k3", "sensenova-6.8-flash-lite", "sensenova-u1.6-lite")

        override suspend fun getModelSettings(): ModelSettingsDto = settings()

        override suspend fun saveModelSettings(request: SaveModelSettingsRequest): ModelSettingsDto {
            lastSavedModel = request.model
            lastSavedProfileId = request.profileId
            lastSavedReasoningEffort = request.reasoningEffort
            val index = profiles.indexOfFirst { it.profileId == request.profileId }
            if (index >= 0) {
                profiles[index] = profiles[index].copy(
                    model = request.model,
                    reasoningEffort = request.reasoningEffort,
                )
            }
            activeId = request.profileId
            return settings()
        }

        override suspend fun testModelSettings(request: TestModelSettingsRequest): ModelConnectionTestDto =
            error("not used")

        override suspend fun detectModelCapabilities(request: TestModelSettingsRequest): ModelCapabilityReportDto =
            error("not used")

        override suspend fun activateModelProfile(profileId: String): ModelSettingsDto {
            activeId = profileId
            return settings()
        }

        override suspend fun deleteModelProfile(profileId: String): ModelSettingsDto = error("not used")
    }

    private class FakeImageRepository : ImageRepository {
        var savedModel: String? = null
        var lastPrompt: String = ""
        var lastRunId: String = ""
        var lastKind: String = ""
        var lastId: String = ""

        override suspend fun generate(
            runId: String,
            kind: String,
            id: String,
            prompt: String,
            size: String,
        ): ImageAssetDto {
            lastRunId = runId
            lastKind = kind
            lastId = id
            lastPrompt = prompt
            return ImageAssetDto(kind = kind, id = id, version = "scene-v1")
        }

        override suspend fun loadImage(runId: String, kind: String, id: String, version: String): ByteArray =
            byteArrayOf(9, 8, 7)

        override suspend fun getPolicy(): ImagePolicyDto = ImagePolicyDto()

        override suspend fun savePolicy(policy: String): ImagePolicyDto = ImagePolicyDto(policy)

        override suspend fun getImageModel(): ImageModelDto = ImageModelDto("sensenova-u1.6-lite")

        override suspend fun saveImageModel(model: String): ImageModelDto {
            savedModel = model
            return ImageModelDto(model)
        }

        override suspend fun listImageModels(): ImageModelsDto = ImageModelsDto(
            recommended = listOf(
                ImageModelOptionDto(id = "sensenova-u1.6-lite", label = "U1.6 Lite", note = "最新"),
            ),
        )
    }

    private class Fixture(mode: String = "act") {
        val data = MemoryPreferences()
        val preferences = AppPreferencesRepository(data)
        val session = DialogueSessionDto(runId = "run", sessionId = "session", mode = mode, status = "ready", revision = 1,
            transcriptCount = 1, transcript = listOf(TranscriptItemDto(role = "character", speaker = "角色", message = "已有消息", turnId = "earlier")))
        val requests = mutableListOf<List<Any?>>()
        var event: DialogueStreamEvent? = DialogueStreamEvent.Failure("模型暂不可用", true)
        var operationUnavailable = false
        /** 非空时流式响应等待测试手动完成，模拟仍在生成中的一轮。 */
        var gatedEvent: CompletableDeferred<DialogueStreamEvent?>? = null
        var operationStatus = "failed"
        var operationFailureMessage = "模型暂不可用"
        var operationRetryable = true
        var operationResultSession: DialogueSessionDto? = null
        var operationAppended: List<TranscriptItemDto> = emptyList()
        var operationTranscriptCount = 0
        val sessions = proxy<SessionRepository> { name, _ -> when (name) {
            "getSessionOperation" -> {
                if (operationUnavailable) throw IllegalStateException("离线")
                DialogueOperationStatusResponse(
                    status = operationStatus,
                    retryable = operationRetryable,
                    failureMessage = operationFailureMessage,
                    transcriptCount = operationTranscriptCount,
                    session = operationResultSession,
                    appendedTranscript = operationAppended,
                )
            }
            "getSession" -> session
            else -> error(name)
        } }
        val dialogue = proxy<DialogueRepository> { name, args -> when (name) {
            "streamReply" -> {
                requests += args.toList()
                val gate = gatedEvent
                if (gate != null) flow { gate.await()?.let { emit(it) } }
                else flow { event?.let { emit(it) } }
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
