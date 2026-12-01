package top.wkbin.zaomeng.ktor.utils

/**
 * 读心短独白长度上限：按 Kotlin UTF-16 code units 计，流式投影与最终解析共用这一处。
 */
object InnerThoughtLimit {
    const val MAX_UTF16_UNITS = 50

    /**
     * 截到上限，并去掉末尾孤立的高代理项：截断点落在代理对中间时少取一个。
     * 流式部分值末尾的高代理项会等低代理项到达后一并计入；流式累计值与最终解析按同一规则截断（最终解析先 trim）。
     */
    fun truncate(value: String): String {
        val capped = if (value.length > MAX_UTF16_UNITS) value.substring(0, MAX_UTF16_UNITS) else value
        return if (capped.lastOrNull()?.isHighSurrogate() == true) capped.dropLast(1) else capped
    }
}
