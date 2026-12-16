package top.wkbin.zaomeng.data.api

import kotlinx.serialization.Serializable

/** 把应用里显示的文案（含报错）改写成用户喜欢的说法。 */
@Serializable
data class TextRuleDto(
    /** 命中的原文片段；按普通子串匹配，不解释正则。 */
    val pattern: String = "",
    val replacement: String = "",
    val note: String = "",
)

/**
 * 用户对造梦的定制覆盖层。
 *
 * 只描述"改什么"，不改源码：提示词按相对路径覆盖，风格以键值对叠加到提示词，
 * 文案规则作用于界面显示的错误与通知。
 */
@Serializable
data class CustomizationDto(
    val style: Map<String, String> = emptyMap(),
    /** 相对 `prompts/` 的路径（如 `dialogue/turn_system.yaml`）到完整替换文本。 */
    val promptOverrides: Map<String, String> = emptyMap(),
    val textRules: List<TextRuleDto> = emptyList(),
    val updatedAt: String = "",
)
