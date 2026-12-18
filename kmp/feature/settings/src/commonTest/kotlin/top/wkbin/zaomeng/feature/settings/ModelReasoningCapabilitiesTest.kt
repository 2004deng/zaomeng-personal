package top.wkbin.zaomeng.feature.settings

import top.wkbin.zaomeng.data.api.modelCatalogs
import top.wkbin.zaomeng.data.api.modelReasoningEfforts
import top.wkbin.zaomeng.data.api.normalizedReasoningEffort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelReasoningCapabilitiesTest {
    @Test
    fun displayedControlsMatchTheImplementedProviderParameters() {
        val dashscope = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        assertEquals(listOf("auto", "off"), modelReasoningEfforts("openai-compatible", dashscope, "qwen-plus"))
        assertEquals(listOf("auto"), modelReasoningEfforts("openai-compatible", dashscope, "qwen-max"))
        assertEquals(listOf("auto"), modelReasoningEfforts("openai-compatible", dashscope, "qwen-turbo"))
        assertEquals(listOf("auto"), modelReasoningEfforts("openai-compatible", "https://proxy.example/dashscope.aliyuncs.com", "qwen-plus"))
        assertEquals(listOf("auto", "low", "high"), modelReasoningEfforts("openai-compatible", "https://api.stepfun.com/v1", "step-3.5-flash"))
    }

    @Test
    fun capabilitiesAreModelSpecific() {
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh"),
            modelReasoningEfforts("openai-compatible", "https://api.deepseek.com", "deepseek-v4-pro"),
        )
        assertEquals(
            listOf("auto", "low", "medium", "high"),
            modelReasoningEfforts("openai", "", "o3-mini"),
        )
        assertEquals(
            listOf("auto", "off"),
            modelReasoningEfforts(
                "openai-compatible",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-plus",
            ),
        )
        assertEquals(
            listOf("auto", "low", "high"),
            modelReasoningEfforts(
                "openai-compatible",
                "https://api.stepfun.com/v1",
                "step-3.5-flash",
            ),
        )
        assertEquals(
            listOf("auto", "low", "high"),
            modelReasoningEfforts(
                "openai-compatible",
                "https://api.stepfun.com/v1",
                "step-3.5-flash-2603",
            ),
        )
        assertEquals(
            listOf("auto"),
            modelReasoningEfforts("openai", "", "gpt-4.1"),
        )
    }

    @Test
    fun stepFunIsAvailableAsBuiltInCatalog() {
        val catalog = modelCatalogs.first { it.id == "stepfun" }

        assertEquals("阶跃星辰", catalog.title)
        assertEquals("openai-compatible", catalog.provider)
        assertEquals("https://api.stepfun.com/v1", catalog.baseUrl)
        assertEquals(
            listOf("step-3.7-flash", "step-3.5-flash"),
            catalog.models.map { it.id },
        )
    }

    @Test
    fun senseNovaIsAvailableAsBuiltInCatalogWithMatchingReasoningLevels() {
        val catalog = modelCatalogs.first { it.id == "sensenova" }

        assertEquals("商汤日日新", catalog.title)
        assertEquals("openai-compatible", catalog.provider)
        assertEquals("https://token.sensenova.cn/v1", catalog.baseUrl)
        assertEquals(
            listOf(
                "deepseek-flash",
                "glm-5.3",
                "kimi-k3",
                "sensenova-6.8-flash",
                "sensenova-6.8-flash-lite",
                "sensenova-u1.6-lite",
            ),
            catalog.models.map { it.id },
        )
        assertFalse(catalog.models.first { it.id == "sensenova-u1.6-lite" }.chatSupported)
        assertEquals(
            listOf("auto", "low", "medium", "high", "xhigh", "max"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "glm-5.3"),
        )
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh", "max"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "deepseek-v4.1-flash"),
        )
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "sensenova-6.8-flash"),
        )
        assertEquals(
            listOf("auto", "off"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "kimi-k3"),
        )
    }

    @Test
    fun requiredThinkingOnlyRemovesOffForExactSenseNovaModel() {
        listOf(
            "https://token.sensenova.cn/v1" to "glm-5.2",
            "https://token.sensenova.cn.evil.example/v1" to "glm-5.3",
            "https://example.com/token.sensenova.cn/v1" to "glm-5.3",
        ).forEach { (baseUrl, model) ->
            assertTrue("off" in modelReasoningEfforts("openai-compatible", baseUrl, model))
            assertEquals("off", normalizedReasoningEffort("openai-compatible", baseUrl, model, "off"))
        }
        assertEquals(
            "auto",
            normalizedReasoningEffort("openai-compatible", "https://token.sensenova.cn/v1", "glm-5.3", "off"),
        )
    }

    @Test
    fun unsupportedReasoningValueFallsBackToModelDefault() {
        assertEquals(
            "auto",
            normalizedReasoningEffort(
                "openai-compatible",
                "https://api.stepfun.com/v1",
                "step-3.7-flash",
                "off",
            ),
        )
        assertEquals(
            "off",
            normalizedReasoningEffort(
                "openai-compatible",
                "https://api.deepseek.com",
                "deepseek-v4-pro",
                "unsupported",
            ),
        )
    }
}
