package top.wkbin.zaomeng.data.api

/** Provider/model limits shared by settings and every model request path. */
data class ModelRequestConstraints(
    val fixedTemperature: Double? = null,
    val thinkingRequired: Boolean = false,
    /** The model supports DashScope's enable_thinking request parameter. */
    val supportsEnableThinking: Boolean = false,
)

/**
 * 单个模型的请求能力。新增或调整模型时优先改这里，
 * 设置界面、请求构造和能力探测只消费这份结果。
 */
data class ModelCapabilities(
    val reasoningEfforts: List<String>,
    val requestConstraints: ModelRequestConstraints,
    val isReasoningModel: Boolean,
    val supportsNativeJsonObject: Boolean,
    val supportsStreamUsage: Boolean,
    val defaultTokenParameter: String,
)

enum class ModelThinkingMode {
    Default,
    Enabled,
    Disabled,
}

/** 由模型能力解析出的思考参数，尚未映射到具体 JSON 请求体。 */
data class ModelReasoningRequest(
    val thinkingMode: ModelThinkingMode = ModelThinkingMode.Default,
    val reasoningEffort: String? = null,
    val enableThinking: Boolean? = null,
)

/**
 * 模型能力的唯一来源。
 *
 * 这里集中维护模型 ID、服务商地址和请求参数之间的映射；调用方不要再自行判断
 * `gpt-5`、`deepseek-v4`、`glm-5.3` 等模型名。
 */
object ModelCapabilityRegistry {
    private const val SENSE_NOVA_HOST = "token.sensenova.cn"
    private const val DEEPSEEK_HOST = "api.deepseek.com"
    private const val OPENAI_HOST = "api.openai.com"
    private const val ANTHROPIC_HOST = "api.anthropic.com"

    private val senseNovaApi = Regex(
        "^https?://token\\.sensenova\\.cn(?::[0-9]+)?(?:[/?#]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val dashScopeApi = Regex(
        "^https?://dashscope\\.aliyuncs\\.com(?::[0-9]+)?(?:[/?#]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val qwenHybridSnapshot = Regex("qwen-(plus|flash)-(\\d{4}-\\d{2}-\\d{2})")

    private val senseNovaFixedTemperatures = mapOf("kimi-k3" to 1.0)
    private val senseNovaThinkingRequiredModels = setOf("glm-5.3")
    private val senseNovaMaxEffortPrefixes = listOf("glm-5.", "deepseek-v4.1-")
    private val openAiReasoningPrefixes = listOf("gpt-5", "o1", "o3", "o4")
    private val oSeriesPrefixes = listOf("o1", "o3", "o4")
    private val deepSeekV4Prefixes = listOf("deepseek-v4-", "deepseek-v4.")
    private val senseNovaReasoningPrefixes = listOf("sensenova-", "glm-")

    private val autoOnly = listOf("auto")
    private val autoOff = listOf("auto", "off")
    private val autoLowHigh = listOf("auto", "low", "high")
    private val autoLowMediumHigh = listOf("auto", "low", "medium", "high")
    private val autoLowMediumHighXHigh = listOf("auto", "low", "medium", "high", "xhigh")
    private val autoOffLowMediumHighXHigh = listOf("auto", "off", "low", "medium", "high", "xhigh")
    private val autoOffLowMediumHighXHighMax =
        listOf("auto", "off", "low", "medium", "high", "xhigh", "max")

    fun requestConstraints(baseUrl: String, model: String): ModelRequestConstraints =
        constraints(baseUrl.trim(), model.trim().lowercase())

    fun capabilities(
        provider: String,
        baseUrl: String,
        model: String,
    ): ModelCapabilities {
        val normalizedProvider = provider.trim().lowercase()
        val normalizedBaseUrl = baseUrl.trim()
        val normalizedModel = model.trim().lowercase()
        val constraints = constraints(normalizedBaseUrl, normalizedModel)
        return ModelCapabilities(
            reasoningEfforts = reasoningEfforts(
                normalizedProvider,
                normalizedBaseUrl,
                normalizedModel,
                constraints,
            ),
            requestConstraints = constraints,
            isReasoningModel = isReasoningModel(normalizedBaseUrl, normalizedModel, constraints),
            supportsNativeJsonObject = supportsNativeJsonObject(normalizedBaseUrl, normalizedModel),
            supportsStreamUsage = supportsStreamUsage(normalizedProvider, normalizedBaseUrl),
            defaultTokenParameter = defaultTokenParameter(normalizedBaseUrl, normalizedModel),
        )
    }

    fun reasoningRequest(
        provider: String,
        baseUrl: String,
        model: String,
        effort: String,
    ): ModelReasoningRequest {
        val normalizedProvider = provider.trim().lowercase()
        val normalizedBaseUrl = baseUrl.trim()
        val normalizedModel = model.trim().lowercase()
        val normalizedEffort = effort.trim().lowercase()
        val constraints = constraints(normalizedBaseUrl, normalizedModel)
        val enableThinking = false.takeIf {
            normalizedProvider == "openai-compatible" &&
                normalizedEffort == "off" &&
                constraints.supportsEnableThinking
        }

        if (constraints.thinkingRequired) {
            // GLM-5.3 拒绝 disabled；旧档案的 off 按模型默认推理处理。
            val supportedEffort = normalizedEffort.takeUnless {
                it.isEmpty() || it == "auto" || it == "off"
            }
            return ModelReasoningRequest(
                thinkingMode = ModelThinkingMode.Enabled,
                reasoningEffort = supportedEffort,
            )
        }
        if (normalizedEffort.isEmpty() || normalizedEffort == "auto") {
            return ModelReasoningRequest()
        }
        // 日日新开放平台的参数规则与官方 DeepSeek 端点不同，需先于 DeepSeek 分支处理。
        if (mentionsHost(normalizedBaseUrl, SENSE_NOVA_HOST)) {
            if (normalizedModel.startsWith("sensenova-")) {
                val value = when (normalizedEffort) {
                    "off" -> "none"
                    "max" -> "xhigh"
                    else -> normalizedEffort
                }
                return ModelReasoningRequest(reasoningEffort = value)
            }
            if (normalizedEffort == "off") {
                return ModelReasoningRequest(thinkingMode = ModelThinkingMode.Disabled)
            }
            val value = when {
                normalizedEffort != "max" -> normalizedEffort
                normalizedModel.startsWithAny(senseNovaMaxEffortPrefixes) -> "max"
                else -> "xhigh"
            }
            return ModelReasoningRequest(reasoningEffort = value)
        }
        if (normalizedEffort == "off") {
            return when {
                normalizedModel.startsWith("deepseek-v4-") &&
                    mentionsHost(normalizedBaseUrl, DEEPSEEK_HOST) ->
                    ModelReasoningRequest(thinkingMode = ModelThinkingMode.Disabled)
                normalizedModel.startsWithAny(openAiReasoningPrefixes) ->
                    ModelReasoningRequest(reasoningEffort = "none")
                else -> ModelReasoningRequest(enableThinking = enableThinking)
            }
        }
        if (normalizedProvider == "openai-compatible" && normalizedModel.startsWith("step-")) {
            val supported = if (normalizedModel.startsWith("step-3.5-flash")) {
                setOf("low", "high")
            } else {
                setOf("low", "medium", "high")
            }
            return ModelReasoningRequest(
                reasoningEffort = normalizedEffort.takeIf(supported::contains),
            )
        }
        if (normalizedModel.startsWithAny(openAiReasoningPrefixes)) {
            return ModelReasoningRequest(reasoningEffort = normalizedEffort)
        }
        if (normalizedModel.startsWith("deepseek-v4-")) {
            return ModelReasoningRequest(
                reasoningEffort = when (normalizedEffort) {
                    "medium" -> "low"
                    "xhigh" -> "max"
                    else -> normalizedEffort
                },
            )
        }
        return ModelReasoningRequest(enableThinking = enableThinking)
    }

    private fun constraints(baseUrl: String, normalizedModel: String): ModelRequestConstraints {
        if (dashScopeApi.containsMatchIn(baseUrl)) {
            val snapshot = qwenHybridSnapshot.matchEntire(normalizedModel)
            val cutoff = if (snapshot?.groupValues?.get(1) == "flash") "2025-07-28" else "2025-04-28"
            val supported = normalizedModel in setOf("qwen-plus", "qwen-plus-latest", "qwen-flash") ||
                (snapshot != null && snapshot.groupValues[2] >= cutoff)
            return ModelRequestConstraints(supportsEnableThinking = supported)
        }
        if (!senseNovaApi.containsMatchIn(baseUrl)) return ModelRequestConstraints()
        return ModelRequestConstraints(
            fixedTemperature = senseNovaFixedTemperatures[normalizedModel],
            thinkingRequired = normalizedModel in senseNovaThinkingRequiredModels,
        )
    }

    private fun reasoningEfforts(
        normalizedProvider: String,
        normalizedBaseUrl: String,
        normalizedModel: String,
        constraints: ModelRequestConstraints,
    ): List<String> {
        if (normalizedProvider == "openai-compatible" && normalizedModel.startsWith("step-")) {
            return if (normalizedModel.startsWith("step-3.5-flash")) autoLowHigh else autoLowMediumHigh
        }
        if (mentionsHost(normalizedBaseUrl, SENSE_NOVA_HOST)) {
            val efforts = when {
                normalizedModel.startsWith("kimi-") -> autoOff
                normalizedModel.startsWithAny(senseNovaMaxEffortPrefixes) ->
                    autoOffLowMediumHighXHighMax
                else -> autoOffLowMediumHighXHigh
            }
            // 仅严格匹配官方日日新地址和 glm-5.3 时才会去掉 off。
            return if (constraints.thinkingRequired) efforts - "off" else efforts
        }
        if (normalizedModel.startsWith("deepseek-v4-")) {
            return if (mentionsHost(normalizedBaseUrl, DEEPSEEK_HOST)) {
                autoOffLowMediumHighXHigh
            } else {
                autoLowMediumHigh
            }
        }
        if (normalizedProvider in setOf("openai", "openai-compatible")) {
            if (normalizedModel.startsWith("gpt-5")) {
                return if (normalizedProvider == "openai") {
                    autoOffLowMediumHighXHigh
                } else {
                    autoLowMediumHigh
                }
            }
            if (normalizedModel.startsWithAny(oSeriesPrefixes)) return autoLowMediumHigh
        }
        if (normalizedProvider == "openai-compatible" && constraints.supportsEnableThinking) {
            return autoOff
        }
        return autoOnly
    }

    private fun isReasoningModel(
        normalizedBaseUrl: String,
        normalizedModel: String,
        constraints: ModelRequestConstraints,
    ): Boolean =
        normalizedModel.startsWithAny(openAiReasoningPrefixes) ||
            normalizedModel.startsWithAny(deepSeekV4Prefixes) ||
            normalizedModel == "deepseek-flash" ||
            normalizedModel.startsWith("step-3.5-flash") ||
            normalizedModel.startsWith("step-3.7-flash") ||
            constraints.supportsEnableThinking ||
            (mentionsHost(normalizedBaseUrl, SENSE_NOVA_HOST) &&
                normalizedModel.startsWithAny(senseNovaReasoningPrefixes))

    private fun supportsNativeJsonObject(normalizedBaseUrl: String, normalizedModel: String): Boolean =
        (mentionsHost(normalizedBaseUrl, DEEPSEEK_HOST) &&
            normalizedModel.startsWith("deepseek-v4-")) ||
            mentionsHost(normalizedBaseUrl, SENSE_NOVA_HOST)

    private fun supportsStreamUsage(normalizedProvider: String, normalizedBaseUrl: String): Boolean =
        normalizedProvider == "openai" ||
            normalizedProvider == "anthropic" ||
            listOf(DEEPSEEK_HOST, OPENAI_HOST, ANTHROPIC_HOST, SENSE_NOVA_HOST).any {
                mentionsHost(normalizedBaseUrl, it)
            }

    private fun defaultTokenParameter(normalizedBaseUrl: String, normalizedModel: String): String =
        when {
            mentionsHost(normalizedBaseUrl, SENSE_NOVA_HOST) -> "max_tokens"
            normalizedModel.startsWithAny(openAiReasoningPrefixes) -> "max_completion_tokens"
            else -> "max_tokens"
        }

    private fun String.startsWithAny(prefixes: List<String>): Boolean = prefixes.any(::startsWith)

    /**
     * 能力判断沿用各网关的地址约定；需要精确主机校验的约束仍由 [constraints] 处理。
     */
    private fun mentionsHost(baseUrl: String, host: String): Boolean =
        baseUrl.contains(host, ignoreCase = true)
}

fun modelRequestConstraints(baseUrl: String, model: String): ModelRequestConstraints =
    ModelCapabilityRegistry.requestConstraints(baseUrl, model)

fun modelCapabilities(
    provider: String,
    baseUrl: String,
    model: String,
): ModelCapabilities = ModelCapabilityRegistry.capabilities(provider, baseUrl, model)

fun modelReasoningRequest(
    provider: String,
    baseUrl: String,
    model: String,
    effort: String,
): ModelReasoningRequest = ModelCapabilityRegistry.reasoningRequest(provider, baseUrl, model, effort)

fun modelReasoningEfforts(
    provider: String,
    baseUrl: String,
    model: String,
): List<String> = ModelCapabilityRegistry.capabilities(provider, baseUrl, model).reasoningEfforts

fun normalizedReasoningEffort(
    provider: String,
    baseUrl: String,
    model: String,
    current: String,
): String {
    val supported = modelReasoningEfforts(provider, baseUrl, model)
    return current.takeIf(supported::contains)
        ?: "off".takeIf(supported::contains)
        ?: "auto"
}
