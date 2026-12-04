package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.TestModelSettingsRequest
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelCompatibilityTest {
    @Test
    fun stepReasoningStrengthReachesConnectionAndBothFormalStreamingApis() = runBlocking {
        listOf("low", "high").forEach { effort ->
            withModelServer { fixture ->
                fixture.settings.saveModelSettings(
                    "openai-compatible", "step-3.7-flash", fixture.baseUrl, "test-key", profileId = "test",
                    reasoningEffort = effort,
                )
                val connection = fixture.settings.testModelSettings(
                    "openai-compatible", "step-3.7-flash", fixture.baseUrl, profileId = "test", reasoningEffort = effort,
                )
                assertTrue(connection.getValue("ok").jsonPrimitive.boolean)
                fixture.client.chatCompletion(fixture.messages)
                fixture.client.chatCompletionStream(fixture.messages, onDelta = {})
                fixture.client.chatCompletionStream(fixture.messages).toList()
                assertEquals(4, fixture.requests.size)
                fixture.requests.forEach {
                    assertEquals(effort, it["reasoning_effort"]?.jsonPrimitive?.content)
                    assertFalse("thinking" in it)
                }
            }
        }
    }

    @Test
    fun savedOllamaCredentialsAreSharedByGenerationAndSameEndpointProbes() = runBlocking {
        withModelServer(requiredAuthorization = "Bearer test-key") { fixture ->
            fixture.settings.saveModelSettings("ollama", "local", fixture.baseUrl, "test-key", profileId = "test")
            assertEquals("{\"ok\":true}", fixture.client.chatCompletion(fixture.messages).choices.first().message?.content)

            val connection = fixture.settings.testModelSettings(
                "ollama", "local", fixture.baseUrl + "/chat/completions", profileId = "test",
            )
            assertTrue(connection.getValue("ok").jsonPrimitive.boolean, connection.toString())
            val capabilities = fixture.settings.detectModelCapabilities(
                "ollama", "local", fixture.baseUrl.removeSuffix("/v1"), profileId = "test",
            )
            assertTrue(capabilities.ok, capabilities.warnings.toString())
        }
    }

    @Test
    fun fullCompletionEndpointsWorkForConnectionAndCapabilityProbes() = runBlocking {
        withModelServer { fixture ->
            val endpoint = " ${fixture.baseUrl}/chat/completions/ "
            val tested = fixture.settings.testModelSettings(
                "openai-compatible", "gpt-5-local", endpoint, "test-key",
            )
            assertTrue(tested.getValue("ok").jsonPrimitive.boolean, tested.toString())
            val report = fixture.settings.detectModelCapabilities(
                "openai-compatible", "gpt-5-local", endpoint, "test-key",
            )
            assertTrue(report.streamSupported, report.warnings.toString())
            assertTrue(report.responseFormatSupported, report.warnings.toString())
        }
    }

    @Test
    fun legacyFullCompletionProfilesWorkForNonStreamingAndBothStreamingApis() = runBlocking {
        withModelServer { fixture ->
            fixture.save()
            val saved = requireNotNull(fixture.storage.readModelSettings())
            fixture.storage.writeModelSettings(saved.copy(
                profiles = saved.profiles.map { it.copy(baseUrl = fixture.baseUrl + "/chat/completions/") },
            ))

            val completed = fixture.client.chatCompletion(fixture.messages)
            assertEquals("{\"ok\":true}", completed.choices.first().message?.content)
            val callbackText = StringBuilder()
            fixture.client.chatCompletionStream(fixture.messages, onDelta = { callbackText.append(it) })
            assertEquals("hello", callbackText.toString())
            assertEquals("hello", fixture.client.chatCompletionStream(fixture.messages).toList().joinToString(""))
            assertEquals(3, fixture.requests.size)
        }
    }

    @Test
    fun `connection test and both formal streams use saved parameter overrides`() = runBlocking {
        withModelServer { fixture ->
            fixture.save(maxTokens = 6, temperature = 0.25)
            val test = fixture.settings.testModelSettings(
                provider = "openai-compatible", model = "gpt-5-local", baseUrl = fixture.baseUrl,
                profileId = "test", maxTokens = 6, temperature = 0.25, reasoningEffort = "high",
                tokenParameter = "max_tokens", responseFormatMode = "json_object",
            )
            assertTrue(test.getValue("ok").jsonPrimitive.boolean, test.toString())
            fixture.client.chatCompletion(fixture.messages, temperature = 0.9, maxTokens = 200, requireJsonObject = true)
            val callbackText = StringBuilder()
            val response = fixture.client.chatCompletionStream(
                fixture.messages, onDelta = { callbackText.append(it) }, temperature = 0.9, maxTokens = 200,
            )
            val flowText = fixture.client.chatCompletionStream(fixture.messages, temperature = 0.9, maxTokens = 200).toList().joinToString("")
            assertEquals("hello", callbackText.toString())
            assertEquals("hello", flowText)
            assertEquals("hello", response.choices.first().message?.content)
            assertEquals(9, response.usage?.total_tokens)
            assertEquals(4, fixture.requests.size)
            fixture.requests.forEach { request ->
                assertEquals(0.25, request.getValue("temperature").jsonPrimitive.double)
                assertEquals(6, request.getValue("max_tokens").jsonPrimitive.int)
                assertEquals("high", request.getValue("reasoning_effort").jsonPrimitive.content)
                assertFalse("max_completion_tokens" in request)
            }
            fixture.requests.take(2).forEach {
                assertEquals("json_object", it.getValue("response_format").jsonObject.getValue("type").jsonPrimitive.content)
            }
            fixture.requests.drop(2).forEach { assertFalse("response_format" in it, "NDJSON must stay unconstrained by json_object") }
        }
    }

    @Test
    fun `capability probes inherit current controls and change only the capability being tested`() = runBlocking {
        withModelServer { fixture ->
            val report = fixture.settings.detectModelCapabilities(
                provider = "openai-compatible", model = "gpt-5-local", baseUrl = fixture.baseUrl, apiKey = "test-key",
                maxTokens = 5, temperature = 1.1, reasoningEffort = "high", responseFormatMode = "prompt_only",
            )
            assertTrue(report.streamSupported)
            assertTrue(report.responseFormatSupported)
            assertEquals(100, report.jsonNdjsonAdherence)
            assertEquals(5, report.recommendedMaxTokens)
            assertEquals("max_completion_tokens", report.recommendedTokenParameter)
            assertEquals(4, fixture.requests.size)
            fixture.requests.forEach { request ->
                assertEquals(1.1, request.getValue("temperature").jsonPrimitive.double)
                assertEquals(5, request.getValue("max_completion_tokens").jsonPrimitive.int)
                assertFalse("max_tokens" in request)
            }
            assertEquals(listOf("high", "high", "high", "none"), fixture.requests.map { it.getValue("reasoning_effort").jsonPrimitive.content })
            assertEquals(listOf(false, false, true, false), fixture.requests.map { "response_format" in it })
        }
    }

    @Test
    fun `token detection can fall back without changing temperature or reasoning`() = runBlocking {
        withModelServer(rejectCompletionTokens = true) { fixture ->
            val report = fixture.settings.detectModelCapabilities(
                provider = "openai-compatible", model = "gpt-5-local", baseUrl = fixture.baseUrl, apiKey = "test-key",
                temperature = 0.4, reasoningEffort = "low",
            )
            assertEquals("max_tokens", report.recommendedTokenParameter)
            assertContains(report.warnings.joinToString(), "max_tokens")
            assertTrue("max_completion_tokens" in fixture.requests[0])
            assertTrue(fixture.requests.drop(1).all { "max_tokens" in it })
            assertTrue(fixture.requests.all { it.getValue("temperature").jsonPrimitive.double == 0.4 })
        }
    }

    @Test
    fun `capability detection stops probing when the provider rate limits the first request`() = runBlocking {
        withModelServer(errorBody = """{"error":{"code":"rate_limit_exceeded","message":"slow down"}}""", status = 429) { fixture ->
            fixture.save()
            val report = fixture.settings.detectModelCapabilities(
                provider = "openai-compatible", model = "gpt-5-local", baseUrl = fixture.baseUrl, profileId = "test",
            )

            assertFalse(report.ok)
            assertEquals(1, fixture.requests.size, "a rate-limited request must not trigger more capability probes")
            assertEquals("unknown", report.tokenParameterStatus)
            assertEquals("unknown", report.streamStatus)
            assertEquals("unknown", report.responseFormatStatus)
            assertFalse(report.ttftObserved)
        }
    }

    @Test
    fun `HTTP 200 provider errors fail tests completions both streams and capability reports`() = runBlocking {
        withModelServer(errorBody = """{"error":{"code":"invalid_parameter","message":"temperature rejected"}}""") { fixture ->
            fixture.save()
            val tested = fixture.settings.testModelSettings("openai-compatible", "gpt-5-local", fixture.baseUrl, profileId = "test")
            assertFalse(tested.getValue("ok").jsonPrimitive.boolean)
            assertContains(tested.getValue("message").jsonPrimitive.content, "temperature rejected")
            assertContains(assertFailsWith<IllegalStateException> {
                fixture.client.chatCompletion(fixture.messages)
            }.message.orEmpty(), "temperature rejected")
            assertFailsWith<IllegalStateException> {
                fixture.client.chatCompletionStream(fixture.messages, onDelta = { error("error text must not become content") })
            }
            assertFailsWith<IllegalStateException> { fixture.client.chatCompletionStream(fixture.messages).toList() }
            val report = fixture.settings.detectModelCapabilities(
                "openai-compatible", "gpt-5-local", fixture.baseUrl, profileId = "test",
            )
            assertFalse(report.ok)
            assertFalse(report.streamSupported)
            assertFalse(report.responseFormatSupported)
            assertContains(report.warnings.joinToString(), "temperature rejected")
        }
    }

    @Test
    fun `HTTP 429 remains actionable after ordinary completion retries`() = runBlocking {
        withModelServer(errorBody = """{"error":"slow down"}""", status = 429) { fixture ->
            fixture.save()
            val error = assertFailsWith<ModelRequestException> { fixture.client.chatCompletion(fixture.messages) }
            assertEquals(ModelRequestFailure.ProviderUnavailable, error.failure)
            assertContains(error.message.orEmpty(), "限流（429）")
            val tested = fixture.settings.testModelSettings("openai-compatible", "gpt-5-local", fixture.baseUrl, profileId = "test")
            assertFalse(tested.getValue("ok").jsonPrimitive.boolean)
            assertContains(tested.getValue("message").jsonPrimitive.content, "限流（429）")
        }
    }

    @Test
    fun `malformed and empty completion envelopes cannot pass a connection test`() = runBlocking {
        listOf("{}", "[]", "not JSON", """{"model":"local","choices":[]}""").forEach { body ->
            withModelServer(errorBody = body) { fixture ->
                val tested = fixture.settings.testModelSettings("openai-compatible", "local", fixture.baseUrl, "test-key")
                assertFalse(tested.getValue("ok").jsonPrimitive.boolean, "body=$body")
            }
        }
    }

    @Test
    fun `temperature persists clears and validates while older DTOs keep their defaults`() = runBlocking {
        withModelServer { fixture ->
            fixture.save(temperature = 0.0)
            val saved = Json.decodeFromJsonElement(ModelSettingsDto.serializer(), fixture.settings.getModelSettings())
            assertEquals(0.0, saved.temperature)
            assertEquals(0.0, saved.profiles.single().temperature)
            assertEquals(0.0, fixture.storage.readModelSettings()?.profiles?.single()?.temperature)
            fixture.save(temperature = null)
            assertEquals(null, fixture.storage.readModelSettings()?.profiles?.single()?.temperature)
            assertEquals(null, Json.decodeFromString<TestModelSettingsRequest>("""{"provider":"openai-compatible","model":"old"}""").temperature)
            listOf(-0.1, 2.1, Double.NaN, Double.POSITIVE_INFINITY).forEach { invalid ->
                assertFailsWith<IllegalArgumentException> { fixture.save(temperature = invalid) }
                assertFailsWith<IllegalArgumentException> {
                    fixture.settings.testModelSettings("openai-compatible", "local", fixture.baseUrl, temperature = invalid)
                }
                assertFailsWith<IllegalArgumentException> {
                    fixture.settings.detectModelCapabilities("openai-compatible", "local", fixture.baseUrl, temperature = invalid)
                }
            }
            assertTrue(fixture.requests.isEmpty(), "invalid configuration must be rejected before making requests")
        }
    }

    private suspend fun withModelServer(
        errorBody: String? = null,
        status: Int = 200,
        rejectCompletionTokens: Boolean = false,
        requiredAuthorization: String? = null,
        block: suspend (Fixture) -> Unit,
    ) {
        val directory = Files.createTempDirectory("zaomeng-model-compatibility").toFile()
        val root = directory.absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val settings = SettingsManagementService(storage, keys)
        val client = LlmClient(keys, storage)
        val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                if (it.requestURI.path != "/v1/chat/completions") {
                    it.sendResponseHeaders(404, -1)
                    return@use
                }
                if (requiredAuthorization != null && it.requestHeaders.getFirst("Authorization") != requiredAuthorization) {
                    val error = """{"error":{"message":"authorization required","type":"authentication_error"}}""".encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(401, error.size.toLong())
                    it.responseBody.write(error)
                    return@use
                }
                val request = Json.parseToJsonElement(it.requestBody.readBytes().decodeToString()).jsonObject
                requests += request
                val rejected = rejectCompletionTokens && "max_completion_tokens" in request
                val stream = request["stream"]?.jsonPrimitive?.boolean == true
                val prompt = request.getValue("messages").toString()
                val text = if ("JSON Lines" in prompt) "{\"name\":\"apple\",\"score\":90}\n{\"name\":\"banana\",\"score\":85}" else "hello"
                val body = when {
                    rejected -> """{"error":{"message":"max_completion_tokens unsupported"}}"""
                    errorBody != null -> errorBody
                    stream -> "data: {\"choices\":[{\"delta\":{\"content\":${Json.encodeToString(kotlinx.serialization.serializer<String>(), text)}}}]}\n\ndata: {\"choices\":[],\"usage\":{\"total_tokens\":9}}\n\ndata: [DONE]\n\n"
                    else -> """{"model":"gpt-5-local","choices":[{"index":0,"message":{"role":"assistant","content":"{\"ok\":true}"}}]}"""
                }
                val bytes = body.encodeToByteArray()
                it.responseHeaders.add("Content-Type", if (stream && errorBody == null) "text/event-stream" else "application/json")
                it.sendResponseHeaders(if (rejected) 400 else status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            block(Fixture("http://127.0.0.1:${server.address.port}/v1", storage, settings, client, requests))
        } finally {
            client.close()
            server.stop(0)
            directory.deleteRecursively()
        }
    }

    private class Fixture(
        val baseUrl: String,
        val storage: StorageService,
        val settings: SettingsManagementService,
        val client: LlmClient,
        val requests: List<JsonObject>,
    ) {
        val messages = listOf(LlmClient.ChatMessage("user", "test"))
        fun save(maxTokens: Int = 0, temperature: Double? = null) = settings.saveModelSettings(
            "openai-compatible", "gpt-5-local", baseUrl, "test-key", profileId = "test",
            temperature = temperature, maxTokens = maxTokens, reasoningEffort = "high",
            tokenParameter = "max_tokens", responseFormatMode = "json_object",
        )
    }
}
