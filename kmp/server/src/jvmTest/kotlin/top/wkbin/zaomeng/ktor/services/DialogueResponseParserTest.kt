package top.wkbin.zaomeng.ktor.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Consecutive alternatives from the same speaker must not become one oversized response. */
class DialogueResponseParserTest {
    @Test
    fun `consecutive same speaker messages keep only the first response`() {
        val content = """
            [{"speaker":"林七夜","message":"第一句。"},
             {"speaker":"林七夜","message":"第二句。"},
             {"speaker":"沈青竹","message":"接话。"}]
        """.trimIndent()
        val parsed = DialogueResponseParser.parse(
            content,
            allowedSpeakers = listOf("林七夜", "沈青竹"),
        )
        assertEquals(2, parsed.size)
        assertEquals("林七夜", parsed[0].speaker)
        assertEquals("第一句。", parsed[0].message)
        assertEquals("沈青竹", parsed[1].speaker)
    }

    @Test
    fun `non consecutive same speaker is preserved`() {
        val content = """
            [{"speaker":"林七夜","message":"第一句。"},
             {"speaker":"沈青竹","message":"接话。"},
             {"speaker":"林七夜","message":"回应。"}]
        """.trimIndent()
        val parsed = DialogueResponseParser.parse(
            content,
            allowedSpeakers = listOf("林七夜", "沈青竹"),
        )
        assertEquals(listOf("林七夜", "沈青竹", "林七夜"), parsed.map { it.speaker })
    }

    @Test
    fun `responses object contract is parsed`() {
        val parsed = DialogueResponseParser.parse(
            """{"responses":[{"speaker":"潘金莲","message":"公子请讲。"}]}""",
            allowedSpeakers = listOf("潘金莲"),
        )

        assertEquals("潘金莲", parsed.single().speaker)
        assertEquals("公子请讲。", parsed.single().message)
    }

    @Test
    fun `ndjson dialogue contract is parsed`() {
        val parsed = DialogueResponseParser.parse(
            """{"speaker":"潘金莲","message":"第一句。"}
{"speaker":"旁白","message":"帘外风起。"}
""",
            allowedSpeakers = listOf("潘金莲", "旁白"),
        )

        assertEquals(listOf("潘金莲", "旁白"), parsed.map { it.speaker })
        assertEquals("帘外风起。", parsed.last().message)
    }

    @Test
    fun `ndjson keeps completed lines when final line is truncated`() {
        val parsed = DialogueResponseParser.parse(
            """{"speaker":"潘金莲","message":"完整回复。"}
{"speaker":"旁白","message":"未完成"""",
            allowedSpeakers = listOf("潘金莲", "旁白"),
        )

        assertEquals("潘金莲", parsed.single().speaker)
        assertEquals("完整回复。", parsed.single().message)
    }

    @Test
    fun `plain text is assigned when exactly one character can reply`() {
        val parsed = DialogueResponseParser.parseSingleSpeakerPlainText(
            "（掩唇一笑）公子这话问得好生直白。",
            allowedSpeakers = listOf("潘金莲", "旁白", "场景提示"),
            forbiddenSpeakers = listOf("沈砚舟"),
        )

        assertEquals("潘金莲", parsed?.single()?.speaker)
        assertEquals("（掩唇一笑）公子这话问得好生直白。", parsed?.single()?.message)
    }

    @Test
    fun `plain text is not guessed in a multi character scene`() {
        val parsed = DialogueResponseParser.parseSingleSpeakerPlainText(
            "有人接过了话。",
            allowedSpeakers = listOf("林七夜", "沈青竹", "旁白"),
        )

        assertNull(parsed)
    }

    @Test
    fun `json shaped output never uses plain text fallback`() {
        val parsed = DialogueResponseParser.parseSingleSpeakerPlainText(
            "[{\"speaker\":\"潘金莲\",\"message\":\"未完成\"}",
            allowedSpeakers = listOf("潘金莲"),
        )

        assertNull(parsed)
    }

    @Test
    fun `bare single object reply is accepted when another participant is forbidden`() {
        val content =
            "{\"speaker\":\"潘金莲\",\"message\":\"（指尖把衣襟攥得发皱，声音细得几乎听不见）奴家都依你。\",\"inner_thought\":\"他这般急着要，我若是不应，怕是又要惹他动怒。\"}"
        val parsed = DialogueResponseParser.parse(
            content,
            allowedSpeakers = listOf("武松", "潘金莲", "旁白", "场景提示"),
            forbiddenSpeakers = listOf("武松"),
        )
        assertEquals("潘金莲", parsed.single().speaker)
        assertEquals("（指尖把衣襟攥得发皱，声音细得几乎听不见）奴家都依你。", parsed.single().message)
    }

    @Test
    fun `inner thought is capped at fifty utf16 code units`() {
        val thought = "一".repeat(51)
        val parsed = DialogueResponseParser.parse(
            "{\"speaker\":\"潘金莲\",\"message\":\"公子请讲。\",\"inner_thought\":\"$thought\"}",
            allowedSpeakers = listOf("潘金莲"),
        )

        assertEquals(50, parsed.single().innerThought?.length)
    }

    @Test
    fun `inner thought emoji uses the same utf16 cap`() {
        val thought = "😀".repeat(30)
        val parsed = DialogueResponseParser.parse(
            "{\"speaker\":\"潘金莲\",\"message\":\"公子请讲。\",\"inner_thought\":\"$thought\"}",
            allowedSpeakers = listOf("潘金莲"),
        )

        assertEquals(50, parsed.single().innerThought?.length)
    }

    @Test
    fun `inner thought cap never splits a surrogate pair`() {
        val thought = "一" + "😀".repeat(30)
        val parsed = DialogueResponseParser.parse(
            "{\"speaker\":\"潘金莲\",\"message\":\"公子请讲。\",\"inner_thought\":\"$thought\"}",
            allowedSpeakers = listOf("潘金莲"),
        )

        val innerThought = assertNotNull(parsed.single().innerThought)
        assertEquals("一" + "😀".repeat(24), innerThought)
        assertEquals(49, innerThought.length)
        assertFalse(innerThought.last().isHighSurrogate())
    }

    @Test
    fun `literal newlines inside message are tolerated`() {
        val content = "{\"speaker\":\"潘金莲\",\"message\":\"第一段。\n第二段。\"}"
        val parsed = DialogueResponseParser.parse(
            content,
            allowedSpeakers = listOf("潘金莲"),
        )

        assertEquals("潘金莲", parsed.single().speaker)
        assertEquals("第一段。\n第二段。", parsed.single().message)
    }

    @Test
    fun `ndjson keeps objects whose message spans physical lines`() {
        val content = "{\"speaker\":\"潘金莲\",\"message\":\"第一段。\n第二段。\"}\n" +
            "{\"speaker\":\"旁白\",\"message\":\"帘外风起。\"}"
        val parsed = DialogueResponseParser.parse(
            content,
            allowedSpeakers = listOf("潘金莲", "旁白"),
        )

        assertEquals(listOf("潘金莲", "旁白"), parsed.map { it.speaker })
        assertEquals("第一段。\n第二段。", parsed.first().message)
        assertEquals("帘外风起。", parsed.last().message)
    }

    @Test
    fun `decorated speaker names are canonicalized`() {
        listOf("潘金莲（掩唇）", "潘金莲：", "潘金莲，", "潘 金 莲").forEach { speaker ->
            val parsed = DialogueResponseParser.parse(
                """{"speaker":"$speaker","message":"公子请讲。"}""",
                allowedSpeakers = listOf("潘金莲"),
            )
            assertEquals("潘金莲", parsed.single().speaker, "speaker: $speaker")
        }
    }

    @Test
    fun `ndjson tolerates trailing commas between objects`() {
        val parsed = DialogueResponseParser.parse(
            """{"speaker":"潘金莲","message":"第一句。"},
{"speaker":"旁白","message":"帘外风起。"}
""",
            allowedSpeakers = listOf("潘金莲", "旁白"),
        )

        assertEquals(listOf("潘金莲", "旁白"), parsed.map { it.speaker })
    }

    @Test
    fun `leading BOM is ignored`() {
        val parsed = DialogueResponseParser.parse(
            "\uFEFF{\"speaker\":\"潘金莲\",\"message\":\"公子请讲。\"}",
            allowedSpeakers = listOf("潘金莲"),
        )

        assertEquals("潘金莲", parsed.single().speaker)
    }

    @Test
    fun `scene speakers never carry inner thought after canonicalization`() {
        listOf("旁白", "旁白（场面）", "场景提示", "场景提示：").forEach { speaker ->
            val parsed = DialogueResponseParser.parse(
                """{"speaker":"$speaker","message":"帘外风起。","inner_thought":"不属于场景"}""",
                allowedSpeakers = listOf("旁白", "场景提示"),
            )

            assertNull(parsed.single().innerThought, "speaker: $speaker")
            assertEquals("帘外风起。", parsed.single().message)
        }
    }

    @Test
    fun `character inner thought survives beside narration`() {
        val parsed = DialogueResponseParser.parse(
            """{"speaker":"旁白","message":"帘外风起。","inner_thought":"不属于旁白"}
                |{"speaker":"潘金莲","message":"公子请讲。","inner_thought":"他为何这样问"}
            """.trimMargin(),
            allowedSpeakers = listOf("旁白", "潘金莲"),
        )

        assertNull(parsed.first().innerThought)
        assertEquals("他为何这样问", parsed.last().innerThought)
    }
}
