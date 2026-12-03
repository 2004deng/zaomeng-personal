package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class ModelRequestConstraintsServiceTest {
    @Test
    fun savedAndLegacyProfilesExposeTheEffectiveModelParameters() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("zaomeng-model-constraints").toFile()
        val root = directory.absolutePath.toPath()
        val storage = StorageService(root)
        val settings = SettingsManagementService(storage, ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties")))
        try {
            settings.saveModelSettings("openai-compatible", "kimi-k3", "https://token.sensenova.cn/v1/chat/completions", "", temperature = 0.4, profileId = "test")
            assertEquals(1.0, storage.readModelSettings()?.profiles?.single()?.temperature)
            val kimi = requireNotNull(storage.readModelSettings())
            storage.writeModelSettings(kimi.copy(profiles = kimi.profiles.map { it.copy(temperature = 0.4) }))
            assertEquals("1.0", settings.getModelSettings()["temperature"]?.jsonPrimitive?.content)
            assertEquals(0.4, storage.readModelSettings()?.profiles?.single()?.temperature)

            settings.saveModelSettings("openai-compatible", "glm-5.3", "https://token.sensenova.cn/v1", "", reasoningEffort = "off", profileId = "test")
            assertEquals("auto", storage.readModelSettings()?.profiles?.single()?.reasoningEffort)
            val glm = requireNotNull(storage.readModelSettings())
            storage.writeModelSettings(glm.copy(profiles = glm.profiles.map { it.copy(reasoningEffort = "off") }))
            assertEquals("auto", settings.getModelSettings()["reasoning_effort"]?.jsonPrimitive?.content)
            assertEquals("off", storage.readModelSettings()?.profiles?.single()?.reasoningEffort)

            settings.saveModelSettings("openai-compatible", "kimi-k3", "https://another.example/v1", "", temperature = 0.4, reasoningEffort = "off", profileId = "test")
            assertEquals(0.4, storage.readModelSettings()?.profiles?.single()?.temperature)
            assertEquals("off", storage.readModelSettings()?.profiles?.single()?.reasoningEffort)
        } finally {
            directory.deleteRecursively()
        }
    }
}
