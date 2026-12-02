package top.wkbin.zaomeng.feature.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModelReasoningCapabilitiesTest {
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
            listOf("auto", "low", "medium", "high"),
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
                "sensenova-6.8-flash-lite",
                "deepseek-v4-flash",
                "deepseek-flash",
                "deepseek-v4.1-flash",
                "deepseek-v4-pro",
                "glm-5.2",
                "kimi-k3",
            ),
            catalog.models.map { it.id },
        )
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh", "max"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "glm-5.2"),
        )
        assertEquals(
            listOf("auto", "off", "low", "medium", "high", "xhigh", "max"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "deepseek-v4.1-flash"),
        )
        assertEquals(
            listOf("auto", "off"),
            modelReasoningEfforts(catalog.provider, catalog.baseUrl, "kimi-k3"),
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
