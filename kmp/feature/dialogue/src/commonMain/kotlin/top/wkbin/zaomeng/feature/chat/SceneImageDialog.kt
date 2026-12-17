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
 * 场景图设置：画面描述留空时服务端按场景档案自动拼；生图模型可手填或从候选里选。
 * 选定的模型在生成时保存到全局生图模型设置，后续自动配图也使用它。
 */
@Composable
internal fun SceneImageDialog(
    state: ChatUiState,
    onPromptChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onLoadModels: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val busy = state.generatingSceneImage
    CouiAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = "生成场景图",
        confirmText = if (busy) "生成中" else "生成",
        onConfirm = onConfirm,
        confirmEnabled = !busy,
        dismissText = "取消",
        onDismiss = { if (!busy) onDismiss() },
        body = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "画面描述留空时，按当前会话的场景档案自动生成；也可在这里改成你想要的内容。",
                    style = COUITheme.textStyles.bodyXS,
                    color = COUITheme.colorScheme.labelSecondary,
                )
                CouiTextField(
                    value = state.sceneImagePromptDraft,
                    onValueChange = onPromptChange,
                    label = "画面描述（可留空）",
                    enabled = !busy,
                    singleLine = false,
                    maxLines = 4,
                )
                CouiTextField(
                    value = state.sceneImageModel,
                    onValueChange = onModelChange,
                    label = "生图模型",
                    enabled = !busy,
                    singleLine = true,
                )
                TextButton(
                    text = if (state.loadingSceneImageModels) "拉取中…" else "拉取模型列表",
                    onClick = onLoadModels,
                    enabled = !state.loadingSceneImageModels && !busy,
                    minWidth = 0.dp,
                )
                if (state.sceneImageError.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            state.sceneImageError,
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.error,
                        )
                    }
                }
                if (state.sceneImageModelOptions.isNotEmpty() || state.sceneImageModelNotice.isNotBlank()) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (state.sceneImageModelNotice.isNotBlank()) {
                            Text(
                                state.sceneImageModelNotice,
                                style = COUITheme.textStyles.bodyXS,
                                color = COUITheme.colorScheme.labelSecondary,
                            )
                        }
                        state.sceneImageModelOptions.take(16).forEach { candidate ->
                            val selected = state.sceneImageModel.trim() == candidate.id
                            TextButton(
                                text = (if (selected) "✓ " else "") + candidate.label.ifBlank { candidate.id },
                                onClick = { onModelChange(candidate.id) },
                                enabled = !busy,
                                minWidth = 0.dp,
                                textStyle = COUITheme.textStyles.bodyXS,
                            )
                            if (candidate.note.isNotBlank()) {
                                Text(
                                    candidate.note,
                                    style = COUITheme.textStyles.bodyXS,
                                    color = COUITheme.colorScheme.labelSecondary,
                                )
                            }
                        }
                    }
                }
                if (busy) {
                    Text(
                        "正在生成，通常需要几秒到一分钟。",
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
            }
        },
    )
}
