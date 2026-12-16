package top.wkbin.zaomeng.ktor.services.agent

import top.wkbin.zaomeng.ktor.services.LlmClient
import top.wkbin.zaomeng.ktor.services.LlmRequestContext

/** 用当前模型档案跑一次非流式请求，供 agent 决定下一步。 */
class AgentRunner(private val llm: LlmClient) {
    suspend fun complete(system: String, user: String): String =
        llm.chatCompletion(
            messages = listOf(
                LlmClient.ChatMessage(role = "system", content = system),
                LlmClient.ChatMessage(role = "user", content = user),
            ),
            temperature = 0.2,
            maxTokens = 1_536,
            context = LlmRequestContext(task = "customization.agent"),
        ).choices.firstOrNull()?.message?.content?.trim().orEmpty()
}
