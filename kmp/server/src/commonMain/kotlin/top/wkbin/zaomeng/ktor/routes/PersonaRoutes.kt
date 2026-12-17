package top.wkbin.zaomeng.ktor.routes
import top.wkbin.zaomeng.ktor.http.respondError

import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.*
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.withContext
import top.wkbin.zaomeng.platform.platformIoDispatcher
import kotlinx.serialization.json.jsonPrimitive
import top.wkbin.zaomeng.ktor.models.SuggestPersonaFieldRequest
import top.wkbin.zaomeng.ktor.services.PersonaService
import top.wkbin.zaomeng.ktor.services.CardMetadataChangedException
import top.wkbin.zaomeng.data.api.UpdateSillyTavernCardMetadataRequest
import top.wkbin.zaomeng.data.api.GeneratePortraitRequest
import top.wkbin.zaomeng.data.api.GeneratePortraitCandidatesRequest
import top.wkbin.zaomeng.data.api.PortraitCandidatesDto
import top.wkbin.zaomeng.data.api.ImageModelDto
import top.wkbin.zaomeng.ktor.services.ImageGenerationException
import top.wkbin.zaomeng.ktor.services.ImageGenerationService

fun Route.personaRoutes(service: PersonaService, images: ImageGenerationService) {
    route("/api/web/images") {
        get("/model") {
            call.respond(ImageModelDto(images.imageModel()))
        }
        get("/models") {
            imageCall { call.respond(images.listModels()) }
        }
        put("/model") {
            try {
                val request = call.receive<ImageModelDto>()
                images.saveImageModel(request.model)
                call.respond(ImageModelDto(images.imageModel()))
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, error.message ?: "生图模型无效。")
            }
        }
    }
    route("/api/web/runs/{run_id}/personas/{character}") {
        get {
            personaCall { runId, character ->
                call.respond(withContext(platformIoDispatcher) { service.getReview(runId, character) })
            }
        }
        get("/sillytavern-card") {
            personaCall { runId, character ->
                val card = withContext(platformIoDispatcher) { service.exportSillyTavernCard(runId, character) }
                call.response.headers.append(HttpHeaders.ContentDisposition, "attachment; filename=character-card.json")
                call.respond(card)
            }
        }
        patch("/card-metadata") {
            personaCall { runId, character ->
                val request = call.receive<UpdateSillyTavernCardMetadataRequest>()
                call.respond(withContext(platformIoDispatcher) { service.updateCardMetadata(runId, character, request) })
            }
        }
        put {
            personaCall { runId, character ->
                val payload = call.receive<JsonObject>()
                val fields = payload.mapValues { it.value.jsonPrimitive.content }
                call.respond(withContext(platformIoDispatcher) { service.saveReview(runId, character, fields) })
            }
        }
        delete {
            personaCall { runId, character -> call.respond(service.deletePersona(runId, character)) }
        }
        get("/quality-report") {
            personaCall { runId, character ->
                call.respond(withContext(platformIoDispatcher) { service.getQualityReport(runId, character) })
            }
        }
        get("/repair-proposal") {
            personaCall { runId, character -> call.respond(service.getRepairProposal(runId, character)) }
        }
        post("/avatar") {
            personaCall { runId, character ->
                var bytes: ByteArray? = null
                call.receiveMultipart().forEachPart { part ->
                    if (part is PartData.FileItem && part.name == "file") bytes = part.provider().toByteArray()
                    part.release()
                }
                call.respond(service.saveAvatar(runId, character, requireNotNull(bytes) { "Avatar file is required." }))
            }
        }
        post("/avatar/generate") {
            imageCall {
                personaCall { runId, character ->
                    val request = call.receive<GeneratePortraitRequest>()
                    val prompt = withContext(platformIoDispatcher) {
                        request.prompt.trim().ifBlank { service.portraitPrompt(runId, character) }
                    }
                    val bytes = images.generate(prompt, request.size)
                    call.respond(service.saveAvatar(runId, character, bytes))
                }
            }
        }
        post("/avatar/candidates") {
            imageCall {
                personaCall { runId, character ->
                    val request = call.receive<GeneratePortraitCandidatesRequest>()
                    val prompt = withContext(platformIoDispatcher) {
                        request.prompt.trim().ifBlank { service.portraitPrompt(runId, character) }
                    }
                    val batch = images.generateCandidates(prompt, request.size, request.count)
                    val saved = withContext(platformIoDispatcher) {
                        service.savePortraitCandidates(runId, character, batch.images)
                    }
                    call.respond(
                        PortraitCandidatesDto(
                            character = character,
                            prompt = prompt,
                            size = batch.size,
                            candidates = saved,
                            notice = if (batch.failedCount > 0) {
                                "有 ${batch.failedCount} 张生成失败，已保留其余 ${batch.images.size} 张。"
                            } else {
                                ""
                            },
                        ),
                    )
                }
            }
        }
        get("/avatar/candidates/{candidate_id}") {
            personaCall { runId, character ->
                val candidateId = call.parameters["candidate_id"].orEmpty()
                val bytes = withContext(platformIoDispatcher) {
                    service.getPortraitCandidate(runId, character, candidateId)
                }
                call.respondBytes(bytes, io.ktor.http.ContentType.Image.PNG)
            }
        }
        post("/avatar/candidates/{candidate_id}/select") {
            personaCall { runId, character ->
                val candidateId = call.parameters["candidate_id"].orEmpty()
                val result = withContext(platformIoDispatcher) {
                    service.selectPortraitCandidate(runId, character, candidateId)
                }
                call.respond(result)
            }
        }
        get("/avatar") {
            personaCall { runId, character ->
                call.respondBytes(service.getAvatarBytes(runId, character), io.ktor.http.ContentType.Image.PNG)
            }
        }
        post("/suggest-field") {
            personaCall { runId, character ->
                val request = call.receive<SuggestPersonaFieldRequest>()
                call.respond(service.suggestField(runId, character, request.field, request.currentFields))
            }
        }
        post("/evolve/proposal") {
            personaCall { runId, character ->
                val request = runCatching { call.receive<top.wkbin.zaomeng.data.api.GenerateEvolutionProposalRequest>() }.getOrNull()
                call.respond(service.generateEvolutionProposal(runId, character, request?.recap))
            }
        }
        post("/evolve/apply") {
            personaCall { runId, character ->
                val request = call.receive<top.wkbin.zaomeng.data.api.ApplyPersonaEvolutionRequest>()
                call.respond(service.applyEvolution(runId, character, request.changes))
            }
        }
    }
}

/**
 * 把生图失败按原因映射成状态码。
 *
 * 缺模型名、缺地址这类还没发请求的失败是 400，上游拒绝是 502；文案原样带给客户端，
 * 否则 StatusPages 只会回一句 "Internal server error"，用户看不到原因。
 */
private suspend fun RoutingContext.imageCall(block: suspend () -> Unit) {
    try {
        block()
    } catch (error: ImageGenerationException) {
        if (!call.response.isCommitted) {
            val status = if (error.badRequest) HttpStatusCode.BadRequest else HttpStatusCode.BadGateway
            call.respondError(status, error.message ?: "生图失败。")
        }
    }
}

private suspend fun RoutingContext.personaCall(block: suspend (String, String) -> Unit) {
    val runId = call.parameters["run_id"] ?: return call.respondError(HttpStatusCode.BadRequest, "Missing run_id")
    val character = call.parameters["character"] ?: return call.respondError(HttpStatusCode.BadRequest, "Missing character")
    try {
        block(runId, character)
    } catch (error: CardMetadataChangedException) {
        call.respondError(HttpStatusCode.Conflict, error.message.orEmpty())
    } catch (error: NoSuchElementException) {
        call.respondError(HttpStatusCode.NotFound, (error.message ?: "Not found"))
    } catch (error: IllegalArgumentException) {
        call.respondError(HttpStatusCode.BadRequest, (error.message ?: "Invalid request"))
    }
}
