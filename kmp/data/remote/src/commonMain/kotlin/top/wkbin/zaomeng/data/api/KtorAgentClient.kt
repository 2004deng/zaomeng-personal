package top.wkbin.zaomeng.data.api

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import top.wkbin.zaomeng.backend.BackendEndpointProvider
/** 定制对话：把一句话交给内嵌后端，由它驱动工具改动。 */
class KtorAgentClient(
    private val http: KtorHttpClientProvider,
    private val endpointProvider: BackendEndpointProvider,
) {
    suspend fun run(message: String): AgentRunDto {
        val endpoint = endpointProvider.requireKtorEndpoint()
        val response = http.client.post(endpoint.baseUrl.trimEnd('/') + "/api/web/agent/run") {
            contentType(ContentType.Application.Json)
            setBody(AgentRunRequest(message))
        }
        if (response.status.value !in 200..299) {
            throw IllegalStateException(response.bodyAsText().take(300))
        }
        return response.body()
    }

    suspend fun textRules(): List<TextRuleDto> {
        val endpoint = endpointProvider.requireKtorEndpoint()
        val response = http.client.get(endpoint.baseUrl.trimEnd('/') + "/api/web/customization")
        if (response.status.value !in 200..299) return emptyList()
        return response.body<CustomizationDto>().textRules
    }
}
