package top.wkbin.zaomeng.ktor.services

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.CustomizationDto
import top.wkbin.zaomeng.data.api.TextRuleDto
import top.wkbin.zaomeng.platform.PromptSource

class CustomizationServiceTest {
    private fun service(): CustomizationService = serviceIn(newDirectory())

    private fun serviceIn(directory: okio.Path): CustomizationService =
        CustomizationService(StorageService(directory))

    private fun newDirectory(): okio.Path =
        Files.createTempDirectory("zaomeng-customization-").toAbsolutePath().toString().toPath()

    @Test
    fun `overrides survive a save and reload`() {
        val directory = newDirectory()
        val service = serviceIn(directory)
        val saved = service.save(
            CustomizationDto(
                style = mapOf("tone" to "冷峻"),
                promptOverrides = mapOf("dialogue/turn_system.yaml" to "更冷峻的旁白"),
                textRules = listOf(TextRuleDto("模型服务限流", "稍等，正在排队")),
            ),
        )
        assertNotEquals("", saved.updatedAt)
        val reloaded = serviceIn(directory)
        assertEquals("冷峻", reloaded.get().style["tone"])
        assertEquals("更冷峻的旁白", reloaded.promptOverride("dialogue/turn_system.yaml"))
        assertEquals("稍等，正在排队（429）", reloaded.applyTextRules("模型服务限流（429）"))
    }

    @Test
    fun `unsafe or oversized entries are dropped`() {
        val service = service()
        val saved = service.save(
            CustomizationDto(
                style = mapOf("" to "x", "tone" to "y".repeat(600)),
                promptOverrides = mapOf("../secret.yaml" to "x", "/abs.yaml" to "y", "ok.yaml" to "z"),
                textRules = listOf(TextRuleDto("", "x"), TextRuleDto("p", "r")),
            ),
        )
        assertEquals(emptyMap(), saved.style)
        assertEquals(setOf("ok.yaml"), saved.promptOverrides.keys)
        assertEquals(1, saved.textRules.size)
    }

    @Test
    fun `prompt source prefers overrides and falls back to the bundled prompt`() {
        val service = service()
        val base = object : PromptSource {
            override fun read(relativePath: String): Pair<String, Long>? = "内置" to 1L
            override fun lastModified(relativePath: String): Long? = 1L
        }
        val source = OverridingPromptSource(base, service)

        assertEquals("内置", source.read("dialogue/turn_system.yaml")?.first)

        service.save(CustomizationDto(promptOverrides = mapOf("dialogue/turn_system.yaml" to "覆盖后")))
        assertEquals("覆盖后", source.read("dialogue/turn_system.yaml")?.first)
        assertEquals("内置", source.read("dialogue/missing.yaml")?.first)

        service.save(CustomizationDto())
        assertEquals("内置", source.read("dialogue/turn_system.yaml")?.first)
    }
}
