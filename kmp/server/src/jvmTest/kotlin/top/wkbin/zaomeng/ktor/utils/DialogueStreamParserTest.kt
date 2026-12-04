package top.wkbin.zaomeng.ktor.utils

import top.wkbin.zaomeng.ktor.services.DialogueResponseParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogueStreamParserTest {
    @Test
    fun projectsPartialMessageWithoutWaitingForCompleteJson() {
        val parser = DialogueStreamParser(chunkSize = 24)

        val first = parser.feed("[{\"speaker\":\"林夕\",\"message\":\"你")
        val second = parser.feed("好")

        assertEquals("你", first.joinToString("") { it.text })
        assertEquals("好", second.joinToString("") { it.text })
    }

    @Test
    fun preservesWhitespaceAndNewlinesAcrossDeltas() {
        val parser = DialogueStreamParser(chunkSize = 24)
        val events = buildList {
            addAll(parser.feed("[{\"speaker\":\"林夕\",\"message\":\"hello"))
            addAll(parser.feed(" "))
            addAll(parser.feed("world\\nnext\"}]"))
        }

        assertEquals("hello world\nnext", events.joinToString("") { it.text })
        assertTrue(events.all { it.kind == "delta" })
    }

    @Test
    fun projectsNdjsonBeforeCurrentLineIsClosed() {
        val parser = DialogueStreamParser(chunkSize = 24)

        val first = parser.feed("{\"speaker\":\"林夕\",\"message\":\"你")
        val second = parser.feed("好\"}\n{\"speaker\":\"旁白\",\"message\":\"风")

        assertEquals("你", first.joinToString("") { it.text })
        assertEquals("好风", second.joinToString("") { it.text })
        assertEquals(listOf(0, 1), second.map { it.index }.distinct())
    }

    @Test
    fun capsInnerThoughtAtFiftyUtf16CodeUnitsDuringStreaming() {
        val parser = DialogueStreamParser(chunkSize = 24)
        val thought = "一".repeat(51)

        val events = parser.feed(
            "{\"speaker\":\"林夕\",\"message\":\"好\",\"inner_thought\":\"$thought\"}",
        )

        val thoughtEvents = events.filter { it.field == "inner_thought" }
        assertEquals(50, thoughtEvents.joinToString("") { it.text }.length)
    }

    @Test
    fun capsEmojiThoughtUsingUtf16LengthLikeFinalParser() {
        val parser = DialogueStreamParser(chunkSize = 24)
        val thought = "😀".repeat(30)

        val events = parser.feed(
            "{\"speaker\":\"林夕\",\"message\":\"好\",\"inner_thought\":\"$thought\"}",
        )

        val thoughtText = events.filter { it.field == "inner_thought" }.joinToString("") { it.text }
        assertEquals(50, thoughtText.length)
    }

    @Test
    fun capDropsTrailingHighSurrogateDuringStreaming() {
        val parser = DialogueStreamParser(chunkSize = 24)
        val thought = "一" + "😀".repeat(30)

        val events = parser.feed(
            "{\"speaker\":\"林夕\",\"message\":\"好\",\"inner_thought\":\"$thought\"}",
        )

        val thoughtText = events.filter { it.field == "inner_thought" }.joinToString("") { it.text }
        assertEquals("一" + "😀".repeat(24), thoughtText)
        assertFalse(thoughtText.last().isHighSurrogate())
    }

    @Test
    fun partialHighSurrogateAtCapIsNeverEmittedAlone() {
        val parser = DialogueStreamParser(chunkSize = 24)
        // 逐字符喂入时，部分值会在第 50 个单元恰好以高代理项结尾。
        val line = "{\"speaker\":\"林夕\",\"message\":\"好\",\"inner_thought\":\"${"一".repeat(49)}😀尾\"}"

        val events = line.map { parser.feed(it.toString()) }.flatten()

        val thoughtText = events.filter { it.field == "inner_thought" }.joinToString("") { it.text }
        val finalThought = DialogueResponseParser.parse(line, allowedSpeakers = listOf("林夕")).single().innerThought
        assertEquals("一".repeat(49), thoughtText)
        assertEquals(finalThought, thoughtText)
        assertTrue(thoughtText.none { it.isSurrogate() })
    }

    @Test
    fun ignoresConsecutiveObjectsFromTheSameSpeaker() {
        val parser = DialogueStreamParser(chunkSize = 24)

        val events = parser.feed(
            """{"speaker":"A","message":"first"}
{"speaker":"A","message":"alternative"}
{"speaker":"B","message":"reply"}
""",
        )

        assertEquals(listOf(0, 2), events.map { it.index }.distinct())
        assertEquals("firstreply", events.joinToString("") { it.text })
    }

    @Test
    fun projectsEscapedUnicodeAndArbitraryFieldOrderAcrossSingleCharacterChunks() {
        val content = """{"message":"开 \"引号\" \\ 路径 你 😀","inner_thought":"心\n声","speaker":"林夕"}"""
        val parser = DialogueStreamParser(chunkSize = 24)
        val events = content.flatMap { parser.feed(it.toString()) }
        val parsed = DialogueResponseParser.parse(content, allowedSpeakers = listOf("林夕")).single()

        assertEquals(parsed.message, events.filter { it.field == "message" }.joinToString("") { it.text })
        assertEquals(parsed.innerThought, events.filter { it.field == "inner_thought" }.joinToString("") { it.text })
        assertEquals("林夕", events.first().speaker)
    }

    @Test
    fun largeMessageMatchesOneFeedWhenFedInTinyChunks() {
        val message = "对白😀".repeat(20_000)
        val content = "{\"message\":\"" + message + "\",\"speaker\":\"林夕\"}"
        val oneFeed = DialogueStreamParser().feed(content)
        val chunkedParser = DialogueStreamParser()
        val tinyChunks = buildList {
            content.chunked(3).forEach { addAll(chunkedParser.feed(it)) }
        }

        fun messageText(events: List<StreamEvent>) =
            events.filter { it.field == "message" }.joinToString("") { it.text }

        assertEquals(message, messageText(oneFeed))
        assertEquals(messageText(oneFeed), messageText(tinyChunks))
        assertEquals(content, chunkedParser.fullContent())
    }
}
