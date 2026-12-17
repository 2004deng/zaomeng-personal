package top.wkbin.zaomeng.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import top.wkbin.zaomeng.data.ImageRepository
import top.wkbin.zaomeng.ui.coui.CouiPage
import top.wkbin.zaomeng.ui.coui.CouiTopBarStyle
import top.wkbin.zaomeng.ui.coui.isWideWindow

private val imagePolicyChoices = listOf(
    Triple("off", "关闭", "不自动生成配图。"),
    Triple("session", "新会话一张", "创建新会话后生成一张场景图，挂在聊天页顶部。"),
    Triple("turn", "每轮一张", "每轮回复先正常显示，配图异步生成后再插入对话。"),
)

/** 全局配图策略：off / session / turn，可在单个会话里覆盖。 */
@Composable
fun ImageSettingsScreen(
    onBack: () -> Unit,
    images: ImageRepository = koinInject(),
) {
    var policy by remember { mutableStateOf("off") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        try {
            policy = images.getPolicy().policy
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error = failure.message ?: "读取配图策略失败。"
        } finally {
            loading = false
        }
    }

    fun select(value: String) {
        if (saving || value == policy) return
        saving = true
        error = ""
        message = ""
        scope.launch {
            try {
                policy = images.savePolicy(value).policy
                message = "配图策略已保存。"
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                error = failure.message ?: "保存配图策略失败。"
            } finally {
                saving = false
            }
        }
    }

    CouiPage(
        title = "配图设置",
        topBarStyle = CouiTopBarStyle.Small,
        onBack = onBack,
        wide = isWideWindow(),
    ) {
        item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "配图策略决定什么时候自动生成图像。也可以在单个聊天会话的工具面板里单独覆盖。",
                    style = COUITheme.textStyles.bodyM,
                    color = COUITheme.colorScheme.labelSecondary,
                )
                if (loading) {
                    Text("正在读取…", style = COUITheme.textStyles.bodyM)
                } else {
                    Card {
                        CardListGroup {
                            imagePolicyChoices.forEach { (value, title, summary) ->
                                item {
                                    SettingsRow(
                                        title = title,
                                        subtitle = summary,
                                        value = if (policy == value) "已选" else if (saving) "保存中" else null,
                                        enabled = !saving,
                                        onClick = { select(value) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (error.isNotBlank()) {
                    Text(error, style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.error)
                }
                if (message.isNotBlank()) {
                    Text(message, style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.primary)
                }
            }
        }
    }
}
