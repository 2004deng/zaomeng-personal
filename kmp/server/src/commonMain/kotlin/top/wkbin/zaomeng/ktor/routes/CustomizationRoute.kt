package top.wkbin.zaomeng.ktor.routes

import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import top.wkbin.zaomeng.data.api.CustomizationDto
import top.wkbin.zaomeng.ktor.services.CustomizationService

/** 用户定制覆盖层：提示词、风格与文案规则。 */
fun Route.customizationRoutes(service: CustomizationService) {
    get("/api/web/customization") {
        call.respond(service.get())
    }
    put("/api/web/customization") {
        val request = call.receive<CustomizationDto>()
        call.respond(service.save(request))
    }
}
