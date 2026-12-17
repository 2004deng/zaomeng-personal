package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.ui.coui.CouiAlertDialog
import top.wkbin.zaomeng.ui.coui.CouiTextField

/**
 * 对话渠道（模型档案）与模型切换。
 *
 * 渠道切换只改变当前生效的档案；选定模型后会保存到当前档案并立即用于后续对话。
 */
@Composable
internal fun ChatModelDialog(
    state: ChatUiState,
    onDraftChange: (String) -> Unit,
    onSelectProfile: (String) -> Unit,
    onDiscoverModels: () -> Unit,
    onSelectModel: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val busy = state.chatModelLoading || state.chatModelSwitching
    CouiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = "对话渠道与模型",
        confirmText = "关闭",
        onConfirm = { if (!busy) onDismiss() },
        confirmEnabled = !busy,
        dismissText = null,
        body = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.chatModelError.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            state.chatModelError,
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.error,
                        )
                    }
                }
                Text(
                    "渠道（模型档案）",
                    style = COUITheme.textStyles.headlineXS,
                )
                if (state.chatModelLoading && state.chatModelSettings == null) {
                    Text("正在读取模型设置…", style = COUITheme.textStyles.bodyM)
                }
                val settings = state.chatModelSettings
                if (settings != null && settings.profiles.isEmpty()) {
                    Text(
                        "还没有模型档案，请先在 设置 → 模型档案 中创建。",
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
                settings?.profiles.orEmpty().forEach { profile ->
                    val active = profile.profileId == settings?.activeProfileId
                    TextButton(
                        text = (if (active) "✓ " else "") +
                            profile.name.ifBlank { profile.provider.ifBlank { profile.profileId } },
                        onClick = { onSelectProfile(profile.profileId) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        minWidth = 0.dp,
                    )
                    Text(
                        listOf(profile.provider, profile.model, profile.baseUrl)
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
                Text("模型", style = COUITheme.textStyles.headlineXS)
                CouiTextField(
                    value = state.chatModelDraft,
                    onValueChange = onDraftChange,
                    label = "模型名称",
                    enabled = !busy,
                    singleLine = true,
                )
                TextButton(
                    text = if (state.chatModelSwitching) "切换中…" else "使用此模型",
                    onClick = { onSelectModel(state.chatModelDraft) },
                    enabled = !busy && state.chatModelDraft.isNotBlank(),
                    minWidth = 0.dp,
                )
                TextButton(
                    text = if (state.chatModelDiscovering) "拉取中…" else "拉取模型列表",
                    onClick = onDiscoverModels,
                    enabled = !busy && !state.chatModelDiscovering && settings != null,
                    minWidth = 0.dp,
                )
                state.chatModelOptions.forEach { modelId ->
                    val selected = state.chatModelDraft.trim() == modelId
                    TextButton(
                        text = (if (selected) "✓ " else "") + modelId,
                        onClick = { onSelectModel(modelId) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        minWidth = 0.dp,
                    )
                }
                Text(
                    "切换渠道只会切换当前生效的模型档案；点选模型会保存到该档案并立即用于后续对话。正在生成的一轮仍按发送时的配置完成。",
                    style = COUITheme.textStyles.bodyXS,
                    color = COUITheme.colorScheme.labelSecondary,
                )
            }
        },
    )
}
