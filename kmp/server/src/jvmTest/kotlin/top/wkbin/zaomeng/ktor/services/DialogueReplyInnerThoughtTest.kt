package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.ktor.utils.StreamEvent
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import top.wkbin.zaomeng.platform.JvmPromptSource
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 回归：读心关闭时，主回复（流式与非流式）不下发、不提交模型多写的 inner_thought；
 * 请求开关或会话 inner-thoughts 增强器任一开启时保留。
 */
class DialogueReplyInnerThoughtTest {
    @Test
    fun `stream drops inner thought deltas in both attempts and commits none when mind reading is off`() =
        withHarness { harness ->
            val sessionId = harness.createSession("sess-stream-off", enhancerOn = false)
            // 首轮输出截断、解析失败，迫使格式重试：两条流都要过滤
            harness.outputs += TRUNCATED_OUTPUT
            val frames = harness.stream.replyDialogueTurnFrames(
                RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-off",
            ).toList()
            assertEquals(2, harness.requests.size, "首轮解析失败后应格式重试一次")
            val (first, retry) = splitAtReset(frames)
            assertEquals("请", first.textOf("message"))
            assertEquals("请进。", retry.textOf("message"))
            assertTrue((first + retry).none { it.field == "inner_thought" }, "读心关闭时两条流都不应下发内心增量")

            val outcome = (frames.last() as DialogueStreamFrame.Completed).outcome
            assertEquals("请进。", outcome.responses.single().message)
            assertNull(outcome.responses.single().innerThought)
            assertTrue(outcome.appendedTranscript.none { "inner_thought" in it })
            assertTrue(harness.storedTranscript(sessionId).none { "inner_thought" in it })

            // COMMITTING 恢复与重放读取的回执在提交前就已剥离
            val receipt = requireNotNull(harness.operations.get(RUN_ID, sessionId, "turn-off")?.result)
            assertNull(receipt.responses.single().innerThought)
            val replay = harness.stream.replyDialogueTurnFrames(
                RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-off",
            ).toList().single() as DialogueStreamFrame.Completed
            assertTrue(replay.outcome.replayed)
            assertNull(replay.outcome.responses.single().innerThought)
            assertEquals(2, harness.requests.size, "重放不应再次调用模型")
            assertEquals(emptyList<String>(), harness.filesContaining(THOUGHT), "内心原文不应落盘")
        }

    @Test
    fun `stream keeps inner thoughts in both attempts when the session enhancer is on`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-stream-on", enhancerOn = true)
        harness.outputs += TRUNCATED_OUTPUT
        val frames = harness.stream.replyDialogueTurnFrames(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-on",
        ).toList()
        val (first, retry) = splitAtReset(frames)
        assertEquals(THOUGHT, first.textOf("inner_thought"))
        assertEquals(THOUGHT, retry.textOf("inner_thought"))

        val outcome = (frames.last() as DialogueStreamFrame.Completed).outcome
        assertEquals(THOUGHT, outcome.responses.single().innerThought)
        assertEquals(THOUGHT, outcome.appendedTranscript.last().innerThought())
        assertEquals(THOUGHT, harness.storedTranscript(sessionId).last().innerThought())
    }

    @Test
    fun `stream and plain replies persist the payload cap for modes and mentions`() = withHarness { harness ->
        val cases = listOf(
            Triple("dialogue", "请继续。", 2),
            Triple("plot", "请继续。", 3),
            Triple("fourth_wall", "请继续。", 3),
            Triple("dialogue", "@林晚 @沈照 @李斌 @许宁 请回应。", 4),
            Triple("plot", "@林晚 @沈照 @李斌 @许宁 请回应。", 5),
        )
        cases.forEachIndexed { index, (kind, message, cap) ->
            val expected = PARTICIPANTS.take(cap)
            val streamSession = harness.createSession("sess-cap-stream-$index", false, PARTICIPANTS)
            harness.outputs += MULTI_RESPONSE_OUTPUT
            val frames = harness.stream.replyDialogueTurnFrames(
                RUN_ID, streamSession, message, messageKind = kind, operationId = "turn-cap-stream-$index",
            ).toList()
            val streamOutcome = (frames.last() as DialogueStreamFrame.Completed).outcome
            assertEquals(expected, streamOutcome.responses.map { it.speaker })
            assertEquals(expected, frames.filterIsInstance<DialogueStreamFrame.Delta>()
                .map { it.event }.filter { it.field == "message" }.groupBy { it.index }.values
                .map { it.first().speaker })
            assertEquals(expected, harness.storedTranscript(streamSession).drop(1).map { it.getValue("speaker").jsonPrimitive.content })
            assertEquals(streamOutcome.responses, requireNotNull(
                harness.operations.get(RUN_ID, streamSession, "turn-cap-stream-$index")?.result,
            ).responses)

            val plainSession = harness.createSession("sess-cap-plain-$index", false, PARTICIPANTS)
            harness.outputs += MULTI_RESPONSE_OUTPUT
            val plainOutcome = harness.dialogue.replyDialogueTurnOutcome(
                RUN_ID, plainSession, message, messageKind = kind, operationId = "turn-cap-plain-$index",
            )
            assertEquals(streamOutcome.responses, plainOutcome.responses)
            assertEquals(expected, plainOutcome.appendedTranscript.drop(1).map { it.getValue("speaker").jsonPrimitive.content })
            assertEquals(expected, harness.storedTranscript(plainSession).drop(1).map { it.getValue("speaker").jsonPrimitive.content })
            assertEquals(plainOutcome.responses, requireNotNull(
                harness.operations.get(RUN_ID, plainSession, "turn-cap-plain-$index")?.result,
            ).responses)
            assertEquals(false, harness.requests.last()["stream"]?.jsonPrimitive?.booleanOrNull)
        }
        assertEquals(cases.size * 2, harness.requests.size)
    }

    @Test
    fun `streamed whitespace agrees with final transcript and receipt`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-whitespace", enhancerOn = true)
        harness.outputs += """{"speaker":"林晚","message":"  请 进。\n门开着。  ","inner_thought":"  先 观察。  "}"""
        val frames = harness.stream.replyDialogueTurnFrames(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-whitespace",
        ).toList()
        val deltas = frames.filterIsInstance<DialogueStreamFrame.Delta>().map { it.event }
        val response = (frames.last() as DialogueStreamFrame.Completed).outcome.responses.single()
        assertEquals("请 进。\n门开着。", response.message)
        assertEquals("先 观察。", response.innerThought)
        assertEquals(response.message, deltas.textOf("message"))
        assertEquals(response.innerThought, deltas.textOf("inner_thought"))
        assertEquals(response.message, harness.storedTranscript(sessionId).last().getValue("message").jsonPrimitive.content)
        assertEquals(response.innerThought, harness.storedTranscript(sessionId).last().innerThought())
        assertEquals(response, requireNotNull(harness.operations.get(RUN_ID, sessionId, "turn-whitespace")?.result).responses.single())
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun `format retry gets a fresh stream response budget`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-cap-retry", false, PARTICIPANTS)
        // 未闭合数组不能被最终解析回收；首轮已投影的两个对象先耗满上限。
        harness.outputs += "[" + MULTI_RESPONSE_OUTPUT.replace("\n", ",") + ","
        harness.outputs += MULTI_RESPONSE_OUTPUT
        val frames = harness.stream.replyDialogueTurnFrames(
            RUN_ID, sessionId, "请继续。", messageKind = "dialogue", operationId = "turn-cap-retry",
        ).toList()
        val (first, retry) = splitAtReset(frames)
        listOf(first, retry).forEach { attempt ->
            assertEquals(PARTICIPANTS.take(2), attempt.filter { it.field == "message" }
                .groupBy(StreamEvent::index).values.map { it.first().speaker })
            assertEquals("回应1。回应2。", attempt.textOf("message"))
        }
        assertEquals(2, harness.requests.size)
        assertEquals(PARTICIPANTS.take(2), (frames.last() as DialogueStreamFrame.Completed).outcome.responses.map { it.speaker })
        assertEquals(3, harness.storedTranscript(sessionId).size)
    }

    @Test
    fun `correction enforces cap after its current responder whitelist`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-cap-correction", false, PARTICIPANTS)
        harness.dialogue.replyDialogueTurnOutcome(
            RUN_ID, sessionId, "请继续。", messageKind = "dialogue", operationId = "turn-original",
        )
        val source = harness.storedTranscript(sessionId)
        harness.storage.updateSessionManifest(RUN_ID, sessionId) { current ->
            buildJsonObject {
                current.forEach { (key, value) -> put(key, value) }
                put("muted_characters", buildJsonArray { add(JsonPrimitive("林晚")) })
            }
        }
        harness.outputs += MULTI_RESPONSE_OUTPUT
        val branch = harness.advanced.correctLatest(RUN_ID, sessionId)
        val branchId = branch.getValue("session_id").jsonPrimitive.content
        assertEquals(listOf("沈照", "李斌"), harness.storedTranscript(branchId).drop(1)
            .map { it.getValue("speaker").jsonPrimitive.content })
        assertEquals(source, harness.storedTranscript(sessionId))
        assertEquals(2, harness.requests.size)
    }

    @Test
    fun `legacy committing and completed receipts keep responses beyond the new cap`() = withHarness { harness ->
        val legacy = DialogueResponseParser.parse(MULTI_RESPONSE_OUTPUT, PARTICIPANTS)
        listOf(false, true).forEach { streaming ->
            val sessionId = harness.createSession("sess-legacy-$streaming", false, PARTICIPANTS)
            val operationId = "turn-legacy-$streaming"
            val active = harness.operations.begin(ReplyOperationRequest(
                RUN_ID, sessionId, operationId, "旧请求", "dialogue",
            )) as ReplyOperationBegin.Active
            harness.operations.markCommitting(active.lease, ReplyOperationResult(
                turnId = operationId,
                committedRevision = 1,
                transcriptCountAtCommit = legacy.size + 1,
                appendedTranscript = emptyList(),
                message = "旧请求",
                messageKind = "dialogue",
                inputSpeaker = "User",
                responses = legacy,
            ))
            harness.operations.release(active.lease)
            suspend fun reply(): DialogueReplyOutcome = if (streaming) {
                (harness.stream.replyDialogueTurnFrames(
                    RUN_ID, sessionId, "旧请求", "dialogue", operationId = operationId,
                ).toList().single() as DialogueStreamFrame.Completed).outcome
            } else {
                harness.dialogue.replyDialogueTurnOutcome(
                    RUN_ID, sessionId, "旧请求", "dialogue", operationId = operationId,
                )
            }
            assertEquals(legacy, reply().responses, "COMMITTING 恢复必须保留既有回执")
            val replay = reply()
            assertTrue(replay.replayed)
            assertEquals(legacy, replay.responses, "COMPLETED 重放必须保留既有回执")
            assertEquals(legacy.size + 1, harness.storedTranscript(sessionId).size)
        }
        assertTrue(harness.requests.isEmpty(), "旧回执恢复和重放都不应请求模型")
    }

    @Test
    fun `plain reply commits no inner thought when mind reading is off`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-plain-off", enhancerOn = false)
        val outcome = harness.dialogue.replyDialogueTurnOutcome(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-plain-off",
        )
        assertEquals(false, harness.requests.single()["stream"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("请进。", outcome.responses.single().message)
        assertNull(outcome.responses.single().innerThought)
        assertTrue(outcome.appendedTranscript.none { "inner_thought" in it })
        assertTrue(harness.storedTranscript(sessionId).none { "inner_thought" in it })
        assertEquals(emptyList<String>(), harness.filesContaining(THOUGHT), "内心原文不应落盘")
    }

    @Test
    fun `stream keeps inner thoughts when the request turns mind reading on`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-stream-request-on", enhancerOn = false)
        val frames = harness.stream.replyDialogueTurnFrames(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", includeInnerThoughts = true,
            operationId = "turn-stream-request-on",
        ).toList()
        val deltas = frames.filterIsInstance<DialogueStreamFrame.Delta>().map { it.event }
        assertEquals(THOUGHT, deltas.filter { it.field == "inner_thought" }.joinToString("") { it.text })

        val outcome = (frames.last() as DialogueStreamFrame.Completed).outcome
        assertEquals(THOUGHT, outcome.responses.single().innerThought)
        assertEquals(THOUGHT, outcome.appendedTranscript.last().innerThought())
        assertEquals(THOUGHT, harness.storedTranscript(sessionId).last().innerThought())
    }

    @Test
    fun `plain reply keeps inner thoughts when the session enhancer is on`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-plain-enhancer-on", enhancerOn = true)
        val outcome = harness.dialogue.replyDialogueTurnOutcome(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", operationId = "turn-plain-enhancer-on",
        )
        assertEquals(THOUGHT, outcome.responses.single().innerThought)
        assertEquals(THOUGHT, outcome.appendedTranscript.last().innerThought())
        assertEquals(THOUGHT, harness.storedTranscript(sessionId).last().innerThought())
    }

    @Test
    fun `plain reply keeps inner thoughts when the request turns mind reading on`() = withHarness { harness ->
        val sessionId = harness.createSession("sess-plain-on", enhancerOn = false)
        val outcome = harness.dialogue.replyDialogueTurnOutcome(
            RUN_ID, sessionId, "开门。", messageKind = "dialogue", includeInnerThoughts = true,
            operationId = "turn-plain-on",
        )
        assertEquals(THOUGHT, outcome.responses.single().innerThought)
        assertEquals(THOUGHT, outcome.appendedTranscript.last().innerThought())
        assertEquals(THOUGHT, harness.storedTranscript(sessionId).last().innerThought())
    }

    private fun splitAtReset(frames: List<DialogueStreamFrame>): Pair<List<StreamEvent>, List<StreamEvent>> {
        val events = frames.filterIsInstance<DialogueStreamFrame.Delta>().map { it.event }
        val reset = events.indexOfFirst { it.kind == "reset" }
        assertTrue(reset > 0, "首轮应先有增量，解析失败后再发 reset 重试")
        return events.take(reset) to events.drop(reset + 1)
    }

    private fun List<StreamEvent>.textOf(field: String): String =
        filter { it.field == field }.joinToString("") { it.text }

    private fun JsonObject.innerThought(): String? = this["inner_thought"]?.jsonPrimitive?.contentOrNull

    private class Harness(
        val directory: File,
        val storage: StorageService,
        val dialogue: DialogueService,
        val stream: DialogueStreamService,
        val advanced: DialogueAdvancedService,
        val operations: DialogueReplyOperationCoordinator,
        val requests: List<JsonObject>,
        val outputs: Queue<String>,
    ) {
        /** 直接写 session manifest；enhancerOn 时写入 inner-thoughts 增强器状态。 */
        fun createSession(
            sessionId: String,
            enhancerOn: Boolean,
            participants: List<String> = listOf(SPEAKER),
        ): String {
            storage.writeTextAtomically(
                storage.getDialogueSessionManifestFile(RUN_ID, sessionId),
                buildJsonObject {
                    put("session_id", sessionId)
                    put("run_id", RUN_ID)
                    put("title", "读心测试")
                    put("mode", "observe")
                    put("status", "ready")
                    put("participants", buildJsonArray { participants.forEach { add(JsonPrimitive(it)) } })
                    put("transcript", buildJsonArray {})
                    if (enhancerOn) {
                        put("plugin_enhancer_states", buildJsonObject {
                            put("com.zaomeng.inner-thoughts", buildJsonObject { put("inner-thoughts", true) })
                        })
                    }
                }.toString(),
            )
            return sessionId
        }

        fun storedTranscript(sessionId: String): List<JsonObject> =
            storage.getDialogueSession(RUN_ID, sessionId).getValue("transcript").jsonArray.map { it.jsonObject }

        /** 数据目录中仍含该文字的文件；后台派生任务可能正在替换文件，读失败按不含处理。 */
        fun filesContaining(text: String): List<String> = directory.walkTopDown()
            .filter { it.isFile && runCatching { it.readText() }.getOrDefault("").contains(text) }
            .map { it.relativeTo(directory).path }
            .toList()
    }

    private fun withHarness(block: suspend (Harness) -> Unit) = runBlocking<Unit> {
        val directory = Files.createTempDirectory("zaomeng-reply-inner-thought").toFile()
        val requests = CopyOnWriteArrayList<JsonObject>()
        val outputs = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                val request = Json.parseToJsonElement(it.requestBody.readBytes().decodeToString()).jsonObject
                requests += request
                val output = outputs.poll() ?: MODEL_OUTPUT
                val stream = request["stream"]?.jsonPrimitive?.booleanOrNull == true
                val body = if (stream) sseBody(output) else completionBody(output)
                it.responseHeaders.add("Content-Type", if (stream) "text/event-stream" else "application/json")
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        val root = directory.absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val client = LlmClient(keys, storage)
        try {
            SettingsManagementService(storage, keys).saveModelSettings(
                provider = "openai-compatible",
                model = "local",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                apiKey = "test-key",
            )
            storage.writeRunManifest(RUN_ID, buildJsonObject {
                put("run_id", RUN_ID)
                put("title", "测试")
            })
            val operations = DialogueReplyOperationCoordinator(storage)
            val prompts = PromptLoader(JvmPromptSource())
            val dialogue = DialogueService(storage, client, prompts, operations = operations)
            val stream = DialogueStreamService(storage, client, prompts, dialogue, operations = operations)
            val advanced = DialogueAdvancedService(storage, client, prompts)
            try {
                block(Harness(directory, storage, dialogue, stream, advanced, operations, requests, outputs))
            } finally {
                storage.listDialogueSessionIds(RUN_ID).forEach { sessionId ->
                    dialogue.deleteSessionData(RUN_ID, sessionId)
                }
            }
        } finally {
            client.close()
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val RUN_ID = "run-1"
        const val SPEAKER = "林晚"
        const val THOUGHT = "他来得正好。"
        const val MODEL_OUTPUT = """{"speaker":"林晚","message":"请进。","inner_thought":"他来得正好。"}"""
        val PARTICIPANTS = listOf("林晚", "沈照", "李斌", "许宁", "顾远")
        val MULTI_RESPONSE_OUTPUT = PARTICIPANTS.mapIndexed { index, speaker ->
            """{"speaker":"$speaker","message":"回应${index + 1}。"}"""
        }.joinToString("\n")

        // 根对象与 inner_thought 均未闭合：流式能投影出内心，最终解析失败
        const val TRUNCATED_OUTPUT = """{"speaker":"林晚","message":"请","inner_thought":"他来得正好。"""

        /** 分块下发，覆盖未闭合字符串的增量投影。 */
        fun sseBody(output: String): ByteArray = buildString {
            output.chunked(9).forEach { part ->
                val chunk = buildJsonObject {
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject { put("content", part) })
                        })
                    })
                }
                append("data: ").append(chunk).append("\n\n")
            }
            append("data: [DONE]\n\n")
        }.encodeToByteArray()

        fun completionBody(output: String): ByteArray = buildJsonObject {
            put("model", "local")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        put("content", output)
                    })
                })
            })
        }.toString().encodeToByteArray()
    }
}
