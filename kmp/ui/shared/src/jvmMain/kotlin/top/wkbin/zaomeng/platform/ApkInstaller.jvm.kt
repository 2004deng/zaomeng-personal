package top.wkbin.zaomeng.platform

import androidx.compose.runtime.Composable

@Composable
actual fun rememberApkInstaller(): (String) -> Unit = { path ->
    println("[ApkInstaller] 桌面端不支持安装 APK：$path")
}
