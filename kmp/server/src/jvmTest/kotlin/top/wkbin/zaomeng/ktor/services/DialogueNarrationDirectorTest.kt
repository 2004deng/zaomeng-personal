package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.JvmPromptSource
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogueNarrationDirectorTest {
    @Test
    fun `narration continues from the user's narration as established canon`() = runBlocking {
        val (payload, prompt) = render("narration", "门外响起急促的敲门声，有人低声唤她的名字。")

        val instructions = payload["instructions"] as Map<*, *>
        val hostAction = payload["host_action"] as Map<*, *>
        assertTrue(instructions["generation_goal"].toString().contains("already-established canon"))
        assertTrue(hostAction["output_rule"].toString().contains("Do not restate"))
        assertTrue(prompt.contains("已经成立的叙事内容"))
        assertTrue(prompt.contains("继续往下写"))
        assertFalse(prompt.contains("必须执行的剧情指令"))
    }

    @Test
    fun `director instruction is enforced as a concrete story event`() = runBlocking {
        val (payload, prompt) = render("plot", "让林晚立即摔碎茶盏，并当众指出沈照在说谎。")

        val instructions = payload["instructions"] as Map<*, *>
        val hostAction = payload["host_action"] as Map<*, *>
        assertTrue(instructions["generation_goal"].toString().contains("mandatory story event"))
        assertTrue(hostAction["output_rule"].toString().contains("carry out the director instruction"))
        assertTrue(prompt.contains("必须执行的剧情指令"))
        assertTrue(prompt.contains("不得只讨论是否要执行"))
        assertFalse(prompt.contains("已经成立的叙事内容"))
    }

    private suspend fun render(kind: String, message: String): Pair<Map<String, Any?>, String> {
        val directory = createTempDirectory("narration-director")
        try {
            val storage = StorageService(directory.toString().toPath())
            val runManifest = buildJsonObject {
                put("run_id", "run")
                put("artifact_index", buildJsonObject {
                    put("characters", buildJsonArray {
                        add(buildJsonObject { put("name", "林晚") })
                    })
                })
            }
            val session = buildJsonObject {
                put("session_id", "session")
                put("mode", "observe")
                put("participants", buildJsonArray { add(JsonPrimitive("林晚")) })
                put("transcript", buildJsonArray {
                    add(buildJsonObject {
                        put("speaker", "林晚")
                        put("message", "她正在灯下翻信。")
                        put("role", "character")
                    })
                })
            }
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(
                runManifest = runManifest,
                session = session,
                turnId = "turn-$kind",
                message = message,
                messageKind = kind,
            )
            val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
                .buildDialogueLlmMessages(payload)
                .joinToString("\n") { it.content.orEmpty() }
            return payload to prompt
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
