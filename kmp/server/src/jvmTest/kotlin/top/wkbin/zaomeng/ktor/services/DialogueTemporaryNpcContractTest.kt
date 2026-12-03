package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogueTemporaryNpcContractTest {
    @Test
    fun `unregistered temporary NPC is narrated but is not a reply speaker`() = runBlocking {
        withStorage { storage ->
            val payload = buildPayload(storage, participants = listOf("林晚"))
            val input = payload["input"] as Map<*, *>
            val allowedResponders = input["allowed_responders"] as List<*>
            val rule = ((payload["instructions"] as Map<*, *>)["temporary_npc_rule"]).toString()

            assertEquals(listOf("林晚"), input["participants"])
            assertEquals(listOf("林晚"), allowedResponders)
            assertFalse("店小二" in allowedResponders)
            assertTrue(rule.contains("input.allowed_responders 为唯一白名单"))
            assertTrue(rule.contains("未登记临时 NPC"))
            assertTrue(rule.contains("只能由「旁白」或「场景提示」转述"))
            assertTrue(rule.contains("不得输出以该 NPC 名字为 speaker 的独立回复对象"))
            assertTrue(rule.contains("不得虚构主角身份、秘密背景或第二名未登记 NPC"))
            assertTrue(rule.contains("不得自行将未登记 NPC 加入参与者名单"))
            assertTrue(rule.contains("不得承诺其在后续回合继续可用"))
        }
    }

    @Test
    fun `plugin registered temporary NPC remains an allowed responder`() = runBlocking {
        withStorage { storage ->
            val payload = buildPayload(
                storage,
                participants = listOf("林晚", "店小二"),
                registeredTemporaryNpc = "店小二",
            )
            val input = payload["input"] as Map<*, *>
            val rule = ((payload["instructions"] as Map<*, *>)["temporary_npc_rule"]).toString()

            assertEquals(listOf("林晚", "店小二"), input["participants"])
            assertEquals(listOf("林晚", "店小二"), input["allowed_responders"])
            assertTrue(rule.contains("已由插件登记、列入 participants 且位于本轮 allowed_responders"))
        }
    }

    private suspend fun buildPayload(
        storage: StorageService,
        participants: List<String>,
        registeredTemporaryNpc: String? = null,
    ): Map<String, Any?> {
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
            put("participants", buildJsonArray {
                participants.forEach { add(JsonPrimitive(it)) }
            })
            put("transcript", buildJsonArray { })
            if (registeredTemporaryNpc != null) {
                put("temporary_npcs", buildJsonObject {
                    put(registeredTemporaryNpc, buildJsonObject {
                        put("name", registeredTemporaryNpc)
                        put("source", "plugin")
                        put("status", "active")
                    })
                })
            }
        }
        return DialoguePayloadBuilder(storage).buildTurnPayload(
            runManifest = runManifest,
            session = session,
            turnId = "turn",
            message = "店里有人走动。",
        )
    }

    private inline fun <T> withStorage(block: (StorageService) -> T): T {
        val directory = createTempDirectory("temporary-npc-contract")
        try {
            return block(StorageService(directory.toString().toPath()))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
