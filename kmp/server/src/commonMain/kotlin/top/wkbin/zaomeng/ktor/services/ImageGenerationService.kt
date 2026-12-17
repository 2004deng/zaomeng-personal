package top.wkbin.zaomeng.ktor.services

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okio.ByteString.Companion.decodeBase64
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.ImageModelsDto
import top.wkbin.zaomeng.platform.PlatformLog
import top.wkbin.zaomeng.platform.createHttpClientEngine
import top.wkbin.zaomeng.platform.platformIoDispatcher

/** 生图结果：base64 或可下载 URL，二者取其一。 */
internal data class GeneratedImage(val bytes: ByteArray)

/** 一次生成多张候选的结果；失败的张数用于提示，但至少有一张成功。 */
internal data class GeneratedImageBatch(
    val images: List<ByteArray>,
    val failedCount: Int,
    val firstFailure: ImageGenerationException?,
    val size: String,
)

/**
 * 生图相关的失败。
 *
 * [badRequest] 为 true 表示还没发出去（缺模型名、缺地址、缺 Key），由路由映射成 400；
 * 其余是上游拒绝或返回不可用，映射成 502。文案直接给用户看，不要塞 JSON。
 */
class ImageGenerationException(message: String, val badRequest: Boolean = false) : RuntimeException(message)

/**
 * 调用 OpenAI 兼容的 `images/generations`（商汤日日新走 token.sensenova.cn 的这一支）。
 *
 * 模型名存在 `settings/image-model.txt`：与对话模型分开，避免混用。
 */
class ImageGenerationService(
    private val storage: StorageService,
    private val apiKey: () -> String?,
    /**
     * 生图是慢请求：OkHttp 默认 10 秒 socket 超时会把 4K 出图直接打断，
     * 所以这里单独给一个宽松的超时，和对话请求的档案超时分开。
     */
    private val timeoutMillis: Long = IMAGE_REQUEST_TIMEOUT_MILLIS,
    private val httpClient: HttpClient = HttpClient(createHttpClientEngine()) {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = timeoutMillis
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = timeoutMillis
        }
    },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun imageModel(): String =
        runCatching { storage.readTextOrNull(IMAGE_MODEL_FILE)?.trim().orEmpty() }.getOrDefault("")

    fun saveImageModel(model: String) {
        val normalized = model.trim().take(120)
        require(normalized.isNotEmpty()) { "生图模型不能为空。" }
        storage.mkdirs(requireNotNull(IMAGE_MODEL_FILE.parent))
        storage.writeTextAtomically(IMAGE_MODEL_FILE, normalized)
    }

    /**
     * 可用的生图模型：内置推荐 + 接口返回。
     *
     * 接口的 `/models` 是对话模型清单，商汤日日新的生图模型不在其中，所以即使请求成功
     * 也可能一个生图模型都没有。接口失败时仍返回内置推荐，界面不至于空白。
     */
    suspend fun listModels(): ImageModelsDto = guard("拉取模型列表") { loadModels() }

    /** 见 [generate]：任何未预期的异常都换成能读的文案。 */
    private suspend fun loadModels(): ImageModelsDto = withContext(platformIoDispatcher) {
        val settings = storage.readModelSettings()
            ?: throw ImageGenerationException("请先配置模型接口地址。", badRequest = true)
        val activeProfile = settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
            ?: settings.profiles.firstOrNull()
        val baseUrl = activeProfile?.baseUrl?.trim()?.trimEnd('/').orEmpty()
        if (baseUrl.isEmpty()) throw ImageGenerationException("缺少模型接口地址。", badRequest = true)
        val key = apiKey() ?: throw ImageGenerationException("缺少 API Key。", badRequest = true)
        val recommended = ImageModelCatalog.recommendedFor(baseUrl)
        val discovered = try {
            fetchModelIds(baseUrl, key)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            if (recommended.isEmpty()) throw error
            return@withContext ImageModelsDto(
                recommended = recommended,
                notice = "接口没给模型列表（" + (error.message ?: "未知原因").take(120) + "），下面是内置推荐。",
            )
        }
        val filtered = ImageModelCatalog.filterImageModelIds(discovered)
        ImageModelsDto(
            models = filtered.filterNot { id -> recommended.any { it.id == id } },
            recommended = recommended,
            notice = if (filtered.isEmpty()) "接口没有返回生图模型，下面是内置推荐。" else "",
        )
    }

    /** 收口未预期的异常：带上异常类型和原始消息，便于定位又不必暴露堆栈。 */
    private suspend fun <T> guard(action: String, block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: ImageGenerationException) {
        throw error
    } catch (error: Throwable) {
        PlatformLog.e(TAG, "image $action failed", error)
        if (isTimeout(error)) {
            throw ImageGenerationException(
                "${action}超时（已等待 ${timeoutMillis / 1000} 秒）：模型可能还在计算，稍后重试或把尺寸调小。",
            )
        }
        val kind = error::class.simpleName ?: "未知错误"
        val reason = error.message?.takeIf { it.isNotBlank() } ?: "没有更多信息"
        throw ImageGenerationException("${action}失败（$kind）：$reason")
    }

    /** 超时的异常类型各平台不同（OkHttp 的 SocketTimeoutException、Ktor 的 HttpRequestTimeoutException），按名字判断。 */
    private fun isTimeout(error: Throwable): Boolean =
        "Timeout" in error::class.simpleName.orEmpty() ||
            error.message?.contains("timeout", ignoreCase = true) == true

    private suspend fun fetchModelIds(baseUrl: String, key: String): List<String> {
        val response = httpClient.get(baseUrl + "/models") {
            header(HttpHeaders.Authorization, "Bearer " + key)
        }
        if (!response.status.isSuccess()) {
            throw ImageGenerationException("拉取模型失败：" + describeFailure(response.status.value, response.bodyAsText()))
        }
        return json.decodeFromString<ModelListResponse>(response.bodyAsText())
            .data.map { it.id.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }

    /**
     * 生成一张图。
     *
     * 所有失败都抛 [ImageGenerationException]：路由据此回 400/502 并把文案交给界面，
     * 否则 StatusPages 只会回一句 Internal server error，用户看不到原因。
     */
    suspend fun generate(prompt: String, size: String = "1024x1024"): ByteArray =
        guard("生成图片") { requestImage(prompt, size) }

    /**
     * 一次生成多张候选图（用于立绘挑选）。
     *
     * 任意一张失败不连累其它张：只要有成功的就返回成功的图，并在 [GeneratedImageBatch] 里
     * 带上失败张数；全部失败时抛出第一张的失败原因，交给路由映射成 400/502。
     */
    internal suspend fun generateCandidates(prompt: String, size: String, count: Int): GeneratedImageBatch {
        if (count !in 1..MAX_CANDIDATE_COUNT) {
            throw ImageGenerationException("候选张数需在 1–$MAX_CANDIDATE_COUNT 之间。", badRequest = true)
        }
        val normalizedSize = normalizeSize(size)
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) throw ImageGenerationException("请先写下画面描述。", badRequest = true)
        val results = coroutineScope {
            List(count) {
                async {
                    try {
                        Result.success(generate(trimmed, normalizedSize))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: ImageGenerationException) {
                        Result.failure(error)
                    }
                }
            }.awaitAll()
        }
        val images = results.mapNotNull { it.getOrNull() }
        val failures = results.mapNotNull { it.exceptionOrNull() as? ImageGenerationException }
        if (images.isEmpty()) {
            throw failures.firstOrNull() ?: ImageGenerationException("生图失败（$count 张都没有成功）。")
        }
        return GeneratedImageBatch(
            images = images,
            failedCount = results.size - images.size,
            firstFailure = failures.firstOrNull(),
            size = normalizedSize,
        )
    }

    private suspend fun requestImage(prompt: String, size: String): ByteArray = withContext(platformIoDispatcher) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) throw ImageGenerationException("请先写下画面描述。", badRequest = true)
        val normalizedSize = normalizeSize(size)
        val settings = storage.readModelSettings()
            ?: throw ImageGenerationException("请先配置模型接口地址。", badRequest = true)
        val model = imageModel().ifBlank {
            throw ImageGenerationException("请先在模型设置里填写生图模型名。", badRequest = true)
        }
        val activeProfile = settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
            ?: settings.profiles.firstOrNull()
        val baseUrl = activeProfile?.baseUrl?.trim()?.trimEnd('/').orEmpty()
        if (baseUrl.isEmpty()) throw ImageGenerationException("缺少模型接口地址。", badRequest = true)
        val key = apiKey() ?: throw ImageGenerationException("缺少 API Key。", badRequest = true)
        val response = httpClient.post(baseUrl + "/images/generations") {
            header(HttpHeaders.Authorization, "Bearer " + key)
            contentType(ContentType.Application.Json)
            setBody(buildString {
                append("{\"model\":\"").append(escape(model))
                append("\",\"prompt\":\"").append(escape(trimmed))
                append("\",\"n\":1,\"size\":\"").append(escape(normalizedSize))
                append("\",\"response_format\":\"b64_json\",\"watermark\":false}")
            })
        }
        if (!response.status.isSuccess()) {
            throw ImageGenerationException("生图失败：" + describeFailure(response.status.value, response.bodyAsText()))
        }
        val payload = json.decodeFromString<ImageResponse>(response.bodyAsText())
        val first = payload.data.firstOrNull() ?: throw ImageGenerationException("生图接口没有返回图片。")
        first.b64Json?.let { return@withContext decodeBase64(it) }
        val url = first.url?.takeIf { it.isNotBlank() } ?: throw ImageGenerationException("生图接口没有返回图片。")
        val download = httpClient.get(url)
        if (!download.status.isSuccess()) {
            throw ImageGenerationException("图片下载失败：" + describeFailure(download.status.value, download.bodyAsText()))
        }
        download.body<ByteArray>()
    }

    @Serializable
    private data class ModelListResponse(val data: List<ModelItem> = emptyList())

    @Serializable
    private data class ModelItem(val id: String = "")

    @Serializable
    private data class ImageResponse(val data: List<ImageItem> = emptyList())

    @Serializable
    private data class ImageItem(
        @SerialName("b64_json") val b64Json: String? = null,
        val url: String? = null,
    )

    companion object {
        private const val TAG = "ZaomengImage"
        private const val IMAGE_REQUEST_TIMEOUT_MILLIS = 180_000L
        private val IMAGE_MODEL_FILE = "settings/image-model.txt".toPath()
        private val whitespace = Regex("\\s+")
        const val MAX_CANDIDATE_COUNT = 4
        const val DEFAULT_SIZE = "1024x1024"
        private val SIZE_PATTERN = Regex("^(\\d+)\\s*[xX×]\\s*(\\d+)$")

        /**
         * 校验并规整图片尺寸：商汤日日新支持 512–4096、32 的倍数，最长边不超过最短边的 3 倍。
         * 留空时返回默认 1024x1024。
         */
        fun normalizeSize(size: String): String {
            val raw = size.trim()
            if (raw.isEmpty()) return DEFAULT_SIZE
            val match = SIZE_PATTERN.matchEntire(raw)
                ?: throw ImageGenerationException(
                    "图片尺寸格式应为 宽x高，例如 1024x1024。",
                    badRequest = true,
                )
            val width = match.groupValues[1].toIntOrNull()
            val height = match.groupValues[2].toIntOrNull()
            if (width == null || height == null ||
                width !in 512..4096 || height !in 512..4096 ||
                width % 32 != 0 || height % 32 != 0
            ) {
                throw ImageGenerationException(
                    "图片宽高需为 512–4096 之间的 32 的倍数，例如 1024x1024。",
                    badRequest = true,
                )
            }
            if (maxOf(width, height) > minOf(width, height) * 3) {
                throw ImageGenerationException("图片最长边不能超过最短边的 3 倍。", badRequest = true)
            }
            return "${width}x${height}"
        }

        fun escape(value: String): String = buildString {
            value.forEach { c ->
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c < ' ') append(" ") else append(c)
                }
            }
        }

        fun decodeBase64(value: String): ByteArray = value.decodeBase64()?.toByteArray()
            ?: throw ImageGenerationException("生图接口返回的 base64 无法解析。")

        /**
         * 把上游错误压成一句能读的话。
         *
         * OpenAI 兼容接口一般回 `{"error":{"message":"..."}}`，取那句就够；取不到就把原始
         * 响应压成单行并截到 400 字符——够看清楚原因，又不会把整段 JSON 糊到界面上。
         */
        fun describeFailure(status: Int, body: String): String {
            val fromJson = runCatching {
                val element = Json.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
                listOf(
                    (element["error"] as? JsonObject)?.get("message"),
                    element["error"],
                    element["message"],
                    element["detail"],
                ).firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull }
            }.getOrNull()?.takeIf { it.isNotBlank() }
            val detail = (fromJson ?: body).replace(whitespace, " ").trim()
            return "HTTP $status" + if (detail.isEmpty()) "" else " · " + detail.take(400)
        }
    }
}
