package top.wkbin.zaomeng.data.api

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import top.wkbin.zaomeng.backend.BackendEndpoint
import top.wkbin.zaomeng.backend.BackendEndpointProvider

class KtorImageClient(
    private val http: KtorHttpClientProvider,
    private val endpointProvider: BackendEndpointProvider,
) {
    suspend fun generate(runId: String, request: GenerateRunImageRequest): ImageAssetDto {
        val response = request { endpoint ->
            http.client.post(
                "${endpoint.baseUrl.trimEnd('/')}/api/web/runs/${runId.encodeURLPathPart()}/images/generate",
            ) {
                contentType(ContentType.Application.Json)
                setBody(request)
            }
        }
        return response.body()
    }

    suspend fun loadImage(runId: String, kind: String, id: String, version: String): ByteArray? {
        val endpoint = endpointProvider.requireKtorEndpoint()
        val response = http.client.get(
            "${endpoint.baseUrl.trimEnd('/')}/api/web/runs/${runId.encodeURLPathPart()}" +
                "/images/${kind.encodeURLPathPart()}/${id.encodeURLPathPart()}?v=${version.encodeURLPathPart()}",
        )
        if (response.status.value == 404) return null
        if (response.status.value !in 200..299) throw IllegalStateException(response.userFacingError())
        return response.body()
    }

    suspend fun getPolicy(): ImagePolicyDto = request { endpoint ->
        http.client.get("${endpoint.baseUrl.trimEnd('/')}/api/web/images/policy")
    }.body()

    suspend fun savePolicy(policy: String): ImagePolicyDto = request { endpoint ->
        http.client.put("${endpoint.baseUrl.trimEnd('/')}/api/web/images/policy") {
            contentType(ContentType.Application.Json)
            setBody(ImagePolicyDto(policy))
        }
    }.body()

    suspend fun getImageModel(): ImageModelDto = request { endpoint ->
        http.client.get("${endpoint.baseUrl.trimEnd('/')}/api/web/images/model")
    }.body()

    suspend fun saveImageModel(model: String): ImageModelDto = request { endpoint ->
        http.client.put("${endpoint.baseUrl.trimEnd('/')}/api/web/images/model") {
            contentType(ContentType.Application.Json)
            setBody(ImageModelDto(model))
        }
    }.body()

    suspend fun listImageModels(): ImageModelsDto = request { endpoint ->
        http.client.get("${endpoint.baseUrl.trimEnd('/')}/api/web/images/models")
    }.body()

    private suspend fun request(block: suspend (BackendEndpoint) -> HttpResponse): HttpResponse {
        val response = block(endpointProvider.requireKtorEndpoint())
        if (response.status.value !in 200..299) {
            throw IllegalStateException(response.userFacingError())
        }
        return response
    }
}
