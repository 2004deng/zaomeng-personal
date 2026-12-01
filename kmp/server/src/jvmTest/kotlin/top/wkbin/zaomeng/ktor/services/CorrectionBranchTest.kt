package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import top.wkbin.zaomeng.platform.JvmPromptSource
import top.wkbin.zaomeng.platform.PromptSource
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 回归：修正最新回复必须新建 `consistency_correction` 分支，源会话保持不变；
 * 修正版沿用源会话的读心开关，关闭时请求与分支都不带内心。
 */
class CorrectionBranchTest {
    private class StubPromptSource : PromptSource {
        override fun read(relativePath: String): Pair<String, Long>? = "key: value" to 1000L
        override fun lastModified(relativePath: String): Long? = 1000L
    }

    /** 一次修正的结果：存储、correctLatest 返回的分支与模型收到的请求体。 */
    private class CorrectionResult(
        val storage: StorageService,
        val branch: JsonObject,
        val requestBody: String,
    ) {
        val branchId: String get() = branch.getValue("session_id").jsonPrimitive.content

        fun branchSession(): JsonObject = storage.getDialogueSession(RUN_ID, branchId)

        /** 分支最后一条，即重新生成的回复。 */
        fun correctedEntry(): JsonObject = branchSession().getValue("transcript").jsonArray.last().jsonObject
    }

    @Test
    fun `correct latest forks before the target turn and keeps the source session`() =
        runCorrection(modelOutput = """{"speaker":"角色甲","message":"修正后的回答"}""") { result ->
            assertNotEquals(SESSION_ID, result.branchId, "修正必须创建新会话")

            val source = result.storage.getDialogueSession(RUN_ID, SESSION_ID)
            assertEquals(4, source.getValue("transcript").jsonArray.size, "源会话 transcript 不应被修改")
            assertEquals("旧回答二", messagesOf(source).last())
            assertEquals(1, source.getValue("revision").jsonPrimitive.content.toInt(), "源会话 revision 不应变化")

            val origin = result.branch.getValue("branch_origin").jsonObject
            assertEquals(SESSION_ID, origin.getValue("session_id").jsonPrimitive.contentOrNull)
            assertEquals("consistency_correction", origin.getValue("kind").jsonPrimitive.contentOrNull)
            assertEquals("turn-2", origin.getValue("turn_id").jsonPrimitive.contentOrNull)

            val branchSession = result.branchSession()
            assertEquals(
                listOf("第一问", "旧回答一", "第二问", "修正后的回答"),
                messagesOf(branchSession),
                "分支应保留目标回合之前的内容，并重新生成该回合回复",
            )
            assertEquals(2, branchSession.getValue("turn_count").jsonPrimitive.content.toInt())
            val branchMonitor = branchSession.getValue("consistency_monitor").jsonObject
            assertTrue(branchMonitor.getValue("latest").jsonObject.isEmpty(), "新分支不应继承旧的审校问题")

            assertTrue(result.requestBody.contains("第二问"), "生成请求应携带被修正回合的用户输入")
            assertTrue(result.requestBody.contains("correction_context"), "生成请求应注入修正上下文")
            assertTrue(result.requestBody.contains("original_responses"), "修正上下文应携带原始回复供模型对照")
        }

    @Test
    fun `correction keeps inner thoughts when mind reading is on`() =
        runCorrection(
            modelOutput = CORRECTED_WITH_THOUGHT,
            promptSource = JvmPromptSource(),
            oldThoughts = true,
            mindReading = true,
        ) { result ->
            val body = result.requestBody
            assertTrue(body.contains(INNER_THOUGHT_EXAMPLE), "读心开启时输出约定应包含 inner_thought")
            assertTrue(body.contains("读心开启"), "应注入读心开启的视角规则")
            assertFalse(body.contains("读心关闭：采用外部观察视角"))
            assertTrue(body.contains("旧内心一"), "读心开启时历史保留内心")
            assertTrue(body.contains("旧内心二"), "读心开启时修正上下文保留原回复的内心")

            val corrected = result.correctedEntry()
            assertEquals("修正后的回答", corrected.getValue("message").jsonPrimitive.content)
            assertEquals("新的内心", corrected["inner_thought"]?.jsonPrimitive?.contentOrNull)
        }

    @Test
    fun `correction drops inner thoughts when mind reading is off`() =
        runCorrection(
            modelOutput = CORRECTED_WITH_THOUGHT,
            promptSource = JvmPromptSource(),
            oldThoughts = true,
            mindReading = false,
        ) { result ->
            val body = result.requestBody
            assertFalse(body.contains(INNER_THOUGHT_EXAMPLE), "读心关闭时输出约定不应包含 inner_thought")
            assertTrue(body.contains("读心关闭：采用外部观察视角"), "应注入外部观察视角规则")
            assertFalse(body.contains("读心开启"))
            assertFalse(body.contains("旧内心一"), "读心关闭时历史不应带内心")
            assertFalse(body.contains("旧内心二"), "读心关闭时修正上下文不应带原回复的内心")
            assertTrue(body.contains("旧回答二"), "原回复正文仍应交给模型对照")

            val corrected = result.correctedEntry()
            assertEquals("修正后的回答", corrected.getValue("message").jsonPrimitive.content)
            assertFalse("inner_thought" in corrected, "读心关闭时分支不应保存模型输出的内心")
        }

    /**
     * 桩模型固定返回 [modelOutput]，写入两轮源会话后修正最新回复一次。
     * [oldThoughts] 让两条旧回复带上内心；[mindReading] 为 null 时会话没有读心状态。
     */
    private fun runCorrection(
        modelOutput: String,
        promptSource: PromptSource = StubPromptSource(),
        oldThoughts: Boolean = false,
        mindReading: Boolean? = null,
        verify: (CorrectionResult) -> Unit,
    ) = runBlocking<Unit> {
        val directory = Files.createTempDirectory("zaomeng-correction-branch").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requestBody = AtomicReference("")
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                requestBody.set(it.requestBody.readBytes().decodeToString())
                val response = completionBody(modelOutput).encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        try {
            val root = directory.absolutePath.toPath()
            val storage = StorageService(root)
            val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
            SettingsManagementService(storage, keys).saveModelSettings(
                provider = "openai-compatible",
                model = "local",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                apiKey = "test-key",
            )
            val client = LlmClient(keys, storage)
            try {
                storage.writeRunManifest(
                    RUN_ID,
                    buildJsonObject {
                        put("run_id", RUN_ID)
                        put("title", "测试")
                    },
                )
                writeSourceSession(storage, oldThoughts, mindReading)
                val branch = DialogueAdvancedService(
                    storage = storage,
                    llm = client,
                    prompts = PromptLoader(promptSource),
                ).correctLatest(RUN_ID, SESSION_ID)
                verify(CorrectionResult(storage, branch, requestBody.get()))
            } finally {
                client.close()
            }
        } finally {
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    private fun completionBody(content: String): String = buildJsonObject {
        put("model", "local")
        put(
            "choices",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("index", 0)
                        put(
                            "message",
                            buildJsonObject {
                                put("role", "assistant")
                                put("content", content)
                            },
                        )
                    },
                )
            },
        )
    }.toString()

    private fun writeSourceSession(storage: StorageService, oldThoughts: Boolean, mindReading: Boolean?) {
        val transcript = buildJsonArray {
            add(entry("旅人", "第一问", "user", "turn-1"))
            add(entry("角色甲", "旧回答一", "character", "turn-1", "旧内心一".takeIf { oldThoughts }))
            add(entry("旅人", "第二问", "user", "turn-2"))
            add(entry("角色甲", "旧回答二", "character", "turn-2", "旧内心二".takeIf { oldThoughts }))
        }
        storage.writeTextAtomically(
            storage.getDialogueSessionManifestFile(RUN_ID, SESSION_ID),
            buildJsonObject {
                put("session_id", SESSION_ID)
                put("run_id", RUN_ID)
                put("title", "测试会话")
                put("mode", "observe")
                put("status", "ready")
                put("participants", buildJsonArray { add(JsonPrimitive("角色甲")) })
                put("revision", 1)
                put("transcript_start", 0)
                put("transcript_count", 4)
                put("turn_count", 2)
                put("current_turn_id", "turn-2")
                put("last_entry_preview", "旧回答二")
                put("transcript", transcript)
                // 与插件开关写入的形状一致：plugin_enhancer_states[插件 id][增强器 id] = 布尔值。
                mindReading?.let { enabled ->
                    put(
                        "plugin_enhancer_states",
                        buildJsonObject {
                            put("com.zaomeng.inner-thoughts", buildJsonObject { put("inner-thoughts", enabled) })
                        },
                    )
                }
                put(
                    "consistency_monitor",
                    buildJsonObject {
                        put(
                            "latest",
                            buildJsonObject {
                                put("turn_id", "turn-2")
                                put("issues", buildJsonArray { add(buildJsonObject { put("type", "fact") }) })
                            },
                        )
                        put("history", buildJsonArray {})
                        put("checked_turns", 2)
                        put("issue_count", 1)
                        put("knowledge_ledger", buildJsonArray {})
                    },
                )
            }.toString(),
        )
    }

    private fun entry(
        speaker: String,
        message: String,
        role: String,
        turnId: String,
        innerThought: String? = null,
    ): JsonObject = buildJsonObject {
        put("speaker", speaker)
        put("message", message)
        innerThought?.let { put("inner_thought", it) }
        put("role", role)
        put("turn_id", turnId)
        put("timestamp", "2026-01-01T00:00:00Z")
    }

    private fun messagesOf(session: JsonObject): List<String> =
        session.getValue("transcript").jsonArray.mapNotNull {
            it.jsonObject["message"]?.jsonPrimitive?.contentOrNull
        }

    private companion object {
        const val RUN_ID = "run-1"
        const val SESSION_ID = "sess-1"
        const val CORRECTED_WITH_THOUGHT = """{"speaker":"角色甲","message":"修正后的回答","inner_thought":"新的内心"}"""

        // DialoguePayloadBuilder expected_output 里的内心示例：只在读心开启时出现。
        const val INNER_THOUGHT_EXAMPLE = "What the character thinks but does not say."
    }
}
