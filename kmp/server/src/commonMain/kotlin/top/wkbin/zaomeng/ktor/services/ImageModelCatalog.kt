package top.wkbin.zaomeng.ktor.services

import io.ktor.http.Url
import top.wkbin.zaomeng.data.api.ImageModelOptionDto

/**
 * 生图模型的内置目录。
 *
 * `/models` 返回的是对话模型清单，多数服务商不把生图模型放进去：商汤日日新的
 * `sensenova-u1.5-lite` 只写在文档里，接口并不返回它。只靠接口就会拿到一堆
 * 对话模型、却看不到最新的生图模型，所以界面除了接口结果还要有一份随版本更新的清单。
 */
internal object ImageModelCatalog {

    /** 商汤日日新：新模型发布后在这里补一行，旧的保留，界面按顺序展示。 */
    private val senseNova = listOf(
        ImageModelOptionDto("sensenova-u1.6-lite", "日日新 U1.6 Lite", "最新：生成与编辑一体，最高 4K"),
        ImageModelOptionDto("sensenova-u1.5-lite", "日日新 U1.5 Lite", "上一代：生成与编辑一体，最高 4K"),
        ImageModelOptionDto("sensenova-u1.5-fast", "日日新 U1.5 Fast", "U1.5 加速版"),
        ImageModelOptionDto("sensenova-u1-fast", "日日新 U1 Fast", "初代加速版"),
    )

    private val openAi = listOf(
        ImageModelOptionDto("gpt-image-1", "GPT Image 1", "OpenAI 图像模型"),
        ImageModelOptionDto("dall-e-3", "DALL·E 3", "OpenAI 旧版图像模型"),
    )

    /** 看起来像生图模型的 id 片段；只在接口返回里做筛选，不参与推荐。 */
    private val imageHints = listOf(
        "image", "dall-e", "imagen", "flux", "seedream", "kolors", "cogview",
        "ideogram", "recraft", "playground", "sdxl", "stable-diffusion", "sd3",
        "u1.", "u1-", "t2i", "text-to-image", "wanx", "hunyuan-image", "qwen-image",
    )

    /** 按接口地址挑内置推荐；不认识的服务商返回空表，界面只显示接口结果。 */
    fun recommendedFor(baseUrl: String): List<ImageModelOptionDto> {
        val host = hostOf(baseUrl)
        return when {
            host.contains("sensenova") -> senseNova
            host == "api.openai.com" -> openAi
            else -> emptyList()
        }
    }

    /**
     * 从 `/models` 结果里挑出生图模型。
     *
     * 一个都不像时原样返回，避免自建代理用自定义名字时被整段过滤掉。
     */
    fun filterImageModelIds(ids: List<String>): List<String> {
        val normalized = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val matched = normalized.filter { id -> imageHints.any { it in id.lowercase() } }
        return if (matched.isEmpty()) normalized else matched
    }

    /** 推荐在前、接口结果去掉重复项后接上。 */
    fun merge(
        recommended: List<ImageModelOptionDto>,
        discovered: List<String>,
    ): List<ImageModelOptionDto> {
        val recommendedIds = recommended.map { it.id }.toSet()
        return recommended + discovered
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in recommendedIds }
            .distinct()
            .map { ImageModelOptionDto(id = it, label = it, note = "") }
    }

    private fun hostOf(baseUrl: String): String =
        runCatching { Url(baseUrl.trim().trimEnd('/')).host }.getOrDefault("").lowercase()
}