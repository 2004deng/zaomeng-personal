package top.wkbin.zaomeng.ktor.utils

import top.wkbin.zaomeng.ktor.services.DialogueResponseParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialogueStreamIncrementalTest {
    @Test
    fun supportsEveryFieldOrderAndEscapeBoundary() {
        val speaker = """"speaker":"A""""
        val message = """"message":"  \u4f60\u597d \"引号\" \\path\nnext  """"
        val thought = """"inner_thought":"  想一想  """"
        val orders = listOf(
            listOf(speaker, message, thought), listOf(speaker, thought, message),
            listOf(message, speaker, thought), listOf(message, thought, speaker),
            listOf(thought, speaker, message), listOf(thought, message, speaker),
        )
        for (fields in orders) {
            val raw = "{" + fields.joinToString(",") + "}"
            val expected = DialogueResponseParser.parse(raw, allowedSpeakers = listOf("A")).single()
            for (split in 0..raw.length) {
                val parser = DialogueStreamParser(chunkSize = 3)
                val events = parser.feed(raw.take(split)) + parser.feed(raw.drop(split))
                assertEquals(expected.message, events.text("message"), "split=" + split)
                assertEquals(expected.innerThought, events.text("inner_thought"), "split=" + split)
                assertEquals(raw, parser.fullContent())
            }
            val parser = DialogueStreamParser(chunkSize = 3)
            val events = raw.flatMap { parser.feed(it.toString()) }
            assertEquals(expected.message, events.text("message"))
            assertEquals(expected.innerThought, events.text("inner_thought"))
        }
    }

    @Test
    fun preservesManyCompletedObjectsWithoutReplayingTheirPrefixes() {
        val raw = (0 until 250).joinToString("\n") { index ->
            val speaker = if (index % 2 == 0) "A" else "B"
            "{\"speaker\":\"" + speaker + "\",\"message\":\"消息" + index +
                " {[]}\",\"metadata\":{\"note\":\"忽略\"}}"
        }
        val parser = DialogueStreamParser(chunkSize = 7)
        val events = raw.flatMap { parser.feed(it.toString()) }
        assertEquals((0 until 250).toList(), events.map(StreamEvent::index).distinct())
        events.groupBy(StreamEvent::index).forEach { (index, messages) ->
            assertEquals("消息" + index + " {[]}", messages.text("message"))
        }
        assertTrue(parser.feed("").isEmpty())
        assertEquals(raw, parser.fullContent())
    }

    @Test
    fun supportsNestedThoughtAndSplitMarkdownFences() {
        val body = """{"speaker":"A","message":"真实内容","inner_thought":"保留"}"""
        val raw = "<think>outer<think>inner</think>hidden</think>" +
            "\uFEFF```NDJSON\n" + body + "\n```"
        val parser = DialogueStreamParser()
        val events = raw.flatMap { parser.feed(it.toString()) }
        assertEquals("真实内容", events.text("message"))
        assertEquals("保留", events.text("inner_thought"))
        assertEquals("真实内容", DialogueResponseParser.parse(raw, allowedSpeakers = listOf("A")).single().message)
    }

    @Test
    fun keepsWhitespacePendingUntilItBecomesInternalToTheMessage() {
        val parser = DialogueStreamParser()
        assertEquals("开头", parser.feed("{\"speaker\":\"A\",\"message\":\"  开头").text("message"))
        assertTrue(parser.feed(" \n\t").isEmpty())
        assertEquals(" \n\t结尾", parser.feed("结尾  \"}").text("message"))
    }

    @Test
    fun resetAllowsReuseAfterAnAmbiguousThoughtBoundary() {
        val raw = """{"speaker":"A","message":"回答"}"""
        val parser = DialogueStreamParser()
        parser.feed(raw)
        kotlin.test.assertFailsWith<IllegalArgumentException> { parser.feed("</think>") }
        parser.reset()
        assertEquals("回答", parser.feed(raw).text("message"))
        assertEquals(raw, parser.fullContent())
    }

    private fun List<StreamEvent>.text(field: String): String =
        filter { it.field == field }.joinToString("") { it.text }
}
