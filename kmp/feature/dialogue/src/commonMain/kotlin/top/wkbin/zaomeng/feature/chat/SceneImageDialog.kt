package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.Chip
import io.github.suqi8.coui.kmp.basic.CircularProgressIndicator
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Close
import io.github.suqi8.coui.kmp.icon.extended.Refresh
import io.github.suqi8.coui.kmp.overlay.OverlayBottomSheet
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.ui.coui.CouiTextField

/**
 * 场景图设置面板。
 *
 * 从屏幕底部展开，方便单手操作：标题与说明左对齐，输入区和候选模型按从上到下的
 * 阅读顺序排布，主操作固定在内容末尾。点「生成」后面板立即关闭，图片在后台生成，
 * 不会遮挡聊天输入。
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
    OverlayBottomSheet(
        show = true,
        onDismissRequest = { if (!busy) onDismiss() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 28.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "生成场景图",
                        style = COUITheme.textStyles.headlineM,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "留空时按当前会话的场景档案自动生成，也可以写下你想要的画面。",
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    enabled = !busy,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = COUIIcons.Close,
                        contentDescription = "关闭",
                        tint = COUITheme.colorScheme.labelSecondary,
                    )
                }
            }

            Spacer(Modifier.size(18.dp))
            CouiTextField(
                value = state.sceneImagePromptDraft,
                onValueChange = onPromptChange,
                label = "画面描述（可留空）",
                enabled = !busy,
                singleLine = false,
                minLines = 3,
                maxLines = 6,
            )

            Spacer(Modifier.size(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "生图模型",
                    modifier = Modifier.weight(1f),
                    style = COUITheme.textStyles.bodyS,
                    color = COUITheme.colorScheme.labelSecondary,
                )
                if (state.loadingSceneImageModels) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(6.dp))
                    Text(
                        text = "拉取中…",
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                } else {
                    IconButton(
                        onClick = onLoadModels,
                        enabled = !busy,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = COUIIcons.Refresh,
                            contentDescription = "刷新生图模型列表",
                            tint = COUITheme.colorScheme.labelSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            CouiTextField(
                value = state.sceneImageModel,
                onValueChange = onModelChange,
                label = "模型名称",
                enabled = !busy,
                singleLine = true,
            )
            val options = state.sceneImageModelOptions.take(16).distinctBy { it.id }
            if (options.isNotEmpty()) {
                Spacer(Modifier.size(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    options.forEach { candidate ->
                        val selected = state.sceneImageModel.trim() == candidate.id
                        Chip(
                            selected = selected,
                            onClick = { onModelChange(candidate.id) },
                            enabled = !busy,
                            label = candidate.label.ifBlank { candidate.id },
                        )
                    }
                }
                val selectedNote = options.firstOrNull { it.id == state.sceneImageModel.trim() }?.note
                if (!selectedNote.isNullOrBlank()) {
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = selectedNote,
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
            }
            if (state.sceneImageModelNotice.isNotBlank()) {
                Spacer(Modifier.size(8.dp))
                Text(
                    text = state.sceneImageModelNotice,
                    style = COUITheme.textStyles.bodyXS,
                    color = COUITheme.colorScheme.labelSecondary,
                )
            }
            if (state.sceneImageError.isNotBlank()) {
                Spacer(Modifier.size(10.dp))
                SelectionContainer {
                    Text(
                        text = state.sceneImageError,
                        style = COUITheme.textStyles.bodyXS,
                        color = COUITheme.colorScheme.error,
                    )
                }
            }
            if (busy) {
                Spacer(Modifier.size(10.dp))
                Text(
                    text = "正在生成，通常需要几秒到一分钟。",
                    style = COUITheme.textStyles.bodyXS,
                    color = COUITheme.colorScheme.labelSecondary,
                )
            }

            Spacer(Modifier.size(20.dp))
            Button(
                onClick = onConfirm,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (busy) "生成中…" else "生成场景图",
                    style = COUITheme.textStyles.buttonM,
                )
            }
        }
    }
}
