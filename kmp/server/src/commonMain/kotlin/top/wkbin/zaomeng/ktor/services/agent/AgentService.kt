package top.wkbin.zaomeng.ktor.services.agent

import kotlinx.serialization.json.JsonObject

/** 一步执行记录，用于界面展示与排查。 */
data class AgentStep(
    val index: Int,
    val tool: String = "",
    val args: JsonObject = JsonObject(emptyMap()),
    val result: String = "",
    val failed: Boolean = false,
)

data class AgentRun(
    val message: String,
    val steps: List<AgentStep>,
    /** 达到步数上限被截断，界面上提示"还没做完"。 */
    val truncated: Boolean = false,
)

/**
 * agent 循环：模型决定动作，工具在本地执行，结果回填后再问模型。
 *
 * 模型与工具都以函数注入，便于测试；任何工具异常都转成失败结果回填，不中断循环。
 */
class AgentService(
    private val model: suspend (system: String, user: String) -> String,
    private val tools: Map<String, suspend (JsonObject) -> String>,
    private val maxSteps: Int = 6,
) {
    suspend fun run(
        toolsSpec: List<AgentToolSpec>,
        userMessage: String,
        history: List<String> = emptyList(),
    ): AgentRun {
        val system = AgentProtocol.systemPrompt(toolsSpec)
        val transcript = ArrayList<String>(history)
        transcript += "用户：" + userMessage
        val steps = ArrayList<AgentStep>()
        var index = 0
        while (index < maxSteps) {
            val raw = model(system, transcript.joinToString("\n"))
            when (val action = AgentProtocol.parse(raw)) {
                is AgentAction.Final -> {
                    val message = action.message.ifBlank { "这次没有产生可执行的改动。" }
                    transcript += "助手：" + message
                    return AgentRun(message, steps)
                }
                is AgentAction.Call -> {
                    val tool = tools[action.tool]
                    val result = if (tool == null) {
                        "没有名为 " + action.tool + " 的工具。可用：" + tools.keys.joinToString("、")
                    } else {
                        runCatching { tool(action.args) }.getOrElse { error ->
                            "工具执行失败：" + (error.message ?: error::class.simpleName.orEmpty())
                        }
                    }
                    val failed = tool == null || result.startsWith("工具执行失败：")
                    steps += AgentStep(index, action.tool, action.args, result, failed)
                    transcript += "调用 " + action.tool + "(" + action.args + ") → " + result
                    index += 1
                }
            }
        }
        return AgentRun(
            message = "已经执行 " + steps.size + " 步仍未完成，先停在这里；可以让我继续。",
            steps = steps,
            truncated = true,
        )
    }
}
