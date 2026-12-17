package top.wkbin.zaomeng.platform

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File

@Composable
actual fun rememberApkInstaller(): (String) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        installer@{ path ->
            val file = File(path)
            if (!file.isFile) {
                Toast.makeText(context, "安装包不存在，请重新下载。", Toast.LENGTH_LONG).show()
                return@installer
            }
            // Android 8+ 需要用户显式允许本应用安装未知来源应用，否则系统安装器不会弹出。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                Toast.makeText(context, "请允许「造梦」安装未知应用，然后重新点击安装。", Toast.LENGTH_LONG).show()
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                return@installer
            }
            try {
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    clipData = ClipData.newRawUri("zaomeng-update", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (error: Exception) {
                Toast.makeText(
                    context,
                    "无法调起系统安装器：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}
