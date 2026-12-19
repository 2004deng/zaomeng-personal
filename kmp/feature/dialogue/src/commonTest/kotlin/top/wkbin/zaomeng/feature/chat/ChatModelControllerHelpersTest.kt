package top.wkbin.zaomeng.feature.chat

import top.wkbin.zaomeng.data.api.ModelProfileDto
import top.wkbin.zaomeng.data.api.ModelSettingsDto
import top.wkbin.zaomeng.data.api.SaveModelSettingsRequest
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatModelControllerHelpersTest {
    @Test
    fun `label uses active profile metadata and reasoning display`() {
        val profile = ModelProfileDto(
            profileId = "p1",
            name = "日日新",
            provider = "openai-compatible",
            model = "glm-5.3",
            baseUrl = "https://token.sensenova.cn/v1",
            reasoningEffort = "high",
        )
        val settings = ModelSettingsDto(
            activeProfileId = "p1",
            provider = profile.provider,
            model = profile.model,
            baseUrl = profile.baseUrl,
            reasoningEffort = profile.reasoningEffort,
            profiles = listOf(profile),
        )

        assertEquals("GLM-5.3 高", chatModelLabel(settings))
    }

    @Test
    fun `label falls back to top level model and returns blank without any model`() {
        val profile = ModelProfileDto(
            profileId = "p1",
            provider = "openai-compatible",
            baseUrl = "https://token.sensenova.cn/v1",
        )
        val settings = ModelSettingsDto(
            activeProfileId = "p1",
            provider = "openai-compatible",
            baseUrl = "https://token.sensenova.cn/v1",
            model = "kimi-k3",
            reasoningEffort = "off",
            profiles = listOf(profile),
        )

        assertEquals("Kimi K3 不思考", chatModelLabel(settings))
        assertEquals("", chatModelLabel(ModelSettingsDto()))
    }

    @Test
    fun `save request preserves profile fields and activates the edited profile`() {
        val profile = ModelProfileDto(
            profileId = "p1",
            name = "渠道",
            provider = "openai",
            model = "gpt-5",
            baseUrl = "https://api.example/v1",
            maxTokens = 2048,
            temperature = 0.3,
            reasoningEffort = "low",
            tokenParameter = "max_completion_tokens",
            responseFormatMode = "json_object",
            requestTimeoutSeconds = 90,
        )

        assertEquals(
            SaveModelSettingsRequest(
                provider = "openai",
                model = "gpt-5-mini",
                baseUrl = "https://api.example/v1",
                maxTokens = 2048,
                temperature = 0.3,
                reasoningEffort = "high",
                tokenParameter = "max_completion_tokens",
                responseFormatMode = "json_object",
                profileId = "p1",
                profileName = "渠道",
                createProfile = false,
                activateProfile = true,
                requestTimeoutSeconds = 90,
            ),
            chatModelSaveRequest(profile, "gpt-5-mini", "high"),
        )
    }
}
