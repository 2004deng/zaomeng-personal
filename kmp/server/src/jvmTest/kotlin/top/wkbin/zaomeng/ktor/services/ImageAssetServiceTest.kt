package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.ImageTargetDto
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ImageAssetServiceTest {
    private fun tempRoot(prefix: String) =
        Files.createTempDirectory(prefix).toFile().absolutePath.toPath()

    private fun StorageService.seedRun(runId: String) {
        writeRunManifest(runId, buildJsonObject { put("run_id", runId); put("title", "测试书卷") })
    }

    private fun StorageService.writeChapter(runId: String, chapterId: String, title: String) {
        writeTextAtomically(
            getChapterFile(runId, chapterId),
            buildJsonObject {
                put("chapter_id", chapterId)
                put("order", 1)
                put("title", title)
                put("goal", "找到旧钥匙")
                put("participants", buildJsonArray { add(JsonPrimitive("沈照")) })
                put("content", "雨夜里，旧宅的门被推开。")
            }.toString(),
        )
    }

    private fun StorageService.writeSession(
        runId: String,
        sessionId: String,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ) {
        val manifest = buildJsonObject {
            put("session_id", sessionId)
            put("run_id", runId)
            put("mode", "observe")
            put("status", "ready")
            put("participants", buildJsonArray { add(JsonPrimitive("沈照")) })
            put("scene_profile", buildJsonObject {
                put("title", "旧宅雨夜")
                put("location", "旧宅门厅")
                put("atmosphere", "潮湿而安静")
            })
            put("transcript", buildJsonArray {
                add(buildJsonObject {
                    put("turn_id", "turn-1")
                    put("speaker", "沈照")
                    put("message", "这扇门后面有东西。")
                    put("role", "character")
                })
            })
            extra()
        }
        writeTextAtomically(getDialogueSessionManifestFile(runId, sessionId), manifest.toString())
    }

    @Test
    fun `chapter image stores bytes and only records version in chapter manifest`() = runBlocking<Unit> {
        val root = tempRoot("zaomeng-chapter-image")
        try {
            val storage = StorageService(root)
            storage.seedRun("run-1")
            storage.writeChapter("run-1", "chapter-1", "雨夜旧宅")
            var capturedPrompt = ""
            var capturedSize = ""
            val service = ImageAssetService(
                storage = storage,
                generateImage = { prompt, size ->
                    capturedPrompt = prompt
                    capturedSize = size
                    byteArrayOf(1, 2, 3, 4)
                },
            )
            val asset = service.generate(
                "run-1",
                ImageTargetDto(kind = "chapter", id = "chapter-1"),
                prompt = "",
                size = "",
            )
            assertEquals("chapter", asset.kind)
            assertEquals("chapter-1", asset.id)
            assertTrue(asset.version.isNotBlank())
            assertContains(capturedPrompt, "雨夜旧宅")
            assertContains(capturedPrompt, "旧宅的门被推开")
            assertEquals("1024x1024", capturedSize)
            val imageFile = storage.imageFile("run-1", "chapter", "chapter-1")
            assertTrue(imageFile.toString().replace('\\', '/').endsWith("images/chapter-chapter-1.png"))
            assertEquals(4L, storage.fileSize(imageFile))
            assertEquals(asset.version, storage.imageVersion("run-1", "chapter", "chapter-1"))
            val chapter = storage.listChapters("run-1").first()
            assertEquals(asset.version, chapter["illustration_version"]?.jsonPrimitive?.contentOrNull)
            assertTrue(service.readImage("run-1", "chapter", "chapter-1")!!.contentEquals(byteArrayOf(1, 2, 3, 4)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `session image policy can be overridden and new sessions generate one scene image`() = runBlocking<Unit> {
        val root = tempRoot("zaomeng-session-image")
        try {
            val storage = StorageService(root)
            storage.seedRun("run-1")
            storage.writeSession("run-1", "session-1")
            val service = ImageAssetService(
                storage = storage,
                generateImage = { _, _ -> byteArrayOf(9, 8, 7) },
            )
            assertEquals("off", service.globalPolicy())
            service.saveGlobalPolicy("session")
            assertEquals("session", service.effectivePolicy("run-1", "session-1"))
            val asset = assertNotNull(service.generateSessionSceneIfEnabled("run-1", "session-1"))
            val manifest = storage.loadSessionManifest("run-1", "session-1")
            assertEquals(
                asset.version,
                manifest["scene_image_version"]?.jsonPrimitive?.contentOrNull,
            )
            storage.updateSessionManifest("run-1", "session-1") { current ->
                buildJsonObject {
                    current.forEach { (key, value) -> put(key, value) }
                    put("image_policy", "turn")
                }
            }
            assertEquals("turn", service.effectivePolicy("run-1", "session-1"))
            storage.updateSessionManifest("run-1", "session-1") { current ->
                buildJsonObject {
                    current.forEach { (key, value) -> put(key, value) }
                    put("image_policy", "")
                }
            }
            assertEquals("session", service.effectivePolicy("run-1", "session-1"))
            assertFailsWith<IllegalArgumentException> { service.saveGlobalPolicy("bad") }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `turn image is scheduled asynchronously and version is recorded per turn`() = runBlocking<Unit> {
        val root = tempRoot("zaomeng-turn-image")
        try {
            val storage = StorageService(root)
            storage.seedRun("run-1")
            storage.writeSession("run-1", "session-1") {
                put("image_policy", "turn")
            }
            val service = ImageAssetService(
                storage = storage,
                generateImage = { prompt, _ ->
                    assertTrue(prompt.contains("这扇门后面有东西"))
                    byteArrayOf(5, 5, 5)
                },
            )
            service.scheduleTurnImage("run-1", "session-1", "turn-1")
            withTimeout(5_000) {
                while (true) {
                    val manifest = storage.loadSessionManifest("run-1", "session-1")
                    val version = manifest["turn_image_versions"]?.jsonObject
                        ?.get("turn-1")?.jsonPrimitive?.contentOrNull
                    if (!version.isNullOrBlank()) {
                        assertTrue(version.isNotBlank())
                        break
                    }
                    delay(20)
                }
            }
            val manifest = storage.loadSessionManifest("run-1", "session-1")
            val version = manifest["turn_image_versions"]?.jsonObject
                ?.get("turn-1")?.jsonPrimitive?.contentOrNull
            assertTrue(!version.isNullOrBlank())
            assertEquals(version, storage.imageVersion("run-1", "turn", "turn-1"))
            assertTrue(service.readImage("run-1", "turn", "turn-1")!!.contentEquals(byteArrayOf(5, 5, 5)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `unknown targets are rejected before calling the image model`() = runBlocking<Unit> {
        val root = tempRoot("zaomeng-image-target")
        try {
            val storage = StorageService(root)
            storage.seedRun("run-1")
            var called = false
            val service = ImageAssetService(
                storage = storage,
                generateImage = { _, _ ->
                    called = true
                    byteArrayOf(1)
                },
            )
            assertFailsWith<IllegalArgumentException> {
                service.generate("run-1", ImageTargetDto("unknown", "x"))
            }
            assertFailsWith<NoSuchElementException> {
                service.generate("run-1", ImageTargetDto("chapter", "missing"))
            }
            assertFailsWith<NoSuchElementException> {
                service.generate("run-1", ImageTargetDto("turn", "missing-turn"))
            }
            assertEquals(false, called)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
