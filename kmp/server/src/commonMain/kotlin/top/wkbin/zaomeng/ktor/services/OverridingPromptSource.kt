package top.wkbin.zaomeng.ktor.services

import top.wkbin.zaomeng.platform.PromptSource

/**
 * 在读取提示词时优先使用用户覆盖层。
 *
 * 覆盖只影响读取结果与缓存版本号，不修改打包资源；清空覆盖即回到内置提示词。
 */
class OverridingPromptSource(
    private val base: PromptSource,
    private val overrides: CustomizationService,
) : PromptSource {
    override fun read(relativePath: String): Pair<String, Long>? {
        val text = overrides.promptOverride(relativePath)
        if (text != null) return text to (overrides.promptVersion(relativePath) ?: 0L)
        return base.read(relativePath)
    }

    override fun lastModified(relativePath: String): Long? =
        overrides.promptVersion(relativePath) ?: base.lastModified(relativePath)
}
