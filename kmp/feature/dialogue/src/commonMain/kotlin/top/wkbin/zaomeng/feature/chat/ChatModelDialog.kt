package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Chip
import io.github.suqi8.coui.kmp.basic.CircularProgressIndicator
import io.github.suqi8.coui.kmp.basic.RadioButton
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.overlay.OverlayBottomSheet
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.data.api.ModelChoice
import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.modelCatalogForEndpoint
import top.wkbin.zaomeng.data.api.modelReasoningEfforts
import top.wkbin.zaomeng.data.api.modelTitleFor
import top.wkbin.zaomeng.data.api.normalizedReasoningEffort

/**
 * 对话模型选择面板：渠道标签 → 模型卡片网格 → 思考深度。
 *
 * 点渠道标签会激活该模型档案；点模型卡片或思考深度会立即保存到该档案并生效。
 * 「管理模型」跳到设置里的模型档案页，继续手动填写或增删档案。
 */
@Composable
internal fun ChatModelDialog(
    state: ChatUiState,
    onSelectProfile: (String) -> Unit,
    onDiscoverModels: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectReasoningEffort: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val busy = state.chatModelLoading || state.chatModelSwitching
    OverlayBottomSheet(
        show = true,
        title = "选择模型",
        onDismissRequest = { if (!busy) onDismiss() },
    ) {
        val settings = state.chatModelSettings
        if (settings == null) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 4.dp, end = 24.dp, bottom = 48.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.chatModelLoading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在读取模型设置…", style = COUITheme.textStyles.bodyM)
                    }
                }
                if (state.chatModelError.isNotBlank()) {
                    Text(state.chatModelError, style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.error)
                }
                TextButton(
                    text = "管理模型 >",
                    onClick = { if (!busy) onOpenModelSettings() },
                    enabled = !busy,
                    minWidth = 0.dp,
                )
            }
            return@OverlayBottomSheet
        }
        val selectedProfileId = state.chatModelSheetProfileId.ifBlank { settings.activeProfileId }
        val profile = settings.profiles.firstOrNull { it.profileId == selectedProfileId }
            ?: settings.profiles.firstOrNull { it.profileId == settings.activeProfileId }
            ?: settings.profiles.firstOrNull()
        val models = profile?.let {
            chatModelChoices(it, state.chatModelOptionsByProfile[it.profileId].orEmpty())
        }.orEmpty()
        val efforts = profile?.let {
            modelReasoningEfforts(it.provider, it.baseUrl, it.model)
        }.orEmpty()
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.chatModelError.isNotBlank()) {
                item {
                    SelectionContainer {
                        Text(
                            state.chatModelError,
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.error,
                        )
                    }
                }
            }
            if (settings.profiles.isEmpty()) {
                item {
                    Text(
                        "还没有模型渠道，请到设置 → 模型档案里添加一个渠道。",
                        style = COUITheme.textStyles.bodyM,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
            } else {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        settings.profiles.forEach { candidate ->
                            Chip(
                                selected = candidate.profileId == profile?.profileId,
                                onClick = { if (!busy) onSelectProfile(candidate.profileId) },
                                label = candidate.name.ifBlank {
                                    modelTitleFor(candidate.provider, candidate.baseUrl, candidate.model)
                                        .ifBlank { candidate.profileId }
                                },
                            )
                        }
                    }
                }
            }
            if (profile != null) {
                val discovering = state.chatModelDiscovering &&
                    state.chatModelDiscoveringProfileId == profile.profileId
                if (discovering) {
                    item {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                "正在拉取模型列表…",
                                style = COUITheme.textStyles.bodyXS,
                                color = COUITheme.colorScheme.labelSecondary,
                            )
                        }
                    }
                }
                if (models.isEmpty() && !discovering) {
                    item {
                        Text(
                            "没有可用模型；可以到设置里检查渠道配置后重试。",
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.labelSecondary,
                        )
                    }
                }
                items(
                    items = models.chunked(2),
                    key = { rowModels -> rowModels.joinToString("|") { it.id } },
                ) { rowModels ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowModels.forEach { model ->
                            ChatModelCard(
                                model = model,
                                selected = model.id == profile.model,
                                enabled = !busy,
                                onClick = { onSelectModel(model.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowModels.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                if (efforts.size > 1) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "思考深度",
                                style = COUITheme.textStyles.bodyS,
                                color = COUITheme.colorScheme.labelSecondary,
                            )
                            val selectedEffort = normalizedReasoningEffort(
                                profile.provider,
                                profile.baseUrl,
                                profile.model,
                                profile.reasoningEffort,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                efforts.forEach { effort ->
                                    Chip(
                                        selected = effort == selectedEffort,
                                        onClick = { if (!busy) onSelectReasoningEffort(effort) },
                                        label = reasoningEffortDisplayLabel(effort),
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.chatModelError.isNotBlank() || models.isEmpty()) {
                    item {
                        TextButton(
                            text = if (discovering) "拉取中…" else "重新拉取模型列表",
                            onClick = onDiscoverModels,
                            enabled = !busy && !discovering,
                            minWidth = 0.dp,
                        )
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TextButton(
                        text = "管理模型 >",
                        onClick = { if (!busy) onOpenModelSettings() },
                        enabled = !busy,
                        minWidth = 0.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatModelCard(
    model: ModelChoice,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        onClick = { if (enabled) onClick() },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = model.title,
                modifier = Modifier.weight(1f),
                style = COUITheme.textStyles.bodyM,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
        }
    }
}

internal fun reasoningEffortDisplayLabel(value: String): String = when (value) {
    "off" -> "不思考"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "极高"
    "max" -> "最高"
    else -> "自动"
}

internal fun chatModelChoices(
    profile: ModelProfileDto,
    discoveredModels: List<String>,
): List<ModelChoice> {
    val catalog = modelCatalogForEndpoint(profile.provider, profile.baseUrl)
    val presets = catalog?.models.orEmpty()
    val presetById = presets.associateBy { it.id }
    val current = profile.model.trim()
    fun choiceFor(id: String): ModelChoice =
        presetById[id] ?: ModelChoice(
            id = id,
            title = modelTitleFor(profile.provider, profile.baseUrl, id),
        )
    val discovered = discoveredModels.map(String::trim).filter(String::isNotEmpty).distinct()
    if (discovered.isNotEmpty()) {
        return buildList {
            if (current.isNotEmpty() && current !in discovered) add(choiceFor(current))
            discovered.forEach { id ->
                val choice = choiceFor(id)
                if (choice.chatSupported) add(choice)
            }
        }.distinctBy { it.id }
    }
    return buildList {
        if (current.isNotEmpty()) add(choiceFor(current))
        presets.filter { it.chatSupported }.forEach { add(it) }
    }.distinctBy { it.id }
}
