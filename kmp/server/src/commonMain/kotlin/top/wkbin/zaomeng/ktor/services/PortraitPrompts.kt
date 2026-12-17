package top.wkbin.zaomeng.ktor.services

/**
 * 按人物档案拼立绘提示词。
 *
 * 只取与外观直接相关的字段（身份、性别/年龄、外貌辨识、气质、习惯动作），并限制每段长度，
 * 避免把整份档案塞进提示词。用户仍可在界面上改写生成后的描述。
 */
internal object PortraitPrompts {
    private val INSUFFICIENT = setOf("不详", "信息不足", "暂无", "未知", "资料不足", "证据不足", "待补充", "留空")

    fun build(character: String, fields: Map<String, String>): String {
        fun field(key: String, maxChars: Int): String =
            fields[key].orEmpty().replace(Regex("\\s+"), " ").trim()
                .takeIf { it.isNotEmpty() && it !in INSUFFICIENT }
                .orEmpty()
                .take(maxChars)

        val name = character.trim().take(60)
        val identity = field("core_identity", 200)
        val storyRole = field("story_role", 100)
        val gender = field("gender", 20)
        val ageStage = field("age_stage", 40)
        val appearance = field("appearance_feature", 260)
        val temperament = field("temperament_type", 80)
        val habit = field("habit_action", 100)

        val parts = buildList {
            add("中文小说人物立绘")
            if (name.isNotEmpty()) add("角色：$name")
            if (identity.isNotEmpty()) add("身份：$identity")
            if (storyRole.isNotEmpty()) add("故事位置：$storyRole")
            listOf(gender, ageStage).filter(String::isNotEmpty).joinToString("，")
                .takeIf(String::isNotEmpty)?.let { add("性别与年龄：$it") }
            if (appearance.isNotEmpty()) add("外貌：$appearance")
            if (temperament.isNotEmpty()) add("气质：$temperament")
            if (habit.isNotEmpty()) add("习惯动作：$habit")
            add("单人全身，清晰的面部与服饰细节，简洁背景，不要文字和水印")
        }
        return parts.joinToString("。").take(1_200)
    }
}
