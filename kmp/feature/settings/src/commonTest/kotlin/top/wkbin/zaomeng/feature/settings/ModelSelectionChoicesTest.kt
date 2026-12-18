package top.wkbin.zaomeng.feature.settings

import top.wkbin.zaomeng.data.api.ModelChoice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ModelSelectionChoicesTest {
    private val presets = listOf(
        ModelChoice("sensenova-6.8-flash-lite", "日日新 6.8 Flash-Lite"),
        ModelChoice("glm-5.3", "GLM-5.2"),
    )

    @Test
    fun `manual pull replaces preset list instead of appending`() {
        val models = modelSelectionChoices(presets, listOf("model-x", "model-y"), "model-x")

        assertEquals(listOf("model-x", "model-y"), models.map { it.id })
        assertEquals(listOf("model-x", "model-y"), models.map { it.title })
    }

    @Test
    fun `pulled list keeps friendly preset titles`() {
        val models = modelSelectionChoices(presets, listOf("glm-5.3"), "")

        assertEquals(listOf("glm-5.3"), models.map { it.id })
        assertEquals(listOf("GLM-5.2"), models.map { it.title })
    }

    @Test
    fun `selected model missing from pulled list stays visible once`() {
        val models = modelSelectionChoices(presets, listOf("model-x"), "glm-5.3")

        assertEquals(listOf("glm-5.3", "model-x"), models.map { it.id })
    }

    @Test
    fun `without a pull presets and current model remain available`() {
        val models = modelSelectionChoices(presets, emptyList(), "custom-model")

        assertEquals(listOf("custom-model", "sensenova-6.8-flash-lite", "glm-5.3"), models.map { it.id })
    }

    @Test
    fun `pulled list is trimmed and deduplicated`() {
        val models = modelSelectionChoices(presets, listOf(" model-x ", "model-x", ""), "")

        assertEquals(listOf("model-x"), models.map { it.id })
    }

    @Test
    fun `non-chat preset keeps its capability flag after merging`() {
        val models = modelSelectionChoices(
            listOf(ModelChoice("sensenova-u1.6-lite", "日日新 U1.6 Lite", chatSupported = false)),
            listOf("sensenova-u1.6-lite"),
            "",
        )

        assertFalse(models.single().chatSupported)
    }
}
