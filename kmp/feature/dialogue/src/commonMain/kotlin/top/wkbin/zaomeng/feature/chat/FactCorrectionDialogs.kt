package top.wkbin.zaomeng.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Checkbox
import io.github.suqi8.coui.kmp.basic.Chip
import io.github.suqi8.coui.kmp.basic.CircularProgressIndicator
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextButton
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.data.api.FactCorrectionDto
import top.wkbin.zaomeng.ui.coui.CouiAlertDialog
import top.wkbin.zaomeng.ui.coui.CouiTextField
import top.wkbin.zaomeng.ui.format.toLocalDateTimeDisplay

@Composable
internal fun FactCorrectionEditor(
    draft: FactCorrectionDraft,
    onTextChange: (String) -> Unit,
    onScopeChange: (String) -> Unit,
    onToggleCandidate: (String) -> Unit,
    onRetryPreview: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    var candidateQuery by remember(draft.operationId) { mutableStateOf("") }
    var visibleCandidateCount by remember(draft.operationId, candidateQuery) { mutableStateOf(20) }
    CouiAlertDialog(
        title = "纠正剧情事实",
        summary = "纠正会优先用于后续生成，原聊天记录保留。",
        confirmText = when { draft.saving -> "保存中…"; draft.saveAttempted -> "重试核对"; else -> "保存纠正" },
        confirmEnabled = draft.canSave,
        onConfirm = onSave,
        onDismissRequest = { if (!draft.loading && !draft.saving) onDismiss() },
        onDismiss = { if (!draft.loading && !draft.saving) onDismiss() },
        body = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("来源 · ${draft.source.speaker}", style = COUITheme.textStyles.buttonM)
                Text(draft.source.message.take(2000), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                CouiTextField(
                    value = draft.text,
                    onValueChange = onTextChange,
                    label = "正确的事实",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = draft.editable,
                    singleLine = false,
                    minLines = 3,
                    maxLines = 6,
                )
                Text("例如：甲目前还不知道乙的真实身份。${draft.text.length}/1000", style = COUITheme.textStyles.bodyXS)
                Text("作用范围", style = COUITheme.textStyles.buttonM)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(selected = draft.scope == "session", onClick = { onScopeChange("session") }, enabled = draft.editable, label = "仅当前分支")
                    Chip(selected = draft.scope == "run", onClick = { onScopeChange("run") }, enabled = draft.editable, label = "本书全部会话")
                }
                Text(
                    if (draft.scope == "run") "本书现有及新建会话都会使用这条纠正，包括其他分支。"
                    else "只对当前分支生效；以后从保留该来源消息的位置创建分支时会继承。",
                    style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary,
                )
                if (draft.loading) {
                    CircularProgressIndicator()
                    Text("正在核对来源与相关记忆…")
                } else if (draft.preview != null) {
                    Text("停用与此纠正冲突的旧条目", style = COUITheme.textStyles.buttonM)
                    Text("只勾选确实冲突的内容。撤销纠正后这些条目可恢复使用。", style = COUITheme.textStyles.bodyXS)
                    val candidates = draft.preview.candidates.filter { candidateQuery.isBlank() || it.text.contains(candidateQuery, ignoreCase = true) }
                    CouiTextField(value = candidateQuery, onValueChange = { candidateQuery = it }, label = "查找旧记忆或事实", modifier = Modifier.fillMaxWidth())
                    Text("已选择 ${draft.selected.size}/60 项", style = COUITheme.textStyles.bodyXS)
                    if (candidates.isEmpty()) Text("没有可选择的相关条目，保存后直接使用正确事实。", style = COUITheme.textStyles.bodyXS)
                    candidates.take(visibleCandidateCount).forEach { candidate ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                            Checkbox(
                                state = ToggleableState(candidate.selectionKey() in draft.selected),
                                onClick = { onToggleCandidate(candidate.selectionKey()) },
                                enabled = draft.editable,
                            )
                            Column(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(candidate.kind.candidateLabel(), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.primary)
                                Text(candidate.text, style = COUITheme.textStyles.bodyS)
                            }
                        }
                    }
                    if (candidates.size > visibleCandidateCount) TextButton(text = "显示更多（还有 ${candidates.size - visibleCandidateCount} 项）", onClick = { visibleCandidateCount += 20 })
                }
                if (draft.error.isNotBlank()) {
                    Text(draft.error, style = COUITheme.textStyles.bodyS, color = COUITheme.colorScheme.error)
                    if (draft.preview == null && !draft.loading) TextButton(text = "重新读取", onClick = onRetryPreview)
                }
            }
        },
    )
}

@Composable
internal fun FactCorrectionsDialog(
    state: ChatUiState,
    onRefresh: () -> Unit,
    onUndo: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var pendingUndo by remember(state.runId, state.sessionId) { mutableStateOf<FactCorrectionDto?>(null) }
    var visibleHistoryCount by remember(state.runId, state.sessionId) { mutableStateOf(20) }
    val busy = state.toolBusy.startsWith("fact_")
    CouiAlertDialog(
        title = "事实纠错记录",
        summary = "显示本书通用纠正与当前分支的纠正。",
        confirmText = "关闭",
        confirmEnabled = !busy,
        onConfirm = onDismiss,
        dismissText = null,
        onDismissRequest = { if (!busy) onDismiss() },
        body = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(text = if (busy) "处理中…" else "刷新记录", onClick = onRefresh, enabled = !busy)
                if (state.factCorrectionsError.isNotBlank()) Text(state.factCorrectionsError, color = COUITheme.colorScheme.error)
                if (state.factCorrections.isEmpty() && !busy && state.factCorrectionsError.isBlank()) {
                    Text("还没有纠错记录。长按一条消息，选择「纠正事实」。")
                }
                val sorted = state.factCorrections.sortedByDescending { it.createdAt }
                sorted.take(visibleHistoryCount).forEach { correction ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${if (correction.scope == "run") "本书全部会话" else "当前分支"} · ${if (correction.status == "active") "生效中" else "已撤销"}",
                            style = COUITheme.textStyles.buttonM,
                            color = if (correction.status == "active") COUITheme.colorScheme.primary else COUITheme.colorScheme.labelSecondary,
                        )
                        Text(correction.text, style = COUITheme.textStyles.bodyM)
                        Text("来源 · ${correction.sourceSpeaker}：${correction.sourceMessage}", style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                        val count = correction.replacedMemoryIds.size + correction.replacedAutomaticMemoryIds.size + correction.replacedWorldFactIds.size
                        Text("${correction.createdAt.toLocalDateTimeDisplay("时间未记录")} · ${if (correction.status == "active") "停用" else "曾停用"} $count 项旧内容", style = COUITheme.textStyles.bodyXS)
                        if (correction.status == "active") {
                            if (pendingUndo?.correctionId == correction.correctionId) {
                                Text(
                                    if (correction.scope == "run") "撤销会停止在本书所有会话中应用这条纠正，并恢复它停用的旧条目。"
                                    else "撤销会停止在当前分支应用这条纠正，并恢复它停用的旧条目。",
                                    style = COUITheme.textStyles.bodyXS,
                                )
                                Row {
                                    TextButton(text = "取消", onClick = { pendingUndo = null }, enabled = !busy)
                                    TextButton(text = "确认撤销", onClick = { pendingUndo = null; onUndo(correction.correctionId) }, enabled = !busy)
                                }
                            } else TextButton(text = "撤销纠正", onClick = { pendingUndo = correction }, enabled = !busy)
                        }
                        HorizontalDivider()
                    }
                }
                if (sorted.size > visibleHistoryCount) TextButton(text = "显示更早记录", onClick = { visibleHistoryCount += 20 })
            }
        },
    )
}

private fun String.candidateLabel(): String = when (this) {
    "memory" -> "固定记忆"
    "automatic_memory" -> "自动记忆"
    "world_fact" -> "剧情事实"
    else -> "相关内容"
}
