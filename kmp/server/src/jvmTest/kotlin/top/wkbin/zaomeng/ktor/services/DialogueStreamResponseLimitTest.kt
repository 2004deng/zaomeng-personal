package top.wkbin.zaomeng.ktor.services

import top.wkbin.zaomeng.ktor.utils.DialogueStreamParser
import top.wkbin.zaomeng.ktor.utils.StreamEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DialogueStreamResponseLimitTest {
    @Test
    fun `counts accepted response indices rather than fields or chunks`() {
        val limiter = DialogueStreamResponseLimit(2)
        val visible = limiter.filter(
            listOf(
                event(0, "林晚", "message", "你来了。"),
                event(0, "林晚", "inner_thought", "终于等到你。"),
                event(1, "沈照", "message", "我在。"),
                event(1, "沈照", "inner_thought", "先观察。"),
                event(2, "李斌", "message", "不应超出上限。"),
            ),
        )

        assertEquals(listOf(0, 0, 1, 1), visible.map(StreamEvent::index))
        assertEquals(listOf("message", "inner_thought", "message", "inner_thought"), visible.map(StreamEvent::field))
    }

    @Test
    fun `forbidden and unknown speakers do not consume cap before filtering`() {
        val limiter = DialogueStreamResponseLimit(2)
        val visible = filterDialogueStreamEvents(
            events = listOf(
                event(0, "未知", "message", "丢弃"),
                event(1, "李斌", "message", "禁止"),
                event(2, "林晚", "message", "保留一"),
                event(3, "沈照", "message", "保留二"),
                event(4, "旁白", "message", "超出"),
            ),
            allowedSpeakers = listOf("林晚", "沈照", "旁白", "李斌"),
            forbiddenSpeakers = listOf("李斌"),
        ).let(limiter::filter)

        assertEquals(listOf("林晚", "沈照"), visible.map(StreamEvent::speaker))
        assertEquals(listOf(2, 3), visible.map(StreamEvent::index))
    }

    @Test
    fun `canonical consecutive speakers share one response slot`() {
        val limiter = DialogueStreamResponseLimit(2)
        val visible = filterDialogueStreamEvents(
            events = listOf(
                event(0, "林晚", "message", "第一段"),
                event(1, "林 晚", "message", "重复备选"),
                event(2, "沈照", "message", "接话"),
                event(3, "李斌", "message", "超出"),
            ),
            allowedSpeakers = listOf("林晚", "沈照", "李斌"),
            forbiddenSpeakers = emptyList(),
        ).let(limiter::filter)

        assertEquals(listOf("林晚", "沈照"), visible.map(StreamEvent::speaker))
        assertEquals(listOf(0, 2), visible.map(StreamEvent::index))
    }

    @Test
    fun `accepted index remains open for later deltas after cap is reached`() {
        val limiter = DialogueStreamResponseLimit(1)
        val first = limiter.filter(listOf(event(0, "林晚", "message", "先")))
        val later = limiter.filter(
            listOf(
                event(0, "林晚", "message", "后"),
                event(0, "林晚", "inner_thought", "心声"),
                event(1, "沈照", "message", "拒绝"),
            ),
        )

        assertEquals(listOf("先"), first.map(StreamEvent::text))
        assertEquals(listOf("后", "心声"), later.map(StreamEvent::text))
    }

    @Test
    fun `real parser chunks match final capped responses after all filters`() {
        val lines = listOf(
            """{"speaker":"未知","message":"丢弃"}""",
            """{"speaker":"受 控","message":"禁止"}""",
            """{"speaker":"沈照","message":"  ","inner_thought":"空白不占位"}""",
            """{"speaker":"林晚","message":"  第一 条\n正文  ","inner_thought":"  保留 内心  "}""",
            """{"speaker":"【林 晚】","message":"重复备选"}""",
            """{"speaker":"【旁白】","message":"  风 过庭院。  ","inner_thought":"场景没有内心"}""",
            """{"speaker":"沈照","message":"最后一条的后续分块也保留","inner_thought":"最后的内心"}""",
            """{"speaker":"李斌","message":"超过三条"}""",
        )
        val formats = listOf(
            lines.joinToString("\n"),
            lines.joinToString(",", "[", "]"),
            lines.joinToString(",", "{\"responses\":[", "]}"),
        )
        val allowed = listOf("林晚", "沈照", "李斌", "受控", "旁白")
        formats.forEach { output ->
            listOf(1, 9, output.length).forEach { chunkSize ->
                val parser = DialogueStreamParser(chunkSize = 3)
                val limiter = DialogueStreamResponseLimit(3)
                val events = output.chunked(chunkSize).flatMap { chunk ->
                    filterDialogueStreamEvents(parser.feed(chunk), allowed, listOf("受控"))
                        .let(limiter::filter)
                }
                val final = DialogueResponseParser.parse(output, allowed, listOf("受控"), responseLimit = 3)
                val byResponse = events.groupBy(StreamEvent::index).values.toList()
                assertEquals(listOf(3, 5, 6), events.map(StreamEvent::index).distinct())
                assertEquals(final.map { it.speaker }, byResponse.map { it.first().speaker })
                assertEquals(final.map { it.message }, byResponse.map { fields ->
                    fields.filter { it.field == "message" }.joinToString("") { it.text }
                })
                assertEquals(final.map { it.innerThought.orEmpty() }, byResponse.map { fields ->
                    fields.filter { it.field == "inner_thought" }.joinToString("") { it.text }
                })
                assertEquals("scene", byResponse[1].first().role)
            }
        }
    }

    @Test
    fun `blank partial reply waits for text then keeps all later accepted fields`() {
        val parser = DialogueStreamParser(chunkSize = 2)
        val limiter = DialogueStreamResponseLimit(1)
        fun feed(chunk: String) = filterDialogueStreamEvents(
            parser.feed(chunk), listOf("林晚", "沈照"), emptyList(),
        ).let(limiter::filter)

        assertEquals(emptyList(), feed("{\"speaker\":\"林晚\",\"message\":\"  "))
        val first = feed("你")
        assertEquals("你", first.joinToString("") { it.text }, "首个可见正文不等待 JSON 闭合")
        assertEquals(emptyList(), feed(" "), "可能的尾随空白暂留，不能提前发到 UI")
        val middle = feed("好")
        assertEquals(" 好", middle.joinToString("") { it.text }, "跨块词间空白与新正文一起立即投影")
        assertEquals(emptyList(), feed("  "), "闭合前的尾随空白不投影")
        val later = feed("\",\"inner_thought\":\"  保留 内心  \"}\n{\"speaker\":\"沈照\",\"message\":\"超出\"}")
        assertEquals(listOf(0), later.map(StreamEvent::index).distinct())
        assertEquals("", later.filter { it.field == "message" }.joinToString("") { it.text })
        assertEquals("保留 内心", later.filter { it.field == "inner_thought" }.joinToString("") { it.text })
        val final = DialogueResponseParser.parse(parser.fullContent(), listOf("林晚", "沈照"), responseLimit = 1).single()
        val visible = first + middle + later
        assertEquals(final.message, visible.filter { it.field == "message" }.joinToString("") { it.text })
        assertEquals(final.innerThought, visible.filter { it.field == "inner_thought" }.joinToString("") { it.text })
    }

    @Test
    fun `response limit helper defaults invalid hints to two`() {
        assertEquals(2, dialogueResponseLimit(emptyMap()))
        assertEquals(2, dialogueResponseLimit(mapOf("host_action" to mapOf("response_limit_hint" to 0))))
        assertEquals(3, dialogueResponseLimit(mapOf("host_action" to mapOf("response_limit_hint" to 3))))
    }

    @Test
    fun `non positive limiter is rejected`() {
        assertFailsWith<IllegalArgumentException> { DialogueStreamResponseLimit(0) }
        assertFailsWith<IllegalArgumentException> { DialogueStreamResponseLimit(-1) }
    }

    private fun event(index: Int, speaker: String, field: String, text: String) = StreamEvent(
        index = index,
        speaker = speaker,
        role = "assistant",
        field = field,
        text = text,
    )
}
