package top.wkbin.zaomeng.ktor.routes

import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import top.wkbin.zaomeng.data.api.AgentRunDto
import top.wkbin.zaomeng.data.api.AgentRunRequest
import top.wkbin.zaomeng.data.api.AgentStepDto
import top.wkbin.zaomeng.ktor.services.agent.AgentService
import top.wkbin.zaomeng.ktor.services.agent.CustomizationTools

/** 造梦内的定制对话：一句话 → 若干次工具调用 → 结论。 */
fun Route.agentRoutes(service: AgentService) {
    post("/api/web/agent/run") {
        val request = call.receive<AgentRunRequest>()
        require(request.message.isNotBlank()) { "请输入要对造梦做的改动。" }
        val run = service.run(CustomizationTools.spec(), request.message)
        call.respond(
            AgentRunDto(
                message = run.message,
                steps = run.steps.map {
                    AgentStepDto(tool = it.tool, args = it.args.toString(), result = it.result, failed = it.failed)
                },
                truncated = run.truncated,
            ),
        )
    }
}
