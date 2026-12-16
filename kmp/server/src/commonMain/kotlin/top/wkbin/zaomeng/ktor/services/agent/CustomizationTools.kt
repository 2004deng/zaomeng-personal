package top.wkbin.zaomeng.ktor.services.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import top.wkbin.zaomeng.data.api.CustomizationDto
import top.wkbin.zaomeng.data.api.TextRuleDto
import top.wkbin.zaomeng.ktor.services.CustomizationService

/**
 * 对话窗口能对造梦做的改动：全部落在定制覆盖层上。
 *
 * 这里只暴露"改现有功能"的能力，不开放代码执行；每个工具都返回一句给模型看的结果，
 * 让模型据此决定下一步或给用户结论。
 */
object CustomizationTools {
    /** 打包在 `prompts/` 下的可覆盖文件；路径非法时工具会拒绝。 */
    private val PROMPT_PATHS = listOf(
        "dialogue/turn_system.yaml",
        "dialogue/inner_thought_rule.yaml",
        "dialogue/director.yaml",
        "dialogue/consistency_review.yaml",
        "dialogue/suggestions.yaml",
        "dialogue/history_retrieval.md",
        "dialogue/session_projection.md",
        "distill/distill_prompt.md",
        "distill/guidance.yaml",
        "distill/output_schema.md",
        "distill/logic_constraint.md",
        "distill/profile_repair.md",
        "distill/relation_prompt.md",
        "distill/style_differ.md",
        "chapters/ask.yaml",
        "chapters/novel_rewrite.yaml",
        "chapters/rewrite_user.yaml",
    )

    private val json = Json { prettyPrint = true }

    fun spec(): List<AgentToolSpec> = listOf(
        AgentToolSpec("list_prompts", "列出可覆盖的提示词文件", "{}"),
        AgentToolSpec("get_customization", "查看当前定制：风格、提示词覆盖、文案规则", "{}"),
        AgentToolSpec(
            "set_style",
            "设置一条风格键值，影响生成效果，例如 tone=冷峻、pacing=慢",
            """{"key":"tone","value":"冷峻"}""",
        ),
        AgentToolSpec(
            "set_prompt_override",
            "整段替换一个提示词文件；text 必须是完整的新内容，路径取自 list_prompts",
            """{"path":"dialogue/turn_system.yaml","text":"完整内容"}""",
        ),
        AgentToolSpec(
            "set_text_rule",
            "改写界面里显示的文案（含报错）；pattern 是原文片段，replacement 是新说法",
            """{"pattern":"模型服务限流","replacement":"稍等，正在排队"}""",
        ),
        AgentToolSpec("remove_text_rule", "删除一条文案规则", """{"pattern":"模型服务限流"}"""),
        AgentToolSpec("reset_customization", "清空全部定制，恢复内置行为", "{}"),
    )

    fun build(service: CustomizationService): Map<String, suspend (JsonObject) -> String> = mapOf(
        "list_prompts" to { _: JsonObject -> PROMPT_PATHS.joinToString("\n") },
        "get_customization" to { _: JsonObject ->
            json.encodeToString(CustomizationDto.serializer(), service.get())
        },
        "set_style" to { args: JsonObject ->
            val key = args.text("key")
            val value = args.text("value")
            require(key.isNotBlank()) { "需要 key" }
            val saved = service.update { it.copy(style = it.style + (key to value)) }
            "已设置风格 " + key + "=" + value + "；当前风格：" + saved.style
        },
        "set_prompt_override" to { args: JsonObject ->
            val path = args.text("path")
            val text = args.text("text")
            require(path in PROMPT_PATHS) { "不支持覆盖 " + path + "；可用路径见 list_prompts" }
            require(text.isNotBlank()) { "text 不能为空" }
            service.update { it.copy(promptOverrides = it.promptOverrides + (path to text)) }
            "已覆盖 " + path + "（" + text.length + " 字），下一轮生成立即生效"
        },
        "set_text_rule" to { args: JsonObject ->
            val pattern = args.text("pattern")
            val replacement = args.text("replacement")
            require(pattern.isNotBlank()) { "pattern 不能为空" }
            service.update { current ->
                val rest = current.textRules.filterNot { it.pattern == pattern }
                current.copy(textRules = rest + TextRuleDto(pattern, replacement))
            }
            "已把「" + pattern + "」显示为「" + replacement + "」"
        },
        "remove_text_rule" to { args: JsonObject ->
            val pattern = args.text("pattern")
            val saved = service.update { current ->
                current.copy(textRules = current.textRules.filterNot { it.pattern == pattern })
            }
            "已删除规则「" + pattern + "」，剩余 " + saved.textRules.size + " 条"
        },
        "reset_customization" to { _: JsonObject ->
            service.update { CustomizationDto() }
            "已清空全部定制，恢复内置行为"
        },
    )

    private fun JsonObject.text(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
}
