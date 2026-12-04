package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.db.DocumentStore
import top.wkbin.zaomeng.db.FileSystemDocumentStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialoguePayloadCacheInvalidationTest {
    @Test
    fun profileCacheFollowsSameMetadataRewritesDeleteRecreateAndRename() = runBlocking {
        val directory = Files.createTempDirectory("zaomeng-profile-cache")
        try {
            val root = directory.toString().toPath()
            val delegate = FileSystemDocumentStore()
            val profile = root / "runs/run-cache/artifacts/characters/林晚/PROFILE.md"
            val documents = object : DocumentStore by delegate {
                override fun fileVersion(path: Path): String? =
                    if (path.normalized() == profile.normalized() && delegate.isFile(path)) {
                        "fixed-mtime-" + delegate.fileSize(path)
                    } else delegate.fileVersion(path)
            }
            val storage = StorageService(root, documents)
            storage.mkdirs(profile.parent!!)
            val manifest = buildJsonObject {
                put("run_id", "run-cache")
                put("artifact_index", buildJsonObject {
                    put("characters", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "林晚")
                            put("profile_file", profile.toString())
                        })
                    })
                })
            }
            val session = buildJsonObject {
                put("session_id", "session-cache")
                put("mode", "insert")
                put("participants", buildJsonArray { add(JsonPrimitive("林晚")) })
                put("transcript", buildJsonArray { })
            }
            val builder = DialoguePayloadBuilder(storage)
            suspend fun identity(): String {
                val contexts = builder.buildTurnPayload(manifest, session, "turn-cache", "你好。")
                    .get("persona_contexts") as? List<*> ?: error("persona_contexts missing")
                val context = contexts.single() as Map<*, *>
                val profileMap = context["profile"] as? Map<*, *> ?: error("profile missing")
                return profileMap["core_identity"]?.toString().orEmpty()
            }
            fun profileText(identity: String) = "---\ncore_identity: " + identity + "\n---\n"

            storage.writeTextAtomically(profile, profileText("深夜诊所的医生"))
            val initialBackendVersion = documents.fileVersion(profile)
            assertEquals("深夜诊所的医生", identity())

            storage.writeTextAtomically(profile, profileText("深夜诊所的护士"))
            assertEquals(initialBackendVersion, documents.fileVersion(profile), "fixture must preserve backend metadata")
            assertEquals("深夜诊所的护士", identity(), "equal mtime/size rewrite must invalidate the parsed cache")

            storage.deleteFile(profile)
            storage.writeTextAtomically(profile, profileText("旧城旅馆的掌柜"))
            assertEquals("旧城旅馆的掌柜", identity(), "delete and recreate must invalidate the parsed cache")

            val moved = profile.parent!! / "PROFILE.moved"
            assertTrue(storage.rename(profile, moved))
            assertEquals("", identity(), "rename away must not return the old cached profile")
            assertTrue(storage.rename(moved, profile))
            assertEquals("旧城旅馆的掌柜", identity(), "rename back must expose the current profile")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
