package top.wkbin.zaomeng.ktor.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import top.wkbin.zaomeng.data.api.GenerateRunImageRequest
import top.wkbin.zaomeng.data.api.ImagePolicyDto
import top.wkbin.zaomeng.data.api.ImageTargetDto
import top.wkbin.zaomeng.ktor.http.respondError
import top.wkbin.zaomeng.ktor.services.ImageAssetService
import top.wkbin.zaomeng.ktor.services.ImageGenerationException

/** 统一图像资产接口：生成、读取与全局配图策略。 */
fun Route.imageAssetRoutes(service: ImageAssetService) {
    route("/api/web/runs/{run_id}/images") {
        post("/generate") {
            val runId = call.parameters["run_id"].orEmpty()
            try {
                val request = call.receive<GenerateRunImageRequest>()
                if (request.target.kind.isBlank() || request.target.id.isBlank()) {
                    return@post call.respondError(HttpStatusCode.BadRequest, "缺少图像目标（kind 和 id）。")
                }
                val asset = service.generate(
                    runId = runId,
                    target = request.target,
                    prompt = request.prompt,
                    size = request.size,
                )
                call.respond(asset)
            } catch (error: ImageGenerationException) {
                val status = if (error.badRequest) HttpStatusCode.BadRequest else HttpStatusCode.BadGateway
                call.respondError(status, error.message ?: "生图失败。")
            } catch (error: NoSuchElementException) {
                call.respondError(HttpStatusCode.NotFound, error.message ?: "Not found")
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, error.message ?: "Invalid request")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                call.respondError(HttpStatusCode.InternalServerError, error.message ?: "保存图片失败。")
            }
        }
        get("/{kind}/{id}") {
            val runId = call.parameters["run_id"].orEmpty()
            val kind = call.parameters["kind"].orEmpty()
            val id = call.parameters["id"].orEmpty()
            val bytes = service.readImage(runId, kind, id)
            if (bytes == null) {
                call.respondError(HttpStatusCode.NotFound, "Image not found")
            } else {
                call.respondBytes(bytes, ContentType.Image.PNG)
            }
        }
    }
    route("/api/web/images") {
        get("/policy") {
            call.respond(ImagePolicyDto(service.globalPolicy()))
        }
        put("/policy") {
            try {
                val request = call.receive<ImagePolicyDto>()
                call.respond(ImagePolicyDto(service.saveGlobalPolicy(request.policy)))
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, error.message ?: "配图策略无效。")
            }
        }
    }
}
