package top.wkbin.zaomeng.data.api

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerApiContractTest {
    private val wire = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Test
    fun `dialogue reply request keeps wire names and accepts older minimal payloads`() {
        val encoded = wire.encodeToJsonElement(
            DialogueReplyRequest.serializer(),
            DialogueReplyRequest(message = "你好"),
        ).jsonObject
        assertEquals(
            setOf(
                "message",
                "message_kind",
                "pacing",
                "speaker_override",
                "suppress_transcript_message",
                "include_inner_thoughts",
                "include_model_reasoning",
                "include_transcript",
                "operation_id",
                "include_prompt_preview",
            ),
            encoded.keys,
        )
        assertEquals("dialogue", encoded.getValue("message_kind").toString().trim('"'))
        assertEquals(
            DialogueReplyRequest(message = "你好"),
            wire.decodeFromJsonElement(
                DialogueReplyRequest.serializer(),
                Json.parseToJsonElement("""{"message":"你好"}"""),
            ),
        )
    }

    @Test
    fun `operation status and messages pagination expose stable wire fields`() {
        val operation = wire.encodeToJsonElement(
            DialogueOperationStatusResponse.serializer(),
            DialogueOperationStatusResponse(
                operationId = "op-1",
                turnId = "turn-1",
                status = "completed",
                baseRevision = 2,
                committedRevision = 3,
                transcriptCount = 4,
                retryable = false,
            ),
        ).jsonObject
        listOf(
            "operation_id",
            "turn_id",
            "status",
            "base_revision",
            "committed_revision",
            "transcript_count",
            "failure_code",
            "failure_message",
            "retryable",
            "session",
            "appended_transcript",
        ).forEach { assertTrue(it in operation, "missing operation field: $it") }
        assertEquals("completed", operation.getValue("status").toString().trim('"'))

        val messages = wire.encodeToJsonElement(
            MessagesResponse.serializer(),
            MessagesResponse(items = emptyList(), total = 4, hasMore = false, revision = 3),
        ).jsonObject
        listOf("items", "total", "has_more", "revision", "next_offset").forEach {
            assertTrue(it in messages, "missing messages field: $it")
        }
        assertFalse(messages.getValue("has_more").toString().toBoolean())
    }

    @Test
    fun `session and plugin chat response keep snake case compatibility`() {
        val session = wire.encodeToJsonElement(
            DialogueSessionDto.serializer(),
            DialogueSessionDto(
                sessionId = "s-1",
                runId = "r-1",
                title = "客栈",
                transcriptCount = 2,
                sceneImageVersion = "v1",
            ),
        ).jsonObject
        assertEquals("s-1", session.getValue("session_id").toString().trim('"'))
        assertEquals("r-1", session.getValue("run_id").toString().trim('"'))
        assertTrue("transcript_count" in session)
        assertTrue("scene_image_version" in session)
        assertTrue("plugin_enhancer_states" in session)
        assertTrue("turn_image_versions" in session)

        val pluginResponse = wire.encodeToJsonElement(
            PluginChatActionResponse.serializer(),
            PluginChatActionResponse(
                suggestion = "继续",
                choicePrompt = "选择方向",
                session = DialogueSessionDto(sessionId = "s-2"),
            ),
        ).jsonObject
        listOf(
            "suggestion",
            "suggestions",
            "notice",
            "character",
            "session",
            "choice_prompt",
            "choices",
        ).forEach { assertTrue(it in pluginResponse, "missing plugin response field: $it") }
        assertEquals("选择方向", pluginResponse.getValue("choice_prompt").toString().trim('"'))
    }

    @Test
    fun `model settings accept legacy payloads while preserving new fields`() {
        val decoded = wire.decodeFromString(
            SaveModelSettingsRequest.serializer(),
            """{"provider":"openai-compatible","model":"custom"}""",
        )
        assertEquals("", decoded.baseUrl)
        assertEquals(0, decoded.maxTokens)
        assertEquals("off", decoded.reasoningEffort)
        assertEquals("auto", decoded.tokenParameter)
        assertEquals("auto", decoded.responseFormatMode)
        assertEquals(true, decoded.activateProfile)
        assertEquals(null, decoded.requestTimeoutSeconds)

        val encoded = wire.encodeToJsonElement(
            SaveModelSettingsRequest.serializer(),
            SaveModelSettingsRequest(
                provider = "openai-compatible",
                model = "custom",
                baseUrl = "https://api.example/v1",
                profileId = "profile-1",
            ),
        ).jsonObject
        listOf(
            "base_url",
            "api_key",
            "max_tokens",
            "reasoning_effort",
            "token_parameter",
            "response_format_mode",
            "profile_id",
            "profile_name",
            "create_profile",
            "activate_profile",
            "request_timeout_seconds",
        ).forEach { assertTrue(it in encoded, "missing settings field: $it") }
        assertEquals("profile-1", encoded.getValue("profile_id").toString().trim('"'))
    }

    @Test
    fun `plugin builder contract enum wire values stay stable`() {
        assertEquals(
            JsonPrimitive("chat_action"),
            wire.encodeToJsonElement(
                PluginBuilderTemplate.serializer(),
                PluginBuilderTemplate.ChatAction,
            ),
        )
        assertEquals(
            JsonPrimitive("temporary_npc"),
            wire.encodeToJsonElement(
                PluginBuilderTemplate.serializer(),
                PluginBuilderTemplate.TemporaryNpc,
            ),
        )
    }
}
