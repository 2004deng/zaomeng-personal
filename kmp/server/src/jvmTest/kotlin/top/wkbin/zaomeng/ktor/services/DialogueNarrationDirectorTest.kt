package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.AuthorNoteDto
import top.wkbin.zaomeng.data.api.AuthorNotePosition
import top.wkbin.zaomeng.platform.JvmPromptSource
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogueNarrationDirectorTest {
    @Test
    fun `narration continues from the user's narration as established canon`() = runBlocking {
        val (payload, prompt) = render("narration", "门外响起急促的敲门声，有人低声唤她的名字。")

        val instructions = payload["instructions"] as Map<*, *>
        val hostAction = payload["host_action"] as Map<*, *>
        assertTrue(instructions["generation_goal"].toString().contains("already-established canon"))
        assertTrue(instructions["response_style"].toString().contains("one scene-level 场景提示 or 旁白 beat, then write the reactions"))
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

    @Test
    fun `description rules keep perspective and user agency explicit`() = runBlocking {
        val (_, externalPrompt) = render("dialogue", "我没有回答。")
        assertTrue(externalPrompt.contains("读心关闭"))
        assertTrue(externalPrompt.contains("不能换用旁白泄露被隐藏的内心"))
        assertTrue(externalPrompt.contains("用户控制权"))
        assertTrue(externalPrompt.contains("意图和尝试不等于用户已经接住"))
        assertTrue(externalPrompt.contains("交互或关键动作"))
        assertTrue(externalPrompt.contains("叙述与台词混写时，台词用中文引号“”标出"))
        assertFalse(externalPrompt.contains("她其实在等。"))

        val (_, innerPrompt) = render("dialogue", "我没有回答。", includeInnerThoughts = true)
        assertTrue(innerPrompt.contains("读心开启"))
        assertTrue(innerPrompt.contains("不跨人物全知跳转"))
        assertTrue(innerPrompt.contains("她其实在等。"))
        assertFalse(innerPrompt.contains("读心关闭：采用外部观察视角"))
    }

    @Test
    fun `inner thought output contract stays enabled only for selected NPC mode`() = runBlocking {
        val (payload, prompt) = render("dialogue", "她递来一盏茶。", includeInnerThoughts = true)
        assertEquals(true, payload["include_inner_thoughts"])
        val action = payload["host_action"] as Map<*, *>
        assertTrue(action["expected_output"].toString().contains("inner_thought"))
        assertTrue(prompt.contains("读心开启"))

        val (externalPayload, externalPrompt) = render("dialogue", "她递来一盏茶。")
        assertEquals(false, externalPayload["include_inner_thoughts"])
        val externalAction = externalPayload["host_action"] as Map<*, *>
        assertFalse(externalAction["expected_output"].toString().contains("inner_thought"))
        assertTrue(externalPrompt.contains("读心关闭：采用外部观察视角"))
    }

    @Test
    fun `user agency rule protects the controlled character and the self insert`() = runBlocking {
        val (actPayload, actPrompt) = render(
            "dialogue",
            "我把信收进袖中。",
            mode = "act",
            participants = listOf("林晚", "沈照"),
            controlledCharacter = "沈照",
        )
        assertEquals(listOf("沈照"), (actPayload["input"] as Map<*, *>)["forbidden_responders"])
        assertTrue(actPrompt.contains("用户控制权：沈照 属于用户一侧"))

        val (insertPayload, insertPrompt) = render(
            "dialogue",
            "我推门进来。",
            mode = "insert",
            selfDisplayName = "阿青",
        )
        assertEquals(listOf("阿青"), (insertPayload["input"] as Map<*, *>)["forbidden_responders"])
        assertTrue(insertPrompt.contains("用户控制权：阿青 属于用户一侧"))
    }

    @Test
    fun `in chat author note branch carries inner thoughts only when mind reading is on`() {
        val builder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
        fun prompt(includeInnerThoughts: Boolean): String = builder.buildDialogueLlmMessages(
            mapOf(
                "include_inner_thoughts" to includeInnerThoughts,
                "mode" to "observe",
                "input" to mapOf(
                    "speaker" to "User",
                    "message" to "我没有回答。",
                    "message_kind" to "dialogue",
                    "participants" to listOf("林晚"),
                    "active_participants" to listOf("林晚"),
                    "allowed_responders" to listOf("林晚"),
                ),
                "history" to listOf(
                    mapOf(
                        "speaker" to "林晚",
                        "message" to "她正在灯下翻信。",
                        "inner_thought" to "她其实在等。",
                        "role" to "character",
                    ),
                ),
                // 作者注释插入聊天历史时，提示词走带 sceneHistory 的分支。
                "author_note" to AuthorNoteDto(text = "保持雨夜的安静。", depth = 1, position = AuthorNotePosition.InChat),
            ),
        ).joinToString("\n") { it.content.orEmpty() }

        val inner = prompt(includeInnerThoughts = true)
        assertTrue(inner.contains("保持雨夜的安静。"))
        assertTrue(inner.contains("她正在灯下翻信。"))
        assertTrue(inner.contains("她其实在等。"))

        val external = prompt(includeInnerThoughts = false)
        assertTrue(external.contains("保持雨夜的安静。"))
        assertTrue(external.contains("她正在灯下翻信。"))
        assertFalse(external.contains("她其实在等。"))
    }

    @Test
    fun `suggestions never receive historical inner thoughts`() = runBlocking {
        withStorage { storage ->
            val loader = PromptLoader(JvmPromptSource())
            val payload = DialoguePayloadBuilder(storage).buildSuggestionPayload(
                runManifest = runManifest(listOf("林晚")),
                session = session(mode = "observe", participants = listOf("林晚"), innerThoughtsEnabled = true),
            )
            // 即使 payload 声明读心开启，续写建议也只代写用户一侧，不能看到 NPC 内心。
            val prompt = DialoguePromptBuilder(loader)
                .buildDialogueSuggestionLlmMessages(payload + ("include_inner_thoughts" to true))
                .joinToString("\n") { it.content.orEmpty() }
            assertTrue(prompt.contains("她正在灯下翻信。"))
            assertFalse(prompt.contains("她其实在等。"))
        }
    }

    private suspend fun render(
        kind: String,
        message: String,
        includeInnerThoughts: Boolean = false,
        mode: String = "observe",
        participants: List<String> = listOf("林晚"),
        controlledCharacter: String = "",
        selfDisplayName: String = "",
    ): Pair<Map<String, Any?>, String> = withStorage { storage ->
        val payload = DialoguePayloadBuilder(storage).buildTurnPayload(
            runManifest = runManifest(participants),
            session = session(mode, participants, controlledCharacter, selfDisplayName),
            turnId = "turn-$kind",
            message = message,
            messageKind = kind,
            includeInnerThoughts = includeInnerThoughts,
        )
        val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
            .buildDialogueLlmMessages(payload)
            .joinToString("\n") { it.content.orEmpty() }
        payload to prompt
    }

    private inline fun <T> withStorage(block: (StorageService) -> T): T {
        val directory = createTempDirectory("narration-director")
        try {
            return block(StorageService(directory.toString().toPath()))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun runManifest(characters: List<String>): JsonObject = buildJsonObject {
        put("run_id", "run")
        put("artifact_index", buildJsonObject {
            put("characters", buildJsonArray {
                characters.forEach { name -> add(buildJsonObject { put("name", name) }) }
            })
        })
    }

    private fun session(
        mode: String,
        participants: List<String>,
        controlledCharacter: String = "",
        selfDisplayName: String = "",
        innerThoughtsEnabled: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("session_id", "session")
        put("mode", mode)
        put("participants", buildJsonArray { participants.forEach { add(JsonPrimitive(it)) } })
        if (controlledCharacter.isNotBlank()) put("controlled_character", controlledCharacter)
        if (selfDisplayName.isNotBlank()) {
            put("self_profile", buildJsonObject { put("display_name", selfDisplayName) })
        }
        if (innerThoughtsEnabled) {
            put("plugin_enhancer_states", buildJsonObject {
                put("com.zaomeng.inner-thoughts", buildJsonObject { put("inner-thoughts", "true") })
            })
        }
        put("transcript", buildJsonArray {
            add(buildJsonObject {
                put("speaker", "林晚")
                put("message", "她正在灯下翻信。")
                put("inner_thought", "她其实在等。")
                put("role", "character")
            })
        })
    }
}
