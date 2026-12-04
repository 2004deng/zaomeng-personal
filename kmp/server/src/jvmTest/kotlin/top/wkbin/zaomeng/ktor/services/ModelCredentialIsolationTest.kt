package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.jsonPrimitive
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.SecureKeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModelCredentialIsolationTest {
    @Test
    fun equivalentEndpointsReuseTheKeyWhileChangedProxyPrefixesRequireRotation() {
        val directory = Files.createTempDirectory("zaomeng-model-key-equivalence").toFile()
        try {
            val keys = ModelApiKeyService(InMemoryModelKeys())
            val settings = SettingsManagementService(StorageService(directory.absolutePath.toPath()), keys)
            settings.saveModelSettings("openai-compatible", "model-a", "https://original.example/proxy/v1", "original-test-key", profileId = "p")
            settings.saveModelSettings("openai-compatible", "model-b", "https://original.example/proxy/v1/chat/completions/", profileId = "p")
            assertEquals("original-test-key", keys.getApiKey("p"))
            assertEquals("https://original.example/proxy/v1", settings.getModelSettings()["base_url"]?.jsonPrimitive?.content)
            assertFailsWith<IllegalArgumentException> {
                settings.saveModelSettings("openai-compatible", "model-b", "https://original.example/other/v1", profileId = "p")
            }
            assertEquals("original-test-key", keys.getApiKey("p"))
            settings.saveModelSettings("openai-compatible", "model-b", "https://original.example/other/v1", "replacement-test-key", profileId = "p")
            assertEquals("replacement-test-key", keys.getApiKey("p"))
            assertEquals("https://original.example/other/v1", settings.getModelSettings()["base_url"]?.jsonPrimitive?.content)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun keylessOllamaProfilesCanStillChangeEndpoints() {
        val directory = Files.createTempDirectory("zaomeng-model-ollama-no-key").toFile()
        try {
            val keys = ModelApiKeyService(InMemoryModelKeys())
            val settings = SettingsManagementService(StorageService(directory.absolutePath.toPath()), keys)
            settings.saveModelSettings("ollama", "local", "http://127.0.0.1:11434", profileId = "p")
            settings.saveModelSettings("ollama", "local", "http://127.0.0.1:11435", profileId = "p")
            assertEquals("http://127.0.0.1:11435", settings.getModelSettings()["base_url"]?.jsonPrimitive?.content)
            assertEquals(null, keys.getApiKey("p"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedFirstKeyWriteDoesNotCreateAProfile() {
        val directory = Files.createTempDirectory("zaomeng-model-first-key-write").toFile()
        try {
            val storage = StorageService(directory.absolutePath.toPath())
            val original = storage.readModelSettings()
            val store = InMemoryModelKeys().apply { failWrites = true }
            val keys = ModelApiKeyService(store)
            val settings = SettingsManagementService(storage, keys)
            assertFailsWith<IllegalStateException> {
                settings.saveModelSettings("openai-compatible", "model-a", "https://original.example/v1", "new-test-key", profileId = "p")
            }
            assertEquals(original, storage.readModelSettings())
            assertEquals(null, keys.getApiKey("p"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedKeyWriteDoesNotReportSuccessOrReplaceTheSavedProfile() {
        val directory = Files.createTempDirectory("zaomeng-model-key-write").toFile()
        try {
            val storage = StorageService(directory.absolutePath.toPath())
            val store = InMemoryModelKeys()
            val keys = ModelApiKeyService(store)
            val settings = SettingsManagementService(storage, keys)
            settings.saveModelSettings("openai-compatible", "model-a", "https://original.example/v1", "original-test-key", profileId = "p")
            store.failWrites = true

            assertFailsWith<IllegalStateException> {
                settings.saveModelSettings("openai-compatible", "model-b", "https://original.example/v1", "replacement-test-key", profileId = "p")
            }

            assertEquals("model-a", settings.getModelSettings()["model"]?.jsonPrimitive?.content)
            assertEquals("original-test-key", keys.getApiKey("p"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun changingEndpointRequiresAnExplicitKeyAndLeavesTheSavedProfileUntouched() {
        val directory = Files.createTempDirectory("zaomeng-model-key-isolation").toFile()
        try {
            val storage = StorageService(directory.absolutePath.toPath())
            val keys = ModelApiKeyService(InMemoryModelKeys())
            val settings = SettingsManagementService(storage, keys)
            settings.saveModelSettings("openai-compatible", "model-a", "https://original.example/v1", "original-test-key", profileId = "p")

            val failure = assertFailsWith<IllegalArgumentException> {
                settings.saveModelSettings("openai-compatible", "model-b", "https://different.example/v1", profileId = "p")
            }

            assertContains(failure.message.orEmpty(), "API Key")
            assertEquals("https://original.example/v1", settings.getModelSettings()["base_url"]?.jsonPrimitive?.content)
            assertEquals("model-a", settings.getModelSettings()["model"]?.jsonPrimitive?.content)
            assertEquals("original-test-key", keys.getApiKey("p"))
        } finally {
            directory.deleteRecursively()
        }
    }
}

private class InMemoryModelKeys : SecureKeyValueStore {
    private val values = mutableMapOf<String, String>()
    override fun get(key: String): String? = values[key]
    var failWrites: Boolean = false
    override fun put(key: String, value: String) {
        check(!failWrites) { "simulated secure storage write failure" }
        values[key] = value
    }
    override fun remove(key: String) { values.remove(key) }
    override fun entries(): Map<String, String> = values.toMap()
}
