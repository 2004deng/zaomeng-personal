package top.wkbin.zaomeng.data.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModelRequestConstraintsTest {
    @Test
    fun qwenThinkingToggleRequiresAKnownHybridModelAtTheActualDashScopeHost() {
        val base = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        listOf("qwen-plus", "qwen-plus-latest", "qwen-plus-2025-04-28", "qwen-flash", "qwen-flash-2025-07-28").forEach {
            assertTrue(modelRequestConstraints(base, it).supportsEnableThinking)
        }
        listOf("qwen-max", "qwen-turbo", "qwen-plus-2025-01-25", "qwen3-235b-a22b-thinking-2507").forEach {
            assertEquals(false, modelRequestConstraints(base, it).supportsEnableThinking)
        }
        listOf(
            "https://other.example/v1",
            "https://dashscope.aliyuncs.com.evil.example/v1",
            "https://evil.example/dashscope.aliyuncs.com/v1",
        ).forEach {
            assertEquals(false, modelRequestConstraints(it, "qwen-plus").supportsEnableThinking)
        }
    }

    @Test
    fun constraintsRecognizeOnlyTheActualProviderHostAndExactModel() {
        listOf("https://token.sensenova.cn/v1", " HTTPS://TOKEN.SENSENOVA.CN:443/v1/chat/completions/ ").forEach {
            assertEquals(1.0, modelRequestConstraints(it, " KIMI-K3 ").fixedTemperature)
            assertTrue(modelRequestConstraints(it, "glm-5.3").thinkingRequired)
            assertEquals(ModelRequestConstraints(), modelRequestConstraints(it, "kimi-k3-other"))
            assertEquals(ModelRequestConstraints(), modelRequestConstraints(it, "glm-5.2"))
        }
        listOf(
            "https://another.example/v1",
            "https://token.sensenova.cn.evil.example/v1",
            "https://evil.example/token.sensenova.cn/v1",
            "https://evil.example/?host=token.sensenova.cn",
            "https://token.sensenova.cn@evil.example/v1",
        ).forEach {
            assertEquals(ModelRequestConstraints(), modelRequestConstraints(it, "kimi-k3"))
            assertEquals(ModelRequestConstraints(), modelRequestConstraints(it, "glm-5.3"))
        }
    }
}
