package top.wkbin.zaomeng.ktor.services.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 一个可供 agent 调用的能力。 */
data class AgentToolSpec(
    val name: String,
    val description: String,
    /** 参数示例，写进系统提示让模型照着填。 */
    val argsHint: String = "{}",
)

/** 模型每一步给出的动作。 */
sealed interface AgentAction {
    /** 调用某个工具；[args] 原样传给工具。 */
    data class Call(val tool: String, val args: JsonObject) : AgentAction

    /** 直接回复用户，结束本轮。 */
    data class Final(val message: String) : AgentAction
}

/**
 * agent 的极简协议：模型每步只输出一个 JSON 对象。
 *
 * 不用原生 tool calling，是因为对话主链路是 NDJSON 流式，混入工具调用会打乱增量展示；
 * 这里单独走一次非流式请求，解析失败时按"直接回复"处理，避免把解析错误弹给用户。
 */
object AgentProtocol {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun systemPrompt(tools: List<AgentToolSpec>): String = buildString {
        appendLine("你在造梦里替用户操作这个应用。每一步只输出一个 JSON 对象，不要输出解释或代码围栏。")
        appendLine("要调用工具时输出：{\"type\":\"call\",\"tool\":\"工具名\",\"args\":{...}}")
        appendLine("可以直接回答用户时输出：{\"type\":\"final\",\"message\":\"给用户看的中文说明\"}")
        appendLine("一次只调用一个工具；拿到结果后再决定下一步。不要编造工具不存在的能力。")
        appendLine("可用工具：")
        tools.forEach { tool ->
            appendLine("- " + tool.name + "：" + tool.description + "；参数示例 " + tool.argsHint)
        }
    }

    fun parse(raw: String): AgentAction {
        val body = raw.trim().removePrefix("\u0060\u0060\u0060json").removePrefix("\u0060\u0060\u0060").removeSuffix("\u0060\u0060\u0060").trim()
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        if (start < 0 || end <= start) return AgentAction.Final(raw.trim())
        val element = runCatching { json.parseToJsonElement(body.substring(start, end + 1)) }.getOrNull()
            ?: return AgentAction.Final(raw.trim())
        val obj = element as? JsonObject ?: return AgentAction.Final(raw.trim())
        return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "call" -> {
                val tool = obj["tool"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (tool.isBlank()) {
                    AgentAction.Final(raw.trim())
                } else {
                    AgentAction.Call(tool, obj["args"] as? JsonObject ?: JsonObject(emptyMap()))
                }
            }
            "final" -> AgentAction.Final(obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty().trim())
            else -> AgentAction.Final(raw.trim())
        }
    }
}
