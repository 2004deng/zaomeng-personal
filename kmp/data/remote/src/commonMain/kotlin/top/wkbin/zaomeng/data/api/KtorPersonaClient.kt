package top.wkbin.zaomeng.data.api

import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.contentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.JsonObject
import top.wkbin.zaomeng.backend.BackendEndpointProvider
import top.wkbin.zaomeng.backend.BackendEndpoint

class KtorPersonaClient(
    private val http: KtorHttpClientProvider,
    private val endpointProvider: BackendEndpointProvider,
) {
    suspend fun getReview(runId: String, character: String): PersonaReviewDto = request { endpoint ->
        http.client.get(url(endpoint, runId, character))
    }.body()

    suspend fun updateCardMetadata(
        runId: String, character: String, payload: UpdateSillyTavernCardMetadataRequest,
    ): SillyTavernCardMetadataDto = request { endpoint ->
        http.client.patch("${url(endpoint, runId, character)}/card-metadata") { setBody(payload) }
    }.body()

    suspend fun saveReview(runId: String, character: String, fields: JsonObject): PersonaReviewDto = request { endpoint ->
        http.client.put(url(endpoint, runId, character)) { setBody(fields) }
    }.body()

    suspend fun getQuality(runId: String, character: String): PersonaQualityReportDto = request { endpoint ->
        http.client.get("${url(endpoint, runId, character)}/quality-report")
    }.body()

    suspend fun getRepairProposal(runId: String, character: String): PersonaRepairProposalDto = request { endpoint ->
        http.client.get("${url(endpoint, runId, character)}/repair-proposal")
    }.body()

    suspend fun delete(runId: String, character: String): DeleteStatusDto = request { endpoint ->
        http.client.delete(url(endpoint, runId, character))
    }.body()

    /** 用生图模型生成人物立绘，直接写进现有头像存储。 */
    suspend fun generateAvatar(
        runId: String,
        character: String,
        prompt: String,
        size: String = "",
    ): PersonaAvatarDto = request { endpoint ->
        http.client.post(url(endpoint, runId, character) + "/avatar/generate") {
            contentType(ContentType.Application.Json)
            setBody(GeneratePortraitRequest(prompt, size))
        }
    }.body()

    /** 一次生成多张立绘候选，供用户挑选后再采用。 */
    suspend fun generateAvatarCandidates(
        runId: String,
        character: String,
        prompt: String,
        size: String,
        count: Int,
    ): PortraitCandidatesDto = request { endpoint ->
        http.client.post(url(endpoint, runId, character) + "/avatar/candidates") {
            contentType(ContentType.Application.Json)
            setBody(GeneratePortraitCandidatesRequest(prompt = prompt, size = size, count = count))
        }
    }.body()

    suspend fun getAvatarCandidate(runId: String, character: String, candidateId: String): ByteArray? {
        val response = http.client.get(
            "${url(endpointProvider.requireKtorEndpoint(), runId, character)}/avatar/candidates/" +
                candidateId.encodeURLPathPart(),
        )
        if (response.status.value == 404) return null
        if (response.status.value !in 200..299) {
            throw IllegalStateException(response.userFacingError())
        }
        return response.body()
    }

    suspend fun selectAvatarCandidate(
        runId: String,
        character: String,
        candidateId: String,
    ): PersonaAvatarDto = request { endpoint ->
        http.client.post(
            url(endpoint, runId, character) + "/avatar/candidates/" + candidateId.encodeURLPathPart() + "/select",
        )
    }.body()

    /** 拉取服务商的模型列表，供界面挑选生图模型。 */
    suspend fun listImageModels(): ImageModelsDto = request { endpoint ->
        http.client.get(endpoint.baseUrl.trimEnd('/') + "/api/web/images/models")
    }.body()

    suspend fun getImageModel(): ImageModelDto = request { endpoint ->
        http.client.get(endpoint.baseUrl.trimEnd('/') + "/api/web/images/model")
    }.body()

    suspend fun saveImageModel(model: String): ImageModelDto = request { endpoint ->
        http.client.put(endpoint.baseUrl.trimEnd('/') + "/api/web/images/model") {
            contentType(ContentType.Application.Json)
            setBody(ImageModelDto(model))
        }
    }.body()

    suspend fun uploadAvatar(runId: String, character: String, bytes: ByteArray): PersonaAvatarDto = request { endpoint ->
        http.client.post("${url(endpoint, runId, character)}/avatar") {
            setBody(MultiPartFormDataContent(formData {
                append("file", bytes, Headers.build {
                    append(HttpHeaders.ContentType, "image/png")
                    append(HttpHeaders.ContentDisposition, "filename=avatar.png")
                })
            }))
        }
    }.body()

    suspend fun getAvatar(runId: String, character: String): ByteArray? {
        val response = http.client.get("${url(endpointProvider.requireKtorEndpoint(), runId, character)}/avatar")
        if (response.status.value == 404) return null
        if (response.status.value !in 200..299) {
            throw IllegalStateException(response.userFacingError())
        }
        return response.body()
    }

    suspend fun suggestField(runId: String, character: String, field: String): SuggestPersonaFieldResponse = request { endpoint ->
        http.client.post("${url(endpoint, runId, character)}/suggest-field") {
            setBody(SuggestPersonaFieldRequest(field))
        }
    }.body()

    suspend fun getEvolutionProposal(
        runId: String,
        character: String,
        recap: StoryRecapDto? = null,
    ): PersonaEvolutionProposalDto = request { endpoint ->
        http.client.post("${url(endpoint, runId, character)}/evolve/proposal") {
            setBody(GenerateEvolutionProposalRequest(recap = recap))
        }
    }.body()

    suspend fun applyEvolution(
        runId: String,
        character: String,
        changes: List<PersonaEvolutionChangeDto>,
    ): PersonaReviewDto = request { endpoint ->
        http.client.post("${url(endpoint, runId, character)}/evolve/apply") {
            setBody(ApplyPersonaEvolutionRequest(changes = changes))
        }
    }.body()

    private fun url(endpoint: BackendEndpoint, runId: String, character: String): String =
        "${endpoint.baseUrl.trimEnd('/')}/api/web/runs/${runId.encodeURLPathPart()}/personas/${character.encodeURLPathPart()}"

    private suspend fun request(block: suspend (BackendEndpoint) -> HttpResponse): HttpResponse {
        val response = block(endpointProvider.requireKtorEndpoint())
        if (response.status.value !in 200..299) {
            throw IllegalStateException(response.userFacingError())
        }
        return response
    }

}
