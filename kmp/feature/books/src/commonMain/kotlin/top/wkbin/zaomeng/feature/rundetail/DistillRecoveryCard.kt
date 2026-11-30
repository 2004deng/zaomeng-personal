package top.wkbin.zaomeng.feature.rundetail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.data.api.RunManifestDto

@Composable
internal fun DistillRecoveryCard(run: RunManifestDto, busy: Boolean, onResume: () -> Unit, onRetryRelations: () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("继续未完成部分", style = COUITheme.textStyles.headlineXS)
            val remaining = run.unfinishedCharacters
            if (remaining.isNotEmpty()) {
                Text("已完成人物会保留，待完成：${remaining.joinToString("、")}")
                run.progress.characterErrors.entries.take(5).forEach { (name, error) ->
                    Text("$name：$error", style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.error)
                }
                Button(onClick = onResume, enabled = !busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors()) {
                    Text(if (busy) "正在启动…" else "继续未完成人物（${remaining.size} 人）")
                }
            }
            if (run.lockedCharacters.size >= 2 && run.relationGraphStatus !in setOf("complete", "skipped")) {
                Text(if (run.relationGraphStatus == "failed") "关系图生成失败，人物资料仍可使用。" else "关系图尚未完成，可单独继续。")
                if (run.progress.graphError.isNotBlank()) {
                    Text(run.progress.graphError, style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.error)
                }
                Button(onClick = onRetryRelations, enabled = !busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors()) {
                    Text(if (busy) "正在启动…" else "单独重试关系图")
                }
            }
        }
    }
}
