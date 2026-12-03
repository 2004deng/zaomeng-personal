package top.wkbin.zaomeng.ktor.services

import top.wkbin.zaomeng.ktor.utils.StreamEvent
import kotlin.test.Test
import kotlin.test.assertEquals

class DialogueStreamSpeakerFilterTest {
    @Test
    fun `controlled character is never exposed as a temporary streaming reply`() {
        val visible = filterDialogueStreamEvents(
            events = listOf(
                event(index = 0, speaker = "严晓莉", text = "六百六十六？"),
                event(index = 1, speaker = "李斌", text = "我来回答"),
            ),
            allowedSpeakers = listOf("李斌", "严晓莉", "旁白", "场景提示"),
            forbiddenSpeakers = listOf("李斌", "李斌"),
        )

        assertEquals(listOf("严晓莉"), visible.map(StreamEvent::speaker))
        assertEquals(listOf(0), visible.map(StreamEvent::index))
    }

    @Test
    fun `speaker names use the same whitespace normalization as final parsing`() {
        val visible = filterDialogueStreamEvents(
            events = listOf(event(index = 0, speaker = "严 晓 莉", text = "回答")),
            allowedSpeakers = listOf("严晓莉"),
            forbiddenSpeakers = emptyList(),
        )

        assertEquals("严晓莉", visible.single().speaker)
    }

    @Test
    fun `scene speakers never stream inner thought`() {
        val visible = filterDialogueStreamEvents(
            events = listOf(
                event(index = 0, speaker = "旁白", text = "不属于旁白", field = "inner_thought"),
                event(index = 0, speaker = "旁白", text = "帘外风起。"),
                event(index = 1, speaker = "场 景 提 示", text = "不属于场景", field = "inner_thought"),
                event(index = 1, speaker = "场 景 提 示", text = "有人叩门。"),
                event(index = 2, speaker = "李斌", text = "他会不会看出来", field = "inner_thought"),
            ),
            allowedSpeakers = listOf("旁白", "场景提示", "李斌"),
            forbiddenSpeakers = emptyList(),
        )

        assertEquals(
            listOf("旁白:message", "场景提示:message", "李斌:inner_thought"),
            visible.map { "${it.speaker}:${it.field}" },
        )
        assertEquals(listOf("帘外风起。", "有人叩门。", "他会不会看出来"), visible.map(StreamEvent::text))
    }

    @Test
    fun `decorated scene speakers keep streaming text without inner thought`() {
        listOf("旁白（场面）", "场景提示：", "场 景 提 示（雨势）").forEach { speaker ->
            val visible = filterDialogueStreamEvents(
                events = listOf(
                    event(index = 0, speaker = speaker, text = "雨骤然落下。"),
                    event(index = 0, speaker = speaker, text = "不属于场景", field = "inner_thought"),
                ),
                allowedSpeakers = listOf("旁白", "场景提示"),
                forbiddenSpeakers = emptyList(),
            )

            val message = visible.single()
            assertEquals("雨骤然落下。", message.text)
            assertEquals("message", message.field)
            assertEquals("scene", message.role)
            assertEquals(if (speaker.startsWith("旁白")) "旁白" else "场景提示", message.speaker)
        }
    }

    private fun event(
        index: Int,
        speaker: String,
        text: String,
        field: String = "message",
    ) = StreamEvent(
        index = index,
        speaker = speaker,
        role = "assistant",
        field = field,
        text = text,
    )
}
