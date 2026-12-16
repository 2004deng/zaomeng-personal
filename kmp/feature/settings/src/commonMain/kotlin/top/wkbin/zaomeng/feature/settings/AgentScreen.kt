package top.wkbin.zaomeng.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.ui.coui.CouiPage
import top.wkbin.zaomeng.ui.coui.CouiTextField
import top.wkbin.zaomeng.ui.coui.CouiTopBarStyle
import top.wkbin.zaomeng.ui.coui.isWideWindow

/**
 * 定制造梦：说一句想改什么，agent 调用工具改提示词、文风或文案。
 *
 * 每一轮都列出实际调用与结果，失败也照实显示，不用弹窗。
 */
@Composable
fun AgentScreen(viewModel: AgentViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    CouiPage(
        title = "定制造梦",
        topBarStyle = CouiTopBarStyle.Small,
        onBack = onBack,
        wide = isWideWindow(),
    ) {
        item {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.messages.isEmpty()) {
                    Text(
                        "直接说想怎么改：改文风、改提示词、改报错文案都可以。改动立即生效，也可以让我还原。",
                        style = COUITheme.textStyles.bodyM,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
                state.messages.forEach { message -> AgentBubble(message) }
                if (state.error.isNotBlank()) {
                    Text(state.error, style = COUITheme.textStyles.bodyM, color = COUITheme.colorScheme.error)
                }
                CouiTextField(
                    value = state.input,
                    onValueChange = viewModel::updateInput,
                    label = "想怎么改造梦",
                    enabled = !state.running,
                    singleLine = false,
                    maxLines = 4,
                )
                Button(
                    onClick = viewModel::send,
                    enabled = !state.running && state.input.isNotBlank(),
                ) {
                    Text(if (state.running) "处理中…" else "发送")
                }
            }
        }
    }
}

@Composable
private fun AgentBubble(message: AgentMessage) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (message.role == "user") "你" else "造梦",
                style = COUITheme.textStyles.bodyXS,
                color = COUITheme.colorScheme.labelTertiary,
            )
            Text(message.text, style = COUITheme.textStyles.bodyM)
            message.steps.forEach { step ->
                Text(
                    (if (step.failed) "✗ " else "✓ ") + step.tool + "：" + step.result,
                    style = COUITheme.textStyles.bodyXS,
                    color = if (step.failed) COUITheme.colorScheme.error else COUITheme.colorScheme.labelSecondary,
                )
            }
            if (message.truncated) {
                Text(
                    "这一步没做完，可以让我继续。",
                    style = COUITheme.textStyles.bodyXS,
                    color = COUITheme.colorScheme.error,
                )
            }
        }
    }
}
