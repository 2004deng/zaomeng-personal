package top.wkbin.zaomeng.data.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelCapabilityRegistryTest {
    private val senseNova = "https://token.sensenova.cn/v1"
    private val dashScope = "https://dashscope.aliyuncs.com/compatible-mode/v1"

    @Test
    fun capabilitiesExposeAllRulesFromOneRegistry() {
        val glm = modelCapabilities("openai-compatible", senseNova, "glm-5.3")
        assertEquals(
            listOf("auto", "low", "medium", "high", "xhigh", "max"),
            glm.reasoningEfforts,
        )
        assertTrue(glm.requestConstraints.thinkingRequired)
        assertTrue(glm.isReasoningModel)
        assertTrue(glm.supportsNativeJsonObject)
        assertTrue(glm.supportsStreamUsage)
        assertEquals("max_tokens", glm.defaultTokenParameter)

        val kimi = modelCapabilities("openai-compatible", senseNova, "kimi-k3")
        assertEquals(1.0, kimi.requestConstraints.fixedTemperature)
        assertFalse(kimi.requestConstraints.thinkingRequired)
        assertEquals(listOf("auto", "off"), kimi.reasoningEfforts)

        val qwen = modelCapabilities("openai-compatible", dashScope, "qwen-plus")
        assertEquals(listOf("auto", "off"), qwen.reasoningEfforts)
        assertTrue(qwen.requestConstraints.supportsEnableThinking)
        assertFalse(qwen.supportsNativeJsonObject)

        val step = modelCapabilities(
            "openai-compatible",
            "https://api.stepfun.com/v1",
            "step-3.5-flash",
        )
        assertEquals(listOf("auto", "low", "high"), step.reasoningEfforts)
        assertEquals("max_tokens", step.defaultTokenParameter)
        assertFalse(step.supportsStreamUsage)

        val deepSeek = modelCapabilities(
            "openai-compatible",
            "https://api.deepseek.com",
            "deepseek-v4-pro",
        )
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh"),
            deepSeek.reasoningEfforts,
        )
        assertTrue(deepSeek.supportsNativeJsonObject)
        assertTrue(deepSeek.supportsStreamUsage)
        assertEquals("max_tokens", deepSeek.defaultTokenParameter)

        val gpt = modelCapabilities("openai", "", "gpt-5")
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh"),
            gpt.reasoningEfforts,
        )
        assertEquals("max_completion_tokens", gpt.defaultTokenParameter)
        assertFalse(gpt.supportsNativeJsonObject)
        assertTrue(gpt.supportsStreamUsage)
    }

    @Test
    fun reasoningRequestsUseTheSameModelRules() {
        assertEquals(
            ModelReasoningRequest(ModelThinkingMode.Enabled),
            modelReasoningRequest("openai-compatible", senseNova, "glm-5.3", "off"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "none"),
            modelReasoningRequest(
                "openai-compatible",
                senseNova,
                "sensenova-6.8-flash",
                "off",
            ),
        )
        assertEquals(
            ModelReasoningRequest(thinkingMode = ModelThinkingMode.Disabled),
            modelReasoningRequest("openai-compatible", senseNova, "deepseek-v4-flash", "off"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "xhigh"),
            modelReasoningRequest("openai-compatible", senseNova, "deepseek-v4-flash", "max"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "max"),
            modelReasoningRequest("openai-compatible", senseNova, "deepseek-v4.1-flash", "max"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "high"),
            modelReasoningRequest(
                "openai-compatible",
                "https://api.stepfun.com/v1",
                "step-3.5-flash",
                "high",
            ),
        )
        assertEquals(
            ModelReasoningRequest(),
            modelReasoningRequest(
                "openai-compatible",
                "https://api.stepfun.com/v1",
                "step-3.7-flash",
                "max",
            ),
        )
        assertEquals(
            ModelReasoningRequest(enableThinking = false),
            modelReasoningRequest("openai-compatible", dashScope, "qwen-plus", "off"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "none"),
            modelReasoningRequest("openai", "", "gpt-5", "off"),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "low"),
            modelReasoningRequest(
                "openai-compatible",
                "https://api.deepseek.com",
                "deepseek-v4-pro",
                "medium",
            ),
        )
        assertEquals(
            ModelReasoningRequest(reasoningEffort = "max"),
            modelReasoningRequest(
                "openai-compatible",
                "https://api.deepseek.com",
                "deepseek-v4-pro",
                "xhigh",
            ),
        )
    }

    @Test
    fun unknownModelsKeepConservativeDefaults() {
        val unknown = modelCapabilities(
            "openai-compatible",
            "https://custom.example/v1",
            "custom-model",
        )
        assertEquals(listOf("auto"), unknown.reasoningEfforts)
        assertEquals(ModelRequestConstraints(), unknown.requestConstraints)
        assertFalse(unknown.isReasoningModel)
        assertFalse(unknown.supportsNativeJsonObject)
        assertFalse(unknown.supportsStreamUsage)
        assertEquals("max_tokens", unknown.defaultTokenParameter)
        assertEquals(
            ModelReasoningRequest(),
            modelReasoningRequest(
                "openai-compatible",
                "https://custom.example/v1",
                "custom-model",
                "high",
            ),
        )
    }
}
