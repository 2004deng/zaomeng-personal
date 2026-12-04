package top.wkbin.zaomeng.data.api

/** Provider/model limits shared by settings and every model request path. */
data class ModelRequestConstraints(
    val fixedTemperature: Double? = null,
    val thinkingRequired: Boolean = false,
    /** The model supports DashScope's enable_thinking request parameter. */
    val supportsEnableThinking: Boolean = false,
)

private val senseNovaApi = Regex(
    "^https?://token\\.sensenova\\.cn(?::[0-9]+)?(?:[/?#]|$)",
    RegexOption.IGNORE_CASE,
)

private val dashScopeApi = Regex(
    "^https?://dashscope\\.aliyuncs\\.com(?::[0-9]+)?(?:[/?#]|$)",
    RegexOption.IGNORE_CASE,
)
private val qwenHybridSnapshot = Regex("qwen-(plus|flash)-(\\d{4}-\\d{2}-\\d{2})")

fun modelRequestConstraints(baseUrl: String, model: String): ModelRequestConstraints {
    if (dashScopeApi.containsMatchIn(baseUrl.trim())) {
        val normalized = model.trim().lowercase()
        val snapshot = qwenHybridSnapshot.matchEntire(normalized)
        val cutoff = if (snapshot?.groupValues?.get(1) == "flash") "2025-07-28" else "2025-04-28"
        val supported = normalized in setOf("qwen-plus", "qwen-plus-latest", "qwen-flash") ||
            (snapshot != null && snapshot.groupValues[2] >= cutoff)
        return ModelRequestConstraints(supportsEnableThinking = supported)
    }
    if (!senseNovaApi.containsMatchIn(baseUrl.trim())) return ModelRequestConstraints()
    return when (model.trim().lowercase()) {
        "kimi-k3" -> ModelRequestConstraints(fixedTemperature = 1.0)
        "glm-5.3" -> ModelRequestConstraints(thinkingRequired = true)
        else -> ModelRequestConstraints()
    }
}
