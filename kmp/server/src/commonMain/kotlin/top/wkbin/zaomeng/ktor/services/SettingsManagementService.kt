package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.wkbin.zaomeng.platform.PlatformLog
import top.wkbin.zaomeng.platform.randomUuid
import top.wkbin.zaomeng.ktor.models.*
import top.wkbin.zaomeng.data.api.ModelCapabilityReportDto
import top.wkbin.zaomeng.data.api.DEFAULT_MODEL_REQUEST_TIMEOUT_SECONDS
import top.wkbin.zaomeng.data.api.MAX_MODEL_REQUEST_TIMEOUT_SECONDS
import top.wkbin.zaomeng.data.api.AvailableModelsDto
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import kotlin.time.TimeSource

/**
 * 设置管理服务
 *
 * 对应 Python 的 WebRunService 中的设置管理功能
 */
class SettingsManagementService(
    private val storageService: StorageService,
    private val modelApiKeyService: ModelApiKeyService
) {
    private val json = Json {
        prettyPrint = true
        isLenient = true
        ignoreUnknownKeys = true
    }

    /**
     * 获取模型设置
     */
    fun getModelSettings(): JsonObject {
        val settings = storageService.readModelSettings()
            ?: return emptyModelSettings()
        val activeProfile = settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }

        return buildJsonObject {
            put("active_profile_id", settings.activeProfileId ?: "")
            putProfileFields(activeProfile)
            put("profiles", buildJsonArray {
                settings.profiles.forEach { profile ->
                    add(buildJsonObject {
                        put("profile_id", profile.profileId ?: "")
                        put("name", profile.profileName ?: "")
                        putProfileFields(profile)
                    })
                }
            })
        }
    }

    /**
     * 保存模型设置
     *
     * 对应 Python: run_service.save_model_settings()
     */
    fun saveModelSettings(
        provider: String,
        model: String,
        baseUrl: String = "",
        apiKey: String = "",
        maxTokens: Int = 0,
        reasoningEffort: String = "off",
        tokenParameter: String = "auto",
        responseFormatMode: String = "auto",
        profileId: String = "",
        profileName: String = "",
        createProfile: Boolean = false,
        activateProfile: Boolean = true,
        requestTimeoutSeconds: Int? = null,
        temperature: Double? = null,
    ): JsonObject {
        // 验证参数
        if (provider.isBlank()) {
            throw IllegalArgumentException("Provider cannot be blank")
        }
        if (model.isBlank()) {
            throw IllegalArgumentException("Model cannot be blank")
        }
        if (maxTokens !in 0..16000) {
            throw IllegalArgumentException("maxTokens must be between 0 and 16000")
        }
        validateTemperature(temperature)
        if (profileName.length > 80) {
            throw IllegalArgumentException("Profile name too long (max 80 chars)")
        }
        if (tokenParameter !in setOf("auto", "max_tokens", "max_completion_tokens")) {
            throw IllegalArgumentException("Unsupported token parameter")
        }
        if (responseFormatMode !in setOf("auto", "json_object", "prompt_only")) {
            throw IllegalArgumentException("Unsupported response format mode")
        }
        requireProviderEndpoint(provider, baseUrl)

        // 读取现有设置
        val existingSettings = storageService.readModelSettings()
        val profiles = existingSettings?.profiles?.toMutableList() ?: mutableListOf()

        // 确定要使用的 profile ID
        val targetProfileId = when {
            createProfile -> generateId()
            profileId.isNotBlank() -> profileId
            profiles.isEmpty() -> generateId()
            else -> existingSettings?.activeProfileId ?: profiles.first().profileId ?: generateId()
        }

        val previousProfile = profiles.firstOrNull { it.profileId == targetProfileId }
        val timeoutSeconds = resolveRequestTimeout(requestTimeoutSeconds, previousProfile?.requestTimeoutSeconds)

        // 创建或更新 profile
        val targetProfile = ModelProfile(
            profileId = targetProfileId,
            profileName = profileName.ifBlank { "Default" },
            provider = provider,
            model = model,
            baseUrl = baseUrl,
            maxTokens = maxTokens,
            temperature = temperature,
            reasoningEffort = reasoningEffort,
            tokenParameter = tokenParameter,
            responseFormatMode = responseFormatMode,
            requestTimeoutSeconds = timeoutSeconds,
        )

        // 更新 profiles 列表
        val profileIndex = profiles.indexOfFirst { it.profileId == targetProfileId }
        if (profileIndex >= 0) {
            profiles[profileIndex] = targetProfile
        } else {
            profiles.add(targetProfile)
        }

        // 保存 API 密钥到 Keystore
        if (apiKey.isNotBlank()) {
            try {
                modelApiKeyService.saveApiKey(targetProfileId, apiKey)
                PlatformLog.d(TAG, "Saved API key for profile: $targetProfileId")
            } catch (e: Exception) {
                PlatformLog.e(TAG, "Failed to save API key: ${e.message}")
            }
        }

        // 创建新的设置对象
        val newSettings = ModelSettings(
            activeProfileId = if (activateProfile) targetProfileId else existingSettings?.activeProfileId,
            profiles = profiles
        )

        // 写入设置
        storageService.writeModelSettings(newSettings)

        PlatformLog.d(TAG, "Saved model settings: provider=$provider, model=$model, profile=$targetProfileId")

        return getModelSettings()
    }

    fun activateProfile(profileId: String): JsonObject {
        val normalized = profileId.trim()
        val settings = storageService.readModelSettings()
            ?: throw NoSuchElementException("Profile not found: $normalized")
        if (settings.profiles.none { it.profileId == normalized }) {
            throw NoSuchElementException("Profile not found: $normalized")
        }
        storageService.writeModelSettings(settings.copy(activeProfileId = normalized))
        return getModelSettings()
    }

    fun deleteProfile(profileId: String): JsonObject {
        val normalized = profileId.trim()
        val settings = storageService.readModelSettings()
            ?: throw NoSuchElementException("Profile not found: $normalized")
        val remaining = settings.profiles.filterNot { it.profileId == normalized }
        if (remaining.size == settings.profiles.size) throw NoSuchElementException("Profile not found: $normalized")
        val nextActive = when {
            settings.activeProfileId != normalized -> settings.activeProfileId
            else -> remaining.firstOrNull()?.profileId
        }
        storageService.writeModelSettings(settings.copy(activeProfileId = nextActive, profiles = remaining))
        modelApiKeyService.deleteApiKey(normalized)
        return getModelSettings()
    }

    /**
     * 测试模型设置
     *
     * 对应 Python: run_service.test_model_settings()
     */
    suspend fun testModelSettings(
        provider: String,
        model: String,
        baseUrl: String = "",
        apiKey: String = "",
        maxTokens: Int = 0,
        reasoningEffort: String = "off",
        tokenParameter: String = "auto",
        profileId: String = "",
        requestTimeoutSeconds: Int? = null,
        temperature: Double? = null,
        responseFormatMode: String = "auto",
    ): JsonObject {
        // 验证参数
        if (provider.isBlank() || model.isBlank()) {
            throw IllegalArgumentException("Provider and model cannot be blank")
        }
        if (maxTokens !in 0..16000) throw IllegalArgumentException("maxTokens must be between 0 and 16000")
        validateTemperature(temperature)
        if (tokenParameter !in setOf("auto", "max_tokens", "max_completion_tokens")) {
            throw IllegalArgumentException("Unsupported token parameter")
        }
        if (responseFormatMode !in setOf("auto", "json_object", "prompt_only")) {
            throw IllegalArgumentException("Unsupported response format mode")
        }

        // 只允许复用"同一档案且同一接口地址"的已存密钥。不能回退到活动档案：
        // 否则给新档案填另一个服务地址并点测试，会把活动档案的密钥发给新地址。
        val effectiveProfileId = profileId.trim()
        val effectiveApiKey = resolveProbeApiKey(
            profileId = effectiveProfileId,
            requestedApiKey = apiKey,
            requestedBaseUrl = baseUrl,
            provider = provider,
        )
        val keyOptional = provider.trim().equals("ollama", ignoreCase = true)

        if (effectiveApiKey.isBlank() && !keyOptional) {
            return testResult(false, provider, model, 0, "API key not found for profile: $effectiveProfileId")
        }

        val resolvedBaseUrl = resolveProbeBaseUrl(provider, baseUrl)
        val client = modelProbeClient(effectiveProfileId, requestTimeoutSeconds)
        val startedAt = TimeSource.Monotonic.markNow()
        val result = try {
            client.testConnection(
                resolvedBaseUrl,
                effectiveApiKey,
                model,
                tokenParameter,
                temperature,
                reasoningEffort,
                responseFormatMode,
                maxTokens,
                provider,
            )
        } finally {
            client.close()
        }
        val latencyMs = startedAt.elapsedNow().inWholeMilliseconds
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return result.fold(
            onSuccess = { testResult(true, provider, model, latencyMs, "Connection successful") },
            onFailure = { error -> testResult(false, provider, model, latencyMs, error.message ?: "Model connection failed") }
        )
    }

    suspend fun discoverModels(request: DiscoverModelsRequest): AvailableModelsDto {
        val endpoint = modelDiscoveryEndpoint(request.baseUrl)
        val key = request.apiKey.trim().ifBlank {
            val profile = storageService.readModelSettings()?.profiles?.firstOrNull {
                request.profileId.isNotBlank() && it.profileId == request.profileId
            }
            if (profile != null && modelDiscoveryEndpoint(profile.baseUrl.orEmpty()) == endpoint) {
                modelApiKeyService.getApiKey(request.profileId).orEmpty()
            } else {
                ""
            }
        }
        val client = LlmClient(modelApiKeyService, storageService)
        return try {
            AvailableModelsDto(client.discoverModels(endpoint, key))
        } finally {
            client.close()
        }
    }

    suspend fun detectModelCapabilities(
        provider: String,
        model: String,
        baseUrl: String = "",
        apiKey: String = "",
        maxTokens: Int = 0,
        reasoningEffort: String = "auto",
        tokenParameter: String = "auto",
        profileId: String = "",
        requestTimeoutSeconds: Int? = null,
        temperature: Double? = null,
        responseFormatMode: String = "auto",
    ): ModelCapabilityReportDto {
        require(provider.isNotBlank() && model.isNotBlank()) { "Provider and model cannot be blank" }
        require(maxTokens in 0..16000) { "maxTokens must be between 0 and 16000" }
        validateTemperature(temperature)
        require(tokenParameter in setOf("auto", "max_tokens", "max_completion_tokens")) {
            "Unsupported token parameter"
        }
        require(responseFormatMode in setOf("auto", "json_object", "prompt_only")) {
            "Unsupported response format mode"
        }
        val effectiveProfileId = profileId.trim()
        val effectiveApiKey = resolveProbeApiKey(
            profileId = effectiveProfileId,
            requestedApiKey = apiKey,
            requestedBaseUrl = baseUrl,
            provider = provider,
        )
        val keyOptional = provider.trim().equals("ollama", ignoreCase = true)
        require(effectiveApiKey.isNotBlank() || keyOptional) {
            "API key not found for profile: $effectiveProfileId"
        }
        val client = modelProbeClient(effectiveProfileId, requestTimeoutSeconds)
        return try {
            client.detectCapabilities(
                provider = provider,
                baseUrl = resolveProbeBaseUrl(provider, baseUrl),
                apiKey = effectiveApiKey,
                model = model,
                reasoningEffort = reasoningEffort,
                tokenParameter = tokenParameter,
                configuredMaxTokens = maxTokens,
                configuredTemperature = temperature,
                responseFormatMode = responseFormatMode,
            )
        } finally {
            client.close()
        }
    }

    private fun validateTemperature(temperature: Double?) {
        require(temperature == null || (temperature.isFinite() && temperature in 0.0..2.0)) {
            "temperature must be between 0 and 2"
        }
    }

    private fun requireProviderEndpoint(provider: String, baseUrl: String) {
        if (!provider.trim().equals("anthropic", ignoreCase = true)) return
        val normalized = baseUrl.trim()
        if (normalized.isEmpty() || "api.anthropic.com" in normalized) {
            throw IllegalArgumentException(
                "Anthropic 原生协议尚未支持；请填写 OpenAI 兼容网关地址，或改用自定义服务商。",
            )
        }
    }

    private fun resolveProbeBaseUrl(provider: String, baseUrl: String): String {
        requireProviderEndpoint(provider, baseUrl)
        val isOllama = provider.trim().equals("ollama", ignoreCase = true)
        val fallback = if (isOllama) "http://127.0.0.1:11434/v1" else "https://api.openai.com/v1"
        val resolved = baseUrl.trim().ifBlank { fallback }
        if (!isOllama) return resolved
        val trimmed = resolved.trimEnd('/')
        return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
    }

    /**
     * 测试/能力检测使用的密钥：只有用户显式输入，或"同一档案 + 同一接口地址"时才复用已存密钥。
     * 不回退到当前活动档案，避免把一个服务的密钥发送到另一个地址。
     */
    private fun resolveProbeApiKey(
        profileId: String,
        requestedApiKey: String,
        requestedBaseUrl: String,
        provider: String,
    ): String {
        val explicit = requestedApiKey.trim()
        if (explicit.isNotBlank()) return explicit
        if (profileId.isBlank()) return ""
        if (provider.trim().equals("ollama", ignoreCase = true)) return ""
        val savedProfile = storageService.readModelSettings()?.profiles
            ?.firstOrNull { it.profileId == profileId }
            ?: return ""
        val savedEndpoint = modelDiscoveryEndpoint(savedProfile.baseUrl.orEmpty())
        val requestedEndpoint = modelDiscoveryEndpoint(requestedBaseUrl)
        if (savedEndpoint != requestedEndpoint) return ""
        return modelApiKeyService.getApiKey(profileId).orEmpty()
    }

    private fun modelProbeClient(profileId: String, requested: Int?): LlmClient {
        val saved = storageService.readModelSettings()?.profiles?.firstOrNull { it.profileId == profileId }
        return LlmClient(modelApiKeyService, storageService, resolveRequestTimeout(requested, saved?.requestTimeoutSeconds))
    }

    private fun resolveRequestTimeout(requested: Int?, saved: Int?): Int {
        require(requested == null || requested in 1..MAX_MODEL_REQUEST_TIMEOUT_SECONDS) {
            "请求超时须在 1 到 $MAX_MODEL_REQUEST_TIMEOUT_SECONDS 秒之间。"
        }
        return requested ?: saved?.takeIf { it in 1..MAX_MODEL_REQUEST_TIMEOUT_SECONDS }
            ?: DEFAULT_MODEL_REQUEST_TIMEOUT_SECONDS
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putProfileFields(profile: ModelProfile?) {
        val profileId = profile?.profileId.orEmpty()
        val keyConfigured = profileId.isNotBlank() && modelApiKeyService.hasApiKey(profileId)
        val keyOptional = profile?.provider?.trim()?.equals("ollama", ignoreCase = true) == true
        val configured = !profile?.provider.isNullOrBlank() && !profile.model.isNullOrBlank() &&
            (keyConfigured || keyOptional)
        put("provider", profile?.provider.orEmpty())
        put("model", profile?.model.orEmpty())
        put("base_url", profile?.baseUrl.orEmpty())
        put("max_tokens", profile?.maxTokens ?: 0)
        put("temperature", profile?.temperature?.let(::JsonPrimitive) ?: JsonNull)
        put("reasoning_effort", profile?.reasoningEffort ?: "off")
        put("token_parameter", profile?.tokenParameter ?: "auto")
        put("request_timeout_seconds", resolveRequestTimeout(null, profile?.requestTimeoutSeconds))
        put("response_format_mode", profile?.responseFormatMode ?: "auto")
        put("api_key_configured", keyConfigured)
        put("configured", configured)
    }

    private fun emptyModelSettings() = buildJsonObject {
        put("active_profile_id", "")
        putProfileFields(null)
        put("profiles", buildJsonArray { })
    }

    private fun testResult(ok: Boolean, provider: String, model: String, latencyMs: Int, message: String) = buildJsonObject {
        put("ok", ok)
        put("provider", provider)
        put("model", model)
        put("latency_ms", latencyMs)
        put("message", message)
    }

    /**
     * 生成唯一 ID
     */
    private fun generateId(): String {
        return randomUuid().replace("-", "")
    }

    companion object {
        private const val TAG = "SettingsManagementService"
    }
}
