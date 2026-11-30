package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.FactCorrectionDto
import top.wkbin.zaomeng.data.api.SaveFactCorrectionRequest
import top.wkbin.zaomeng.data.api.SaveWorldFactRequest
import top.wkbin.zaomeng.platform.JvmPromptSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FactCorrectionServiceTest {
    private class Fixture {
        val root = createTempDirectory("fact-correction-")
        val storage = StorageService(root.toString().toPath())
        val run = "run-test"
        val session = "session-a"
        val message = "甲已经知道乙的身份，钥匙在旧车站。"
        val service = FactCorrectionService(storage)
        init {
            storage.writeRunManifest(run, buildJsonObject { put("run_id", run) })
            addSession(session)
            addSession("session-b")
        }
        fun entry(turn: String = "turn-1", text: String = message, speaker: String = "甲") = buildJsonObject {
            put("turn_id", turn); put("speaker", speaker); put("message", text); put("role", "character")
        }
        fun addSession(id: String, origin: JsonObject? = null) {
            storage.writeTextAtomically(storage.getDialogueSessionManifestFile(run, id), buildJsonObject {
                put("run_id", run); put("session_id", id); put("mode", "observe"); put("status", "ready")
                put("participants", buildJsonArray { add(JsonPrimitive("甲")); add(JsonPrimitive("乙")) })
                put("transcript", buildJsonArray { add(entry()) })
                put("memory_ledger", buildJsonArray {
                    add(buildJsonObject { put("memory_id", "fixed-1"); put("text", "甲已知身份"); put("enabled", true) })
                    add(buildJsonObject { put("memory_id", "fixed-2"); put("text", "甲喜欢喝茶"); put("enabled", true) })
                })
                put("consistency_monitor", buildJsonObject {
                    put("knowledge_ledger", buildJsonArray { add(buildJsonObject {
                        put("fact", "甲已经知道乙的身份"); put("turn_id", "turn-1")
                        put("holders", buildJsonArray { add(JsonPrimitive("甲")) })
                    }) })
                })
                origin?.let { put("branch_origin", it) }
            }.toString())
        }
        fun request(op: String = "operation-1", scope: String = "session") = SaveFactCorrectionRequest(
            operationId = op, sourceTurnId = "turn-1", sourceSpeaker = "甲", sourceMessage = message,
            text = "甲尚不知道乙的身份，钥匙实际在码头。", scope = scope,
        )
        fun world() {
            storage.writeTextAtomically(storage.getRunDirectory(run) / "world_memory.json", buildJsonObject {
                put("version", 1)
                put("facts", buildJsonArray {
                    add(buildJsonObject {
                        put("fact_id", "world-1"); put("summary", "甲已经知道乙的身份"); put("category", "secret")
                        put("source_session_id", session); put("source_turn_id", "turn-1"); put("source_key", "knowledge:甲已经知道乙的身份")
                        put("characters", buildJsonArray { add(JsonPrimitive("甲")) }); put("active", true)
                    })
                    add(buildJsonObject { put("fact_id", "world-2"); put("summary", "天空下雨"); put("category", "setting") })
                })
                put("timeline", buildJsonArray { add(buildJsonObject {
                    put("timeline_id", "timeline-1"); put("source_session_id", session); put("source_turn_id", "turn-1")
                    put("title", "身份被知晓"); put("updated_at", "2026-01-01T00:00:00Z")
                }) })
            }.toString())
        }
        fun rawWorld() = Json.parseToJsonElement(storage.readText(storage.getRunDirectory(run) / "world_memory.json")).jsonObject
        suspend fun payload(id: String = session): Map<String, Any?> = DialoguePayloadBuilder(storage).buildTurnPayload(
            storage.readRunManifest(run)!!, storage.loadSessionManifest(run, id), "turn-next", "钥匙和身份是什么情况？",
        )
    }

    @Test
    fun `legacy book without overlay keeps context and preview never changes originals`() = runBlocking {
        val f = Fixture(); f.world()
        val before = f.storage.readText(f.storage.getDialogueSessionManifestFile(f.run, f.session))
        val world = f.rawWorld()
        assertTrue(f.service.list(f.run, f.session).items.isEmpty())
        val preview = f.service.preview(f.run, f.session, "turn-1", "甲", f.message)
        assertEquals(f.message, preview.sourceMessage)
        assertTrue(preview.candidates.any { it.kind == "world_fact" && it.id == "world-1" })
        assertTrue(preview.candidates.all { !it.selectedByDefault })
        assertFalse(f.storage.isFile(f.storage.getRunDirectory(f.run) / FACT_CORRECTIONS_FILE))
        assertEquals(before, f.storage.readText(f.storage.getDialogueSessionManifestFile(f.run, f.session)))
        assertEquals(world, f.rawWorld())
        assertTrue((f.payload()["fact_corrections"] as List<*>).isEmpty())
    }

    @Test
    fun `save and undo are idempotent and an operation cannot be reused for a different payload`() {
        val f = Fixture()
        val first = f.service.save(f.run, f.session, f.request())
        assertEquals(first, FactCorrectionService(StorageService(f.root.toString().toPath())).save(f.run, f.session, f.request()))
        assertEquals(1, f.service.list(f.run, f.session).items.size)
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, f.request().copy(text = "另一事实")) }
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, "session-b", f.request()) }
        val undone = f.service.undo(f.run, f.session, first.correctionId)
        assertEquals("undone", undone.status)
        assertEquals(undone, f.service.undo(f.run, f.session, first.correctionId))
        assertEquals(undone, f.service.save(f.run, f.session, f.request()))
        assertTrue(f.service.projection(f.run, f.session).isEmpty)
    }

    @Test
    fun `session overlay is isolated while run overlay applies to every session`() {
        val f = Fixture(); f.world()
        val local = f.service.save(f.run, f.session, f.request())
        assertEquals(listOf(local.correctionId), f.service.list(f.run, f.session).items.map { it.correctionId })
        assertTrue(f.service.list(f.run, "session-b").items.isEmpty())
        assertFailsWith<NoSuchElementException> { f.service.undo(f.run, "session-b", local.correctionId) }
        assertTrue(f.service.projection(f.run, "session-b").isEmpty)
        assertFalse(WorldMemoryService(f.storage).get(f.run).facts.any { it.source == "user_correction" })
        val global = f.service.save(f.run, f.session, f.request("operation-global", "run"))
        assertEquals(listOf(global.correctionId), f.service.list(f.run, "session-b").items.map { it.correctionId })
        assertEquals(1, WorldMemoryService(f.storage).get(f.run).facts.count { it.source == "user_correction" })
        assertEquals(2, WorldMemoryService(f.storage).get(f.run, f.session).facts.count { it.source == "user_correction" })
        f.service.undo(f.run, "session-b", global.correctionId)
        assertTrue(f.service.projection(f.run, "session-b").isEmpty)
    }

    @Test
    fun `selected context is projected out and undo preserves later edits and background writes`() = runBlocking {
        val f = Fixture(); f.world()
        val memories = LongTermMemoryService(f.storage)
        memories.appendTurn(f.run, f.session, "turn-1", "", listOf(mapOf("speaker" to "甲", "message" to "旧车站身份")))
        val beforeHistory = f.storage.loadSessionManifest(f.run, f.session)["transcript"]
        val fix = f.service.save(f.run, f.session, f.request().copy(
            replacedMemoryIds = listOf("fixed-1"), replacedAutomaticMemoryIds = listOf("mem-turn-1-0"),
            replacedWorldFactIds = listOf("world-1"),
        ))
        val payload = f.payload()
        val memoryContext = payload["memory_context"] as Map<*, *>
        assertFalse(memoryContext["controlled_memories"].toString().contains("甲已知身份"))
        assertTrue(memoryContext["controlled_memories"].toString().contains("甲喜欢喝茶"))
        assertFalse(memoryContext["world_facts"].toString().contains("甲已经知道乙的身份"))
        assertFalse(payload["knowledge_context"].toString().contains("甲已经知道乙的身份"))
        assertTrue(memories.search(f.run, f.session, "旧车站身份").isEmpty())
        assertEquals(beforeHistory, f.storage.loadSessionManifest(f.run, f.session)["transcript"])
        assertEquals("甲已经知道乙的身份", f.rawWorld().factObjects("facts").first().factString("summary"))
        assertTrue(WorldMemoryService(f.storage).get(f.run, f.session).timeline.any { "事实纠正" in it.title })

        f.storage.updateSessionManifest(f.run, f.session) { current -> JsonObject(current + ("memory_ledger" to buildJsonArray {
            add(buildJsonObject { put("memory_id", "fixed-1"); put("text", "用户后来编辑的记忆"); put("enabled", true) })
        })) }
        WorldMemoryService(f.storage).saveFact(f.run, "world-1", SaveWorldFactRequest(summary = "用户后来编辑的世界事实", locked = true))
        memories.replaceTurn(f.run, f.session, "turn-1", "", listOf(mapOf("speaker" to "甲", "message" to "后台重新建立的记忆")))
        assertTrue(memories.search(f.run, f.session, "后台重新建立").isEmpty())
        f.service.undo(f.run, f.session, fix.correctionId)
        assertTrue(f.storage.loadSessionManifest(f.run, f.session)["memory_ledger"].toString().contains("用户后来编辑"))
        assertTrue(WorldMemoryService(f.storage).get(f.run, f.session).facts.any { it.summary == "用户后来编辑的世界事实" })
        assertTrue(memories.search(f.run, f.session, "后台重新建立").isNotEmpty())
        assertFalse(WorldMemoryService(f.storage).get(f.run, f.session).timeline.any { "事实纠正" in it.title })
    }

    @Test
    fun `a second correction selecting the same context survives undoing the first`() {
        val f = Fixture()
        val request = f.request().copy(replacedMemoryIds = listOf("fixed-1"))
        val first = f.service.save(f.run, f.session, request)
        val second = f.service.save(f.run, f.session, request.copy(operationId = "second", text = "另一条明确事实"))
        f.service.undo(f.run, f.session, first.correctionId)
        assertTrue(f.service.projection(f.run, f.session).excludesMemory("fixed-1"))
        f.service.undo(f.run, f.session, second.correctionId)
        assertFalse(f.service.projection(f.run, f.session).excludesMemory("fixed-1"))
    }

    @Test
    fun `source verification includes archives and enforces exact bounded original reference`() {
        val f = Fixture()
        val longMessage = "真实原文".repeat(800)
        val archive = f.storage.getDialogueSessionManifestFile(f.run, f.session).parent!! / "transcript-archive/0000000000.json"
        f.storage.writeTextAtomically(archive, JsonArray(listOf(f.entry("turn-old", longMessage))).toString())
        f.storage.updateSessionManifest(f.run, f.session) { JsonObject(it + ("transcript_start" to JsonPrimitive(1))) }
        val request = f.request().copy(sourceTurnId = "turn-old", sourceMessage = longMessage.take(2000))
        assertEquals(2000, f.service.save(f.run, f.session, request).sourceMessage.length)
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, request.copy(operationId = "prefix", sourceMessage = "真实")) }
        assertFailsWith<IllegalArgumentException> { f.service.preview(f.run, f.session, "turn-old", "乙", longMessage.take(2000)) }
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, request.copy(operationId = "overlong", sourceMessage = longMessage)) }
    }

    @Test
    fun `invalid identifiers text scope missing sources and foreign selected ids are rejected`() {
        val f = Fixture()
        assertFailsWith<IllegalArgumentException> { f.service.list("../escape", f.session) }
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, "../escape", f.request()) }
        val bad = listOf(
            f.request().copy(operationId = "../bad"), f.request().copy(sourceTurnId = ""),
            f.request().copy(text = " "), f.request().copy(text = "字".repeat(1001)),
            f.request().copy(scope = "all"), f.request().copy(sourceMessage = "伪造原消息"),
            f.request().copy(replacedMemoryIds = listOf("not-visible")),
            f.request().copy(replacedAutomaticMemoryIds = listOf("not-visible")),
            f.request().copy(replacedWorldFactIds = listOf("not-visible")),
            f.request().copy(replacedWorldFactIds = listOf("../bad")),
        )
        bad.forEach { request -> assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, request) } }
        assertFailsWith<NoSuchElementException> { f.service.save(f.run, "missing-session", f.request()) }
        assertTrue(f.service.list(f.run, f.session).items.isEmpty())
    }

    @Test
    fun `future world facts beyond fork are not selectable`() {
        val f = Fixture()
        f.storage.writeTextAtomically(f.storage.getRunDirectory(f.run) / "world_memory.json", buildJsonObject {
            put("facts", buildJsonArray { listOf("turn-1", "turn-2").forEach { turn -> add(buildJsonObject {
                put("fact_id", "fact-$turn"); put("summary", turn); put("source_session_id", f.session); put("source_turn_id", turn)
            }) } })
            put("timeline", buildJsonArray { listOf("turn-1", "turn-2").forEach { turn -> add(buildJsonObject {
                put("source_session_id", f.session); put("source_turn_id", turn)
            }) } })
        }.toString())
        f.addSession("branch", buildJsonObject { put("source_session_id", f.session); put("source_turn_id", "turn-1") })
        val preview = f.service.preview(f.run, "branch", "turn-1", "甲", f.message)
        assertTrue(preview.candidates.any { it.id == "fact-turn-1" })
        assertFalse(preview.candidates.any { it.id == "fact-turn-2" })
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, "branch", f.request().copy(replacedWorldFactIds = listOf("fact-turn-2"))) }
    }

    @Test
    fun `branch inheritance is independent idempotent and excludes discarded source turns`() {
        val f = Fixture()
        val local = f.service.save(f.run, f.session, f.request().copy(replacedMemoryIds = listOf("fixed-1")))
        f.addSession("branch")
        f.service.inheritForBranch(f.run, f.session, "branch", emptySet())
        assertTrue(f.service.list(f.run, "branch").items.isEmpty())
        f.service.inheritForBranch(f.run, f.session, "branch", setOf("turn-1"))
        val inherited = f.service.list(f.run, "branch").items.single()
        assertEquals(f.session, inherited.sourceSessionId)
        assertTrue(f.service.projection(f.run, "branch").excludesMemory("fixed-1"))
        assertFalse(inherited.correctionId == local.correctionId)
        f.service.undo(f.run, "branch", inherited.correctionId)
        f.service.inheritForBranch(f.run, f.session, "branch", setOf("turn-1"))
        assertEquals(1, f.service.list(f.run, "branch").items.size)
        assertTrue(f.service.projection(f.run, "branch").isEmpty)
        assertFalse(f.service.projection(f.run, f.session).isEmpty)
    }

    @Test
    fun `real branch api inherits correction and branch undo leaves source active`() {
        val f = Fixture()
        val original = f.service.save(f.run, f.session, f.request().copy(replacedMemoryIds = listOf("fixed-1")))
        val sourceBefore = f.storage.readText(f.storage.getDialogueSessionManifestFile(f.run, f.session))
        val branch = DialogueAdvancedService(f.storage, llm = null, prompts = null)
            .branchFromTurn(f.run, f.session, "turn-1")
        val branchId = branch.factString("session_id")
        val inherited = f.service.list(f.run, branchId).items.single()
        assertFalse(inherited.correctionId == original.correctionId)
        assertTrue(f.service.projection(f.run, branchId).excludesMemory("fixed-1"))
        f.service.undo(f.run, branchId, inherited.correctionId)
        assertTrue(f.service.projection(f.run, branchId).isEmpty)
        assertFalse(f.service.projection(f.run, f.session).isEmpty)
        assertEquals(sourceBefore, f.storage.readText(f.storage.getDialogueSessionManifestFile(f.run, f.session)))
    }

    @Test
    fun `real branch inheritance limit failure leaves no half created session or records`() {
        val f = Fixture()
        f.service.save(f.run, f.session, f.request())
        val file = f.storage.getRunDirectory(f.run) / FACT_CORRECTIONS_FILE
        val stored = Json.parseToJsonElement(f.storage.readText(file)).jsonObject
        val template = stored["items"]!!.jsonArray.first().jsonObject
        val full = buildJsonArray {
            add(template)
            repeat(199) { index -> add(JsonObject(template + mapOf(
                "correction_id" to JsonPrimitive("old-fix-$index"),
                "operation_id" to JsonPrimitive("old-operation-$index"),
                "status" to JsonPrimitive("undone"),
            ))) }
        }
        f.storage.writeTextAtomically(file, JsonObject(stored + ("items" to full)).toString())
        val sessionsBefore = f.storage.listDialogueSessionIds(f.run)
        val foldersBefore = f.storage.listFiles(f.storage.getDialogueSessionsDirectory(f.run)).map { it.name }.sorted()
        val correctionsBefore = f.storage.readText(file)
        assertFailsWith<IllegalArgumentException> {
            DialogueAdvancedService(f.storage, llm = null, prompts = null).branchFromTurn(f.run, f.session, "turn-1")
        }
        assertEquals(sessionsBefore, f.storage.listDialogueSessionIds(f.run))
        assertEquals(foldersBefore, f.storage.listFiles(f.storage.getDialogueSessionsDirectory(f.run)).map { it.name }.sorted())
        assertEquals(correctionsBefore, f.storage.readText(file))
    }

    @Test
    fun `document remap changes ids not correction text and originals remain portable`() {
        val f = Fixture()
        f.service.save(f.run, f.session, f.request().copy(text = "session-a 这个名字是用户事实，不应被重写"))
        val newRun = "run-imported"
        val raw = f.storage.readText(f.storage.getRunDirectory(f.run) / FACT_CORRECTIONS_FILE)
        f.storage.writeRunManifest(newRun, buildJsonObject { put("run_id", newRun) })
        f.storage.writeTextAtomically(f.storage.getDialogueSessionManifestFile(newRun, "new-session"),
            """{"session_id":"new-session","run_id":"run-imported","transcript":[]}""")
        f.storage.writeTextAtomically(f.storage.getRunDirectory(newRun) / FACT_CORRECTIONS_FILE, raw)
        FactCorrectionService(f.storage).remapImportedDocument(newRun, mapOf(f.session to "new-session"))
        val imported = FactCorrectionService(f.storage).list(newRun, "new-session").items.single()
        assertEquals("new-session", imported.sourceSessionId)
        assertTrue(imported.text.startsWith("session-a"))
    }

    @Test
    fun `cross instance concurrent saves do not lose records or duplicate an operation`() {
        val f = Fixture()
        val executor = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(1)
            val results = (0 until 12).map { index -> executor.submit<FactCorrectionDto> {
                start.await()
                FactCorrectionService(StorageService(f.root.toString().toPath())).save(f.run, f.session, f.request("op-$index"))
            } }
            start.countDown()
            results.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(12, f.service.list(f.run, f.session).items.size)
            val same = (0 until 4).map { executor.submit<FactCorrectionDto> {
                FactCorrectionService(StorageService(f.root.toString().toPath())).save(f.run, f.session, f.request("same-op"))
            } }.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, same.map { it.correctionId }.distinct().size)
            assertEquals(13, f.service.list(f.run, f.session).items.size)
        } finally { executor.shutdownNow() }
    }

    @Test
    fun `active and historical limits reject rather than dropping records and corruption is never overwritten`() {
        val f = Fixture()
        repeat(20) { f.service.save(f.run, f.session, f.request("op-$it")) }
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, f.request("overflow")) }
        assertEquals(20, f.service.list(f.run, f.session).items.size)
        val file = f.storage.getRunDirectory(f.run) / FACT_CORRECTIONS_FILE
        val stored = Json.parseToJsonElement(f.storage.readText(file)).jsonObject
        val template = stored["items"]!!.jsonArray.first().jsonObject
        val twoHundred = buildJsonArray { repeat(200) { index -> add(JsonObject(template + mapOf(
            "correction_id" to JsonPrimitive("fix-$index"), "operation_id" to JsonPrimitive("history-$index"),
            "status" to JsonPrimitive("undone"),
        ))) } }
        f.storage.writeTextAtomically(file, JsonObject(stored + ("items" to twoHundred)).toString())
        assertFailsWith<IllegalArgumentException> { f.service.save(f.run, f.session, f.request("full-history")) }
        assertEquals(200, f.service.list(f.run, f.session).items.size)
        f.storage.writeTextAtomically(file, "{broken")
        assertFailsWith<IllegalStateException> { f.service.save(f.run, f.session, f.request("broken-doc")) }
        assertEquals("{broken", f.storage.readText(file))
    }

    @Test
    fun `all generation and review prompts carry priority layer including card chat path`() = runBlocking {
        val f = Fixture()
        f.service.save(f.run, f.session, f.request())
        val payload = f.payload()
        val builder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
        val prompts = listOf(
            builder.buildDialogueLlmMessages(payload),
            builder.buildDialogueLlmMessages(payload + ("sillytavern_card" to mapOf("name" to "甲", "post_history_instructions" to "保持人物语气"))),
            builder.buildDialogueSuggestionLlmMessages(payload),
            builder.buildDialogueAssociationLlmMessages(payload),
            builder.buildDialogueDirectorLlmMessages(payload),
            builder.buildDialogueConsistencyReviewMessages(DialoguePayloadBuilder(f.storage).buildConsistencyReviewPayload(
                f.storage.readRunManifest(f.run)!!, f.storage.loadSessionManifest(f.run, f.session), emptyList(),
            )),
        )
        prompts.forEach { messages ->
            assertEquals("system", messages.last().role)
            assertTrue(messages.last().content.orEmpty().contains("用户纠正优先于历史"))
            assertTrue(messages.last().content.orEmpty().contains("甲尚不知道乙的身份"))
            assertTrue(messages.last().content.orEmpty().contains("不表示所有角色都知道"))
        }
        assertTrue(payload["history"].toString().contains(f.message))
    }
}
