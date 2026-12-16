package top.wkbin.zaomeng.data.api

import kotlinx.serialization.Serializable

/** 用户在对话窗口里对造梦说的一句话。 */
@Serializable
data class AgentRunRequest(
    val message: String = "",
)

@Serializable
data class AgentStepDto(
    val tool: String = "",
    val args: String = "",
    val result: String = "",
    val failed: Boolean = false,
)

@Serializable
data class AgentRunDto(
    val message: String = "",
    val steps: List<AgentStepDto> = emptyList(),
    val truncated: Boolean = false,
)
