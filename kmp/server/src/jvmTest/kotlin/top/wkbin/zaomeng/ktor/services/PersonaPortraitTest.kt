package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonaPortraitTest {
    private fun tempRoot(prefix: String) =
        Files.createTempDirectory(prefix).toFile().absolutePath.toPath()

    private fun seedPersona(storage: StorageService): PersonaService {
        storage.writeRunManifest("run-1", buildJsonObject {
            put("run_id", "run-1")
            put("title", "测试书卷")
            put("artifact_index", buildJsonObject {
                put("characters", buildJsonArray {
                    add(buildJsonObject { put("name", "林晚") })
                })
            })
        })
        val profileDir = storage.getRunDirectory("run-1") / "artifacts/characters/林晚"
        storage.mkdirs(profileDir)
        storage.writeTextAtomically(
            profileDir / "PROFILE.md",
            """
            ---
            name: 林晚
            core_identity: 旧宅书吏
            gender: 女
            age_stage: 青年
            appearance_feature: 素色长衫，左眉有痣
            temperament_type: 沉静
            habit_action: 翻书时轻敲桌面
            ---
            """.trimIndent(),
        )
        return PersonaService(storage, relations = RelationsService(storage))
    }

    @Test
    fun portraitPromptUsesSavedPersonaFields() {
        val root = tempRoot("zaomeng-portrait-prompt")
        try {
            val storage = StorageService(root)
            val persona = seedPersona(storage)
            val prompt = persona.portraitPrompt("run-1", "林晚")
            assertContains(prompt, "旧宅书吏")
            assertContains(prompt, "素色长衫")
            assertContains(prompt, "沉静")
            assertContains(prompt, "翻书时轻敲桌面")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun candidatesStayOutOfAvatarUntilSelectedAndAreClearedAfterSelection() {
        val root = tempRoot("zaomeng-portrait-candidates")
        try {
            val storage = StorageService(root)
            val persona = seedPersona(storage)
            val firstPng = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1, 2, 3)
            val secondPng = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 4, 5, 6, 7)
            val candidates = persona.savePortraitCandidates("run-1", "林晚", listOf(firstPng, secondPng))
            assertEquals(2, candidates.size)
            assertTrue(persona.getPortraitCandidate("run-1", "林晚", candidates[0].id).contentEquals(firstPng))
            assertTrue(persona.getPortraitCandidate("run-1", "林晚", candidates[1].id).contentEquals(secondPng))
            assertFailsWith<NoSuchElementException> { persona.getAvatar("run-1", "林晚") }

            val avatar = persona.selectPortraitCandidate("run-1", "林晚", candidates[1].id)
            assertTrue(avatar.avatarVersion.isNotBlank())
            assertTrue(persona.getAvatarBytes("run-1", "林晚").contentEquals(secondPng))
            assertFalse(storage.isDirectory(storage.avatarCandidatesDirectory("run-1", "林晚")))
            assertFailsWith<NoSuchElementException> {
                persona.getPortraitCandidate("run-1", "林晚", candidates[0].id)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
