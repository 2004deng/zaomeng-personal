package top.wkbin.zaomeng.data.api

/** 内置模型目录项：用于展示友好名称，并标记图像等非对话模型。 */
data class ModelChoice(
    val id: String,
    val title: String,
    val chatSupported: Boolean = true,
)

data class ModelCatalog(
    val id: String,
    val title: String,
    val provider: String,
    val baseUrl: String,
    val models: List<ModelChoice>,
    val needsApiKey: Boolean = true,
)

val modelCatalogs = listOf(
    ModelCatalog(
        "deepseek", "DeepSeek", "openai-compatible", "https://api.deepseek.com",
        listOf(
            ModelChoice("deepseek-v4-flash", "DeepSeek V4 Flash"),
            ModelChoice("deepseek-v4-pro", "DeepSeek V4 Pro")
        ),
    ),
    ModelCatalog(
        "openai", "OpenAI", "openai", "",
        listOf(
            ModelChoice("gpt-5", "GPT-5"),
            ModelChoice("gpt-5-mini", "GPT-5 mini"),
            ModelChoice("gpt-4.1", "GPT-4.1")
        ),
    ),
    ModelCatalog(
        "qwen",
        "通义千问",
        "openai-compatible",
        "https://dashscope.aliyuncs.com/compatible-mode/v1",
        listOf(
            ModelChoice("qwen-plus", "Qwen Plus"),
            ModelChoice("qwen-max", "Qwen Max"),
            ModelChoice("qwen-turbo", "Qwen Turbo")
        ),
    ),
    ModelCatalog(
        "mimo", "小米 MiMo", "openai-compatible", "https://api.xiaomimimo.com/v1",
        listOf(
            ModelChoice("mimo-v2.5", "MiMo V2.5"),
            ModelChoice("mimo-v2.5-pro", "MiMo V2.5 Pro")
        ),
    ),
    ModelCatalog(
        "stepfun", "阶跃星辰", "openai-compatible", "https://api.stepfun.com/v1",
        listOf(
            ModelChoice("step-3.7-flash", "Step 3.7 Flash"),
            ModelChoice("step-3.5-flash", "Step 3.5 Flash")
        ),
    ),
    ModelCatalog(
        "anthropic", "Anthropic 兼容网关", "anthropic", "",
        listOf(
            ModelChoice("claude-sonnet-4-20250514", "Claude Sonnet"),
            ModelChoice("claude-3-7-sonnet-20250219", "Claude 3.7 Sonnet")
        ),
    ),
    ModelCatalog(
        "ollama", "Ollama", "ollama", "http://127.0.0.1:11434",
        listOf(
            ModelChoice("qwen2.5:7b", "Qwen 2.5 7B"),
            ModelChoice("llama3.3", "Llama 3.3"),
            ModelChoice("deepseek-r1:7b", "DeepSeek R1 7B")
        ),
        needsApiKey = false,
    ),
    ModelCatalog(
        "sensenova", "商汤日日新", "openai-compatible", "https://token.sensenova.cn/v1",
        listOf(
            ModelChoice("deepseek-flash", "DeepSeek Flash"),
            ModelChoice("glm-5.3", "GLM-5.3"),
            ModelChoice("kimi-k3", "Kimi K3"),
            ModelChoice("sensenova-6.8-flash", "日日新 6.8 Flash"),
            ModelChoice("sensenova-6.8-flash-lite", "日日新 6.8 Flash-Lite"),
            ModelChoice("sensenova-u1.6-lite", "日日新 U1.6 Lite", chatSupported = false)
        ),
    ),
    ModelCatalog("custom", "自定义", "openai-compatible", "", emptyList()),
)

/** 按接口地址找内置目录；找不到时返回 null，调用方继续用发现列表或原始模型 ID。 */
fun modelCatalogForEndpoint(provider: String, baseUrl: String): ModelCatalog? {
    val normalizedBase = baseUrl.trim().trimEnd('/')
    return modelCatalogs.firstOrNull {
        it.provider == provider.trim() && it.baseUrl.trimEnd('/') == normalizedBase
    }
}

/** 模型展示名：优先当前渠道目录里的名称，再按模型 ID 跨目录查找，最后退回原始 ID。 */
fun modelTitleFor(provider: String, baseUrl: String, model: String): String {
    val id = model.trim()
    modelCatalogForEndpoint(provider, baseUrl)?.models?.firstOrNull { it.id == id }?.let { return it.title }
    return modelCatalogs.asSequence()
        .flatMap { it.models.asSequence() }
        .firstOrNull { it.id == id }?.title
        ?: id
}

fun modelChatSupported(provider: String, baseUrl: String, model: String): Boolean {
    val id = model.trim()
    modelCatalogForEndpoint(provider, baseUrl)?.models?.firstOrNull { it.id == id }?.let { return it.chatSupported }
    return modelCatalogs.asSequence()
        .flatMap { it.models.asSequence() }
        .firstOrNull { it.id == id }?.chatSupported
        ?: true
}
