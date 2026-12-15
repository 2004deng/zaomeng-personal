package top.wkbin.zaomeng.platform

import androidx.compose.runtime.Composable

/**
 * 调起系统安装器安装已下载的 APK。
 *
 * 只应传入应用私有缓存目录里的文件；Android 通过 FileProvider 授权读取，
 * 桌面端没有对应能力，调用会被忽略并记录日志。
 */
@Composable
expect fun rememberApkInstaller(): (String) -> Unit
