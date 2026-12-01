package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import top.wkbin.zaomeng.platform.JvmPromptSource
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 回归：读心关闭后，联想、导演、深度复核与会话摘要的模型输入都不带 transcript 里存量的 inner_thought；
 * 读心开启时照常保留。
 */
class DialogueContextInnerThoughtTest {
    private val promptBuilder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))

    @Test
    fun `latest exchange keeps stored inner thoughts only when mind reading is on`() = withStorage { storage ->
        val builder = DialoguePayloadBuilder(storage)
        // observe 没有导演锚点，两条都进 replies；act 以用户条目为 user_turn
        for (mode in listOf("observe", "act")) {
            val closed = builder.buildLatestExchange(session(mode, innerThoughts = false))
            assertInnerThoughts(false, closed.toString(), "$mode 最近一轮")
            assertEquals(REPLY_MESSAGE, (closed["latest_reply"] as Map<*, *>)["message"])

            val open = builder.buildLatestExchange(session(mode, innerThoughts = true))
            assertInnerThoughts(true, open.toString(), "$mode 最近一轮")
        }
        val userTurn = builder.buildLatestExchange(session("act", innerThoughts = false))["user_turn"] as Map<*, *>
        assertEquals(USER_MESSAGE, userTurn["message"])
        assertEquals(null, userTurn["inner_thought"])
    }

    @Test
    fun `association and director inputs follow the session mind reading switch`() = withStorage { storage ->
        val builder = DialoguePayloadBuilder(storage)
        for (enabled in listOf(false, true)) {
            val manifest = session("observe", innerThoughts = enabled)
            val association = builder.buildAssociationPayload(RUN_MANIFEST, manifest)
            val director = builder.buildDirectorPayload(RUN_MANIFEST, manifest, goal = "继续情节")
            assertInnerThoughts(enabled, association["latest_exchange"].toString(), "联想 latest_exchange")
            assertInnerThoughts(enabled, director["latest_exchange"].toString(), "导演 latest_exchange")
            assertInnerThoughts(enabled, render(promptBuilder.buildDialogueAssociationLlmMessages(association)), "联想请求")
            assertInnerThoughts(enabled, render(promptBuilder.buildDialogueDirectorLlmMessages(director)), "导演请求")
        }
    }

    @Test
    fun `deep review history follows the session mind reading switch`() = withStorage { storage ->
        val builder = DialoguePayloadBuilder(storage)
        val responses = listOf(
            mapOf<String, Any?>("speaker" to "林晚", "message" to REPLY_MESSAGE, "inner_thought" to REPLY_THOUGHT),
        )
        for (enabled in listOf(false, true)) {
            val payload = builder.buildConsistencyReviewPayload(RUN_MANIFEST, session("observe", enabled), responses)
            assertInnerThoughts(enabled, payload["history"].toString(), "复核 history")
            assertEquals(enabled, payload["responses"].toString().contains(REPLY_THOUGHT), "复核 responses")
            assertInnerThoughts(enabled, render(promptBuilder.buildDialogueConsistencyReviewMessages(payload)), "复核请求")
        }
    }

    @Test
    fun `session summary request drops stored inner thoughts when mind reading is off`() {
        val closed = summaryRequest(innerThoughts = false)
        assertTrue(closed.contains(REPLY_MESSAGE), "摘要请求应携带台词")
        assertFalse(closed.contains(REPLY_THOUGHT), "读心关闭时摘要请求不应带角色内心")
        assertFalse(closed.contains(USER_THOUGHT), "读心关闭时摘要请求不应带用户条目内心")

        val open = summaryRequest(innerThoughts = true)
        assertTrue(open.contains(REPLY_THOUGHT), "读心开启时摘要请求保留内心")
    }

    /** 读心开启时两段内心都在，关闭时都不在；台词始终保留。 */
    private fun assertInnerThoughts(expected: Boolean, text: String, label: String) {
        assertTrue(text.contains(REPLY_MESSAGE), "$label 应保留台词")
        assertEquals(expected, text.contains(REPLY_THOUGHT), "$label：角色内心")
        assertEquals(expected, text.contains(USER_THOUGHT), "$label：用户条目内心")
    }

    private fun render(messages: List<LlmClient.ChatMessage>): String =
        messages.joinToString("\n") { it.content.orEmpty() }

    private fun withStorage(block: suspend (StorageService) -> Unit) = runBlocking<Unit> {
        val directory = createTempDirectory("zaomeng-inner-thought-context")
        try {
            block(StorageService(directory.toString().toPath()))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    /** 本地桩模型记录请求体；重建会话摘要直到 fresh，返回摘要模型收到的全部请求体。 */
    private fun summaryRequest(innerThoughts: Boolean): String = runBlocking {
        val directory = createTempDirectory("zaomeng-inner-thought-summary").toFile()
        val bodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                bodies += it.requestBody.readBytes().decodeToString()
                val response = completion("""{"summary":"摘要","key_points":["要点"]}""")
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
                storage.writeTextAtomically(
                    storage.getDialogueSessionManifestFile(RUN_ID, SESSION_ID),
                    session("observe", innerThoughts).toString(),
                )
                val service = SessionProjectionService(storage, client, PromptLoader(JvmPromptSource()))
                var projection = service.rebuild(RUN_ID, SESSION_ID)
                val deadline = System.currentTimeMillis() + 60_000
                while (projection.status != "fresh" && projection.status != "failed" &&
                    System.currentTimeMillis() < deadline
                ) {
                    delay(50)
                    projection = service.get(RUN_ID, SESSION_ID)
                }
                assertEquals("fresh", projection.status, "摘要应生成成功：${projection.error}")
                assertEquals("摘要", service.freshPromptSummaries(RUN_ID, SESSION_ID)?.first?.get("recap"))
                bodies.joinToString("\n")
            } finally {
                client.close()
            }
        } finally {
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    private fun completion(content: String): ByteArray = buildJsonObject {
        put("model", "local")
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("message", buildJsonObject {
                    put("role", "assistant")
                    put("content", content)
                })
            })
        })
    }.toString().encodeToByteArray()

    private fun session(mode: String, innerThoughts: Boolean): JsonObject = buildJsonObject {
        put("run_id", RUN_ID)
        put("session_id", SESSION_ID)
        put("title", "读心测试")
        put("mode", mode)
        put("revision", 1)
        put("participants", buildJsonArray { add(JsonPrimitive("林晚")) })
        // 与插件开关写入的形状一致：关闭后为 false
        put("plugin_enhancer_states", buildJsonObject {
            put("com.zaomeng.inner-thoughts", buildJsonObject { put("inner-thoughts", innerThoughts) })
        })
        put("transcript", buildJsonArray {
            // 用户条目正常不带内心；这里加上，用来覆盖 user_turn
            add(entry("我", "user", USER_MESSAGE, USER_THOUGHT))
            add(entry("林晚", "character", REPLY_MESSAGE, REPLY_THOUGHT))
        })
    }

    private fun entry(speaker: String, role: String, message: String, thought: String): JsonObject =
        buildJsonObject {
            put("turn_id", "turn-1")
            put("speaker", speaker)
            put("role", role)
            put("message", message)
            put("inner_thought", thought)
            put("timestamp", "2026-01-01T00:00:00Z")
        }

    private companion object {
        const val RUN_ID = "run-1"
        const val SESSION_ID = "session-1"
        const val USER_MESSAGE = "你还在等谁？"
        const val USER_THOUGHT = "他其实知道答案。"
        const val REPLY_MESSAGE = "她正在灯下翻信。"
        const val REPLY_THOUGHT = "她其实在等。"
        val RUN_MANIFEST = buildJsonObject {
            put("run_id", RUN_ID)
            put("artifact_index", buildJsonObject {
                put("characters", buildJsonArray { add(buildJsonObject { put("name", "林晚") }) })
            })
        }
    }
}
