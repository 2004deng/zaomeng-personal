package top.wkbin.zaomeng.feature.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okio.Path.Companion.toPath
import okio.Sink
import top.wkbin.zaomeng.data.DiagnosticsRepository
import top.wkbin.zaomeng.data.update.UpdateRepository
import top.wkbin.zaomeng.data.update.UpdateSource
import top.wkbin.zaomeng.data.ModelSettingsRepository
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import top.wkbin.zaomeng.data.api.ModelCapabilityReportDto
import top.wkbin.zaomeng.data.api.ModelConnectionTestDto
import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.modelReasoningEfforts
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import top.wkbin.zaomeng.data.api.TestModelSettingsRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ModelProfileParametersTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setup() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `editor passes the same unsaved controls to save connection test and capability detection`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()
        assertEquals("0.4", editor.state.value.temperature)
        assertFalse(editor.state.value.isDirty)
        editor.updateTemperature("0.25")
        editor.updateMaxTokens("512")
        editor.updateReasoningEffort("high")
        editor.updateTokenParameter("max_completion_tokens")
        editor.updateResponseFormatMode("prompt_only")
        assertTrue(editor.state.value.isDirty)
        editor.testConnection()
        advanceUntilIdle()
        editor.save()
        advanceUntilIdle()
        editor.detectCapabilities()
        advanceUntilIdle()
        val saved = requireNotNull(repository.saved)
        listOf(requireNotNull(repository.tested), requireNotNull(repository.detected)).forEach {
            assertEquals(saved.temperature, it.temperature)
            assertEquals(saved.maxTokens, it.maxTokens)
            assertEquals(saved.reasoningEffort, it.reasoningEffort)
            assertEquals(saved.tokenParameter, it.tokenParameter)
            assertEquals(saved.responseFormatMode, it.responseFormatMode)
            assertEquals(saved.requestTimeoutSeconds, it.requestTimeoutSeconds)
        }
        assertEquals(0.25, saved.temperature)
    }

    @Test
    fun `kimi shows and sends fixed temperature for legacy and empty values`() = runTest(dispatcher) {
        listOf(0.4, null).forEach { storedTemperature ->
            val repository = RecordingModelSettingsRepository(senseNovaProfile("kimi-k3", storedTemperature))
            val editor = ModelProfileEditorViewModel(repository, "test")
            advanceUntilIdle()
            assertEquals("1.0", editor.state.value.displayedTemperature)
            assertFalse(editor.state.value.temperatureEditable)
            assertFalse(editor.state.value.isDirty)
            editor.updateTemperature("0.2")
            assertEquals(storedTemperature?.toString().orEmpty(), editor.state.value.temperature)
            editor.testConnection()
            advanceUntilIdle()
            editor.detectCapabilities()
            advanceUntilIdle()
            editor.save()
            advanceUntilIdle()
            assertEquals(1.0, repository.tested?.temperature)
            assertEquals(1.0, repository.detected?.temperature)
            assertEquals(1.0, repository.saved?.temperature)
        }
    }

    @Test
    fun `switching away from kimi restores editable temperature without losing the draft`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()
        editor.updateTemperature("0.25")
        editor.updateBaseUrl("https://token.sensenova.cn/v1")
        editor.updateModel("kimi-k3")
        assertEquals("1.0", editor.state.value.displayedTemperature)
        assertFalse(editor.state.value.temperatureEditable)
        editor.updateModel("sensenova-6.8-flash-lite")
        assertTrue(editor.state.value.temperatureEditable)
        assertEquals("0.25", editor.state.value.displayedTemperature)
        editor.updateTemperature("0.6")
        editor.testConnection()
        advanceUntilIdle()
        assertEquals(0.6, repository.tested?.temperature)
        editor.updateModel("kimi-k3")
        editor.updateBaseUrl("https://other.example/v1")
        assertTrue(editor.state.value.temperatureEditable)
        assertEquals("0.6", editor.state.value.displayedTemperature)
        editor.updateTemperature("0.3")
        editor.save()
        advanceUntilIdle()
        assertEquals(0.3, repository.saved?.temperature)
    }

    @Test
    fun `glm legacy off and capability recommendation normalize to auto`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository(senseNovaProfile("glm-5.3", 0.4)).apply {
            capabilityReport = ModelCapabilityReportDto(ok = true, recommendedReasoningEffort = "off")
        }
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()
        assertEquals("auto", editor.state.value.reasoningEffort)
        assertTrue(editor.state.value.requestConstraints.thinkingRequired)
        assertFalse(modelReasoningEfforts("openai-compatible", editor.state.value.baseUrl, "glm-5.3").contains("off"))
        editor.updateReasoningEffort("off")
        editor.testConnection()
        advanceUntilIdle()
        editor.detectCapabilities()
        advanceUntilIdle()
        editor.applyCapabilityRecommendation()
        assertEquals("auto", editor.state.value.reasoningEffort)
        editor.save()
        advanceUntilIdle()
        assertEquals("auto", repository.tested?.reasoningEffort)
        assertEquals("auto", repository.detected?.reasoningEffort)
        assertEquals("auto", repository.saved?.reasoningEffort)
        editor.updateModel("glm-5.2")
        editor.updateReasoningEffort("off")
        assertEquals("off", editor.state.value.reasoningEffort)
        editor.updateModel("glm-5.3")
        assertEquals("auto", editor.state.value.reasoningEffort)
        editor.updateReasoningEffort("max")
        assertEquals("max", editor.state.value.reasoningEffort)
    }

    @Test
    fun `same named models at other providers keep editable temperature and shortcut controls`() = runTest(dispatcher) {
        listOf("kimi-k3", "glm-5.3").forEach { model ->
            val repository = RecordingModelSettingsRepository(
                senseNovaProfile(model, 0.4).copy(baseUrl = "https://other.example/v1"),
            )
            val editor = ModelProfileEditorViewModel(repository, "test")
            advanceUntilIdle()
            assertTrue(editor.state.value.temperatureEditable)
            assertEquals("0.4", editor.state.value.displayedTemperature)
            assertFalse(editor.state.value.requestConstraints.thinkingRequired)
            editor.updateTemperature("0.2")
            editor.detectCapabilities()
            advanceUntilIdle()
            assertEquals(0.2, repository.detected?.temperature)
            val settings = SettingsViewModel(repository, object : DiagnosticsRepository {
                override suspend fun exportDiagnostics(destination: Sink) = 0L
            }, testUpdater())
            advanceUntilIdle()
            settings.testConnection()
            advanceUntilIdle()
            settings.save()
            advanceUntilIdle()
            assertEquals(0.4, repository.tested?.temperature)
            assertEquals(0.4, repository.saved?.temperature)
            assertEquals("off", repository.tested?.reasoningEffort)
            assertEquals("off", repository.saved?.reasoningEffort)
        }
    }

    @Test
    fun `settings shortcuts use the same fixed temperature and required thinking as editor`() = runTest(dispatcher) {
        listOf(0.4, null).forEach { storedTemperature ->
            val repository = RecordingModelSettingsRepository(senseNovaProfile("kimi-k3", storedTemperature))
            val settings = SettingsViewModel(repository, object : DiagnosticsRepository {
                override suspend fun exportDiagnostics(destination: Sink) = 0L
            }, testUpdater())
            advanceUntilIdle()
            settings.testConnection()
            advanceUntilIdle()
            settings.save()
            advanceUntilIdle()
            assertEquals(1.0, repository.tested?.temperature)
            assertEquals(1.0, repository.saved?.temperature)
            settings.updateBaseUrl("https://other.example/v1")
            settings.testConnection()
            advanceUntilIdle()
            assertEquals(storedTemperature, repository.tested?.temperature)
        }
        val repository = RecordingModelSettingsRepository(senseNovaProfile("glm-5.3", 0.4))
        val settings = SettingsViewModel(repository, object : DiagnosticsRepository {
            override suspend fun exportDiagnostics(destination: Sink) = 0L
        }, testUpdater())
        advanceUntilIdle()
        settings.testConnection()
        advanceUntilIdle()
        settings.save()
        advanceUntilIdle()
        assertEquals("auto", repository.tested?.reasoningEffort)
        assertEquals("auto", repository.saved?.reasoningEffort)
    }

    @Test
    fun `failed capability detection does not overwrite unsaved profile settings`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository().apply {
            capabilityReport = ModelCapabilityReportDto(
                ok = false,
                recommendedMaxTokens = 8192,
                recommendedReasoningEffort = "off",
                recommendedTokenParameter = "max_tokens",
                recommendedResponseFormatMode = "prompt_only",
                warnings = listOf("HTTP 429 rate limited"),
            )
        }
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()

        editor.updateMaxTokens("1536")
        editor.updateReasoningEffort("high")
        editor.updateTokenParameter("max_completion_tokens")
        editor.updateResponseFormatMode("json_object")
        val before = editor.state.value

        editor.detectCapabilities()
        advanceUntilIdle()
        editor.applyCapabilityRecommendation()

        val after = editor.state.value
        assertEquals(before.maxTokens, after.maxTokens)
        assertEquals(before.reasoningEffort, after.reasoningEffort)
        assertEquals(before.tokenParameter, after.tokenParameter)
        assertEquals(before.responseFormatMode, after.responseFormatMode)
        assertEquals(before.isDirty, after.isDirty)
        assertEquals(repository.capabilityReport, after.capabilityReport)
    }

    @Test
    fun `invalid temperature is rejected without silently changing its value`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()
        listOf("-0.5", "2.1", "NaN", "1..2", "abc").forEach {
            editor.updateTemperature(it)
            editor.testConnection()
            advanceUntilIdle()
            assertEquals(it, editor.state.value.temperature)
            assertTrue(editor.state.value.error.contains("温度"))
            assertEquals(null, repository.tested)
        }
        editor.updateTemperature("")
        editor.save()
        advanceUntilIdle()
        assertEquals(null, requireNotNull(repository.saved).temperature)
    }

    @Test
    fun `settings shortcut preserves advanced profile parameters in test and save`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository()
        val settings = SettingsViewModel(repository, object : DiagnosticsRepository {
            override suspend fun exportDiagnostics(destination: Sink) = 0L
        }, testUpdater())
        advanceUntilIdle()
        settings.testConnection()
        advanceUntilIdle()
        settings.save()
        advanceUntilIdle()
        assertEquals(0.4, repository.tested?.temperature)
        assertEquals(0.4, repository.saved?.temperature)
        assertEquals("high", repository.tested?.reasoningEffort)
        assertEquals("json_object", repository.tested?.responseFormatMode)
    }

    @Test
    fun `failed connection test is shown as an error instead of success`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository().apply {
            connectionTest = ModelConnectionTestDto(
                ok = false,
                provider = "openai",
                model = "gpt-5",
                message = "模型服务限流（429）：请稍后重试。",
            )
        }
        val editor = ModelProfileEditorViewModel(repository, "test")
        advanceUntilIdle()

        editor.testConnection()
        advanceUntilIdle()

        assertFalse(editor.state.value.testing)
        assertEquals("模型服务限流（429）：请稍后重试。", editor.state.value.error)
        assertEquals("", editor.state.value.message)
    }

    @Test
    fun `settings shortcut reports failed connection test as an error`() = runTest(dispatcher) {
        val repository = RecordingModelSettingsRepository().apply {
            connectionTest = ModelConnectionTestDto(ok = false, message = "401 Unauthorized")
        }
        val settings = SettingsViewModel(repository, object : DiagnosticsRepository {
            override suspend fun exportDiagnostics(destination: Sink) = 0L
        }, testUpdater())
        advanceUntilIdle()

        settings.testConnection()
        advanceUntilIdle()

        assertFalse(settings.state.value.testing)
        assertEquals("401 Unauthorized", settings.state.value.error)
        assertEquals("", settings.state.value.message)
    }
}

private fun senseNovaProfile(model: String, temperature: Double?) = ModelProfileDto(
    profileId = "test", name = "Test", provider = "openai-compatible", model = model,
    baseUrl = "https://token.sensenova.cn/v1", temperature = temperature, reasoningEffort = "off",
)

private class RecordingModelSettingsRepository(
    profile: ModelProfileDto = ModelProfileDto(
        profileId = "test", name = "Test", provider = "openai", model = "gpt-5",
        maxTokens = 1024, temperature = 0.4, reasoningEffort = "high",
        responseFormatMode = "json_object", requestTimeoutSeconds = 120,
    ),
) : ModelSettingsRepository {
    private val settings = ModelSettingsDto(activeProfileId = "test", profiles = listOf(profile))
    var saved: SaveModelSettingsRequest? = null
    var tested: TestModelSettingsRequest? = null
    var detected: TestModelSettingsRequest? = null
    var capabilityReport = ModelCapabilityReportDto(ok = true)
    var connectionTest = ModelConnectionTestDto(ok = true)
    override suspend fun getModelSettings() = settings
    override suspend fun discoverModels(request: DiscoverModelsRequest) = emptyList<String>()
    override suspend fun saveModelSettings(request: SaveModelSettingsRequest): ModelSettingsDto {
        saved = request
        return settings
    }
    override suspend fun testModelSettings(request: TestModelSettingsRequest): ModelConnectionTestDto {
        tested = request
        return connectionTest
    }
    override suspend fun detectModelCapabilities(request: TestModelSettingsRequest): ModelCapabilityReportDto {
        detected = request
        return capabilityReport
    }
    override suspend fun activateModelProfile(profileId: String) = settings
    override suspend fun deleteModelProfile(profileId: String) = settings
}

private fun testUpdater(): UpdateSource = UpdateRepository("/tmp/zaomeng-settings-test".toPath())
