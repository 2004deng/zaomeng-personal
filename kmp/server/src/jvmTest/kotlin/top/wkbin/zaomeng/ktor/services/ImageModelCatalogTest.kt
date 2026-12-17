package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.ImageModelOptionDto
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImageModelCatalogTest {

    @Test
    fun imageSizesAreNormalizedAndRejectedWithReadableErrors() {
        assertEquals("1024x1024", ImageGenerationService.normalizeSize(""))
        assertEquals("768x1024", ImageGenerationService.normalizeSize(" 768 X 1024 "))
        val tooSmall = assertFailsWith<ImageGenerationException> {
            ImageGenerationService.normalizeSize("100x100")
        }
        assertTrue(tooSmall.badRequest)
        assertContains(tooSmall.message.orEmpty(), "512")
        val tooWide = assertFailsWith<ImageGenerationException> {
            ImageGenerationService.normalizeSize("4096x512")
        }
        assertTrue(tooWide.badRequest)
        assertContains(tooWide.message.orEmpty(), "3 倍")
    }

    @Test
    fun candidateGenerationKeepsSuccessfulImagesAndReportsFailures() = runBlocking<Unit> {
        val root = Files.createTempDirectory("zaomeng-image-candidates").toFile().absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1, 2, 3, 4)
        val base64 = Base64.getEncoder().encodeToString(png)
        val attempts = AtomicInteger()
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/images/generations") { exchange ->
            exchange.use {
                requests.add(it.requestBody.readBytes().decodeToString())
                val attempt = attempts.incrementAndGet()
                val response = if (attempt == 1) {
                    """{"error":{"message":"临时失败"}}"""
                } else {
                    """{"data":[{"b64_json":"$base64"}]}"""
                }.encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(if (attempt == 1) 500 else 200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
        try {
            SettingsManagementService(storage, keys).saveModelSettings(
                "openai-compatible", "sensenova-6.5-pro", baseUrl, "test-key",
            )
            val images = ImageGenerationService(storage, apiKey = { "test-key" })
            images.saveImageModel("sensenova-u1.6-lite")
            val batch = images.generateCandidates("一只海獭", "768x1024", 3)
            assertEquals(2, batch.images.size)
            assertEquals(1, batch.failedCount)
            assertEquals("768x1024", batch.size)
            assertEquals(3, attempts.get())
            assertTrue(batch.images.all { it.contentEquals(png) })
            assertContains(batch.firstFailure?.message.orEmpty(), "临时失败")
            assertTrue(requests.all { it.contains("\"size\":\"768x1024\"") })
            assertTrue(requests.all { it.contains("\"watermark\":false") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun senseNovaRecommendationStartsWithTheNewestModel() {
        val recommended = ImageModelCatalog.recommendedFor("https://token.sensenova.cn/v1")
        assertEquals("sensenova-u1.6-lite", recommended.first().id)
        assertTrue(recommended.all { it.note.isNotBlank() })
    }

    @Test
    fun onlyKnownProvidersGetBuiltInRecommendations() {
        assertEquals("gpt-image-1", ImageModelCatalog.recommendedFor("https://api.openai.com/v1").first().id)
        assertTrue(ImageModelCatalog.recommendedFor("https://example.com/v1").isEmpty())
    }

    @Test
    fun discoveredChatModelsAreFilteredOut() {
        val filtered = ImageModelCatalog.filterImageModelIds(
            listOf("sensenova-6.5-pro", " sensenova-u1.5-lite ", "dall-e-3", "  ", "sensenova-6.5-pro"),
        )
        assertEquals(listOf("sensenova-u1.5-lite", "dall-e-3"), filtered)
    }

    @Test
    fun undiscoverableNamesAreKeptVerbatim() {
        assertEquals(listOf("a", "b"), ImageModelCatalog.filterImageModelIds(listOf("a", "b")))
    }

    @Test
    fun mergePutsRecommendationsFirstAndDropsDuplicates() {
        val merged = ImageModelCatalog.merge(
            listOf(ImageModelOptionDto("sensenova-u1.5-lite", "U1.5 Lite", "最新")),
            listOf("sensenova-u1.5-lite", "dall-e-3", "dall-e-3"),
        )
        assertEquals(listOf("sensenova-u1.5-lite", "dall-e-3"), merged.map { it.id })
        assertEquals("U1.5 Lite", merged.first().label)
        assertEquals("dall-e-3", merged[1].label)
    }

    @Test
    fun listModelsDropsChatModelsFromTheProviderList() = runBlocking<Unit> {
        val root = Files.createTempDirectory("zaomeng-image-models").toFile().absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            exchange.use {
                val response = """{"data":[{"id":"sensenova-6.5-pro"},{"id":"sensenova-u1.5-lite"},{"id":"dall-e-3"}]}"""
                    .encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
        try {
            SettingsManagementService(storage, keys).saveModelSettings(
                "openai-compatible", "sensenova-6.5-pro", baseUrl, "test-key",
            )
            val images = ImageGenerationService(storage, apiKey = { "test-key" })
            val result = images.listModels()
            assertEquals(listOf("dall-e-3", "sensenova-u1.5-lite"), result.models)
            assertTrue(result.recommended.isEmpty())
            assertEquals("", result.notice)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun generationFailureKeepsTheUpstreamReasonReadable() = runBlocking<Unit> {
        val root = Files.createTempDirectory("zaomeng-image-generate").toFile().absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/images/generations") { exchange ->
            exchange.use {
                val response = """{"error":{"message":"model sensenova-u1.5-lite not supported"}}"""
                    .encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(400, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
        try {
            SettingsManagementService(storage, keys).saveModelSettings(
                "openai-compatible", "sensenova-6.5-pro", baseUrl, "test-key",
            )
            val images = ImageGenerationService(storage, apiKey = { "test-key" })
            images.saveImageModel("sensenova-u1.5-lite")
            val error = assertFailsWith<ImageGenerationException> { images.generate("一只海獭") }
            assertEquals(false, error.badRequest)
            assertContains(error.message.orEmpty(), "HTTP 400")
            assertContains(error.message.orEmpty(), "not supported")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unexpectedFailuresStillBecomeReadableImageErrors() = runBlocking<Unit> {
        val root = Files.createTempDirectory("zaomeng-image-guard").toFile().absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        SettingsManagementService(storage, keys).saveModelSettings(
            "openai-compatible", "sensenova-6.5-pro", "https://token.sensenova.cn/v1", "test-key",
        )
        // Key 读取本身抛异常时也不能落到通用的 Internal server error。
        val images = ImageGenerationService(storage, apiKey = { error("keystore is locked") })
        val error = assertFailsWith<ImageGenerationException> { images.listModels() }
        assertContains(error.message.orEmpty(), "keystore is locked")
        assertEquals(false, error.badRequest)
    }

    @Test
    fun slowGenerationIsReportedAsTimeoutInsteadOfRawSocketError() = runBlocking<Unit> {
        val root = Files.createTempDirectory("zaomeng-image-timeout").toFile().absolutePath.toPath()
        val storage = StorageService(root)
        val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/images/generations") { exchange ->
            Thread.sleep(1_500)
            exchange.use { it.sendResponseHeaders(200, -1) }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
        try {
            SettingsManagementService(storage, keys).saveModelSettings("openai-compatible", "m", baseUrl, "k")
            val images = ImageGenerationService(storage, apiKey = { "test-key" }, timeoutMillis = 200)
            images.saveImageModel("sensenova-u1.6-lite")
            val error = assertFailsWith<ImageGenerationException> { images.generate("一只海獭") }
            assertContains(error.message.orEmpty(), "超时")
        } finally {
            server.stop(0)
        }
    }
}
