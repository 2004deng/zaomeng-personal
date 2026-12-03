package top.wkbin.zaomeng.data.api

/** Provider/model limits shared by settings and every model request path. */
data class ModelRequestConstraints(
    val fixedTemperature: Double? = null,
    val thinkingRequired: Boolean = false,
)

private val senseNovaApi = Regex(
    "^https?://token\\.sensenova\\.cn(?::[0-9]+)?(?:[/?#]|$)",
    RegexOption.IGNORE_CASE,
)

fun modelRequestConstraints(baseUrl: String, model: String): ModelRequestConstraints {
    if (!senseNovaApi.containsMatchIn(baseUrl.trim())) return ModelRequestConstraints()
    return when (model.trim().lowercase()) {
        "kimi-k3" -> ModelRequestConstraints(fixedTemperature = 1.0)
        "glm-5.3" -> ModelRequestConstraints(thinkingRequired = true)
        else -> ModelRequestConstraints()
    }
}
