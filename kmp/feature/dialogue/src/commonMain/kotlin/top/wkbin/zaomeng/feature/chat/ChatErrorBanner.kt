package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Surface
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.theme.COUITheme

/** 页面内错误提示的可见规则：有错误文案就显示，不依赖弹窗。 */
internal fun showInlineError(state: ChatUiState): Boolean = state.error.isNotBlank()

/**
 * 页面内错误提示条，替代原先的错误 Snackbar。
 *
 * 错误不再自动弹出，但必须留在页面上可读、可关闭；这里不做自动消失，避免用户错过原因。
 */
@Composable
internal fun ChatErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        color = COUITheme.colorScheme.error.copy(alpha = 0.12f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                style = COUITheme.textStyles.description,
                color = COUITheme.colorScheme.error,
            )
            TextButton(
                text = "知道了",
                onClick = onDismiss,
                minWidth = 0.dp,
                textStyle = COUITheme.textStyles.bodyM,
            )
        }
    }
}
