package top.wkbin.zaomeng.domain.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import top.wkbin.zaomeng.data.api.DialogueSessionDto
import top.wkbin.zaomeng.data.api.MemoryQualityReportDto
import top.wkbin.zaomeng.data.api.MessagesResponse

/** Narrow data boundary for opening a chat. */
interface ChatSessionGateway {
    suspend fun listSessions(runId: String? = null): List<DialogueSessionDto>

    suspend fun getSession(
        runId: String,
        sessionId: String,
        includeTranscript: Boolean = true,
    ): DialogueSessionDto

    suspend fun listSessionMessages(
        runId: String,
        sessionId: String,
        offset: Int = 0,
        limit: Int = 100,
        order: String = "asc",
        expectedRevision: Long? = null,
    ): MessagesResponse

    suspend fun recoverSession(
        runId: String,
        sessionId: String,
        force: Boolean = false,
    ): DialogueSessionDto

    suspend fun getPersonaAvatar(runId: String, character: String, version: String): ByteArray?

    suspend fun getDialogueMemoryQuality(runId: String, sessionId: String): MemoryQualityReportDto
}

data class LoadedChatSession(
    val session: DialogueSessionDto,
    val runSessions: List<DialogueSessionDto>,
    val avatarBytes: Map<String, ByteArray>,
    val memoryQuality: MemoryQualityReportDto,
)

/**
 * Opens a chat as one business operation: recover an unfinished session, hydrate the
 * bounded transcript tail, and load optional side data without failing the main chat.
 */
class LoadChatSessionUseCase(
    private val gateway: ChatSessionGateway,
) {
    suspend operator fun invoke(
        runId: String,
        sessionId: String,
        transcriptPageSize: Int = DEFAULT_TRANSCRIPT_PAGE_SIZE,
    ): LoadedChatSession = coroutineScope {
        val runSessions = async { optional { gateway.listSessions(runId) }.orEmpty() }
        val loadedSession = gateway.getSession(runId, sessionId, includeTranscript = false)
        val session = when {
            loadedSession.status != "ready" -> gateway.recoverSession(runId, sessionId, force = true)
            loadedSession.transcript.isEmpty() && loadedSession.transcriptCount > 0 -> {
                val tail = gateway.listSessionMessages(
                    runId = runId,
                    sessionId = sessionId,
                    offset = 0,
                    limit = transcriptPageSize.coerceAtLeast(1),
                    order = "desc",
                    expectedRevision = loadedSession.revision,
                )
                loadedSession.copy(
                    transcript = tail.items.asReversed(),
                    transcriptCount = tail.total,
                    revision = tail.revision,
                )
            }
            else -> loadedSession
        }
        val memoryQuality = async {
            optional { gateway.getDialogueMemoryQuality(runId, sessionId) } ?: MemoryQualityReportDto()
        }
        val avatarPermits = Semaphore(MAX_CONCURRENT_AVATAR_REQUESTS)
        val avatars = session.characterAvatars.map { (character, version) ->
            async {
                avatarPermits.withPermit {
                    optional { gateway.getPersonaAvatar(runId, character, version) }
                        ?.let { character to it }
                }
            }
        }.awaitAll().filterNotNull().toMap()
        LoadedChatSession(
            session = session,
            runSessions = runSessions.await(),
            avatarBytes = avatars,
            memoryQuality = memoryQuality.await(),
        )
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val MAX_CONCURRENT_AVATAR_REQUESTS = 4
        const val DEFAULT_TRANSCRIPT_PAGE_SIZE = 100
    }
}
