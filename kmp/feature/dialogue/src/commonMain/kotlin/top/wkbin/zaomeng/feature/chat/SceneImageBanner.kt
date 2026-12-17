package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.ui.graphics.decodeImageBitmap

/** 聊天页顶部场景图横幅，完整显示画面，下方提供「换场景图」。 */
@Composable
internal fun SceneImageBanner(
    bytes: ByteArray?,
    generating: Boolean,
    onRegenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(bytes) { bytes?.let { decodeImageBitmap(it) } }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // 按图片比例定高并在 140–280dp 间收敛，避免固定横幅把画面上下裁掉。
            val ratio = bitmap?.let { it.width.toFloat() / it.height.toFloat() } ?: (16f / 9f)
            val bannerHeight = (maxWidth / ratio).coerceIn(140.dp, 280.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(bannerHeight)
                    .clip(RoundedCornerShape(16.dp))
                    .background(COUITheme.colorScheme.containerThemeHalftone),
                contentAlignment = Alignment.Center,
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "场景图",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(
                        text = if (generating) "正在生成场景图…" else "场景图暂不可用",
                        style = COUITheme.textStyles.bodyM,
                        color = COUITheme.colorScheme.labelSecondary,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Button(
                onClick = onRegenerate,
                enabled = !generating,
                minWidth = 0.dp,
            ) {
                Text(if (generating) "换图中…" else "换场景图")
            }
        }
    }
}
