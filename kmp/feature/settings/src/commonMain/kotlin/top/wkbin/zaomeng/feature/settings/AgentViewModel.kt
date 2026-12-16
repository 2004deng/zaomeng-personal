package top.wkbin.zaomeng.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import top.wkbin.zaomeng.data.AgentRepository
import top.wkbin.zaomeng.data.api.AgentStepDto

/** 一条对话消息；agent 的回复附带它做过的改动。 */
data class AgentMessage(
    val role: String,
    val text: String,
    val steps: List<AgentStepDto> = emptyList(),
    val truncated: Boolean = false,
)

data class AgentUiState(
    val messages: List<AgentMessage> = emptyList(),
    val input: String = "",
    val running: Boolean = false,
    val error: String = "",
)

private const val AGENT_TIMEOUT_MS = 120_000L

class AgentViewModel(private val agent: AgentRepository) : ViewModel() {
    private val mutableState = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = mutableState.asStateFlow()

    fun updateInput(value: String) {
        mutableState.update { it.copy(input = value) }
    }

    fun send() {
        val message = state.value.input.trim()
        if (message.isEmpty() || state.value.running) return
        mutableState.update {
            it.copy(
                input = "",
                running = true,
                error = "",
                messages = it.messages + AgentMessage("user", message),
            )
        }
        viewModelScope.launch {
            try {
                // 模型与工具链最多两分钟；卡住时不要无限禁用输入框。
                val run = withTimeout(AGENT_TIMEOUT_MS) { agent.run(message) }
                mutableState.update {
                    it.copy(
                        running = false,
                        messages = it.messages + AgentMessage("agent", run.message, run.steps, run.truncated),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update {
                    it.copy(running = false, error = error.message ?: "这次没有改动成功，可以重说一遍。")
                }
            }
        }
    }
}
