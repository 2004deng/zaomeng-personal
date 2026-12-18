package top.wkbin.zaomeng.data.update

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import top.wkbin.zaomeng.client.platform.createClientHttpEngine
import top.wkbin.zaomeng.platform.platformIoDispatcher

/** 个人仓库里一个可安装的新版本。 */
data class AppUpdate(
    val versionName: String,
    val versionCode: Int,
    val downloadUrl: String,
    val releaseUrl: String,
    val sizeBytes: Long = 0L,
)

/**
 * 解析 GitHub `releases/latest` 的响应。
 *
 * 只接受个人仓库发布、带 `versionCode` 的正式 APK；草稿、预发布与来源不明的资源一律忽略，
 * 避免把别的仓库或半成品当成可安装版本。
 */
internal object ReleaseParser {
    private val VERSION_CODE = Regex("""versionCode\s+(\d+)""")
    private val TRUSTED_PREFIX = "https://github.com/2004deng/zaomeng-personal/releases/download/"
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String, localVersionCode: Int): AppUpdate? {
        val release = runCatching { json.decodeFromString<LatestReleaseDto>(raw) }.getOrNull() ?: return null
        if (release.draft || release.prerelease) return null
        val versionName = release.tagName.removePrefix("v").trim()
        if (versionName.isBlank()) return null
        val versionCode = VERSION_CODE.find(release.body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        if (versionCode <= localVersionCode) return null
        val asset = release.assets.firstOrNull { it.name.endsWith(".apk") } ?: return null
        if (!asset.downloadUrl.startsWith(TRUSTED_PREFIX)) return null
        return AppUpdate(
            versionName = versionName,
            versionCode = versionCode,
            downloadUrl = asset.downloadUrl,
            releaseUrl = release.htmlUrl.ifBlank { "https://github.com/2004deng/zaomeng-personal/releases" },
            sizeBytes = asset.size,
        )
    }
}

@Serializable
private data class LatestReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<ReleaseAssetDto> = emptyList(),
)

@Serializable
private data class ReleaseAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val downloadUrl: String = "",
)

/** 更新来源：便于用假实现验证界面状态，不依赖网络。 */
interface UpdateSource {
    suspend fun check(localVersionCode: Int): AppUpdate?

    suspend fun download(
        update: AppUpdate,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Path

    fun downloadedApk(versionName: String): Path?
}

/**
 * 检查个人仓库的最新发布并静默下载 APK。
 *
 * 下载先写 `.part`，完成后再原子改名；中断后再次调用会从已有字节续传。
 */
class UpdateRepository(
    private val cacheDir: Path,
    engine: HttpClientEngine = createClientHttpEngine(),
) : UpdateSource {
    private val httpClient = HttpClient(engine) { expectSuccess = false }
    private val fs = FileSystem.SYSTEM

    /** 返回比 [localVersionCode] 更新的版本；已是最新或没有可用资源时返回 null。 */
    override suspend fun check(localVersionCode: Int): AppUpdate? = withContext(platformIoDispatcher) {
        val response = httpClient.get(LATEST_RELEASE_URL) {
            header("Accept", "application/vnd.github+json")
            header("User-Agent", USER_AGENT)
        }
        if (response.status.value == 404) return@withContext null
        check(response.status.isSuccess()) { "检查更新失败：GitHub 返回 ${response.status.value}" }
        ReleaseParser.parse(response.bodyAsText(), localVersionCode)
    }

    /** 下载并返回 APK 路径；[onProgress] 回调已下载字节与总字节（未知时为 0）。 */
    override suspend fun download(
        update: AppUpdate,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Path = withContext(platformIoDispatcher) {
        val directory = cacheDir / "updates"
        fs.createDirectories(directory)
        val target = directory / "zaomeng-${update.versionName}.apk"
        val partial = directory / "zaomeng-${update.versionName}.apk.part"
        if (fs.exists(target) && fs.metadataOrNull(target)?.size == update.sizeBytes && update.sizeBytes > 0) {
            return@withContext target
        }
        val existing = if (fs.exists(partial)) fs.metadataOrNull(partial)?.size ?: 0L else 0L
        val response = httpClient.get(update.downloadUrl) {
            header("User-Agent", USER_AGENT)
            if (existing > 0) header(HttpHeaders.Range, "bytes=$existing-")
        }
        check(response.status.isSuccess()) { "下载失败：GitHub 返回 ${response.status.value}" }
        val resume = existing > 0 && response.status.value == 206
        if (existing > 0 && !resume) fs.delete(partial)
        val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
        // 重定向后的 CDN 响应可能没有 Content-Length；退回 Release 元数据里的大小，
        // 否则界面只能显示未知进度，看起来像一直卡在 0%。
        val total = when {
            resume && length > 0 -> existing + length
            length > 0 -> length
            else -> update.sizeBytes
        }
        var downloaded = if (resume) existing else 0L
        val channel = response.bodyAsChannel()
        onProgress(downloaded, total)
        fs.appendingSink(partial).buffer().use { sink ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read == -1) break
                sink.write(buffer, 0, read)
                downloaded += read
                onProgress(downloaded, total)
            }
            sink.flush()
        }
        if (update.sizeBytes > 0 && downloaded != update.sizeBytes) {
            error("下载不完整：$downloaded/${update.sizeBytes} 字节")
        }
        if (fs.exists(target)) fs.delete(target)
        fs.atomicMove(partial, target)
        target
    }

    /** 已经下载完成、可直接安装的 APK；没有则返回 null。 */
    override fun downloadedApk(versionName: String): Path? {
        val path = cacheDir / "updates" / "zaomeng-$versionName.apk"
        return path.takeIf { fs.exists(it) }
    }

    private companion object {
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/2004deng/zaomeng-personal/releases/latest"
        const val USER_AGENT = "zaomeng-personal-updater"
    }
}
