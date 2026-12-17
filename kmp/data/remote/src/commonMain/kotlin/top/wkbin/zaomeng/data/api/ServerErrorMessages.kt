package top.wkbin.zaomeng.data.api

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 把后端的错误响应变成能直接给用户看的文案。
 *
 * 后端约定错误体是 `{"error":"..."}`，那句本来就是写给用户看的；解析不出来才退回
 * 原始响应，免得界面出现 `Ktor request failed: 500 {"error":"..."}` 这种没人能读的东西。
 */
internal suspend fun HttpResponse.userFacingError(): String {
    val body = bodyAsText()
    val fromJson = runCatching {
        ((Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonPrimitive)?.content
    }.getOrNull()?.takeIf { it.isNotBlank() }
    return fromJson ?: "请求失败：HTTP ${status.value} $body"
}