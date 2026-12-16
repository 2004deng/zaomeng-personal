package top.wkbin.zaomeng.ktor.services.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentServiceTest {
    private val spec = listOf(AgentToolSpec("list_runs", "列出书卷", "{}"))

    @Test
    fun `model can answer without calling tools`() = runBlocking {
        val run = AgentService(model = { _, _ -> """{"type":"final","message":"你好"}""" }, tools = emptyMap())
            .run(spec, "你好")
        assertEquals("你好", run.message)
        assertTrue(run.steps.isEmpty())
        assertFalse(run.truncated)
    }

    @Test
    fun `tool result is fed back before the final answer`() = runBlocking {
        val prompts = mutableListOf<String>()
        var turn = 0
        val run = AgentService(
            model = { _, user ->
                prompts += user
                if (turn++ == 0) """{"type":"call","tool":"list_runs","args":{}}""" else """{"type":"final","message":"共 2 卷"}"""
            },
            tools = mapOf("list_runs" to { _: JsonObject -> "书卷：A、B" }),
        ).run(spec, "有哪些书")

        assertEquals("共 2 卷", run.message)
        assertEquals(1, run.steps.size)
        assertEquals("list_runs", run.steps.single().tool)
        assertEquals("书卷：A、B", run.steps.single().result)
        assertTrue(prompts.last().contains("书卷：A、B"), "工具结果必须回填给模型")
    }

    @Test
    fun `unknown or failing tools are reported and the loop continues`() = runBlocking {
        var turn = 0
        val run = AgentService(
            model = { _, _ ->
                when (turn++) {
                    0 -> """{"type":"call","tool":"missing","args":{}}"""
                    1 -> """{"type":"call","tool":"boom","args":{}}"""
                    else -> """{"type":"final","message":"换一种做法"}"""
                }
            },
            tools = mapOf("boom" to { _: JsonObject -> error("磁盘满了") }),
        ).run(spec, "试试")

        assertEquals(2, run.steps.size)
        assertTrue(run.steps[0].failed)
        assertTrue(run.steps[0].result.contains("没有名为 missing 的工具"))
        assertTrue(run.steps[1].failed)
        assertTrue(run.steps[1].result.contains("磁盘满了"))
        assertEquals("换一种做法", run.message)
    }

    @Test
    fun `loop stops at the step limit`() = runBlocking {
        val run = AgentService(
            model = { _, _ -> """{"type":"call","tool":"list_runs","args":{}}""" },
            tools = mapOf("list_runs" to { _: JsonObject -> "ok" }),
            maxSteps = 3,
        ).run(spec, "一直调用")

        assertTrue(run.truncated)
        assertEquals(3, run.steps.size)
        assertTrue(run.message.contains("仍未完成"))
    }

    @Test
    fun `protocol tolerates fences and falls back to plain text`() {
        val fenced = "\u0060\u0060\u0060json\n{\"type\":\"final\",\"message\":\"好\"}\n\u0060\u0060\u0060"
        assertEquals(AgentAction.Final("好"), AgentProtocol.parse(fenced))

        val call = AgentProtocol.parse("""{"type":"call","tool":"list_runs","args":{"limit":5}}""")
        assertTrue(call is AgentAction.Call)
        assertEquals(JsonPrimitive(5), (call as AgentAction.Call).args["limit"])

        assertEquals(AgentAction.Final("随便说说"), AgentProtocol.parse("随便说说"))
        assertTrue(AgentProtocol.systemPrompt(spec).contains("list_runs"))
    }
}
