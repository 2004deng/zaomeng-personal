package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LlmClientRequestTest {
    @Test
    fun dashScopeOffUsesEnableThinkingWithoutAddingItToOtherProviders() {
        val profile = mapOf(
            "provider" to "openai-compatible", "base_url" to "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "model" to "qwen-plus", "reasoning_effort" to "off",
        )
        val request = LlmClient.ChatCompletionRequest(
            model = "qwen-plus", messages = listOf(LlmClient.ChatMessage("user", "test")),
            enableThinking = LlmClient.resolveEnableThinking(profile),
        )
        val body = Json { explicitNulls = false }.encodeToString(request).let(Json::parseToJsonElement).jsonObject
        assertEquals("false", body["enable_thinking"]?.jsonPrimitive?.content)
        assertFalse(body.getValue("enable_thinking").jsonPrimitive.isString)
        assertFalse("thinking" in body)
        assertFalse("reasoning_effort" in body)
        assertEquals(null, LlmClient.resolveEnableThinking(profile + ("reasoning_effort" to "auto")))
        assertEquals(null, LlmClient.resolveEnableThinking(profile + ("model" to "qwen-max")))
        assertEquals(null, LlmClient.resolveEnableThinking(profile + ("base_url" to "https://proxy.example/dashscope.aliyuncs.com")))
        assertEquals(null, LlmClient.resolveEnableThinking(profile + ("provider" to "openai")))
    }

    @Test
    fun stepReasoningStrengthIsForwardedWithoutAnUnsupportedOffValue() {
        val profile = mapOf(
            "provider" to "openai-compatible", "base_url" to "https://api.stepfun.com/v1",
            "model" to "step-3.7-flash",
        )
        assertEquals(null to "high", LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to "high")))
        assertEquals(null to "low", LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to "low")))
        assertEquals(null to null, LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to "off")))
        assertEquals(null to null, LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to "auto")))
    }

    @Test
    fun `profile temperature overrides task values and legacy defaults remain intact`() {
        assertEquals(0.2, LlmClient.resolveRequestTemperature(mapOf("temperature" to "0.2"), 0.9))
        assertEquals(0.0, LlmClient.resolveRequestTemperature(mapOf("temperature" to "0"), 0.9))
        assertEquals(0.9, LlmClient.resolveRequestTemperature(emptyMap(), 0.9))
        assertEquals(0.7, LlmClient.resolveRequestTemperature(emptyMap(), null))
        listOf("NaN", "Infinity", "-1", "3", "bad").forEach {
            assertEquals(0.9, LlmClient.resolveRequestTemperature(mapOf("temperature" to it), 0.9))
        }
    }

    @Test
    fun `SenseNova Kimi K3 always uses its required temperature`() {
        val profile = mapOf(
            "base_url" to "https://token.sensenova.cn/v1/chat/completions",
            "model" to "kimi-k3",
        )
        assertEquals(1.0, LlmClient.resolveRequestTemperature(profile, null))
        assertEquals(1.0, LlmClient.resolveRequestTemperature(profile, 0.3))
        assertEquals(1.0, LlmClient.resolveRequestTemperature(profile + ("temperature" to "0.2"), 0.9))
        assertEquals(
            0.2,
            LlmClient.resolveRequestTemperature(
                profile + mapOf("base_url" to "https://another.example/v1", "temperature" to "0.2"),
                0.9,
            ),
        )
    }

    @Test
    fun `SenseNova GLM 5_3 never sends disabled thinking from legacy profiles`() {
        val profile = mapOf("base_url" to "https://token.sensenova.cn/v1", "model" to "glm-5.3")
        listOf("off", "auto", "").forEach { effort ->
            val (thinking, reasoningEffort) = LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to effort))
            assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
            assertEquals(null, reasoningEffort)
        }
        val (thinking, effort) = LlmClient.resolveReasoningParams(profile + ("reasoning_effort" to "max"))
        assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals("max", effort)
    }

    @Test
    fun `configured token limits cap tasks without removing their smaller budgets`() {
        assertEquals(5, LlmClient.resolveRequestMaxTokens(mapOf("max_tokens" to "5"), 128))
        assertEquals(128, LlmClient.resolveRequestMaxTokens(mapOf("max_tokens" to "512"), 128))
        assertEquals(512, LlmClient.resolveRequestMaxTokens(mapOf("max_tokens" to "512"), null))
        assertEquals(null, LlmClient.resolveRequestMaxTokens(mapOf("max_tokens" to "0"), null))
    }

    @Test
    fun `senseNova gateway uses max_tokens and maps reasoning levels safely`() {
        val baseUrl = "https://token.sensenova.cn/v1"

        assertEquals(true, LlmClient.streamUsageOptions(mapOf("base_url" to baseUrl))?.include_usage)
        assertEquals(
            "max_tokens",
            LlmClient.resolveTokenParameter(
                mapOf("base_url" to baseUrl, "token_parameter" to "auto"),
                "glm-5.3",
            ),
        )

        val flashOff = LlmClient.resolveReasoningParams(
            mapOf("base_url" to baseUrl, "model" to "sensenova-6.8-flash-lite", "reasoning_effort" to "off"),
        )
        assertEquals(null, flashOff.first)
        assertEquals("none", flashOff.second)

        val deepseekOff = LlmClient.resolveReasoningParams(
            mapOf("base_url" to baseUrl, "model" to "deepseek-v4-flash", "reasoning_effort" to "off"),
        )
        assertEquals(null, deepseekOff.second)
        assertEquals("disabled", deepseekOff.first?.get("type")?.jsonPrimitive?.content)

        val strongest = LlmClient.resolveReasoningParams(
            mapOf("base_url" to baseUrl, "model" to "glm-5.3", "reasoning_effort" to "max"),
        )
        assertEquals("max", strongest.second)
        assertEquals(
            "xhigh",
            LlmClient.resolveReasoningParams(
                mapOf("base_url" to baseUrl, "model" to "deepseek-v4-flash", "reasoning_effort" to "max"),
            ).second,
        )
        assertEquals(
            "max",
            LlmClient.resolveReasoningParams(
                mapOf("base_url" to baseUrl, "model" to "deepseek-v4.1-flash", "reasoning_effort" to "max"),
            ).second,
        )
        assertEquals(
            null,
            LlmClient.resolveReasoningParams(
                mapOf("base_url" to baseUrl, "model" to "glm-5.3", "reasoning_effort" to "auto"),
            ).second,
        )
        assertEquals(
            "high",
            LlmClient.resolveReasoningParams(
                mapOf("base_url" to baseUrl, "model" to "sensenova-6.8-flash-lite", "reasoning_effort" to "high"),
            ).second,
        )
    }

    @Test
    fun `rate limited responses surface an actionable message`() {
        val limited = modelRateLimitError(429)

        assertTrue(limited?.message.orEmpty().contains("限流"), limited?.message)
        assertTrue(limited?.message.orEmpty().contains("429"), limited?.message)
        assertEquals(null, modelRateLimitError(400))
    }

    @Test
    fun `json output request serializes native response format`() {
        val request = LlmClient.ChatCompletionRequest(
            model = "deepseek-v4-flash",
            messages = listOf(LlmClient.ChatMessage(role = "user", content = "返回 JSON")),
            responseFormat = LlmClient.ResponseFormat(type = "json_object"),
        )

        val encoded = Json.encodeToString(request)
        val responseFormat = Json.parseToJsonElement(encoded).jsonObject["response_format"]?.jsonObject
        assertEquals("json_object", responseFormat?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun `stream payload consumer failures propagate instead of being treated as decode failures`() = runBlocking {
        var decodeFailureReported = false

        val error = assertFailsWith<IOException> {
            consumeDecodedSsePayload(
                data = "valid",
                decode = { "delta" },
                onDecodeFailure = { decodeFailureReported = true },
                consume = { throw IOException("Broken pipe") },
            )
        }

        assertEquals("Broken pipe", error.message)
        assertFalse(decodeFailureReported)
    }

    @Test
    fun `cache diff locates first break cascade and truncation`() {
        val baseline = RequestCacheDiff.slots(listOf(
            LlmClient.ChatMessage("system", "stable"),
            LlmClient.ChatMessage("user", "old"),
            LlmClient.ChatMessage("assistant", "tail"),
        ))
        val current = RequestCacheDiff.slots(listOf(
            LlmClient.ChatMessage("system", "stable"),
            LlmClient.ChatMessage("user", "changed"),
            LlmClient.ChatMessage("assistant", "tail"),
        ))

        val diff = RequestCacheDiff.compare(baseline, current)
        assertEquals(1, diff.firstBreakIndex)
        assertEquals(current[0].estimatedTokens, diff.hitTokens)
        assertEquals(current[1].estimatedTokens, diff.breakTokens)
        assertEquals(current[2].estimatedTokens, diff.cascadeTokens)
        assertEquals(diff.breakTokens + diff.cascadeTokens, diff.invalidatedTokens)
        assertTrue(diff.estimatedPrefixHitRate!! > 0.0)

        val truncated = RequestCacheDiff.compare(baseline, current.take(2))
        assertEquals("truncated", truncated.status)
        assertTrue(truncated.truncated)
    }

    @Test
    fun `request diagnostics separates sessions usage and raw text`() {
        val diagnostics = ModelRequestDiagnostics()
        val context = LlmRequestContext(runId = "run-1", sessionId = "session-1")
        val first = LlmClient.ChatCompletionRequest(
            model = "m",
            messages = listOf(LlmClient.ChatMessage("system", "stable"), LlmClient.ChatMessage("user", "old")),
        )
        val firstId = diagnostics.start(context, first, "https://api.example.com/v1")
        diagnostics.finish(firstId, LlmClient.Usage(prompt_tokens = 20))

        val second = first.copy(
            messages = listOf(LlmClient.ChatMessage("system", "stable"), LlmClient.ChatMessage("user", "secret message"),
        ))
        val secondId = diagnostics.start(context, second, "https://api.example.com/v1")
        diagnostics.finish(
            secondId,
            LlmClient.Usage(
                prompt_tokens = 20,
                prompt_tokens_details = LlmClient.PromptTokenDetails(cached_tokens = 5),
            ),
        )

        val latest = diagnostics.latest("run-1", "session-1")!!
        assertEquals(1, latest.diff.firstBreakIndex)
        assertEquals(5, latest.usage?.cacheReadTokens)
        assertEquals(0.25, latest.usage?.cacheHitRate)
        assertTrue(latest.usage?.observed == true)
        assertEquals(null, diagnostics.latest("run-1", "other"))
        val exported = Json.encodeToString(diagnostics.exportRecent())
        assertFalse(exported.contains("secret message"))
    }
    @Test
    fun `namespace uses real endpoint and failed requests do not form baselines`() {
        val diagnostics = ModelRequestDiagnostics()
        val context = LlmRequestContext(runId = "run-1", sessionId = "session-1")
        val request = LlmClient.ChatCompletionRequest(
            model = "m",
            messages = listOf(LlmClient.ChatMessage("system", "stable")),
        )
        val firstId = diagnostics.start(context, request, "http://example.com/v1")
        diagnostics.finish(firstId)

        val secondId = diagnostics.start(context, request, "https://example.com/v1")
        diagnostics.finish(secondId)
        assertEquals("namespace-changed", diagnostics.latest("run-1", "session-1")?.diff?.status)

        val failedId = diagnostics.start(context.copy(sessionId = "failed"), request, "https://example.com/v1")
        diagnostics.finish(failedId, status = "failed")
        val successId = diagnostics.start(context.copy(sessionId = "failed"), request, "https://example.com/v1")
        diagnostics.finish(successId)
        assertEquals("no-previous", diagnostics.latest("run-1", "failed")?.diff?.status)
    }

    @Test
    fun `out of order completion cannot replace newer latest or baseline`() {
        val diagnostics = ModelRequestDiagnostics()
        val context = LlmRequestContext(runId = "run-1", sessionId = "session-1")
        val first = LlmClient.ChatCompletionRequest(
            model = "m",
            messages = listOf(LlmClient.ChatMessage("user", "first")),
        )
        val second = first.copy(messages = listOf(LlmClient.ChatMessage("user", "second")))
        val firstId = diagnostics.start(context, first, "https://example.com/v1")!!
        val secondId = diagnostics.start(context, second, "https://example.com/v1")!!

        diagnostics.finish(secondId)
        diagnostics.finish(firstId)
        assertEquals(secondId, diagnostics.latest("run-1", "session-1")?.requestId)
        assertEquals(
            "out-of-order",
            diagnostics.exportRecent().first { it.requestId == firstId }.diff.status,
        )

        val thirdId = diagnostics.start(context, second, "https://example.com/v1")!!
        diagnostics.finish(thirdId)
        val latest = diagnostics.latest("run-1", "session-1")!!
        assertEquals("compared", latest.diff.status)
        assertEquals(-1, latest.diff.firstBreakIndex)
    }

    @Test
    fun `request ids are unique and anthropic stream usage is enabled`() {
        val diagnostics = ModelRequestDiagnostics()
        val context = LlmRequestContext(runId = "run-1", sessionId = "session-1")
        val request = LlmClient.ChatCompletionRequest(model = "m", messages = emptyList())
        val ids = (0 until 100).map {
            diagnostics.start(context, request, "https://example.com/v1")
        }
        assertEquals(100, ids.toSet().size)
        val options = LlmClient.streamUsageOptions(mapOf(
            "provider" to "anthropic",
            "base_url" to "https://api.anthropic.com/v1",
        ))
        assertEquals(true, options?.include_usage)
    }

    @Test
    fun `malformed stream payload is skipped without invoking consumer`() = runBlocking {
        var decodeFailureReported = false
        var consumed = false

        val decoded = consumeDecodedSsePayload(
            data = "invalid",
            decode = { throw IllegalArgumentException("malformed JSON") },
            onDecodeFailure = { decodeFailureReported = true },
            consume = { consumed = true },
        )

        assertFalse(decoded)
        assertEquals(true, decodeFailureReported)
        assertFalse(consumed)
    }
}
