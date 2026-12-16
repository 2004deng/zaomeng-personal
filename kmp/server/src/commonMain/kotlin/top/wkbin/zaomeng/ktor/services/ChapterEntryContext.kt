package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 从指定章节进入剧情时，把之前各章的目标拼成前情提要。
 *
 * 只取最近 20 章，避免长书把提示词撑爆；章节不存在时抛错，由路由映射成 400。
 */
object ChapterEntryContext {
    private const val MAX_PREVIOUS = 20

    fun build(chapters: List<JsonObject>, chapterId: String): String {
        val sorted = chapters.sortedBy { it.order() ?: Int.MAX_VALUE }
        val target = sorted.firstOrNull { it["chapter_id"]?.jsonPrimitive?.contentOrNull == chapterId }
            ?: throw IllegalArgumentException("所选章节不存在，请重新选择。")
        val targetOrder = target.order() ?: 1
        val previous = sorted.filter { (it.order() ?: 0) < targetOrder }.takeLast(MAX_PREVIOUS)
        val title = target.text("title")
        val goal = target.text("goal")
        return buildString {
            if (previous.isNotEmpty()) {
                appendLine("前情提要（已经发生，不要重复）：")
                previous.forEach { chapter ->
                    append("- 第").append(chapter.order() ?: 0).append("章")
                    val chapterTitle = chapter.text("title")
                    if (chapterTitle.isNotBlank()) append("《").append(chapterTitle).append("》")
                    val chapterGoal = chapter.text("goal")
                    if (chapterGoal.isNotBlank()) append("：").append(chapterGoal)
                    appendLine()
                }
            }
            append("现在从第").append(targetOrder).append("章")
            if (title.isNotBlank()) append("《").append(title).append("》")
            append("开始")
            if (goal.isNotBlank()) append("，本章目标：").append(goal)
            append("。")
        }
    }

    private fun JsonObject.order(): Int? = this["order"]?.jsonPrimitive?.intOrNull

    private fun JsonObject.text(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
}
