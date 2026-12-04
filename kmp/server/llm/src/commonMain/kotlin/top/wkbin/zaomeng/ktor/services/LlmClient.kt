package top.wkbin.zaomeng.ktor.services

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.serialization.JsonConvertException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.wkbin.zaomeng.data.api.ModelCapabilityReportDto
import top.wkbin.zaomeng.data.api.modelRequestConstraints
import top.wkbin.zaomeng.data.api.DEFAULT_MODEL_REQUEST_TIMEOUT_SECONDS
import top.wkbin.zaomeng.data.api.MAX_MODEL_REQUEST_TIMEOUT_SECONDS
import top.wkbin.zaomeng.platform.PlatformLog
import top.wkbin.zaomeng.platform.nowEpochMillis
import top.wkbin.zaomeng.platform.createHttpClientEngine
import top.wkbin.zaomeng.platform.withStreamingHttpPost
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * LLM HTTP client with retry logic and streaming support.
 *
 * This service handles HTTP communication with LLM providers (OpenAI-compatible APIs).
 * Features:
 * - Automatic retry with exponential backoff
 * - Timeout configuration
 * - Streaming response support
 * - Provider-agnostic (OpenAI, Anthropic, custom endpoints)
 */
class LlmClient(
    private val modelApiKeyService: ModelApiKeyService,
    private val storageService: StorageService,
    requestTimeoutSeconds: Int = DEFAULT_MODEL_REQUEST_TIMEOUT_SECONDS,
    private val requestDiagnostics: ModelRequestDiagnostics? = null,
) {
    companion object {
        private const val TAG = "LlmClient"
        private const val DEFAULT_MAX_RETRIES = 3
        private const val DEFAULT_TEMPERATURE = 0.7
        // Retry-able HTTP status codes
        private val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)

        /**
         * 对齐 Python _apply_reasoning_controls（llm_client.py:67-115）：请求的 thinking / reasoning_effort 参数
         * 完全由模型设置的 reasoning_effort 决定（显示开关 enableReasoning 不影响请求，只影响透传）：
         * - off：DeepSeek v4 直连（api.deepseek.com）→ thinking {"type":"disabled"} 跳过思考（TTFT 最短）；其他模型不发
         * - auto / 空：什么都不发（DeepSeek 默认推理）
         * - low/medium/high/xhigh：OpenAI 推理模型发原值；DeepSeek v4 发映射值（medium→low，xhigh→max）；其他模型不发
         */
        val DISABLED_THINKING: JsonObject = buildJsonObject { put("type", "disabled") }
        private val ENABLED_THINKING: JsonObject = buildJsonObject { put("type", "enabled") }

        /** 解析 thinking / reasoning_effort 请求参数（见 DISABLED_THINKING 注释）。 */
        fun resolveReasoningParams(profile: Map<String, String>): Pair<JsonObject?, String?> {
            val model = profile["model"]?.trim()?.lowercase().orEmpty()
            val baseUrl = profile["base_url"]?.trim()?.lowercase().orEmpty()
            val effort = profile["reasoning_effort"]?.trim()?.lowercase().orEmpty()
            val isDeepSeekV4 = model.startsWith("deepseek-v4-")
            val isDeepSeekV4Direct = isDeepSeekV4 && "api.deepseek.com" in baseUrl
            val isOpenAiReasoning = model.startsWith("gpt-5") ||
                model.startsWith("o1") || model.startsWith("o3") || model.startsWith("o4")
            if (modelRequestConstraints(baseUrl, model).thinkingRequired) {
                // GLM-5.3 拒绝 disabled；旧档案的 off 按模型默认推理处理。
                val supportedEffort = effort.takeUnless { it.isBlank() || it == "auto" || it == "off" }
                return ENABLED_THINKING to supportedEffort
            }
            if (effort.isEmpty() || effort == "auto") return null to null
            // 日日新开放平台的参数规则与官方 DeepSeek 端点不同，需先于 DeepSeek 分支处理。
            if ("token.sensenova.cn" in baseUrl) return senseNovaReasoningParams(model, effort)
            if (effort == "off") {
                return when {
                    isDeepSeekV4Direct -> DISABLED_THINKING to null
                    isOpenAiReasoning -> null to "none"
                    else -> null to null
                }
            }
            if (profile["provider"]?.trim()?.equals("openai-compatible", ignoreCase = true) == true && model.startsWith("step-")) {
                val supported = if (model.startsWith("step-3.5-flash")) setOf("low", "high") else setOf("low", "medium", "high")
                return null to effort.takeIf(supported::contains)
            }
            // low/medium/high/xhigh
            if (isOpenAiReasoning) return null to effort // OpenAI 推理模型用原值
            if (isDeepSeekV4) {
                val deepseekEffort = when (effort) {
                    "medium" -> "low"
                    "xhigh" -> "max"
                    else -> effort // low / high
                }
                return null to deepseekEffort
            }
            return null to null
        }

        /** DashScope hybrid models use enable_thinking; auto preserves the provider default. */
        fun resolveEnableThinking(profile: Map<String, String>): Boolean? {
            if (profile["provider"]?.trim()?.equals("openai-compatible", ignoreCase = true) != true ||
                profile["reasoning_effort"]?.trim()?.equals("off", ignoreCase = true) != true
            ) return null
            return false.takeIf {
                modelRequestConstraints(profile["base_url"].orEmpty(), profile["model"].orEmpty()).supportsEnableThinking
            }
        }

        /**
         * 日日新开放平台（token.sensenova.cn）：
         * - sensenova-* 发送 reasoning_effort:"none" 请求关闭思考；部分网关仍在正文输出思考；
         * - GLM-5.3 强制启用思考，由共享模型约束提前处理；其他 DeepSeek / GLM 系沿用 disabled；
         * - glm-5.x 与 deepseek-v4.1-flash 保留 max；其余模型把 max 收敛为 xhigh，避开 deepseek-v4-flash 对 max 返回 400。
         */
        private fun senseNovaReasoningParams(model: String, effort: String): Pair<JsonObject?, String?> {
            val normalized = model.trim().lowercase()
            if (normalized.startsWith("sensenova-")) {
                val value = when (effort) {
                    "off" -> "none"
                    "max" -> "xhigh"
                    else -> effort
                }
                return null to value
            }
            if (effort == "off") return DISABLED_THINKING to null
            // glm-5.x 与 deepseek-v4.1-flash 支持最强 max；deepseek-v4-flash 等对 max 返回 400，收敛为 xhigh。
            val value = if (effort == "max" && (normalized.startsWith("glm-5.") || normalized.startsWith("deepseek-v4.1-"))) {
                "max"
            } else if (effort == "max") {
                "xhigh"
            } else {
                effort
            }
            return null to value
        }

        fun resolveTokenParameter(profile: Map<String, String>, model: String): String {
            val configured = profile["token_parameter"]?.trim()?.lowercase().orEmpty()
            if (configured in setOf("max_tokens", "max_completion_tokens")) return configured
            val baseUrl = profile["base_url"]?.trim()?.lowercase().orEmpty()
            // 日日新开放平台的对话文档与示例统一使用 max_tokens。
            if ("token.sensenova.cn" in baseUrl) return "max_tokens"
            val normalizedModel = model.trim().lowercase()
            return if (
                normalizedModel.startsWith("gpt-5") || normalizedModel.startsWith("o1") ||
                normalizedModel.startsWith("o3") || normalizedModel.startsWith("o4")
            ) "max_completion_tokens" else "max_tokens"
        }

        /** 模型档案里的“最大输出 Token”是硬上限；0/空表示不额外限制。 */
        fun resolveRequestMaxTokens(profile: Map<String, String>, requested: Int?): Int? {
            val configured = profile["max_tokens"]?.toIntOrNull()?.takeIf { it > 0 } ?: return requested
            return if (requested == null) configured else minOf(requested, configured)
        }

        /** 模型固定温度优先；其余模型沿用档案设置、任务值和旧版默认值。 */
        fun resolveRequestTemperature(profile: Map<String, String>, requested: Double?): Double =
            modelRequestConstraints(profile["base_url"].orEmpty(), profile["model"].orEmpty()).fixedTemperature
                ?: profile["temperature"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..2.0 }
                ?: requested ?: DEFAULT_TEMPERATURE

        internal fun streamUsageOptions(profile: Map<String, String>): StreamOptions? {
            val provider = profile["provider"]?.trim()?.lowercase().orEmpty()
            val baseUrl = profile["base_url"]?.trim()?.lowercase().orEmpty()
            return if (provider == "openai" || provider == "anthropic" ||
                "api.deepseek.com" in baseUrl || "api.openai.com" in baseUrl || "api.anthropic.com" in baseUrl ||
                "token.sensenova.cn" in baseUrl
            ) {
                StreamOptions(include_usage = true)
            } else {
                null
            }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        // null 字段不输出：thinking=null（开推理）时请求体不携带 thinking 字段
        explicitNulls = false
    }

    private val httpClient = HttpClient(createHttpClientEngine()) {
        install(ContentNegotiation) {
            json(json)
        }

        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutSeconds * 1000L
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = requestTimeoutSeconds * 1000L
        }

        // Don't throw exceptions on non-2xx responses
        expectSuccess = false
    }

    @Serializable
    data class ChatMessage(
        // 流式 chunk 的 delta 常缺 role（仅首个 chunk 带 "assistant"），故设默认值
        val role: String = "assistant",
        // 可空：DeepSeek 等 reasoning 模型流式 chunk 的 delta.content 可能为 null（内容在 reasoning_content）
        val content: String? = null
    )

    /**
     * 流式响应专用 DTO（OpenAI/DeepSeek SSE chunk）。
     * 与 ChatMessage 隔离：delta 缺 role、content 可空、含 reasoning_content。
     */
    @Serializable
    data class StreamChunk(
        val id: String? = null,
        val model: String = "",
        val choices: List<StreamChoice> = emptyList(),
        val usage: Usage? = null,
    )

    @Serializable
    data class StreamOptions(
        val include_usage: Boolean,
    )

    @Serializable
    data class StreamChoice(
        val index: Int = 0,
        val delta: StreamDelta? = null,
        @SerialName("finish_reason")
        val finishReason: String? = null,
    )

    @Serializable
    data class StreamDelta(
        val role: String? = null,
        val content: String? = null,
        @SerialName("reasoning_content")
        val reasoningContent: String? = null,
        // 日日新 Flash-Lite 的思考内容使用 reasoning 字段，其余模型使用 reasoning_content。
        @SerialName("reasoning")
        val reasoning: String? = null,
    )

    @Serializable
    data class ResponseFormat(
        val type: String,
    )

    @Serializable
    data class ChatCompletionRequest(
        val model: String,
        val messages: List<ChatMessage>,
        val temperature: Double? = DEFAULT_TEMPERATURE,
        val max_tokens: Int? = null,
        @SerialName("max_completion_tokens")
        val maxCompletionTokens: Int? = null,
        val stream: Boolean = false,
        @SerialName("stream_options")
        val streamOptions: StreamOptions? = null,
        // DeepSeek 推理控制：{"type":"disabled"} 关闭推理（缩短 TTFT）；null 不输出（保留默认推理）
        val thinking: JsonObject? = null,
        // DeepSeek reasoning_effort（low/medium/high/xhigh→max 等）：控制思考预算；null 不输出
        @SerialName("reasoning_effort")
        val reasoningEffort: String? = null,
        @SerialName("enable_thinking")
        val enableThinking: Boolean? = null,
        @SerialName("response_format")
        val responseFormat: ResponseFormat? = null,
    )

    private fun nativeJsonResponseFormat(
        profile: Map<String, String>,
        model: String,
        required: Boolean,
    ): ResponseFormat? {
        if (!required) return null
        when (profile["response_format_mode"]?.trim()?.lowercase()) {
            "json_object" -> return ResponseFormat(type = "json_object")
            "prompt_only" -> return null
        }
        val baseUrl = profile["base_url"]?.trim()?.lowercase().orEmpty()
        // DeepSeek V4 官方端点明确支持 Chat Completions JSON Output。
        // 日日新开放平台的对话模型目录声明支持 json_mode。
        // 未声明能力的第三方 OpenAI-compatible 服务仍靠提示词约束，避免请求参数不兼容。
        return if (("api.deepseek.com" in baseUrl && model.startsWith("deepseek-v4-")) ||
            "token.sensenova.cn" in baseUrl
        ) {
            ResponseFormat(type = "json_object")
        } else {
            null
        }
    }

    @Serializable
    data class ChatCompletionResponse(
        val id: String? = null,
        val model: String,
        val choices: List<Choice>,
        val usage: Usage? = null
    )

    @Serializable
    data class Choice(
        val index: Int,
        val message: ChatMessage? = null,
        val delta: ChatMessage? = null,
        val finish_reason: String? = null
    )

    @Serializable
    data class PromptTokenDetails(
        val cached_tokens: Int? = null,
    )

    @Serializable
    data class Usage(
        val prompt_tokens: Int = 0,
        val completion_tokens: Int = 0,
        val total_tokens: Int = 0,
        val prompt_tokens_details: PromptTokenDetails? = null,
        val prompt_cache_hit_tokens: Int? = null,
        val prompt_cache_miss_tokens: Int? = null,
        val input_tokens: Int? = null,
        val cache_read_input_tokens: Int? = null,
        val cache_creation_input_tokens: Int? = null,
    )

    @Serializable
    data class ErrorResponse(
        val error: ErrorDetail
    )

    @Serializable
    data class ErrorDetail(
        val message: String,
        val type: String? = null,
        val code: String? = null
    )

    /**
     * Load model settings from storage.
     */
    private fun loadModelSettings(): JsonObject? {
        return try {
            val settingsFile = storageService.getModelSettingsPath()
            if (!storageService.exists(settingsFile)) {
                PlatformLog.w(TAG, "Model settings file not found: ${settingsFile}")
                return null
            }
            json.decodeFromString<JsonObject>(storageService.readText(settingsFile))
        } catch (e: Exception) {
            PlatformLog.e(TAG, "Failed to load model settings", e)
            null
        }
    }

    /**
     * Get the active profile configuration.
     */
    private fun getActiveProfile(): Map<String, String> {
        return try {
            val settings = storageService.readModelSettings() ?: return emptyMap()
            val profile = settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
                ?: settings.profiles.firstOrNull()
                ?: return emptyMap()
            val provider = profile.provider.orEmpty()
            val model = profile.model.orEmpty()
            if (
                provider.trim().equals("anthropic", ignoreCase = true) &&
                (profile.baseUrl.isNullOrBlank() || "api.anthropic.com" in profile.baseUrl.orEmpty())
            ) {
                PlatformLog.e(TAG, "Anthropic native endpoint is not supported; configure an OpenAI-compatible gateway")
                return emptyMap()
            }
            val rawBaseUrl = profile.baseUrl?.let(::normalizeModelApiBaseUrl)?.ifBlank { null }
                ?: if (provider.trim().equals("ollama", ignoreCase = true)) {
                    "http://127.0.0.1:11434/v1"
                } else {
                    "https://api.openai.com/v1"
                }
            // Ollama 的 OpenAI 兼容接口在 /v1 下；用户填 http://host:11434 时自动补 /v1。
            val isOllama = provider.trim().equals("ollama", ignoreCase = true)
            val baseUrl = if (isOllama) {
                val trimmed = rawBaseUrl.trimEnd('/')
                if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
            } else {
                rawBaseUrl
            }
            val profileId = profile.profileId.orEmpty()

            mapOf(
                "provider" to provider,
                "model" to model,
                "base_url" to baseUrl,
                "profile_id" to profileId,
                "reasoning_effort" to (profile.reasoningEffort ?: "off"),
                "token_parameter" to (profile.tokenParameter ?: "auto"),
                // 0 表示不限制；>0 时作为所有请求的硬上限。
                "max_tokens" to (profile.maxTokens?.takeIf { it > 0 }?.toString() ?: ""),
                "temperature" to profile.temperature?.toString().orEmpty(),
                "request_timeout_seconds" to profile.requestTimeoutSeconds?.toString().orEmpty(),
                "response_format_mode" to (profile.responseFormatMode ?: "auto")
            )
        } catch (e: Exception) {
            PlatformLog.e(TAG, "Failed to parse model settings", e)
            emptyMap()
        }
    }

    /** 当前模型是否已配置：有 model；需要鉴权的服务还要有 API key（Ollama 允许无钥）。 */
    fun isConfigured(): Boolean {
        val profile = getActiveProfile()
        if (profile["model"]?.trim().isNullOrEmpty()) return false
        if (profile["provider"]?.trim()?.equals("ollama", ignoreCase = true) == true) return true
        val profileId = profile["profile_id"].orEmpty()
        return runCatching { modelApiKeyService.getApiKey(profileId) }.getOrNull()?.isNotBlank() == true
    }

    /** Ollama 本地服务通常不校验鉴权；其余 provider 缺密钥时直接给出可读错误。 */
    private fun apiKeyForProfile(profile: Map<String, String>, profileId: String): String {
        val key = runCatching { modelApiKeyService.getApiKey(profileId) }.getOrNull().orEmpty()
        val keyOptional = profile["provider"]?.trim()?.equals("ollama", ignoreCase = true) == true
        if (key.isBlank() && !keyOptional) {
            throw IllegalStateException("No API key configured for profile: $profileId")
        }
        return key
    }

    private fun authHeaders(apiKey: String): Map<String, String> =
        if (apiKey.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $apiKey")

    /**
     * Make a chat completion request (non-streaming).
     *
     * @param messages List of chat messages
     * @param model Optional model override
     * @param temperature Optional temperature override
     * @param maxTokens Optional max tokens override
     * @return Chat completion response
     * @throws Exception on API errors or network failures
     */
    suspend fun chatCompletion(
        messages: List<ChatMessage>,
        model: String? = null,
        temperature: Double? = null,
        maxTokens: Int? = null,
        enableReasoning: Boolean = false,
        requireJsonObject: Boolean = false,
        context: LlmRequestContext = LlmRequestContext(),
    ): ChatCompletionResponse {
        val profile = getActiveProfile()
        val resolvedModel = model ?: profile["model"] ?: throw IllegalStateException("No model configured")
        val baseUrl = profile["base_url"] ?: "https://api.openai.com/v1"
        val profileId = profile["profile_id"] ?: "default"

        val apiKey = apiKeyForProfile(profile, profileId)

        val request = chatRequest(
            profile = profile,
            model = resolvedModel,
            messages = messages,
            temperature = temperature,
            maxTokens = maxTokens,
            stream = false,
            requireJsonObject = requireJsonObject,
        )

        val diagnosticId = requestDiagnostics?.start(context, request, baseUrl)
        val timeoutSeconds = profile["request_timeout_seconds"]?.toIntOrNull()
            ?.takeIf { it in 1..MAX_MODEL_REQUEST_TIMEOUT_SECONDS }
            ?: DEFAULT_MODEL_REQUEST_TIMEOUT_SECONDS
        val timeoutMillis = timeoutSeconds * 1000L
        var usage: Usage? = null
        var status = "failed"
        try {
            return retryWithBackoff(maxRetries = DEFAULT_MAX_RETRIES) {
            val response: HttpResponse = httpClient.post(modelChatCompletionEndpoint(baseUrl)) {
                timeout {
                    requestTimeoutMillis = timeoutMillis
                    socketTimeoutMillis = timeoutMillis
                }
                contentType(ContentType.Application.Json)
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
                setBody(request)
            }

            when (response.status) {
                HttpStatusCode.OK -> {
                    decodeCompletion(response.bodyAsText())
                }
                in RETRYABLE_STATUS_CODES.map { HttpStatusCode.fromValue(it) } -> {
                    throw RetryableException(response.status.value, "API returned ${response.status}")
                }
                else -> {
                    throw modelApiError(response.status.value, response.status.description, response.bodyAsText())
                }
            }
            }.also { result ->
                usage = result.usage
                status = "completed"
            }
        } catch (error: HttpRequestTimeoutException) {
            PlatformLog.w(TAG, "chatCompletion timeout after ${timeoutSeconds}s")
            throw ModelRequestException(
                failure = ModelRequestFailure.Timeout,
                message = "模型请求超时（${timeoutSeconds} 秒）。可在设置中调大请求超时，或把推理强度设为关闭后重试。",
                cause = error,
            )
        } catch (error: IOException) {
            PlatformLog.w(TAG, "chatCompletion network failure: ${error.message?.take(200)}")
            throw ModelRequestException(
                failure = ModelRequestFailure.Network,
                message = "无法连接模型服务，请检查网络、接口地址与模型配置。",
                cause = error,
            )
        } catch (error: RetryableException) {
            PlatformLog.w(TAG, "chatCompletion provider unavailable: ${error.message}")
            throw ModelRequestException(
                failure = ModelRequestFailure.ProviderUnavailable,
                message = modelRateLimitError(error.statusCode)?.message
                    ?: "模型服务暂时不可用（${error.message}），请稍后重试。",
                cause = error,
            )
        } catch (error: JsonConvertException) {
            PlatformLog.w(TAG, "chatCompletion invalid response: ${error.message?.take(200)}")
            throw ModelRequestException(
                failure = ModelRequestFailure.InvalidResponse,
                message = "模型返回内容无法解析，请确认接口地址是 OpenAI 兼容服务。",
                cause = error,
            )
        } catch (error: SerializationException) {
            throw ModelRequestException(
                failure = ModelRequestFailure.InvalidResponse,
                message = "模型返回内容无法解析，请确认接口地址是 OpenAI 兼容服务。",
                cause = error,
            )
        } finally {
            requestDiagnostics?.finish(diagnosticId, usage, status = status)
        }
    }

    suspend fun discoverModels(endpoint: Url, apiKey: String): List<String> {
        val client = httpClient.config { followRedirects = false }
        try {
            val response = client.get(endpoint) {
                if (apiKey.isNotBlank()) bearerAuth(apiKey)
                accept(ContentType.Application.Json)
                timeout { requestTimeoutMillis = 20_000 }
            }
            if (response.status == HttpStatusCode.Unauthorized) {
                throw ModelDiscoveryException("模型服务返回 HTTP 401，请填写或核对 API Key。")
            }
            if (!response.status.isSuccess()) {
                throw ModelDiscoveryException("模型服务返回 HTTP ${response.status.value}。")
            }
            return parseDiscoveredModels(json, response.bodyAsText())
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: ModelDiscoveryException) {
            throw e
        } catch (e: Exception) {
            throw ModelDiscoveryException("无法读取模型列表，请检查接口地址、网络和返回格式。")
        } finally {
            client.close()
        }
    }

    /** 正式请求、连接测试和能力探测共用参数解析，探测只缩小任务输出预算。 */
    private fun chatRequest(
        profile: Map<String, String>,
        messages: List<ChatMessage>,
        model: String = profile["model"].orEmpty(),
        temperature: Double? = null,
        maxTokens: Int? = null,
        stream: Boolean = false,
        requireJsonObject: Boolean = false,
    ): ChatCompletionRequest {
        val (thinking, reasoningEffort) = resolveReasoningParams(profile + ("model" to model))
        val tokenParameter = resolveTokenParameter(profile, model)
        val effectiveMaxTokens = resolveRequestMaxTokens(profile, maxTokens)
        return ChatCompletionRequest(
            model = model,
            messages = messages,
            temperature = resolveRequestTemperature(profile + ("model" to model), temperature),
            max_tokens = effectiveMaxTokens.takeIf { tokenParameter == "max_tokens" },
            maxCompletionTokens = effectiveMaxTokens.takeIf { tokenParameter == "max_completion_tokens" },
            stream = stream,
            streamOptions = if (stream) streamUsageOptions(profile) else null,
            thinking = thinking,
            reasoningEffort = reasoningEffort,
            enableThinking = resolveEnableThinking(profile + ("model" to model)),
            responseFormat = nativeJsonResponseFormat(profile, model, requireJsonObject),
        )
    }

    private fun probeProfile(
        provider: String,
        baseUrl: String,
        model: String,
        tokenParameter: String,
        temperature: Double?,
        reasoningEffort: String,
        responseFormatMode: String,
        configuredMaxTokens: Int,
    ) = mapOf(
        "provider" to provider,
        "model" to model,
        "base_url" to baseUrl,
        "token_parameter" to tokenParameter,
        "reasoning_effort" to reasoningEffort,
        "response_format_mode" to responseFormatMode,
        "max_tokens" to configuredMaxTokens.takeIf { it > 0 }?.toString().orEmpty(),
        "temperature" to temperature?.toString().orEmpty(),
    )

    suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
        model: String,
        tokenParameter: String = "auto",
        temperature: Double? = null,
        reasoningEffort: String = "off",
        responseFormatMode: String = "auto",
        configuredMaxTokens: Int = 0,
        provider: String = "openai-compatible",
    ): Result<Unit> {
        if (baseUrl.isBlank() || model.isBlank()) {
            return Result.failure(IllegalArgumentException("baseUrl and model are required"))
        }
        return try {
            val profile = probeProfile(
                provider, baseUrl, model, tokenParameter, temperature, reasoningEffort,
                responseFormatMode, configuredMaxTokens,
            )
            val request = chatRequest(
                profile = profile,
                messages = listOf(ChatMessage("user", "Return a JSON object with the boolean field ok set to true.")),
                maxTokens = 128,
                requireJsonObject = true,
            )
            val response = httpClient.post(modelChatCompletionEndpoint(baseUrl)) {
                contentType(ContentType.Application.Json)
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
                setBody(request)
            }
            val body = response.bodyAsText()
            if (!response.status.isSuccess()) {
                throw modelApiError(response.status.value, response.status.description, body)
            }
            requireCompletionContent(decodeCompletion(body))
            Result.success(Unit)
        } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private sealed interface CapabilityProbeResult {
        data class Success(val response: ChatCompletionResponse) : CapabilityProbeResult
        data class Failure(val statusCode: Int?, val message: String) : CapabilityProbeResult
    }

    private fun isExplicitParameterRejection(failure: CapabilityProbeResult.Failure, parameter: String): Boolean {
        val status = failure.statusCode ?: return false
        if (status !in 400..499 || status == 429) return false
        val message = failure.message.lowercase()
        return parameter.lowercase() in message &&
            listOf("unsupported", "unknown", "unrecognized", "invalid", "not allowed", "does not support").any(message::contains)
    }

    private fun shouldStopCapabilityProbes(failure: CapabilityProbeResult.Failure): Boolean =
        failure.statusCode == null || failure.statusCode == 408 || failure.statusCode == 429 || failure.statusCode >= 500

    private fun capabilityFailureWarning(stage: String, failure: CapabilityProbeResult.Failure): String {
        val status = failure.statusCode?.let { "HTTP $it" } ?: "网络错误"
        val reason = failure.message.take(120).takeIf(String::isNotBlank)
        return "$stage 探测未完成：$status" + (reason?.let { " · $it" } ?: "")
    }

    /** 探测使用同一档案参数，仅对待测的 token、JSON 格式或关闭推理控制做单项替换。 */
    suspend fun detectCapabilities(
        provider: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        reasoningEffort: String = "auto",
        tokenParameter: String = "auto",
        configuredMaxTokens: Int = 0,
        configuredTemperature: Double? = null,
        responseFormatMode: String = "auto",
    ): ModelCapabilityReportDto {
        require(baseUrl.isNotBlank() && model.isNotBlank()) { "baseUrl and model are required" }
        val endpoint = modelChatCompletionEndpoint(baseUrl)
        val profile = probeProfile(
            provider, baseUrl, model, tokenParameter, configuredTemperature, reasoningEffort,
            responseFormatMode, configuredMaxTokens,
        )
        val warnings = mutableListOf<String>()
        val preferredTokenParameter = resolveTokenParameter(profile, model)
        val alternateTokenParameter = if (preferredTokenParameter == "max_tokens") {
            "max_completion_tokens"
        } else {
            "max_tokens"
        }
        var shouldStopProbes = false
        var tokenParameterStatus = "unknown"
        suspend fun tokenProbe(parameter: String): CapabilityProbeResult = postCapabilityRequest(
            endpoint, apiKey,
            capabilityRequest(profile + ("token_parameter" to parameter), maxTokens = 128),
        )
        val preferredProbe = tokenProbe(preferredTokenParameter)
        val workingTokenParameter = when (preferredProbe) {
            is CapabilityProbeResult.Success -> {
                tokenParameterStatus = "supported"
                preferredTokenParameter
            }
            is CapabilityProbeResult.Failure -> {
                if (isExplicitParameterRejection(preferredProbe, preferredTokenParameter)) {
                    when (val alternateProbe = tokenProbe(alternateTokenParameter)) {
                        is CapabilityProbeResult.Success -> {
                            tokenParameterStatus = "supported"
                            warnings += "当前 token 参数不兼容，已验证可改用 $alternateTokenParameter。"
                            alternateTokenParameter
                        }
                        is CapabilityProbeResult.Failure -> {
                            tokenParameterStatus = if (isExplicitParameterRejection(alternateProbe, alternateTokenParameter)) "unsupported" else "unknown"
                            warnings += capabilityFailureWarning("备用 token 参数", alternateProbe)
                            shouldStopProbes = true
                            preferredTokenParameter
                        }
                    }
                } else {
                    warnings += capabilityFailureWarning("token 参数", preferredProbe)
                    shouldStopProbes = true
                    preferredTokenParameter
                }
            }
        }
        if (tokenParameterStatus == "unsupported") {
            warnings += "max_tokens 与 max_completion_tokens 均被接口明确拒绝。"
        }
        val workingProfile = profile + ("token_parameter" to workingTokenParameter)

        val started = TimeSource.Monotonic.markNow()
        var ttftMs = 0
        var ttftObserved = false
        var streamSupported = false
        var streamStatus = "unknown"
        var trueStreamingStatus = "unknown"
        var streamFailureStatus: Int? = null
        var contentChunkCount = 0
        var lastContentAtMs = 0
        val chunkSizes = mutableListOf<Int>()
        val streamedContent = StringBuilder()
        val streamRequest = chatRequest(
            profile = workingProfile,
            messages = listOf(ChatMessage("user", "Output exactly two JSON Lines. Each line must be one JSON object followed by a newline. No array, markdown, or extra text. Lines: {\"name\":\"apple\",\"score\":90} and {\"name\":\"banana\",\"score\":85}.")),
            maxTokens = 160,
            stream = true,
        )
        if (!shouldStopProbes) {
            try {
                withStreamingHttpPost(
                    url = endpoint,
                    headers = authHeaders(apiKey),
                    body = json.encodeToString(ChatCompletionRequest.serializer(), streamRequest),
                ) { response ->
                    if (response.statusCode !in 200..299) {
                        streamFailureStatus = response.statusCode
                        throw modelApiError(response.statusCode, response.statusDescription, response.readRemainingText())
                    }
                    consumeModelSse(response::readUtf8Line, json) { chunk, bytes ->
                        chunkSizes += bytes
                        chunk.choices.firstOrNull()?.delta?.content?.takeIf(String::isNotEmpty)?.let { delta ->
                            if (contentChunkCount == 0) {
                                ttftMs = started.elapsedNow().inWholeMilliseconds.coerceToInt()
                                ttftObserved = true
                            }
                            lastContentAtMs = started.elapsedNow().inWholeMilliseconds.coerceToInt()
                            contentChunkCount += 1
                            streamedContent.append(delta)
                        }
                    }
                    streamSupported = contentChunkCount > 0
                }
                streamStatus = if (streamSupported) "supported" else "unknown"
                if (!streamSupported) warnings += "SSE 请求完成，但没有观测到可见回复内容；流式能力未知。"
            } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
                throw cancelled
            } catch (probeError: Exception) {
                val failure = CapabilityProbeResult.Failure(streamFailureStatus, probeError.message.orEmpty())
                streamStatus = if (isExplicitParameterRejection(failure, "stream") || isExplicitParameterRejection(failure, "streaming")) "unsupported" else "unknown"
                warnings += capabilityFailureWarning("SSE 流式", failure)
                shouldStopProbes = shouldStopCapabilityProbes(failure) || streamStatus == "unknown"
            }
        }
        val totalMs = started.elapsedNow().inWholeMilliseconds.coerceToInt()
        val ndjsonOk = streamStatus == "supported" && validateNdjson(streamedContent.toString())
        val trueStreaming = streamStatus == "supported" && contentChunkCount > 1 && lastContentAtMs - ttftMs >= 15
        trueStreamingStatus = when (streamStatus) {
            "supported" -> if (trueStreaming) "supported" else "unsupported"
            "unsupported" -> "unsupported"
            else -> "unknown"
        }
        if (streamSupported && !trueStreaming) {
            warnings += "接口接受 stream=true，但正文未呈现可观测的分时增量，可能在网关缓冲后集中返回。"
        }
        if (streamSupported && !ndjsonOk) warnings += "模型未严格遵循 NDJSON 输出约束。"

        var responseFormatSupported = false
        var responseFormatStatus = "unknown"
        if (!shouldStopProbes) {
            when (val jsonProbe = postCapabilityRequest(
                endpoint, apiKey,
                capabilityRequest(workingProfile + ("response_format_mode" to "json_object"), maxTokens = 128),
            )) {
                is CapabilityProbeResult.Success -> {
                    responseFormatSupported = runCatching {
                        json.parseToJsonElement(requireCompletionContent(jsonProbe.response)).jsonObject
                    }.isSuccess
                    responseFormatStatus = if (responseFormatSupported) "supported" else "unsupported"
                }
                is CapabilityProbeResult.Failure -> {
                    responseFormatStatus = if (isExplicitParameterRejection(jsonProbe, "response_format")) "unsupported" else "unknown"
                    warnings += capabilityFailureWarning("response_format", jsonProbe)
                    shouldStopProbes = shouldStopCapabilityProbes(jsonProbe)
                }
            }
        }
        if (responseFormatStatus == "unsupported") {
            warnings += "response_format=json_object 被接口明确拒绝，将继续依赖提示词约束和校验重试。"
        }

        val normalizedModel = model.trim().lowercase()
        val isReasoningModel = normalizedModel.startsWith("gpt-5") ||
            listOf("o1", "o3", "o4", "deepseek-v4-", "deepseek-v4.").any(normalizedModel::startsWith) ||
            normalizedModel == "deepseek-flash" ||
            normalizedModel.startsWith("step-3.5-flash") || normalizedModel.startsWith("step-3.7-flash") ||
            modelRequestConstraints(baseUrl, model).supportsEnableThinking ||
            ("token.sensenova.cn" in baseUrl.lowercase() &&
                listOf("sensenova-", "glm-").any(normalizedModel::startsWith))
        val thinkingRequired = modelRequestConstraints(baseUrl, model).thinkingRequired
        val offProfile = workingProfile + ("reasoning_effort" to "off")
        val offControls = resolveReasoningParams(offProfile)
        var reasoningOffSupported = !isReasoningModel
        var reasoningOffStatus = if (isReasoningModel) "unknown" else "not_required"
        if (!isReasoningModel) {
            reasoningOffSupported = true
        } else if (thinkingRequired) {
            reasoningOffSupported = false
            reasoningOffStatus = "unsupported"
        } else if (!shouldStopProbes && (offControls.first != null || offControls.second != null || resolveEnableThinking(offProfile) != null)) {
            when (val offProbe = postCapabilityRequest(endpoint, apiKey, capabilityRequest(offProfile, maxTokens = 128))) {
                is CapabilityProbeResult.Success -> { reasoningOffSupported = true; reasoningOffStatus = "supported" }
                is CapabilityProbeResult.Failure -> {
                    reasoningOffStatus = if (isExplicitParameterRejection(offProbe, "reasoning_effort") || isExplicitParameterRejection(offProbe, "thinking")) "unsupported" else "unknown"
                    warnings += capabilityFailureWarning("关闭推理", offProbe)
                    shouldStopProbes = shouldStopCapabilityProbes(offProbe)
                }
            }
        }
        if (isReasoningModel && reasoningOffStatus == "unsupported") {
            warnings += if (thinkingRequired) "该模型必须启用思考，不探测或推荐关闭推理。"
                else "接口明确拒绝关闭推理参数，建议保持 auto。"
        }

        val adherence = (if (ndjsonOk) 50 else 0) + (if (responseFormatSupported) 50 else 0)
        val recommendedMaxTokens = when {
            configuredMaxTokens in 1..16000 -> configuredMaxTokens
            isReasoningModel -> 8192
            else -> 4096
        }
        return ModelCapabilityReportDto(
            ok = streamStatus == "supported" || responseFormatStatus == "supported",
            provider = provider,
            model = model,
            ttftMs = ttftMs,
            ttftObserved = ttftObserved,
            totalMs = totalMs,
            streamSupported = streamSupported,
            streamStatus = streamStatus,
            trueStreaming = trueStreaming,
            trueStreamingStatus = trueStreamingStatus,
            sseChunkCount = chunkSizes.size,
            sseChunkMinBytes = chunkSizes.minOrNull() ?: 0,
            sseChunkAvgBytes = chunkSizes.takeIf { it.isNotEmpty() }?.average()?.toInt() ?: 0,
            sseChunkMaxBytes = chunkSizes.maxOrNull() ?: 0,
            jsonNdjsonAdherence = adherence,
            structuredAdherenceStatus = if (streamStatus == "supported" && responseFormatStatus != "unknown") "measured" else "unknown",
            responseFormatSupported = responseFormatSupported,
            responseFormatStatus = responseFormatStatus,
            tokenParameterStatus = tokenParameterStatus,
            reasoningOffSupported = reasoningOffSupported,
            reasoningOffStatus = reasoningOffStatus,
            recommendedMaxTokens = recommendedMaxTokens,
            recommendedReasoningEffort = when {
                reasoningOffSupported -> "off"
                thinkingRequired && reasoningEffort.trim().lowercase() == "off" -> "auto"
                else -> reasoningEffort.ifBlank { "auto" }
            },
            recommendedTokenParameter = workingTokenParameter,
            recommendedResponseFormatMode = if (responseFormatSupported) "json_object" else "prompt_only",
            warnings = warnings.distinct(),
        )
    }

    private fun capabilityRequest(profile: Map<String, String>, maxTokens: Int) = chatRequest(
        profile = profile,
        messages = listOf(ChatMessage("user", "Return one JSON object with the boolean field ok set to true. No markdown.")),
        maxTokens = maxTokens,
        requireJsonObject = true,
    )

    private suspend fun postCapabilityRequest(
        endpoint: String,
        apiKey: String,
        request: ChatCompletionRequest,
    ): CapabilityProbeResult = try {
        val response = httpClient.post(endpoint) {
            contentType(ContentType.Application.Json)
            if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
            setBody(request)
        }
        val status = response.status.value
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            CapabilityProbeResult.Failure(status, modelApiError(status, response.status.description, body).message.orEmpty())
        } else {
            CapabilityProbeResult.Success(decodeCompletion(body).also { requireCompletionContent(it) })
        }
    } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
        throw cancelled
    } catch (probeError: Exception) {
        CapabilityProbeResult.Failure(null, probeError.message.orEmpty().take(160))
    }

    private fun decodeCompletion(body: String): ChatCompletionResponse {
        try {
            val element = json.parseToJsonElement(body)
            providerError(element)?.let { throw it.asException() }
            return json.decodeFromJsonElement(ChatCompletionResponse.serializer(), element)
        } catch (error: SerializationException) {
            throw ModelRequestException(
                ModelRequestFailure.InvalidResponse,
                "模型返回内容无法解析，请确认接口地址是 OpenAI 兼容服务。",
                error,
            )
        }
    }

    private fun requireCompletionContent(response: ChatCompletionResponse): String =
        response.choices.firstOrNull()?.message?.content?.takeIf(String::isNotBlank)
            ?: throw ModelRequestException(ModelRequestFailure.InvalidResponse, "模型返回内容缺少 choices.message.content，请确认接口为 OpenAI 兼容服务。")

    private fun validateNdjson(value: String): Boolean {
        val lines = value.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        return lines.size == 2 && lines.all { line ->
            runCatching { json.parseToJsonElement(line).jsonObject }.isSuccess
        }
    }

    private fun Long.coerceToInt(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /**
     * Make a chat completion request with streaming (callback-based).
     *
     * @param messages List of chat messages
     * @param onDelta Callback for each content delta
     * @param model Optional model override
     * @param temperature Optional temperature override
     * @param maxTokens Optional max tokens override
     * @return Final accumulated response
     * @throws Exception on API errors or network failures
     */
    suspend fun chatCompletionStream(
        messages: List<ChatMessage>,
        onDelta: (String) -> Unit,
        model: String? = null,
        temperature: Double? = null,
        maxTokens: Int? = null,
        onReasoning: (String) -> Unit = {},
        enableReasoning: Boolean = false,
        requireJsonObject: Boolean = false,
        context: LlmRequestContext = LlmRequestContext(),
    ): ChatCompletionResponse {
        val profile = getActiveProfile()
        val resolvedModel = model ?: profile["model"] ?: throw IllegalStateException("No model configured")
        val baseUrl = profile["base_url"] ?: "https://api.openai.com/v1"
        val profileId = profile["profile_id"] ?: "default"

        val apiKey = apiKeyForProfile(profile, profileId)

        val request = chatRequest(
            profile = profile,
            model = resolvedModel,
            messages = messages,
            temperature = temperature,
            maxTokens = maxTokens,
            stream = true,
            requireJsonObject = requireJsonObject,
        )

        val diagnosticId = requestDiagnostics?.start(context, request, baseUrl)
        var lastUsage: Usage? = null
        var status = "failed"
        var firstContentAt: Long? = null
        val requestStartedAt = nowEpochMillis()
        try {
            return withStreamingHttpPost(
            url = modelChatCompletionEndpoint(baseUrl),
            headers = authHeaders(apiKey),
            body = json.encodeToString(ChatCompletionRequest.serializer(), request),
        ) { response ->
            if (response.statusCode !in 200..299) {
                throw modelApiError(response.statusCode, response.statusDescription, response.readRemainingText())
            }

            val contentBuilder = StringBuilder()
            var finishReason: String? = null
            var responseModel = resolvedModel
            consumeModelSse(response::readUtf8Line, json) { chunk, _ ->
                    lastUsage = chunk.usage ?: lastUsage
                    responseModel = chunk.model.ifBlank { responseModel }
                    val delta = chunk.choices.firstOrNull()?.delta
                    delta?.content?.takeIf { it.isNotEmpty() }?.let {
                        if (firstContentAt == null) firstContentAt = nowEpochMillis()
                        contentBuilder.append(it)
                        onDelta(it)
                    }
                    (delta?.reasoningContent ?: delta?.reasoning)?.takeIf { it.isNotEmpty() }?.let(onReasoning)
                    chunk.choices.firstOrNull()?.finishReason?.let { finishReason = it }
            }

            ChatCompletionResponse(
                model = responseModel,
                choices = listOf(
                    Choice(
                        index = 0,
                        message = ChatMessage(role = "assistant", content = contentBuilder.toString()),
                        finish_reason = finishReason,
                    )
                ),
                usage = lastUsage,
            )
            }.also { status = "completed" }
        } finally {
            requestDiagnostics?.finish(
                diagnosticId,
                lastUsage,
                ttftMs = firstContentAt?.let { it - requestStartedAt },
                status = status,
            )
        }
    }

    /**
     * Make a chat completion request with streaming (Flow-based).
     *
     * @param messages List of chat messages
     * @param model Optional model override
     * @param temperature Optional temperature override
     * @param maxTokens Optional max tokens override
     * @return Flow of content deltas
     * @throws Exception on API errors or network failures
     */
    fun chatCompletionStream(
        messages: List<ChatMessage>,
        model: String? = null,
        temperature: Double? = null,
        maxTokens: Int? = null,
        onReasoning: (suspend (String) -> Unit)? = null,
        enableReasoning: Boolean = false,
        requireJsonObject: Boolean = false,
        context: LlmRequestContext = LlmRequestContext(),
    ): Flow<String> = flow {
        val profile = getActiveProfile()
        val resolvedModel = model ?: profile["model"] ?: throw IllegalStateException("No model configured")
        val baseUrl = profile["base_url"] ?: "https://api.openai.com/v1"
        val profileId = profile["profile_id"] ?: "default"

        val apiKey = apiKeyForProfile(profile, profileId)

        val request = chatRequest(
            profile = profile,
            model = resolvedModel,
            messages = messages,
            temperature = temperature,
            maxTokens = maxTokens,
            stream = true,
            requireJsonObject = requireJsonObject,
        )

        val diagnosticId = requestDiagnostics?.start(context, request, baseUrl)
        var lastUsage: Usage? = null
        var status = "failed"
        var firstContentAt: Long? = null
        val requestStartedAt = nowEpochMillis()
        try {
            withStreamingHttpPost(
            url = modelChatCompletionEndpoint(baseUrl),
            headers = authHeaders(apiKey),
            body = json.encodeToString(ChatCompletionRequest.serializer(), request),
        ) { response ->
            if (response.statusCode !in 200..299) {
                throw modelApiError(response.statusCode, response.statusDescription, response.readRemainingText())
            }
            consumeModelSse(response::readUtf8Line, json) { chunk, _ ->
                    lastUsage = chunk.usage ?: lastUsage
                    val delta = chunk.choices.firstOrNull()?.delta
                    delta?.content?.takeIf { it.isNotEmpty() }?.let {
                        if (firstContentAt == null) firstContentAt = nowEpochMillis()
                        emit(it)
                    }
                    (delta?.reasoningContent ?: delta?.reasoning)?.takeIf { it.isNotEmpty() }?.let { onReasoning?.invoke(it) }
            }
            status = "completed"
        }
        } finally {
            requestDiagnostics?.finish(
                diagnosticId,
                lastUsage,
                ttftMs = firstContentAt?.let { it - requestStartedAt },
                status = status,
            )
        }
    }

    internal fun modelApiError(statusCode: Int, statusDescription: String, body: String): IllegalStateException {
        modelRateLimitError(statusCode)?.let { return it }
        val detail = runCatching { providerError(json.parseToJsonElement(body)) }.getOrNull()
        detail?.let { return it.asException(statusCode) }
        val message = body.take(500).ifBlank { "模型服务返回未知错误。" }
        val status = listOf(statusCode.toString(), statusDescription.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        return IllegalStateException("API error ($status): $message")
    }

    /**
     * Retry logic with exponential backoff.
     */
    private suspend fun <T> retryWithBackoff(
        maxRetries: Int,
        initialDelayMs: Long = 1000,
        maxDelayMs: Long = 10000,
        factor: Double = 2.0,
        block: suspend () -> T
    ): T {
        var currentDelay = initialDelayMs
        for (attempt in 1 until maxRetries) {
            try {
                return block()
            } catch (error: Exception) {
                val transientIo = error is IOException && error !is HttpRequestTimeoutException
                if (!transientIo && error !is RetryableException) throw error
                PlatformLog.w(TAG, "Completion attempt $attempt/$maxRetries failed (${error::class.simpleName}), retry in ${currentDelay}ms")
                delay(currentDelay)
                currentDelay = (currentDelay * factor).toLong().coerceAtMost(maxDelayMs)
            }
        }
        return block()
    }

    /**
     * Exception indicating the request can be retried.
     */
    private class RetryableException(val statusCode: Int, message: String) : Exception(message)

    /**
     * Close the HTTP client when done.
     */
    fun close() {
        httpClient.close()
    }
}

/**
 * Only decoding failures are recoverable for an individual SSE payload.
 * Exceptions raised by [consume] (for example a downstream Broken pipe) must propagate so a Flow
 * stops immediately instead of attempting more emissions from a failed collector.
 */
internal suspend fun <T> consumeDecodedSsePayload(
    data: String,
    decode: (String) -> T,
    onDecodeFailure: (Exception) -> Unit,
    consume: suspend (T) -> Unit,
): Boolean {
    val decoded = try {
        decode(data)
    } catch (cancelled: kotlin.coroutines.cancellation.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onDecodeFailure(error)
        return false
    }
    consume(decoded)
    return true
}

/** 429 限流给出可操作提示；其他状态返回 null，由调用方补充原始错误。 */
internal fun modelRateLimitError(statusCode: Int): IllegalStateException? =
    if (statusCode == 429) {
        IllegalStateException(
            "模型服务限流（429）：请求次数或 Token 速率超出配额，请等待片刻后重试，" +
                "或降低思考强度、减少并发。",
        )
    } else {
        null
    }
