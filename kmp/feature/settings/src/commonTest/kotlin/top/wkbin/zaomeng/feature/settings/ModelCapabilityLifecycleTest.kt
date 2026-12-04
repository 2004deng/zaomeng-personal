package top.wkbin.zaomeng.feature.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import top.wkbin.zaomeng.data.ModelSettingsRepository
import top.wkbin.zaomeng.data.api.DiscoverModelsRequest
import top.wkbin.zaomeng.data.api.ModelCapabilityReportDto
import top.wkbin.zaomeng.data.api.ModelConnectionTestDto
import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import top.wkbin.zaomeng.data.api.TestModelSettingsRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class ModelCapabilityLifecycleTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setup() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `stale capability report is discarded after changing model and endpoint`() = runTest(dispatcher) {
        val repository = LifecycleModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "p")
        advanceUntilIdle()

        editor.detectCapabilities()
        runCurrent()

        editor.updateModel("model-b")
        editor.updateBaseUrl("https://second.invalid/v1")
        repository.reportFor("model-a").complete(
            successfulReport(
                model = "model-a",
                maxTokens = 8192,
                tokenParameter = "max_completion_tokens",
                responseFormatMode = "json_object",
            ),
        )
        advanceUntilIdle()

        val afterDetection = editor.state.value
        assertEquals("model-b", afterDetection.model)
        assertEquals("https://second.invalid/v1", afterDetection.baseUrl)
        assertEquals(null, afterDetection.capabilityReport)
        assertFalse(afterDetection.detecting)
        assertEquals("1024", afterDetection.maxTokens)
        assertEquals("max_tokens", afterDetection.tokenParameter)
        assertEquals("auto", afterDetection.responseFormatMode)

        editor.applyCapabilityRecommendation()

        val afterApply = editor.state.value
        assertEquals("model-b", afterApply.model)
        assertEquals("https://second.invalid/v1", afterApply.baseUrl)
        assertEquals("1024", afterApply.maxTokens)
        assertEquals("max_tokens", afterApply.tokenParameter)
        assertEquals("auto", afterApply.responseFormatMode)
    }

    @Test
    fun `completed report is cleared when API key changes`() = runTest(dispatcher) {
        val repository = LifecycleModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "p")
        advanceUntilIdle()

        editor.detectCapabilities()
        runCurrent()
        repository.reportFor("model-a").complete(successfulReport(model = "model-a"))
        advanceUntilIdle()
        assertEquals("model-a", editor.state.value.capabilityReport?.model)

        editor.updateApiKey("test-placeholder")
        assertEquals(null, editor.state.value.capabilityReport)
        assertFalse(editor.state.value.detecting)

        editor.applyCapabilityRecommendation()
        assertEquals("1024", editor.state.value.maxTokens)
        assertEquals("max_tokens", editor.state.value.tokenParameter)
    }

    @Test
    fun `late report from older detection cannot replace the newer report`() = runTest(dispatcher) {
        val repository = LifecycleModelSettingsRepository()
        val editor = ModelProfileEditorViewModel(repository, "p")
        advanceUntilIdle()

        editor.detectCapabilities()
        runCurrent()
        editor.updateModel("model-b")
        editor.updateBaseUrl("https://second.invalid/v1")
        editor.detectCapabilities()
        runCurrent()

        repository.reportFor("model-b").complete(
            successfulReport(
                model = "model-b",
                maxTokens = 2048,
                tokenParameter = "max_completion_tokens",
                responseFormatMode = "json_object",
            ),
        )
        advanceUntilIdle()
        assertEquals("model-b", editor.state.value.capabilityReport?.model)

        repository.reportFor("model-a").complete(
            successfulReport(
                model = "model-a",
                maxTokens = 8192,
                tokenParameter = "max_tokens",
                responseFormatMode = "prompt_only",
            ),
        )
        advanceUntilIdle()

        assertEquals("model-b", editor.state.value.capabilityReport?.model)
        assertFalse(editor.state.value.detecting)
        editor.applyCapabilityRecommendation()
        assertEquals("2048", editor.state.value.maxTokens)
        assertEquals("max_completion_tokens", editor.state.value.tokenParameter)
        assertEquals("json_object", editor.state.value.responseFormatMode)
    }
}

private fun successfulReport(
    model: String,
    maxTokens: Int = 4096,
    tokenParameter: String = "max_tokens",
    responseFormatMode: String = "prompt_only",
) = ModelCapabilityReportDto(
    ok = true,
    model = model,
    recommendedMaxTokens = maxTokens,
    recommendedTokenParameter = tokenParameter,
    recommendedResponseFormatMode = responseFormatMode,
    tokenParameterStatus = "supported",
    responseFormatStatus = "supported",
)

private class LifecycleModelSettingsRepository : ModelSettingsRepository {
    private val reports = mapOf(
        "model-a" to CompletableDeferred<ModelCapabilityReportDto>(),
        "model-b" to CompletableDeferred<ModelCapabilityReportDto>(),
    )

    fun reportFor(model: String) = reports.getValue(model)

    private val settings = ModelSettingsDto(
        activeProfileId = "p",
        profiles = listOf(
            ModelProfileDto(
                profileId = "p",
                name = "Profile P",
                provider = "openai-compatible",
                model = "model-a",
                baseUrl = "https://first.invalid/v1",
                maxTokens = 1024,
                reasoningEffort = "off",
                tokenParameter = "max_tokens",
                responseFormatMode = "auto",
            ),
        ),
    )

    override suspend fun discoverModels(request: DiscoverModelsRequest) = emptyList<String>()

    override suspend fun getModelSettings() = settings

    override suspend fun saveModelSettings(request: SaveModelSettingsRequest) = settings

    override suspend fun testModelSettings(request: TestModelSettingsRequest) = ModelConnectionTestDto(ok = true)

    override suspend fun detectModelCapabilities(request: TestModelSettingsRequest): ModelCapabilityReportDto =
        withContext(NonCancellable) { reportFor(request.model).await() }

    override suspend fun activateModelProfile(profileId: String) = settings

    override suspend fun deleteModelProfile(profileId: String) = settings
}
