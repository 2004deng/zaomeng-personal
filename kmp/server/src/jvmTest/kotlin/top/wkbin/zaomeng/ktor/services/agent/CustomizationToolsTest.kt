package top.wkbin.zaomeng.ktor.services.agent

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.ktor.services.CustomizationService
import top.wkbin.zaomeng.ktor.services.StorageService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CustomizationToolsTest {
    private fun service(): CustomizationService {
        val directory = Files.createTempDirectory("zaomeng-agent-tools-").toAbsolutePath().toString().toPath()
        return CustomizationService(StorageService(directory))
    }

    @Test
    fun `style and text rules reach the overlay`() = runBlocking {
        val service = service()
        val tools = CustomizationTools.build(service)

        tools.getValue("set_style")(buildJsonObject { put("key", "tone"); put("value", "冷峻") })
        assertEquals("冷峻", service.get().style["tone"])

        tools.getValue("set_text_rule")(
            buildJsonObject { put("pattern", "模型服务限流"); put("replacement", "稍等，正在排队") },
        )
        assertEquals("稍等，正在排队（429）", service.applyTextRules("模型服务限流（429）"))

        tools.getValue("reset_customization")(buildJsonObject {})
        assertEquals(emptyMap(), service.get().style)
        assertEquals(emptyList(), service.get().textRules)
    }

    @Test
    fun `prompt overrides must use a known path`() = runBlocking {
        val service = service()
        val tools = CustomizationTools.build(service)
        val rejected = runCatching {
            tools.getValue("set_prompt_override")(
                buildJsonObject { put("path", "../secret.yaml"); put("text", "x") },
            )
        }.exceptionOrNull()
        assertNotNull(rejected)
        assertTrue(rejected.message.orEmpty().contains("不支持覆盖"))

        tools.getValue("set_prompt_override")(
            buildJsonObject { put("path", "dialogue/turn_system.yaml"); put("text", "新的系统提示") },
        )
        assertEquals("新的系统提示", service.get().promptOverrides["dialogue/turn_system.yaml"])
    }

    @Test
    fun `agent turns a request into an overlay change`() = runBlocking {
        val service = service()
        var turn = 0
        val agent = AgentService(
            model = { _, user ->
                if (turn++ == 0) {
                    assertTrue(user.contains("改成稍等"))
                    """{"type":"call","tool":"set_text_rule","args":{"pattern":"模型服务限流","replacement":"稍等"}}"""
                } else {
                    """{"type":"final","message":"已经改成「稍等」了"}"""
                }
            },
            tools = CustomizationTools.build(service),
        )

        val run = agent.run(CustomizationTools.spec(), "把 429 的报错改成稍等")
        assertEquals("已经改成「稍等」了", run.message)
        assertEquals(1, run.steps.size)
        assertEquals("稍等（429）", service.applyTextRules("模型服务限流（429）"))
    }
}
