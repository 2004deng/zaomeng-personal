package top.wkbin.zaomeng.ktor.utils

import top.wkbin.zaomeng.ktor.services.DialogueResponseParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Exercises the projector and final parser used together by DialogueStreamService. */
class DialogueThinkingContentTest {
    private val example = """{"speaker":"林夕","message":"示例"}"""
    private val answer = """{"speaker":"林夕","message":"真实回复"}"""
    private val allowed = listOf("林夕", "旁白")

    @Test
    fun explicitThoughtExamplesNeverReachProjectionOrFinalParse() {
        val parser = DialogueStreamParser()
        assertTrue(parser.feed("<think>格式示例：$example").isEmpty())
        assertEquals("真", parser.feed("</think>{\"speaker\":\"林夕\",\"message\":\"真").messageText())
        assertEquals("实回复", parser.feed("实回复\"}").messageText())
        assertEquals("真实回复", finalMessage(parser.fullContent()))
    }

    @Test
    fun proseBeforeImplicitThoughtEndDoesNotProjectJsonExamples() {
        val parser = DialogueStreamParser()
        val thought = "先分析格式。示例：\n$example\n"
        thought.forEach { assertTrue(parser.feed(it.toString()).isEmpty()) }
        "</think>".forEach { assertTrue(parser.feed(it.toString()).isEmpty()) }
        assertEquals("真", parser.feed("{\"speaker\":\"林夕\",\"message\":\"真").messageText())
        parser.feed("实回复\"}")
        assertEquals("真实回复", finalMessage(parser.fullContent()))
    }

    @Test
    fun everyChunkBoundaryFiltersThoughtExamplesAndKeepsAnswer() {
        listOf("<think>格式示例：$example</think>", "格式示例：$example</think>").forEach { prefix ->
            val text = prefix + answer
            for (split in 0..text.length) {
                val parser = DialogueStreamParser()
                val events = parser.feed(text.take(split)) + parser.feed(text.drop(split))
                assertEquals("真实回复", events.messageText(), "split=$split prefix=$prefix")
                assertEquals("真实回复", finalMessage(parser.fullContent()))
            }
            val parser = DialogueStreamParser()
            val events = text.flatMap { parser.feed(it.toString()) }
            assertEquals("真实回复", events.messageText())
        }
    }

    @Test
    fun ordinaryNdjsonArraysAndResponseWrappersKeepFirstMessageIncrementImmediate() {
        listOf("", "[", "{\"responses\":[").forEach { prefix ->
            val parser = DialogueStreamParser()
            assertEquals("你", parser.feed(prefix + "{\"speaker\":\"林夕\",\"message\":\"你").messageText())
            assertEquals("好", parser.feed("好").messageText())
        }
        val parser = DialogueStreamParser()
        val events = parser.feed(answer + "\n{\"speaker\":\"旁白\",\"message\":\"风起")
        assertEquals("真实回复风起", events.messageText())
        assertEquals(listOf(0, 1), events.map { it.index }.distinct())
    }

    @Test
    fun literalThoughtTagsInsideMessageSurviveTokenBoundaries() {
        val content = """{"speaker":"林夕","message":"标签 <think>保留</think> 与 \"引号\" 和 \\路径"}"""
        val expected = "标签 <think>保留</think> 与 \"引号\" 和 \\路径"
        val parser = DialogueStreamParser()
        val events = content.flatMap { parser.feed(it.toString()) }
        assertEquals(expected, events.messageText())
        assertEquals(expected, finalMessage(content))
    }

    @Test
    fun onlyTagsOutsideJsonStringsDelimitAnImplicitThoughtPrefix() {
        val prefix = "思考示例：{\"speaker\":\"林夕\",\"message\":\"字面 </think> 标签\"}\n"
        val parser = DialogueStreamParser()
        assertTrue(parser.feed(prefix).isEmpty())
        assertEquals("真实回复", parser.feed("</think>$answer").messageText())
        assertEquals("真实回复", finalMessage(parser.fullContent()))
    }

    @Test
    fun unterminatedThoughtAndUnmarkedProseCannotCommitJsonExamples() {
        listOf("<think>$example", "格式示例：\n$example").forEach { content ->
            assertTrue(DialogueStreamParser().feed(content).isEmpty())
            assertFailsWith<IllegalArgumentException> { finalMessage(content) }
        }
    }

    @Test
    fun lateUnmarkedThoughtEndAbortsAnAlreadyVisibleAmbiguousStream() {
        // This prefix is byte-for-byte identical to an ordinary answer. It cannot be
        // classified before the closing marker without delaying every clean reply.
        val parser = DialogueStreamParser()
        assertEquals("示例", parser.feed(example).messageText())
        assertTrue(parser.feed("</thi").isEmpty())
        assertFailsWith<IllegalArgumentException> { parser.feed("nk>$answer") }
        assertEquals("真实回复", finalMessage(parser.fullContent()))
    }

    @Test
    fun finalParseDropsImplicitPrefixEvenWhenItStartsAsValidDialogueJson() {
        assertEquals("真实回复", finalMessage("$example</think>$answer"))
        assertEquals("真实回复", DialogueStreamParser().feed("$example</think>$answer").messageText())
    }

    @Test
    fun thoughtFilteringRetainsLegacyReplyFormatsAndFences() {
        listOf(answer, "[$answer]", "{\"responses\":[$answer]}").forEach { body ->
            listOf("<think>$example</think>", "格式示例：$example</think>").forEach { prefix ->
                val parser = DialogueStreamParser()
                val events = (prefix + body).flatMap { parser.feed(it.toString()) }
                assertEquals("真实回复", events.messageText())
                assertEquals("真实回复", finalMessage(parser.fullContent()))
            }
        }
        val parser = DialogueStreamParser()
        assertTrue(parser.feed("\uFEFF```json\n").isEmpty())
        assertEquals("真", parser.feed("{\"speaker\":\"林夕\",\"message\":\"真").messageText())
        parser.feed("实回复\"}\n```")
        assertEquals("真实回复", finalMessage(parser.fullContent()))
    }

    @Test
    fun resetClearsThoughtBoundaryAndEmittedOffsets() {
        val parser = DialogueStreamParser()
        assertEquals("真实回复", parser.feed("思考$example</think>$answer").messageText())
        parser.reset()
        assertEquals("真实回复", parser.feed(answer).messageText())
    }

    private fun finalMessage(content: String): String =
        DialogueResponseParser.parse(content, allowedSpeakers = allowed).single().message

    private fun List<StreamEvent>.messageText(): String =
        filter { it.field == "message" }.joinToString("") { it.text }
}
