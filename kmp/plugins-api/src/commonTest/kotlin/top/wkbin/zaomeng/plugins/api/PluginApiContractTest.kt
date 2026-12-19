package top.wkbin.zaomeng.plugins.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginApiContractTest {
    @Test
    fun `legacy manifest fields keep stable defaults`() {
        val manifest = PluginManifest(id = "legacy.plugin", name = "Legacy")

        assertEquals("1", manifest.apiVersion)
        assertEquals("1.0.0", manifest.version)
        assertFalse(manifest.defaultEnabled)
        assertTrue(manifest.permissions.isEmpty())
        assertTrue(manifest.settings.isEmpty())
        assertTrue(manifest.contributes.chatActions.isEmpty())
        assertTrue(manifest.contributes.generationEnhancers.isEmpty())
        assertTrue(manifest.contributes.temporaryNpcGenerators.isEmpty())
    }

    @Test
    fun `new contribution lists leave older contribution kinds empty`() {
        val contributions = PluginContributions(
            chatActions = listOf(ChatActionDescriptor(id = "roll", title = "掷骰")),
            temporaryNpcGenerators = listOf(
                TemporaryNpcGeneratorDescriptor(id = "npc", title = "临时人物"),
            ),
        )

        assertEquals("composer", contributions.chatActions.single().placement)
        assertTrue(contributions.generationEnhancers.isEmpty())
        assertNull(contributions.temporaryNpcGenerators.single().icon.takeIf(String::isNotBlank))
    }

    @Test
    fun `minimal hosts inherit optional capabilities and empty defaults`() = runTest {
        val host = MinimalPluginHost()

        assertNull(host.readPluginData("plugin", "key"))
        host.writePluginData("plugin", "key", "value")
        assertNull(host.invokeHttp("GET", "https://example.com"))
        assertTrue(host.listRunPersonas("run").isEmpty())
        assertTrue(host.listOffScenePersonas("run", "session").isEmpty())
        assertTrue(host.listSessionCharacters("run", "session").isEmpty())
        assertNull(host.invokeReplyAsCharacter("run", "session", "角色", "seed", "direction"))
        assertNull(host.setSessionCharacterMuted("run", "session", "角色", true))
        val legacyHost: PluginHost = host
        assertFalse(legacyHost is VersionedPluginDataHost)
    }

    @Test
    fun `action results keep optional fields additive`() {
        assertEquals(ChatActionResult(), ChatActionResult(suggestion = ""))
        assertEquals(ChatActionResult().choices, emptyList())
        assertEquals(ChatActionResult().suggestions, emptyList())
        assertEquals(NpcGeneratorResult(JsonObject(emptyMap())), NpcGeneratorResult(JsonObject(emptyMap())))
        assertEquals("", NpcGeneratorResult(JsonObject(emptyMap())).notice)
    }

    private class MinimalPluginHost : PluginHost {
        override suspend fun invokeSuggestion(
            runId: String,
            sessionId: String,
            seedText: String,
            direction: String,
        ): String = ""

        override suspend fun invokeVariants(
            runId: String,
            sessionId: String,
            seedText: String,
            direction: String,
        ): List<SuggestionOption> = emptyList()

        override suspend fun invokeNpc(
            runId: String,
            sessionId: String,
            direction: String,
        ): JsonObject = JsonObject(emptyMap())

        override fun log(pluginId: String, level: String, message: String) = Unit
    }
}
