package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.wkbin.zaomeng.platform.PlatformLog

internal data class ModelSseEvent(val event: String, val data: String)

/** 每次只读取一帧；多行 data 按 SSE 规则用换行拼接，EOF 时交付最后一个未带空行的帧。 */
internal class ModelSseReader(private val readLine: suspend () -> String?) {
    private var firstLine = true

    suspend fun next(): ModelSseEvent? {
        var event = ""
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val raw = readLine() ?: return if (hasData || event == "error") {
                ModelSseEvent(event, data.toString())
            } else null
            val line = if (firstLine) raw.removePrefix("\uFEFF") else raw
            firstLine = false
            if (line.isEmpty()) {
                if (hasData || event == "error") return ModelSseEvent(event, data.toString())
                event = ""
                continue
            }
            if (line.startsWith(':')) continue
            // 有的兼容网关在 stream=true 出错时直接返回单行 JSON，而没有 SSE 包装。
            if (!hasData && line.trimStart().startsWith('{')) return ModelSseEvent(event, line)
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                    if (data.length > 1_048_576) {
                        throw invalidModelStream("模型返回的单个 SSE 事件过大。")
                    }
                }
            }
        }
    }
}

/** 内容审核相关的关键词：OpenAI 的 content_filter、商汤的 security reasons 等。 */
private val moderationHints = listOf(
    "security reasons",
    "inappropriate input",
    "inappropriate output",
    "content_filter",
    "content policy",
    "content_policy",
    "moderation",
    "sensitive content",
    "unsafe content",
    "内容安全",
    "违规内容",
)

internal data class ProviderError(val message: String, val code: String? = null, val type: String? = null) {

    /** 各家对内容审核的措辞不同，命中任一特征就当成审核拒绝。 */
    private fun isModerationRejection(): Boolean {
        val haystack = listOfNotNull(message, code, type).joinToString(" ").lowercase()
        return moderationHints.any { it in haystack }
    }

    fun asException(httpStatus: Int? = null): IllegalStateException {
        val status = code?.toIntOrNull() ?: httpStatus
        if (status == 429 || listOf(code, type).any {
                it?.lowercase() in setOf("rate_limit_exceeded", "rate_limit_error", "too_many_requests")
            }) return requireNotNull(modelRateLimitError(429))
        if (isModerationRejection()) {
            // 内容安全审核不是故障：换说法或换模型就能继续，别让用户以为服务坏了。
            return IllegalStateException(
                "模型服务的安全审核拒绝了这段内容：改写一句再发，或在设置里换一个模型。" +
                    "（原始提示：" + message.take(200) + "）",
            )
        }
        val label = listOfNotNull(code, type).filter(String::isNotBlank).distinct().joinToString(" / ").take(100)
        return IllegalStateException("模型服务错误${if (label.isBlank()) "" else " ($label)"}：${message.take(500)}")
    }
}

/** 识别 OpenAI/OpenRouter/Anthropic 兼容网关和常见 code/message 错误，不把普通 choices 当错误。 */
internal fun providerError(element: JsonElement): ProviderError? {
    val root = element as? JsonObject ?: return null
    fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val envelope = root["error"]?.takeUnless { it == JsonNull || it.text() == "false" }
        ?: (root["errors"] as? JsonArray)?.firstOrNull()
    val detail = envelope as? JsonObject
    val code = (detail?.get("code") ?: root["code"] ?: root["error_code"] ?: root["status_code"] ?: root["status"]).text()
    val type = (detail?.get("type") ?: root["type"]).text()
    val errorCode = code?.toIntOrNull()?.let { it >= 400 } == true ||
        (root["error_code"] != null && code != "0") ||
        code?.lowercase() in setOf("rate_limit_exceeded", "rate_limit_error", "too_many_requests")
    val message = (detail?.get("message") ?: detail?.get("detail") ?: root["message"] ?: root["error_msg"] ?: root["detail"]).text()
    val messageOnly = message != null && root["choices"] == null && code == null
    val namedError = code != null && code.toIntOrNull() == null && message != null &&
        code.lowercase() !in setOf("ok", "success") && root["choices"] == null
    if (envelope == null && type != "error" && !errorCode && !namedError && !messageOnly) return null
    return ProviderError(
        message = message ?: envelope.text() ?: "模型服务返回错误，未提供详细说明。",
        code = code,
        type = type,
    )
}

/** 回调异常与取消直接向上传播；仅孤立的坏帧可跳过，错误事件不能被吞成成功的空回复。 */
internal suspend fun consumeModelSse(
    readLine: suspend () -> String?,
    json: Json,
    consume: suspend (LlmClient.StreamChunk, Int) -> Unit,
) {
    val reader = ModelSseReader(readLine)
    var sawChoice = false
    while (true) {
        val frame = reader.next() ?: break
        if (frame.event.equals("error", ignoreCase = true)) {
            val error = runCatching { providerError(json.parseToJsonElement(frame.data)) }.getOrNull()
            throw (error ?: ProviderError(frame.data.take(500).ifBlank { "SSE error 事件没有错误说明。" })).asException()
        }
        if (frame.data.trim() == "[DONE]") break
        if (frame.data.isBlank()) continue
        val element = try {
            json.parseToJsonElement(frame.data)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PlatformLog.w("LlmClient", "Failed to parse SSE JSON (chars=${frame.data.length})")
            continue
        }
        providerError(element)?.let { throw it.asException() }
        consumeDecodedSsePayload(
            data = frame.data,
            decode = { json.decodeFromJsonElement(LlmClient.StreamChunk.serializer(), element) },
            onDecodeFailure = { PlatformLog.w("LlmClient", "Failed to decode SSE chunk (chars=${frame.data.length})") },
        ) { chunk ->
            if (chunk.choices.isNotEmpty()) sawChoice = true
            consume(chunk, frame.data.encodeToByteArray().size)
        }
    }
    if (!sawChoice) throw invalidModelStream("模型未返回有效的流式 choices，请检查接口和模型配置。")
}

private fun invalidModelStream(message: String) = ModelRequestException(ModelRequestFailure.InvalidResponse, message)
