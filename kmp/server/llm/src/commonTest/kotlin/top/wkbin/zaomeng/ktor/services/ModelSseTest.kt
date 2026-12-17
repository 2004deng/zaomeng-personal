package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelSseTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun lines(text: String): suspend () -> String? {
        val iterator = text.lineSequence().iterator()
        return { if (iterator.hasNext()) iterator.next() else null }
    }

    @Test
    fun `joins data lines and handles comments BOM event resets and EOF`() = runBlocking {
        val reader = ModelSseReader(lines("\uFEFF: heartbeat\nevent: message\nid: 1\ndata: {\ndata:  \"choices\": []\ndata: }\n\n: ping\nevent: ignored\n\ndata: tail"))
        assertEquals(ModelSseEvent("message", "{\n \"choices\": []\n}"), reader.next())
        assertEquals(ModelSseEvent("", "tail"), reader.next())
        assertEquals(null, reader.next())
    }

    @Test
    fun `multiline chunks deliver content reasoning usage and finish before DONE`() = runBlocking {
        val chunks = mutableListOf<LlmClient.StreamChunk>()
        consumeModelSse(lines("""
            : ping
            event: message
            data: {"model":"local",
            data: "choices":[{"delta":{"content":"你好","reasoning_content":"想"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"total_tokens":12}}

            data: [DONE]

            event: error
            data: must not be read
        """.trimIndent()), json) { chunk, bytes ->
            assertTrue(bytes > 0)
            chunks += chunk
        }
        assertEquals("你好", chunks[0].choices[0].delta?.content)
        assertEquals("想", chunks[0].choices[0].delta?.reasoningContent)
        assertEquals("stop", chunks[1].choices[0].finishReason)
        assertEquals(12, chunks[1].usage?.total_tokens)
    }

    @Test
    fun `provider errors cover nested string code message and rate limit envelopes`() {
        listOf(
            """{"error":{"message":"bad temperature","code":"invalid_parameter"}}""" to "bad temperature",
            """{"error":"quota exhausted"}""" to "quota exhausted",
            """{"type":"error","error":{"type":"api_error","message":"upstream down"}}""" to "upstream down",
            """{"code":401,"message":"invalid key"}""" to "invalid key",
            """{"code":"invalid_api_key","message":"invalid key"}""" to "invalid key",
            """{"errors":[{"message":"unavailable"}]}""" to "unavailable",
            """{"error":{"code":429,"message":"slow down"}}""" to "限流",
            """{"error":{"type":"rate_limit_error","message":"slow down"}}""" to "限流",
        ).forEach { (body, message) ->
            val error = providerError(json.parseToJsonElement(body))
            assertContains(requireNotNull(error).asException().message.orEmpty(), message)
        }
        listOf("""{"choices":[],"error":null}""", """{"code":0,"message":"success"}""").forEach {
            assertEquals(null, providerError(json.parseToJsonElement(it)))
        }
    }

    @Test
    fun `SSE errors propagate even after partial content and never emit error text`() = runBlocking {
        listOf(
            "event: error\ndata: overloaded\n\n" to "overloaded",
            "event: error\ndata: {\ndata: \"error\": {\"message\":\"bad input\"}\ndata: }\n\n" to "bad input",
            "data: {\"error\":{\"message\":\"denied\"}}\n\n" to "denied",
            "{\"error\":\"plain JSON error\"}" to "plain JSON error",
            "event: error\n\n" to "没有错误说明",
        ).forEach { (tail, expected) ->
            val content = StringBuilder()
            val error = assertFailsWith<IllegalStateException> {
                consumeModelSse(lines("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n$tail"), json) { chunk, _ ->
                    content.append(chunk.choices.firstOrNull()?.delta?.content.orEmpty())
                }
            }
            assertEquals("partial", content.toString())
            assertContains(error.message.orEmpty(), expected)
        }
    }

    @Test
    fun `isolated malformed payload is skipped but empty streams fail`() = runBlocking {
        var count = 0
        consumeModelSse(lines("data: broken\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}"), json) { _, _ -> count++ }
        assertEquals(1, count)
        val error = assertFailsWith<ModelRequestException> {
            consumeModelSse(lines("data: broken\n\ndata: [DONE]\n\n"), json) { _, _ -> error("unexpected") }
        }
        assertEquals(ModelRequestFailure.InvalidResponse, error.failure)
    }

    @Test
    fun `consumer cancellation and downstream failures stop further reads`() = runBlocking {
        var reads = 0
        val source = lines("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\nevent: error\ndata: later\n\n")
        assertFailsWith<CancellationException> {
            consumeModelSse({ reads++; source() }, json) { _, _ -> throw CancellationException("stop") }
        }
        assertEquals(2, reads)
        var decodeFailure = false
        assertFailsWith<CancellationException> {
            consumeDecodedSsePayload<Unit>("", { throw CancellationException("stop") }, { decodeFailure = true }) {}
        }
        assertFalse(decodeFailure)
    }

    @Test
    fun `first frame emits while the stream is still open`() = runBlocking {
        var delivered = false
        var line = 0
        val source: suspend () -> String? = {
            when (line++) {
                0 -> "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}"
                1 -> ""
                else -> {
                    assertTrue(delivered, "first delta must arrive before reading more of the response")
                    null
                }
            }
        }
        consumeModelSse(source, json) { _, _ -> delivered = true }
        assertTrue(delivered)
    }

    @Test
    fun `flash lite reasoning field decodes for display`() = runBlocking {
        val chunks = mutableListOf<LlmClient.StreamChunk>()
        consumeModelSse(
            lines("data: {\"choices\":[{\"delta\":{\"reasoning\":\"轻想\"}}]}\n\ndata: [DONE]\n\n"),
            json,
        ) { chunk, _ ->
            chunks += chunk
        }
        assertEquals("轻想", chunks[0].choices[0].delta?.reasoning)
    }

    @Test
    fun `moderation rejections are explained instead of looking like a failure`() {
        val error = providerError(
            json.parseToJsonElement(
                """{"error":{"code":18,"type":"invalid_request_error","message":"Inappropriate input/output rejected for security reasons"}}""",
            ),
        )
        val message = requireNotNull(error).asException().message.orEmpty()
        assertContains(message, "安全审核")
        assertContains(message, "security reasons")
    }
}