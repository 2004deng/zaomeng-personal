package top.wkbin.zaomeng.feature.chat

import top.wkbin.zaomeng.data.api.TranscriptItemDto
import kotlin.test.Test
import kotlin.test.assertEquals

/** 断连重试 / 失败恢复时，transcript 按 turn_id 或 seq 幂等合并，避免重叠消息重复。 */
class MergeTranscriptTest {
    private fun item(turnId: String, speaker: String, message: String, seq: Int = -1) = TranscriptItemDto(
        seq = seq,
        speaker = speaker,
        message = message,
        innerThought = "",
        role = "assistant",
        turnId = turnId,
        timestamp = "",
    )

    @Test
    fun `overlapping append replaces instead of duplicating`() {
        val history = listOf(item("t1", "甲", "第一句"), item("t2", "乙", "第二句"))
        val append = listOf(item("t2", "乙", "第二句"), item("t3", "丙", "第三句"))

        val merged = mergeTranscript(history, append)

        assertEquals(listOf("t1", "t2", "t3"), merged.map { it.turnId })
        assertEquals(3, merged.size)
    }

    @Test
    fun `whole history replay dedupes to single copy`() {
        val history = listOf(item("t1", "甲", "第一句"), item("t2", "乙", "第二句"))
        val append = history

        val merged = mergeTranscript(history, append)

        assertEquals(listOf("t1", "t2"), merged.map { it.turnId })
        assertEquals(2, merged.size)
    }

    @Test
    fun `non overlapping append stays append only`() {
        val history = listOf(item("t1", "甲", "第一句"))
        val append = listOf(item("t2", "乙", "第二句"))

        val merged = mergeTranscript(history, append)

        assertEquals(listOf("t1", "t2"), merged.map { it.turnId })
    }

    @Test
    fun `sequence overlap and whole batch replay are idempotent without turn ids`() {
        val history = listOf(
            item("t1", "甲", "已有历史", seq = 0),
            item("", "乙", "已提交回复", seq = 1),
        )
        val append = listOf(
            item("", "乙", "已提交回复", seq = 1),
            item("", "丙", "新回复", seq = 2),
        )

        val merged = mergeTranscript(history, append)

        assertEquals(listOf(0, 1, 2), merged.map { it.seq })
        assertEquals(merged, mergeTranscript(merged, append))
    }

    @Test
    fun `mixed turn replacement and sequence overlap preserve the whole turn`() {
        val history = listOf(
            item("t1", "甲", "历史", seq = 0),
            item("t2", "乙", "旧甲", seq = 1),
            item("t2", "丙", "旧乙", seq = 2),
            item("", "丁", "旧序号项", seq = 3),
            item("t3", "己", "非空turnId不受空ID序号去重影响", seq = 3),
            item("t2", "庚", "整轮中被省略的旧消息", seq = 7),
        )
        val append = listOf(
            item("t2", "乙", "新甲", seq = 1),
            item("t2", "丙", "新乙", seq = 2),
            item("", "丁", "序号更新", seq = 3),
            item("", "戊", "序号新增", seq = 4),
        )

        val merged = mergeTranscript(history, append)

        assertEquals(listOf(0, 3, 1, 2, 3, 4), merged.map { it.seq })
        assertEquals(
            listOf("历史", "非空turnId不受空ID序号去重影响", "新甲", "新乙", "序号更新", "序号新增"),
            merged.map { it.message },
        )
    }

    @Test
    fun `multiple messages from the same turn are retained`() {
        val history = listOf(
            item("t1", "甲", "历史", seq = 0),
            item("t2", "乙", "旧甲", seq = 1),
            item("t2", "丙", "旧乙", seq = 2),
        )
        val append = listOf(
            item("t2", "乙", "新甲", seq = 1),
            item("t2", "丙", "新乙", seq = 2),
        )

        val merged = mergeTranscript(history, append)

        assertEquals(listOf("新甲", "新乙"), merged.filter { it.turnId == "t2" }.map { it.message })
        assertEquals(3, merged.size)
    }

    @Test
    fun `same message content with different seq values stays distinct`() {
        val history = listOf(item("", "甲", "相同内容", seq = 10))
        val append = listOf(item("", "甲", "相同内容", seq = 11))

        val merged = mergeTranscript(history, append)

        assertEquals(listOf(10, 11), merged.map { it.seq })
        assertEquals(listOf("相同内容", "相同内容"), merged.map { it.message })
    }

    @Test
    fun `legacy entries without turn id or seq keep append behavior`() {
        val legacy = item("", "甲", "可以重复的内容")

        val merged = mergeTranscript(listOf(legacy), listOf(legacy))

        assertEquals(listOf(legacy, legacy), merged)
    }

    @Test
    fun `three earlier pages cover 250 messages without gaps`() {
        val all = (0 until 250).map { index ->
            TranscriptItemDto(seq = index, turnId = "turn-${index / 2}", message = "消息$index")
        }
        var transcript = all.drop(150)
        var nextOffset: Int? = null

        val secondOffset = resolveEarlierOffset(nextOffset, transcript.size)
        assertEquals(100, secondOffset)
        val secondPage = all.subList(50, 150).asReversed()
        transcript = mergeEarlierTranscript(transcript, secondPage.asReversed())
        nextOffset = 200
        assertEquals((50..249).toList(), transcript.map { it.seq })

        val thirdOffset = resolveEarlierOffset(nextOffset, transcript.size)
        assertEquals(200, thirdOffset)
        val thirdPage = all.take(50).asReversed()
        transcript = mergeEarlierTranscript(transcript, thirdPage.asReversed())

        assertEquals((0..249).toList(), transcript.map { it.seq })
        assertEquals(250, transcript.distinctBy { it.seq }.size)
    }
}
