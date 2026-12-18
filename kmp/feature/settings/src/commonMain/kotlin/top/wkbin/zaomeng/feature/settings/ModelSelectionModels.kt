package top.wkbin.zaomeng.feature.settings

import top.wkbin.zaomeng.data.api.ModelChoice

/**
 * 模型选择面板的列表来源：
 * - 已手动拉取过模型时，只显示本次拉取结果（预设列表被覆盖）；
 * - 尚未拉取时，显示服务商预设；
 * - 当前选中但不在来源列表中的模型仍保留一项，避免勾选状态消失。
 */
internal fun modelSelectionChoices(
    presetModels: List<ModelChoice>,
    discoveredModels: List<String>,
    currentModel: String,
): List<ModelChoice> {
    val current = currentModel.trim()
    val presetById = presetModels.associateBy { it.id }
    if (discoveredModels.isNotEmpty()) {
        val discovered = discoveredModels
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
        val discoveredIds = discovered.toSet()
        return buildList {
            if (current.isNotEmpty() && current !in discoveredIds) {
                add(presetById[current] ?: ModelChoice(current, current))
            }
            discovered.forEach { id -> add(presetById[id] ?: ModelChoice(id, id)) }
        }
    }
    return buildList {
        if (current.isNotEmpty()) add(presetById[current] ?: ModelChoice(current, current))
        addAll(presetModels)
    }.distinctBy { it.id }
}
