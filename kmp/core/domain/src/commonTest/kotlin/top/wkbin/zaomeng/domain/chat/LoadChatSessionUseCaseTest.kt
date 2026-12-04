package top.wkbin.zaomeng.domain.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.MemoryQualityReportDto
import top.wkbin.zaomeng.data.api.MessagesResponse
import top.wkbin.zaomeng.data.api.TranscriptItemDto

class LoadChatSessionUseCaseTest {
    @Test
    fun hydratesTranscriptTailAndKeepsOptionalFailuresNonFatal() = runTest {
        val gateway = FakeChatSessionGateway(
            session = DialogueSessionDto(
                runId = "run-1",
                sessionId = "session-1",
                transcriptCount = 2,
                revision = 9,
                characterAvatars = mapOf("林冲" to "v1"),
            ),
            messages = MessagesResponse(
                items = listOf(
                    TranscriptItemDto(message = "new"),
                    TranscriptItemDto(message = "old"),
                ),
                total = 2,
                revision = 9,
            ),
            failOptionalData = true,
        )

        val loaded = LoadChatSessionUseCase(gateway)("run-1", "session-1")

        assertEquals(listOf("old", "new"), loaded.session.transcript.map { it.message })
        assertEquals(2, loaded.session.transcriptCount)
        assertTrue(loaded.runSessions.isEmpty())
        assertTrue(loaded.avatarBytes.isEmpty())
        assertEquals(MemoryQualityReportDto(), loaded.memoryQuality)
        assertEquals("desc", gateway.requestedMessageOrder)
        assertEquals(9, gateway.requestedRevision)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun loadsIndependentDataConcurrentlyWithBoundedAvatarRequests() = runTest {
        val session = DialogueSessionDto(
            runId = "run-1",
            sessionId = "session-1",
            characterAvatars = (1..9).associate { "角色$it" to "v1" },
        )
        val base = FakeChatSessionGateway(session)
        var activeAvatars = 0
        var peakAvatars = 0
        val gateway = object : ChatSessionGateway by base {
            override suspend fun listSessions(runId: String?): List<DialogueSessionDto> {
                delay(150)
                return listOf(session)
            }

            override suspend fun getSession(
                runId: String,
                sessionId: String,
                includeTranscript: Boolean,
            ): DialogueSessionDto {
                delay(100)
                return session
            }

            override suspend fun getPersonaAvatar(runId: String, character: String, version: String): ByteArray {
                activeAvatars++
                peakAvatars = maxOf(peakAvatars, activeAvatars)
                try {
                    delay(100)
                    return byteArrayOf(1)
                } finally {
                    activeAvatars--
                }
            }

            override suspend fun getDialogueMemoryQuality(runId: String, sessionId: String): MemoryQualityReportDto {
                delay(200)
                return MemoryQualityReportDto(activeCount = 1)
            }
        }

        val loaded = LoadChatSessionUseCase(gateway)("run-1", "session-1")

        assertEquals(400L, testScheduler.currentTime)
        assertEquals(4, peakAvatars)
        assertEquals(0, activeAvatars)
        assertEquals(session.characterAvatars.keys, loaded.avatarBytes.keys)
        assertEquals(listOf(session), loaded.runSessions)
        assertEquals(1, loaded.memoryQuality.activeCount)
    }

    @Test
    fun propagatesCancellationFromEveryOptionalDataSource() = runTest {
        val session = DialogueSessionDto(
            runId = "run-1",
            sessionId = "session-1",
            characterAvatars = mapOf("林冲" to "v1"),
        )
        val base = FakeChatSessionGateway(session)
        for (cancelledSource in listOf("sessions", "avatar", "memory")) {
            val gateway = object : ChatSessionGateway by base {
                override suspend fun listSessions(runId: String?): List<DialogueSessionDto> {
                    if (cancelledSource == "sessions") throw CancellationException(cancelledSource)
                    return base.listSessions(runId)
                }

                override suspend fun getPersonaAvatar(runId: String, character: String, version: String): ByteArray? {
                    if (cancelledSource == "avatar") throw CancellationException(cancelledSource)
                    return base.getPersonaAvatar(runId, character, version)
                }

                override suspend fun getDialogueMemoryQuality(runId: String, sessionId: String): MemoryQualityReportDto {
                    if (cancelledSource == "memory") throw CancellationException(cancelledSource)
                    return base.getDialogueMemoryQuality(runId, sessionId)
                }
            }

            assertFailsWith<CancellationException>(cancelledSource) {
                LoadChatSessionUseCase(gateway)("run-1", "session-1")
            }
        }
    }

    @Test
    fun recoversSessionThatIsNotReady() = runTest {
        val recovered = DialogueSessionDto(
            runId = "run-1",
            sessionId = "session-1",
            status = "ready",
        )
        val gateway = FakeChatSessionGateway(
            session = recovered.copy(status = "pending"),
            recoveredSession = recovered,
        )

        val loaded = LoadChatSessionUseCase(gateway)("run-1", "session-1")

        assertEquals(recovered, loaded.session)
        assertTrue(gateway.recoveryRequested)
    }
}

private class FakeChatSessionGateway(
    private val session: DialogueSessionDto,
    private val recoveredSession: DialogueSessionDto = session,
    private val messages: MessagesResponse = MessagesResponse(),
    private val failOptionalData: Boolean = false,
) : ChatSessionGateway {
    var recoveryRequested = false
    var requestedMessageOrder = ""
    var requestedRevision: Long? = null

    override suspend fun listSessions(runId: String?): List<DialogueSessionDto> {
        if (failOptionalData) error("optional list unavailable")
        return listOf(session)
    }

    override suspend fun getSession(
        runId: String,
        sessionId: String,
        includeTranscript: Boolean,
    ): DialogueSessionDto = session

    override suspend fun listSessionMessages(
        runId: String,
        sessionId: String,
        offset: Int,
        limit: Int,
        order: String,
        expectedRevision: Long?,
    ): MessagesResponse {
        requestedMessageOrder = order
        requestedRevision = expectedRevision
        return messages
    }

    override suspend fun recoverSession(
        runId: String,
        sessionId: String,
        force: Boolean,
    ): DialogueSessionDto {
        recoveryRequested = force
        return recoveredSession
    }

    override suspend fun getPersonaAvatar(
        runId: String,
        character: String,
        version: String,
    ): ByteArray? {
        if (failOptionalData) error("optional avatar unavailable")
        return byteArrayOf(1)
    }

    override suspend fun getDialogueMemoryQuality(
        runId: String,
        sessionId: String,
    ): MemoryQualityReportDto {
        if (failOptionalData) error("optional memory unavailable")
        return MemoryQualityReportDto(activeCount = 1)
    }
}
