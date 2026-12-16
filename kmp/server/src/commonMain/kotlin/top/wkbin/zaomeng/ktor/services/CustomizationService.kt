package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.CustomizationDto
import top.wkbin.zaomeng.data.api.TextRuleDto
import top.wkbin.zaomeng.platform.SimpleLock
import top.wkbin.zaomeng.platform.nowIsoString

/**
 * 用户定制覆盖层：提示词覆盖、风格键值与文案规则。
 *
 * 存放在 `customization/overrides.json`，写入走原子接口；读取失败时回退为空配置，
 * 不让定制层把正常对话拖垮。
 */
class CustomizationService(private val storage: StorageService) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = true }
    private val lock = SimpleLock()
    // 必须锚定到存储根：相对路径会写到进程工作目录，测试与真机都会写错地方。
    private val path = storage.getStorageRoot() / "customization/overrides.json"

    fun get(): CustomizationDto = lock.withLock { read() }

    fun save(request: CustomizationDto): CustomizationDto {
        return update { request }
    }

    /** 读改写在同一把锁内完成，避免两个入口互相覆盖。 */
    fun update(transform: (CustomizationDto) -> CustomizationDto): CustomizationDto = lock.withLock {
        val stored = sanitize(transform(read())).copy(updatedAt = nowIsoString())
        storage.writeTextAtomically(path, json.encodeToString(CustomizationDto.serializer(), stored))
        stored
    }

    /** 提示词覆盖文本；没有覆盖或内容为空时返回 null，交给内置提示词。 */
    fun promptOverride(relativePath: String): String? = lock.withLock {
        read().promptOverrides[relativePath]?.takeIf { it.isNotBlank() }
    }

    /** 覆盖层的版本号，用于让提示词缓存感知变化。 */
    fun promptVersion(relativePath: String): Long? = lock.withLock {
        read().promptOverrides[relativePath]?.takeIf { it.isNotBlank() }?.hashCode()?.toLong()?.and(0xffffffffL)
    }

    /** 按规则改写界面文案；没有命中时原样返回。 */
    fun applyTextRules(text: String): String {
        if (text.isBlank()) return text
        val rules = lock.withLock { read().textRules }
        return applyRules(text, rules)
    }

    private fun read(): CustomizationDto {
        val raw = storage.readTextOrNull(path) ?: return CustomizationDto()
        return runCatching { json.decodeFromString(CustomizationDto.serializer(), raw) }
            .getOrElse { CustomizationDto() }
    }

    private fun sanitize(request: CustomizationDto): CustomizationDto {
        val style = request.style
            .filterKeys { it.isNotBlank() && it.length <= 40 }
            .filterValues { it.length <= 500 }
            .entries.take(20)
            .associate { it.key.trim() to it.value.trim() }
        val prompts = request.promptOverrides
            .filterKeys { it.isNotBlank() && it.length <= 120 && !it.contains("..") && !it.startsWith("/") }
            .filterValues { it.isNotBlank() && it.length <= 20_000 }
            .entries.take(30)
            .associate { it.key.trim() to it.value }
        val rules = request.textRules
            .filter { it.pattern.isNotBlank() && it.pattern.length <= 200 }
            .map { TextRuleDto(it.pattern, it.replacement.take(500), it.note.take(200)) }
            .take(50)
        return CustomizationDto(style = style, promptOverrides = prompts, textRules = rules)
    }

    private companion object {
        fun applyRules(text: String, rules: List<TextRuleDto>): String {
            var current = text
            for (rule in rules) {
                if (rule.pattern.isBlank()) continue
                current = current.replace(rule.pattern, rule.replacement)
            }
            return current
        }
    }
}
