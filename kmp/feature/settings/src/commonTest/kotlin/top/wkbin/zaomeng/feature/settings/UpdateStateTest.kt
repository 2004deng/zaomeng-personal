package top.wkbin.zaomeng.feature.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import top.wkbin.zaomeng.data.DiagnosticsRepository
import top.wkbin.zaomeng.data.ModelSettingsRepository
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import top.wkbin.zaomeng.data.api.ModelCapabilityReportDto
import top.wkbin.zaomeng.data.api.ModelConnectionTestDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import top.wkbin.zaomeng.data.api.TestModelSettingsRequest
import top.wkbin.zaomeng.data.update.AppUpdate
import top.wkbin.zaomeng.data.update.UpdateSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateStateTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun before() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun after() {
        Dispatchers.resetMain()
    }

    @Test
    fun `finding an update downloads it silently and reports progress`() = runTest(dispatcher) {
        val source = FakeSource(NEWER)
        val vm = SettingsViewModel(EmptyModelSettings(), NoDiagnostics, source)
        advanceUntilIdle()

        vm.checkForUpdate(208)
        advanceUntilIdle()

        assertEquals(NEWER.versionName, vm.state.value.update.available?.versionName)
        assertTrue(vm.state.value.update.checked)
        // 静默下载：检查到新版本后不需要再次点击。
        assertEquals(1, source.downloads)
        assertEquals(1f, vm.state.value.update.downloaded)
        assertEquals(100L, vm.state.value.update.downloadedBytes)
        assertEquals(100L, vm.state.value.update.totalBytes)
        assertFalse(vm.state.value.update.downloading)
        assertEquals(APK_PATH, vm.state.value.update.apkPath)
        assertTrue(vm.state.value.message.contains("可以安装"))
    }

    @Test
    fun `download progress falls back to release size when response total is unknown`() = runTest(dispatcher) {
        val source = FakeSource(NEWER, reportTotal = false)
        val vm = SettingsViewModel(EmptyModelSettings(), NoDiagnostics, source)
        advanceUntilIdle()

        vm.checkForUpdate(208)
        advanceUntilIdle()

        assertEquals(1f, vm.state.value.update.downloaded)
        assertEquals(100L, vm.state.value.update.downloadedBytes)
        assertEquals(100L, vm.state.value.update.totalBytes)
    }

    @Test
    fun `up to date result keeps no download or install target`() = runTest(dispatcher) {
        val vm = SettingsViewModel(EmptyModelSettings(), NoDiagnostics, FakeSource(null))
        advanceUntilIdle()

        vm.checkForUpdate(208)
        advanceUntilIdle()
        assertNull(vm.state.value.update.available)
        assertTrue(vm.state.value.update.checked)
        assertTrue(vm.state.value.update.apkPath.isBlank())
        assertTrue(vm.state.value.message.contains("已是最新"))

        // 没有可下载版本时点击下载不能改变状态，也不能报错。
        vm.downloadUpdate()
        advanceUntilIdle()
        assertFalse(vm.state.value.update.downloading)
        assertTrue(vm.state.value.update.apkPath.isBlank())
    }

    private class FakeSource(
        private val available: AppUpdate?,
        private val reportTotal: Boolean = true,
    ) : UpdateSource {
        var downloads = 0
            private set

        override suspend fun check(localVersionCode: Int): AppUpdate? = available

        override suspend fun download(
            update: AppUpdate,
            onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        ): Path {
            downloads += 1
            val total = if (reportTotal) update.sizeBytes else 0L
            onProgress(update.sizeBytes / 2, total)
            onProgress(update.sizeBytes, total)
            return APK_PATH.toPath()
        }

        override fun downloadedApk(versionName: String): Path? = null
    }

    private class EmptyModelSettings : ModelSettingsRepository {
        override suspend fun discoverModels(request: DiscoverModelsRequest): List<String> = emptyList()
        override suspend fun getModelSettings(): ModelSettingsDto = ModelSettingsDto()
        override suspend fun saveModelSettings(request: SaveModelSettingsRequest): ModelSettingsDto = ModelSettingsDto()
        override suspend fun testModelSettings(request: TestModelSettingsRequest): ModelConnectionTestDto = ModelConnectionTestDto(ok = true)
        override suspend fun detectModelCapabilities(request: TestModelSettingsRequest): ModelCapabilityReportDto = ModelCapabilityReportDto(ok = true)
        override suspend fun activateModelProfile(profileId: String): ModelSettingsDto = ModelSettingsDto()
        override suspend fun deleteModelProfile(profileId: String): ModelSettingsDto = ModelSettingsDto()
    }

    private object NoDiagnostics : DiagnosticsRepository {
        override suspend fun exportDiagnostics(destination: Sink): Long = 0L
    }

    private companion object {
        val NEWER = AppUpdate(
            versionName = "2.1.17-personal.43",
            versionCode = 209,
            downloadUrl = "https://github.com/2004deng/zaomeng-personal/releases/download/v2.1.17-personal.43/androidApp-release.apk",
            releaseUrl = "https://github.com/2004deng/zaomeng-personal/releases/tag/v2.1.17-personal.43",
            sizeBytes = 100L,
        )
        const val APK_PATH = "/cache/updates/zaomeng-2.1.17-personal.43.apk"
    }
}
