package top.wkbin.zaomeng.data.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModelRequestConstraintsTest {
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
