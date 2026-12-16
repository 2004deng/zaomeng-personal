package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChapterEntryContextTest {
    private fun chapter(order: Int, id: String, title: String, goal: String = "") = buildJsonObject {
        put("chapter_id", id)
        put("order", order)
        put("title", title)
        if (goal.isNotBlank()) put("goal", goal)
    }

    @Test
    fun `starting at the first chapter has no synopsis`() {
        val text = ChapterEntryContext.build(listOf(chapter(1, "c1", "启程")), "c1")
        assertFalse(text.contains("前情提要"))
        assertTrue(text.contains("现在从第1章《启程》开始"))
    }

    @Test
    fun `later chapters summarise only the earlier ones`() {
        val chapters = listOf(
            chapter(1, "c1", "启程", "离开故乡"),
            chapter(2, "c2", "相遇"),
            chapter(3, "c3", "夜战", "守住城门"),
            chapter(4, "c4", "归来"),
        )
        val text = ChapterEntryContext.build(chapters, "c3")
        assertTrue(text.contains("前情提要"))
        assertTrue(text.contains("第1章《启程》：离开故乡"))
        assertTrue(text.contains("第2章《相遇》"))
        assertFalse(text.contains("第4章"), "不能把后面的章节写进前情")
        assertTrue(text.contains("现在从第3章《夜战》开始，本章目标：守住城门"))
    }

    @Test
    fun `unknown chapter is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            ChapterEntryContext.build(listOf(chapter(1, "c1", "启程")), "missing")
        }
        assertEquals("所选章节不存在，请重新选择。", error.message)
    }
}
