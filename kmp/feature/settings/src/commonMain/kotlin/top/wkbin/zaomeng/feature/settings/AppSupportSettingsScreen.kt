package top.wkbin.zaomeng.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.theme.COUITheme
import top.wkbin.zaomeng.app.shared.AppMetadata
import top.wkbin.zaomeng.platform.rememberApkInstaller
import top.wkbin.zaomeng.platform.rememberFileExporter
import top.wkbin.zaomeng.platform.rememberOpenExternalUrl
import top.wkbin.zaomeng.platform.rememberToast
import top.wkbin.zaomeng.ui.coui.CouiPage
import top.wkbin.zaomeng.ui.coui.CouiTopBarStyle
import top.wkbin.zaomeng.ui.coui.isWideWindow

@Composable
fun AppSupportSettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val fileExporter = rememberFileExporter(
        onSave = { sink -> viewModel.exportDiagnostics(sink) },
        onCancelled = {},
    )
    val openExternalUrl = rememberOpenExternalUrl()
    val installApk = rememberApkInstaller()
    val toast = rememberToast()
    // 进入页面时静默检查一次；本次会话已经查过就不再重复请求，避免触发 GitHub 限流。
    LaunchedEffect(Unit) {
        if (!viewModel.state.value.update.checked) viewModel.checkForUpdate(AppMetadata.VERSION_CODE)
    }
    CouiPage(
        title = "应用与支持",
        topBarStyle = CouiTopBarStyle.Small,
        onBack = onBack,
        wide = isWideWindow(),
    ) {
        item {
            SettingsSupportGroup(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                state = state,
                onExportDiagnostics = { fileExporter("zaomeng-diagnostics.json", "application/json") },
                onCheckUpdate = { viewModel.checkForUpdate(AppMetadata.VERSION_CODE) },
                onDownloadUpdate = viewModel::downloadUpdate,
                onInstallUpdate = {
                    state.update.apkPath.takeIf { it.isNotBlank() }?.let(installApk)
                },
                onOpenOfficialWebsite = { openExternalUrl(SupportLinks.RELEASES) },
                onOpenProject = { openExternalUrl(SupportLinks.PROJECT) },
                onOpenPackageLibrary = { openExternalUrl(SupportLinks.LIBRARY) },
                onJoinQqGroup = {
                    try {
                        openExternalUrl(
                            "mqqapi://card/show_pslcard?src_type=internal&version=1&uin=1090225658&card_type=group&source=qrcode",
                        )
                    } catch (_: Exception) {
                        toast("未检测到 QQ，请搜索群号 1090225658 加入。")
                    }
                },
            )
        }
    }
}

@Composable
private fun SettingsSupportGroup(
    modifier: Modifier = Modifier,
    state: SettingsUiState,
    onExportDiagnostics: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onOpenOfficialWebsite: () -> Unit,
    onOpenProject: () -> Unit,
    onOpenPackageLibrary: () -> Unit,
    onJoinQqGroup: () -> Unit,
) {
    val update = state.update
    val available = update.available
    Card(modifier = modifier) {
        CardListGroup {
            item {
                SettingsRow(
                    title = "运行诊断",
                    subtitle = "导出启动自检、任务状态与模型连接摘要，不包含密钥或小说内容。",
                    value = if (state.exportingDiagnostics) "导出中" else "导出",
                    enabled = !state.exportingDiagnostics,
                    onClick = onExportDiagnostics,
                )
            }
            item {
                SettingsRow(
                    title = "检查更新",
                    // 检查或下载失败时直接显示原因，不用弹窗。
                    subtitle = state.error.ifBlank { updateSubtitle(update) },
                    value = if (update.checking) "检查中" else null,
                    enabled = !update.checking && !update.downloading,
                    onClick = onCheckUpdate,
                )
            }
            if (available != null && update.apkPath.isBlank()) {
                item {
                    SettingsRow(
                        title = "下载新版本",
                        subtitle = if (update.downloading) {
                            downloadProgressText(update)
                        } else {
                            "v" + available.versionName + "（" + available.versionCode + "）"
                        },
                        value = if (update.downloading) percentText(update.downloaded) else "下载",
                        enabled = !update.downloading,
                        onClick = onDownloadUpdate,
                    )
                }
                if (update.downloading) {
                    item { UpdateProgress(update.downloaded) }
                }
            }
            if (update.apkPath.isNotBlank()) {
                item {
                    SettingsRow(
                        title = "安装新版本",
                        subtitle = "已下载完成，点击调起系统安装器",
                        value = "安装",
                        onClick = onInstallUpdate,
                    )
                }
            }
            item {
                SettingsRow(
                    title = "发布页",
                    subtitle = SupportLinks.RELEASES_LABEL,
                    onClick = onOpenOfficialWebsite,
                )
            }
            item {
                SettingsRow(
                    title = "项目地址",
                    subtitle = SupportLinks.PROJECT_LABEL,
                    onClick = onOpenProject,
                )
            }
            item {
                SettingsRow(
                    title = "书卷包地址",
                    subtitle = SupportLinks.LIBRARY_LABEL,
                    onClick = onOpenPackageLibrary,
                )
            }
            item {
                SettingsRow(
                    title = "版本信息",
                    subtitle = "v${AppMetadata.VERSION_NAME}（${AppMetadata.VERSION_CODE}）· 构建于 ${AppMetadata.BUILD_TIME_TEXT}",
                )
            }
            item {
                SettingsRow(
                    title = "加入 QQ 群",
                    subtitle = "交流群：1090225658",
                    onClick = onJoinQqGroup,
                )
            }
        }
    }
}

private fun updateSubtitle(update: UpdateUiState): String = when {
    update.downloading -> "正在下载，完成后可安装"
    update.available != null -> "发现新版本 v" + update.available.versionName
    update.checked -> "已是最新版本"
    else -> "检查个人仓库的最新发布"
}

private fun percentText(downloaded: Float): String =
    if (downloaded < 0f) {
        "下载中"
    } else {
        val tenths = (downloaded * 1000).toInt().coerceIn(0, 1000)
        "${tenths / 10}.${tenths % 10}%"
    }

private fun bytesText(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> {
        val tenths = (bytes * 10 + 512 * 1024) / (1024 * 1024)
        "${tenths / 10}.${tenths % 10} MB"
    }
    bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
    else -> "$bytes B"
}

private fun downloadProgressText(update: UpdateUiState): String {
    val done = bytesText(update.downloadedBytes)
    return if (update.totalBytes > 0L) "$done / ${bytesText(update.totalBytes)}" else "已下载 $done"
}

/** 下载进度条：总大小未知时只显示底槽，避免给出假进度。 */
@Composable
private fun UpdateProgress(downloaded: Float) {
    val fraction = if (downloaded < 0f) 0f else downloaded.coerceIn(0f, 1f)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 12.dp)
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(COUITheme.colorScheme.labelTertiary.copy(alpha = 0.2f)),
    ) {
        if (fraction > 0f) {
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .fillMaxHeight()
                    .background(COUITheme.colorScheme.primary),
            )
        }
    }
}

/**
 * 应用与支持页的对外链接。
 *
 * 项目与发布页指向个人仓库；书卷包仍以上游仓库为准，因为在线书库实际从那里读取
 * `index.json` 与书卷包，改成本地并不存在的地址会让下载入口失效。
 */
internal object SupportLinks {
    const val PROJECT = "https://github.com/2004deng/zaomeng-personal"
    const val RELEASES = "$PROJECT/releases"
    const val LIBRARY = "https://github.com/wkbin/zaomeng-library"
    const val PROJECT_LABEL = "github.com/2004deng/zaomeng-personal"
    const val RELEASES_LABEL = "github.com/2004deng/zaomeng-personal/releases"
    const val LIBRARY_LABEL = "github.com/wkbin/zaomeng-library"
}
