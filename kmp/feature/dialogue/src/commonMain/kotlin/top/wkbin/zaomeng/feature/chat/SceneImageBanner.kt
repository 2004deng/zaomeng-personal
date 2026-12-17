package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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

/** 聊天页顶部场景图横幅，右侧提供「换场景图」。 */
@Composable
internal fun SceneImageBanner(
    bytes: ByteArray?,
    generating: Boolean,
    onRegenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(bytes) { bytes?.let { decodeImageBitmap(it) } }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .height(140.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(COUITheme.colorScheme.containerThemeHalftone),
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "场景图",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text(
                text = if (generating) "正在生成场景图…" else "场景图暂不可用",
                modifier = Modifier.align(Alignment.Center),
                style = COUITheme.textStyles.bodyM,
                color = COUITheme.colorScheme.labelSecondary,
            )
        }
        Row(
            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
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
