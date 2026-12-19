package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.EditWorldBookEntryRequest
import top.wkbin.zaomeng.data.api.WorldBookInjectionPosition
import top.wkbin.zaomeng.data.api.AuthorNoteDto
import top.wkbin.zaomeng.data.api.AuthorNotePosition
import top.wkbin.zaomeng.data.api.WorldBookInjectionRole
import top.wkbin.zaomeng.data.api.WorldBookGenerationType
import top.wkbin.zaomeng.data.api.WorldBookScanSource
import top.wkbin.zaomeng.data.api.WorldBookTestContext
import top.wkbin.zaomeng.data.api.WORLD_BOOK_CONTENT_CHAR_LIMIT
import top.wkbin.zaomeng.db.DomainStore
import top.wkbin.zaomeng.db.RoomDocumentStore
import top.wkbin.zaomeng.db.buildZaomengDatabase
import top.wkbin.zaomeng.db.getDatabaseBuilder
import top.wkbin.zaomeng.ktor.models.DialogueResponse
import top.wkbin.zaomeng.platform.JvmPromptSource
import java.io.File
import kotlin.test.*

class SillyTavernWorldBookPromptTest {
    @Test
    fun `world book decorators control activation and only the body reaches matching and injection`() {
        val world = Json.parseToJsonElement("""{"recursiveScanning":true,"entries":{
            "0":{"comment":"Forced","key":["missing"],"keysecondary":["also missing"],"order":100,
                "content":"@@activate\r\n@@dont_activate\r\nThe bell rings."},
            "1":{"comment":"Suppressed","constant":true,"content":"@@dont_activate\nFalse alarm."},
            "2":{"comment":"Disabled","disable":true,"content":"@@activate\nDisabled lore."},
            "3":{"comment":"Delayed","delay":3,"content":"@@activate\nDelayed lore."},
            "4":{"comment":"Probability","probability":0,"content":"@@activate\nUnlucky lore."},
            "5":{"comment":"Recursion","key":["bell"],"scanDepth":0,"content":"The keeper answers."},
            "6":{"comment":"Decorator key","key":["@@activate"],"scanDepth":0,"content":"Must stay out."},
            "7":{"comment":"No body","content":"@@activate\n"},
            "8":{"comment":"Later mention","constant":true,"content":"The sign reads:\n@@dont_activate"},
            "9":{"comment":"Fallback","content":"@@extension_hook\n@@@activate\nFallback lore."},
            "10":{"comment":"Unneeded fallback","content":"@@@activate\nUntriggered lore."}
        }}""").jsonObject
        val messages = listOf("Enter")
        val results = SillyTavernImport.evaluateBooks(null, world, messages).associateBy { it.title }
        val forced = results.getValue("Forced")
        assertTrue(forced.forcedActivation)
        assertTrue(forced.keywords.isEmpty())
        assertEquals("The bell rings.", forced.excerpt)
        assertEquals("injected", forced.status)
        assertEquals("decorator_suppressed", results.getValue("Suppressed").status)
        assertEquals("disabled", results.getValue("Disabled").status)
        assertEquals("activation_delay", results.getValue("Delayed").status)
        assertEquals("probability", results.getValue("Probability").status)
        assertEquals("empty", results.getValue("No body").status)
        assertEquals("no_keyword", results.getValue("Decorator key").status)
        assertEquals("no_keyword", results.getValue("Unneeded fallback").status)
        assertEquals("The sign reads:\n@@dont_activate", results.getValue("Later mention").excerpt)
        assertTrue(results.getValue("Fallback").forcedActivation)
        assertEquals(1, results.getValue("Recursion").recursionDepth)
        assertEquals(
            setOf("The bell rings.", "The sign reads:\n@@dont_activate", "Fallback lore.", "The keeper answers."),
            SillyTavernImport.evaluateBooks(null, world, messages, collectDiagnostics = false).map { it.excerpt }.toSet(),
        )
        val exportedEntry = SillyTavernExport.worldBook(world).getValue("entries").jsonObject.getValue("0").jsonObject
        assertEquals("@@activate\r\n@@dont_activate\r\nThe bell rings.", exportedEntry.getValue("content").jsonPrimitive.content)

        val embedded = Json.parseToJsonElement("""{"entries":[{"content":"@@activate\nCard lore."}]}""").jsonObject
        assertEquals("Card lore.", SillyTavernImport.evaluateBooks(embedded, null, messages).single().excerpt)
    }

    @Test
    fun `lore keeps full bodies and applies the shared text budget before recursion`() {
        val prefix = "水".repeat(300)
        val first = prefix + "远处的钟声"
        val second = prefix + "另一条记录"
        val book = Json.parseToJsonElement("""{"recursive_scanning":true,"entries":{
            "1":{"constant":true,"order":100,"content":"$first"},
            "2":{"constant":true,"order":90,"content":"$second"},
            "3":{"constant":true,"order":80,"ignoreBudget":true,"content":"${"废".repeat(WORLD_BOOK_CONTENT_CHAR_LIMIT)}虚假触发"},
            "4":{"key":["远处的钟声"],"scanDepth":0,"content":"递归命中"},
            "5":{"key":["虚假触发"],"scanDepth":0,"content":"不可达"}
        }}""").jsonObject
        val matches = SillyTavernImport.evaluateBooks(null, book, listOf("开始"))
        assertEquals(listOf(first, second, "递归命中"), matches.filter { it.status == "injected" }.map { it.excerpt })
        assertEquals("content_budget", matches.single { it.excerpt.startsWith("废") }.status)
        assertEquals("no_keyword", matches.single { it.excerpt == "不可达" }.status)

        val remaining = 320
        val big = "甲".repeat(WORLD_BOOK_CONTENT_CHAR_LIMIT - remaining)
        val noRoom = "乙".repeat(remaining + 1)
        val fits = "丙".repeat(remaining)
        val exact = listOf(big, noRoom, fits).map { text ->
            buildJsonObject {
                put("constant", true)
                put("content", text)
            }
        }
        val bounded = SillyTavernImport.evaluateLore(exact, emptyList())
        assertEquals(listOf(big, fits), bounded.filter { it.status == "injected" }.map { it.excerpt })
        assertEquals("content_budget", bounded[1].status)
    }

    @Test
    fun `world book budget exemptions survive recursion and respect the total cap`() {
        val book = Json.parseToJsonElement("""{"recursive_scanning":true,"entries":{
            "1":{"constant":true,"content":"Old map","order":10},
            "2":{"constant":true,"content":"Ordinary second","order":9},
            "3":{"key":["map"],"content":"Exempt recursive match","ignoreBudget":true,"scanDepth":0},
            "4":{"constant":true,"content":"Exempt direct match","ignoreBudget":true,"order":20},
            "5":{"constant":true,"content":"Unlucky exempt","ignoreBudget":true,"probability":0}
        }}""").jsonObject
        val results = SillyTavernImport.evaluateBooks(null, book, listOf("Enter"), availableSlots = 1)
        assertEquals(setOf("Old map", "Exempt direct match", "Exempt recursive match"),
            results.filter { it.status == "injected" }.map { it.excerpt }.toSet())
        assertEquals("budget", results.single { it.excerpt == "Ordinary second" }.status)
        assertEquals("probability", results.single { it.excerpt == "Unlucky exempt" }.status)
        assertEquals("Exempt direct match", SillyTavernImport.evaluateBooks(
            null, book, listOf("Enter"), availableSlots = 0, collectDiagnostics = false,
        ).single().excerpt)

        val excessive = List(DialoguePromptRules.WORLD_FACT_LIMIT + 2) { index ->
            buildJsonObject {
                put("constant", true)
                put("ignoreBudget", true)
                put("content", "Exemption $index")
            }
        }
        val limited = SillyTavernImport.evaluateLore(excessive, emptyList(), availableSlots = 0)
        assertEquals(DialoguePromptRules.WORLD_FACT_LIMIT, limited.count { it.status == "injected" })
        assertEquals(2, limited.count { it.status == "total_budget" })
    }

    @Test
    fun `exempt lore reaches the prompt even if locked facts fill the normal budget`() = runBlocking {
        val path = File.createTempFile("zaomeng-world-budget-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val packages = RunPackageService(storage)
            val fallbackLore = "甲".repeat(300) + "补充线索甲"
            val positionedLore = "乙".repeat(300) + "补充线索乙"
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "character_book":{"entries":[
                    {"id":1,"constant":true,"content":"普通条目","insertion_order":100},
                    {"id":2,"constant":true,"content":"$fallbackLore","extensions":{"ignore_budget":true}},
                    {"id":3,"content":"@@activate\n$positionedLore","extensions":{"position":0,"ignore_budget":true}}
                ]}}}"""
            val manifest = packages.importPackage(testRequest("budget.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val world = buildJsonObject {
                put("facts", buildJsonArray {
                    repeat(DialoguePromptRules.WORLD_FACT_LIMIT) { index ->
                        add(buildJsonObject {
                            put("fact_id", "fact-$index")
                            put("summary", "锁定事实 $index。")
                            put("locked", true)
                        })
                    }
                })
            }
            storage.writeTextAtomically(storage.getRunDirectory(runId) / "world_memory.json", world.toString())
            val dialogue = DialogueService(storage)
            val session = SessionManagementService(storage, dialogue)
                .createDialogueSession(runId, mode = "insert", participants = listOf("林晚"))
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "budget", "开始。")
            assertEquals(listOf(fallbackLore, positionedLore), dialogue.extractWorldBookMatches(payload).map { it.excerpt })
            val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource())).buildDialogueLlmMessages(payload)
            for (text in listOf(fallbackLore, positionedLore, "锁定事实 17")) {
                assertTrue(prompt.any { it.content.orEmpty().contains(text) }, text.takeLast(10))
            }
            assertFalse(prompt.any { it.content.orEmpty().contains("@@activate") })

            val service = packages.sillyTavern
            val book = service.listWorldBooks(runId).books.single()
            assertTrue(book.entries[1].ignoreBudget)
            service.editBookEntry(runId, book.source, 1, EditWorldBookEntryRequest(book.revision, ignoreBudget = false))
            val exported = service.exportWorldBook(runId, book.source).getValue("entries").jsonObject
            assertFalse(exported.getValue("2").jsonObject.getValue("ignoreBudget").jsonPrimitive.boolean)
            assertTrue(exported.getValue("3").jsonObject.getValue("ignoreBudget").jsonPrimitive.boolean)
        } finally {
            db.close()
        }
    }

    @Test
    fun `world book scans only enabled card and session sources`() = runBlocking {
        val path = File.createTempFile("zaomeng-world-sources-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "description":"有一把银钥匙","personality":"极为谨慎","creator_notes":"附录标记，完整作者备注。",
                "scenario":"原始场景","extensions":{"depth_prompt":{"prompt":"秘密线索","depth":4}},
                "character_book":{"entries":[
                    {"id":1,"keys":["银钥匙"],"secondary_keys":["附录标记"],"content":"角色资料条目",
                        "extensions":{"match_character_description":true,"match_creator_notes":true}},
                    {"id":2,"keys":["极为谨慎"],"secondary_keys":["秘密线索"],"content":"深度条目",
                        "extensions":{"match_character_personality":true,"match_character_depth_prompt":true}},
                    {"id":3,"keys":["治钟匠"],"secondary_keys":["临时车站"],"content":"会话条目",
                        "extensions":{"match_persona_description":true,"match_scenario":true}},
                    {"id":4,"keys":["附录标记"],"content":"未开启条目"},
                    {"id":5,"keys":["附录标记"],"content":"零深度条目","extensions":{"scan_depth":0,"match_creator_notes":true}}
                ]}}}"""
            val manifest = packages.importPackage(testRequest("sources.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val dialogue = DialogueService(storage)
            val session = SessionManagementService(storage, dialogue).createDialogueSession(
                runId, mode = "insert", participants = listOf("林晚"),
                sceneProfile = buildJsonObject { put("location", "临时车站") },
                selfProfile = buildJsonObject {
                    put("display_name", "旅人")
                    put("scene_identity", "治钟匠")
                },
            )
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "scan", "开始。")
            val excerpts = dialogue.extractWorldBookMatches(payload).map { it.excerpt }.toSet()
            assertEquals(setOf("角色资料条目", "深度条目", "会话条目"), excerpts)
            val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource())).buildDialogueLlmMessages(payload)
            assertTrue(prompt.none { it.content.orEmpty().contains("完整作者备注") })

            val service = packages.sillyTavern
            assertEquals(2, service.testWorldBooks(runId, "开始。").injectedCount)
            val context = WorldBookTestContext("治钟匠", "临时车站")
            assertEquals(3, service.testWorldBooks(runId, "开始。", context = context).injectedCount)
            val book = service.listWorldBooks(runId).books.single()
            val matching = book.entries.first().matching
            assertEquals(listOf(WorldBookScanSource.CharacterDescription, WorldBookScanSource.CreatorNotes), matching.sources)
            service.editBookEntry(runId, book.source, 0, EditWorldBookEntryRequest(
                book.revision, matching = matching.copy(sources = listOf(WorldBookScanSource.CharacterDescription)),
            ))
            val exported = service.exportWorldBook(runId, book.source)
                .getValue("entries").jsonObject.getValue("1").jsonObject
            assertTrue(exported.getValue("matchCharacterDescription").jsonPrimitive.boolean)
            assertFalse(exported.getValue("matchCreatorNotes").jsonPrimitive.boolean)
            assertEquals(2, service.testWorldBooks(runId, "开始。", context = context).injectedCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun `world book restricts generation types for replies and suggestion workflows`() = runBlocking {
        val path = File.createTempFile("zaomeng-world-type-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "character_book":{"entries":[
                    {"id":1,"constant":true,"content":"正常","extensions":{"triggers":["normal"]}},
                    {"id":2,"constant":true,"content":"续写","extensions":{"triggers":["continue"]}},
                    {"id":3,"constant":true,"content":"修正","extensions":{"triggers":["regenerate"]}},
                    {"id":4,"constant":true,"content":"代写","extensions":{"triggers":["impersonate"]}},
                    {"id":5,"constant":true,"content":"建议","extensions":{"triggers":["quiet"]}},
                    {"id":6,"constant":true,"content":"备用","extensions":{"triggers":["swipe"]}},
                    {"id":7,"constant":true,"content":"未知","extensions":{"triggers":["future_mode"]}}
                ]}}}"""
            val manifest = packages.importPackage(testRequest("type.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val dialogue = DialogueService(storage)
            val session = SessionManagementService(storage, dialogue)
                .openDialogueSession(runId, mode = "insert", participants = listOf("林晚"))
            val payloadBuilder = DialoguePayloadBuilder(storage)
            fun lore(payload: Map<String, Any?>) = dialogue.extractWorldBookMatches(payload).single().excerpt
            assertEquals("正常", lore(payloadBuilder.buildTurnPayload(manifest, session, "normal", "请说。")))
            val opening = JsonObject(session + ("transcript" to JsonArray(emptyList())))
            assertEquals("正常", lore(payloadBuilder.buildTurnPayload(manifest, opening, "open", "开场。", countsCurrentInput = false)))
            assertEquals("续写", lore(payloadBuilder.buildTurnPayload(manifest, session, "cont", "继续。", countsCurrentInput = false)))
            assertEquals("修正", lore(payloadBuilder.buildTurnPayload(
                manifest, session, "regen", "请说。", generationType = WorldBookGenerationType.Regenerate,
            )))
            assertEquals("代写", lore(payloadBuilder.buildSuggestionPayload(manifest, session)))
            assertEquals("建议", lore(payloadBuilder.buildDirectorPayload(manifest, session, "继续情节")))

            val service = packages.sillyTavern
            val embedded = service.listWorldBooks(runId).books.single()
            assertTrue(embedded.entries.last().hasUnknownTriggers)
            val swipeTrial = service.testWorldBooks(runId, "试", generationType = WorldBookGenerationType.Swipe)
            assertEquals("备用", swipeTrial.entries.single { it.status == "injected" }.excerpt)
            assertEquals("generation_type", swipeTrial.entries.single { it.excerpt == "未知" }.status)
            service.editBookEntry(runId, embedded.source, 6, EditWorldBookEntryRequest(
                embedded.revision, comment = "保留未知类型",
            ))
            assertEquals("future_mode", service.exportWorldBook(runId, embedded.source)
                .getValue("entries").jsonObject.getValue("7").jsonObject.getValue("triggers").jsonArray.single().jsonPrimitive.content)
            val revision = service.listWorldBooks(runId).books.single().revision
            val unrestricted = service.editBookEntry(runId, embedded.source, 6, EditWorldBookEntryRequest(
                revision, triggers = emptyList(),
            ))
            assertFalse(unrestricted.books.single().entries.last().hasUnknownTriggers)
            assertEquals(2, service.testWorldBooks(runId, "试").injectedCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun `world book groups score and choose across sources before probability`() {
        val card = Json.parseToJsonElement("""{"entries":[
            {"id":1,"keys":["gate"],"content":"Lower score","insertion_order":200,
             "extensions":{"group":"Gate","group_override":true,"use_group_scoring":true}},
            {"id":2,"keys":["gate"],"content":"Zero weight","extensions":{"group":"Weather","group_weight":0}},
            {"id":3,"keys":["gate"],"content":"Prioritized","extensions":{"group":"Prop","group_override":true,"probability":0}},
            {"id":4,"keys":["gate"],"content":"Other prop","extensions":{"group":"Prop"}}
        ]}""").jsonObject
        val world = Json.parseToJsonElement("""{"entries":{
            "1":{"key":["gate","lantern"],"content":"Higher score","group":"Gate","useGroupScoring":true},
            "2":{"key":["gate"],"content":"Nonzero weight","group":"Weather","groupWeight":100}
        }}""").jsonObject
        val results = SillyTavernImport.evaluateBooks(card, world, listOf("gate and lantern"), probabilitySeed = "turn")
        val statuses = results.associate { it.excerpt to it.status }
        assertEquals("injected", statuses["Higher score"])
        assertEquals("group_suppressed", statuses["Lower score"])
        assertEquals("injected", statuses["Nonzero weight"])
        assertEquals("group_suppressed", statuses["Zero weight"])
        assertEquals("probability", statuses["Prioritized"])
        assertEquals("group_suppressed", statuses["Other prop"])
        assertEquals(results, SillyTavernImport.evaluateBooks(card, world, listOf("gate and lantern"), probabilitySeed = "turn"))
    }

    @Test
    fun `world book group selected directly excludes recursive alternatives in overlapping groups`() {
        val world = Json.parseToJsonElement("""{"recursive_scanning":true,"entries":{
            "1":{"key":["gate"],"content":"A bell rings","group":"Gate, Sound","order":90,"groupOverride":true},
            "2":{"key":["gate"],"content":"A different gate","group":"Gate","order":20},
            "3":{"key":["bell"],"content":"A different sound","group":"Sound","order":100,"groupOverride":true},
            "4":{"key":["bell"],"content":"An ungrouped entry"}
        }}""").jsonObject
        val results = SillyTavernImport.evaluateBooks(null, world, listOf("gate"), probabilitySeed = "turn")
        assertEquals(setOf("A bell rings", "An ungrouped entry"), results.filter { it.status == "injected" }.map { it.excerpt }.toSet())
        assertEquals("group_suppressed", results.single { it.excerpt == "A different sound" }.status)
    }

    @Test
    fun `world book sticky and cooldown consume only committed history and rewind on fork`() = runBlocking {
        val path = File.createTempFile("zaomeng-world-timing-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val documents = RoomDocumentStore(db)
            val storage = StorageService(path, documents, DomainStore(path, db.domainDao(), documents))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "character_book":{"entries":[
                    {"id":7,"keys":["钟楼"],"content":"钟楼有三扇门。",
                        "extensions":{"sticky":4,"cooldown":3,"group":"Tower","scan_depth":1}},
                    {"id":8,"keys":["向前走"],"content":"道路向前延伸。",
                        "extensions":{"group":"Tower","group_override":true,"scan_depth":1}}
                ]}}}"""
            val manifest = packages.importPackage(testRequest("card.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val dialogue = DialogueService(storage)
            val sessions = SessionManagementService(storage, dialogue)
            val session = sessions.openDialogueSession(runId, mode = "insert", participants = listOf("林晚"))
            val sessionId = session.getValue("session_id").jsonPrimitive.content
            val openingId = session.getValue("current_turn_id").jsonPrimitive.content
            val payloadBuilder = DialoguePayloadBuilder(storage)
            suspend fun payload(turn: String, message: String, id: String = sessionId) =
                payloadBuilder.buildTurnPayload(manifest, storage.loadSessionManifest(runId, id), turn, message)
            suspend fun commit(turn: String, message: String, payload: Map<String, Any?>) {
                dialogue.commitTurn(
                    runId, sessionId, turn, message, messageKind = "dialogue", inputSpeaker = "旅人",
                    responses = listOf(DialogueResponse("林晚", "明白。")),
                    worldBookMatches = dialogue.extractWorldBookMatches(payload),
                    worldBookTimingDelta = payload[WorldBookTiming.DELTA] as? JsonObject,
                )
            }
            val first = payload("trigger", "钟楼")
            assertFalse(dialogue.extractWorldBookMatches(first).single().stickyActive)
            assertNotNull(first[WorldBookTiming.DELTA])
            assertNull(storage.loadSessionManifest(runId, sessionId)[WorldBookTiming.FIELD])
            assertEquals(first[WorldBookTiming.DELTA], payload("trigger", "钟楼")[WorldBookTiming.DELTA])
            commit("trigger", "钟楼", first)
            val started = storage.loadSessionManifest(runId, sessionId)
            assertNull(leanSession(started)[WorldBookTiming.FIELD])
            assertTrue(transcriptOf(withTranscriptCount(started)).none { WorldBookTiming.DELTA in it })
            commit("trigger", "钟楼", first)
            assertEquals(started[WorldBookTiming.FIELD], storage.loadSessionManifest(runId, sessionId)[WorldBookTiming.FIELD])
            val duringSticky = payload("sticky", "向前走")
            assertTrue(dialogue.extractWorldBookMatches(duringSticky).single().stickyActive)
            assertNull(duringSticky[WorldBookTiming.DELTA])
            commit("sticky", "向前走", duringSticky)
            val expired = payload("cool-start", "钟楼")
            assertTrue(dialogue.extractWorldBookMatches(expired).isEmpty())
            assertNotNull(expired[WorldBookTiming.DELTA])
            commit("cool-start", "钟楼", expired)
            val cooling = payload("cool-active", "钟楼")
            assertTrue(dialogue.extractWorldBookMatches(cooling).isEmpty())
            commit("cool-active", "钟楼", cooling)
            assertFalse(dialogue.extractWorldBookMatches(payload("cool-end", "钟楼")).single().stickyActive)

            storage.mutateSessionHistory(runId, sessionId) { current ->
                val intervening = buildJsonObject {
                    put("role", "character")
                    put("message", "往前走。")
                }
                val extended = current.manifest.getValue("transcript").jsonArray + List(130) { intervening }
                SessionHistoryMutation(JsonObject(current.manifest + ("transcript" to JsonArray(extended))), Unit)
            }
            assertTrue(storage.loadSessionManifest(runId, sessionId).getValue("transcript_start").jsonPrimitive.int > 0)
            val advanced = DialogueAdvancedService(storage, llm = null, prompts = null)
            val oldBranch = advanced.branchFromTurn(runId, sessionId, openingId).getValue("session_id").jsonPrimitive.content
            assertEquals("道路向前延伸。", dialogue.extractWorldBookMatches(payload("branch-before", "向前走", oldBranch)).single().excerpt)
            val stickyBranch = advanced.branchFromTurn(runId, sessionId, "trigger").getValue("session_id").jsonPrimitive.content
            assertTrue(dialogue.extractWorldBookMatches(payload("branch-after", "向前走", stickyBranch)).single().stickyActive)
        } finally {
            db.close()
        }
    }

    @Test
    fun `author note persists and its world book anchors share the selected role and depth`() = runBlocking {
        val path = File.createTempFile("zaomeng-author-note-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val documents = RoomDocumentStore(db)
            val storage = StorageService(path, documents, DomainStore(path, db.domainDao(), documents))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "character_book":{"entries":[
                    {"id":1,"constant":true,"content":"留意门外。","extensions":{"position":2}},
                    {"id":2,"constant":true,"content":"不要替旅人回答。","position":3}
                ]}
            }}"""
            val manifest = packages.importPackage(testRequest("card.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val dialogue = DialogueService(storage)
            val sessions = SessionManagementService(storage, dialogue)
            val fresh = sessions.openDialogueSession(runId, mode = "insert", participants = listOf("林晚"))
            val sessionId = fresh.getValue("session_id").jsonPrimitive.content
            val note = AuthorNoteDto("保持{{char}}的口吻。", depth = 1, role = WorldBookInjectionRole.User)
            assertFailsWith<IllegalArgumentException> { sessions.updateAuthorNote(runId, sessionId, note.copy(depth = -1)) }
            assertEquals(note, sessions.updateAuthorNote(runId, sessionId, note))
            val persisted = sessions.getDialogueSession(runId, sessionId)
            assertEquals(note, Json.decodeFromJsonElement<AuthorNoteDto>(persisted.getValue("author_note")))
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, persisted, "turn", "开门。")
            val builder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
            val messages = builder.buildDialogueLlmMessages(payload)
            assertEquals("开门。", messages.last().content)
            val noteMessage = messages[messages.lastIndex - 1]
            assertEquals("user", noteMessage.role)
            assertEquals("留意门外。\n保持林晚的口吻。\n不要替旅人回答。", noteMessage.content)
            assertEquals(listOf(WorldBookInjectionPosition.BeforeAuthorNote, WorldBookInjectionPosition.AfterAuthorNote),
                dialogue.extractWorldBookMatches(payload).map { it.position })
            dialogue.commitTurn(runId, sessionId, "turn", "开门。", messageKind = "dialogue", inputSpeaker = "旅人",
                responses = listOf(DialogueResponse("林晚", "请进。")))
            assertEquals(note, Json.decodeFromJsonElement<AuthorNoteDto>(
                sessions.getDialogueSession(runId, sessionId).getValue("author_note"),
            ))
            val intervalNote = note.copy(interval = 3)
            assertFailsWith<IllegalArgumentException> {
                sessions.updateAuthorNote(runId, sessionId, intervalNote.copy(interval = 0))
            }
            assertEquals(intervalNote, sessions.updateAuthorNote(runId, sessionId, intervalNote))
            val payloadBuilder = DialoguePayloadBuilder(storage)
            val early = payloadBuilder.buildTurnPayload(manifest, storage.loadSessionManifest(runId, sessionId), "second", "谢谢。")
            assertTrue(dialogue.extractWorldBookMatches(early).isEmpty())
            assertFalse(builder.buildDialogueLlmMessages(early).any { it.content.orEmpty().contains("保持林晚的口吻。") })
            dialogue.commitTurn(runId, sessionId, "second", "谢谢。", messageKind = "dialogue", inputSpeaker = "旅人",
                responses = listOf(DialogueResponse("林晚", "不用谢。"), DialogueResponse("旁白", "灯亮了。")))
            val afterSecond = storage.loadSessionManifest(runId, sessionId)
            val due = payloadBuilder.buildTurnPayload(manifest, afterSecond, "third", "坐下。")
            assertEquals(2, dialogue.extractWorldBookMatches(due).size)
            assertTrue(builder.buildDialogueLlmMessages(due).any { it.content == noteMessage.content })
            val continued = payloadBuilder.buildTurnPayload(manifest, afterSecond, "continue", "继续。", countsCurrentInput = false)
            assertTrue(dialogue.extractWorldBookMatches(continued).isEmpty())
            val delegated = payloadBuilder.buildTurnPayload(manifest, afterSecond, "delegated", "坐下。", speakerOverride = "林晚")
            assertTrue(dialogue.extractWorldBookMatches(delegated).isEmpty())
            for (position in listOf(AuthorNotePosition.BeforePrompt, AuthorNotePosition.AfterPrompt)) {
                sessions.updateAuthorNote(runId, sessionId, intervalNote.copy(position = position))
                val snapshot = storage.loadSessionManifest(runId, sessionId)
                val prompt = builder.buildDialogueLlmMessages(payloadBuilder.buildTurnPayload(manifest, snapshot, "third", "坐下。"))
                assertEquals("system", prompt.first().role)
                val system = prompt.first().content.orEmpty()
                val noteIndex = system.indexOf(assertNotNull(noteMessage.content))
                val characterContextIndex = system.indexOf("STATIC_CHARACTER_CONTEXT")
                assertTrue(noteIndex >= 0)
                when (position) {
                    AuthorNotePosition.BeforePrompt -> assertTrue(characterContextIndex > noteIndex)
                    AuthorNotePosition.AfterPrompt -> assertTrue(characterContextIndex in 0 until noteIndex)
                    AuthorNotePosition.InChat -> error("Unexpected position")
                }
                assertTrue(prompt.drop(1).none { it.content.orEmpty().contains("保持林晚的口吻。") })
            }
            sessions.updateAuthorNote(runId, sessionId, note.copy(enabled = false))
            val disabled = DialoguePayloadBuilder(storage)
                .buildTurnPayload(manifest, sessions.getDialogueSession(runId, sessionId), "next", "谢谢。")
            assertTrue(dialogue.extractWorldBookMatches(disabled).isEmpty())
            assertFalse(builder.buildDialogueLlmMessages(disabled).any { it.content.orEmpty().contains("留意门外。") })
        } finally {
            db.close()
        }
    }

    @Test
    fun `world book examples wrap card examples in SillyTavern order and work without card examples`() {
        val embedded = Json.parseToJsonElement("""{"entries":[
            {"id":1,"constant":true,"content":"<START>\n{{char}}: 角色前高","insertion_order":90,
             "position":"before_char","extensions":{"position":5}},
            {"id":2,"constant":true,"content":"{{char}}: 角色前低","insertion_order":30,"position":5},
            {"id":3,"constant":true,"content":"<START>","insertion_order":100,"position":5}
        ]}""").jsonObject
        val native = Json.parseToJsonElement("""{"entries":{
            "8":{"constant":true,"content":"{{user}}: 示例后高","position":6,"order":80},
            "9":{"constant":true,"content":"<start>\n{{user}}: 示例后低","position":6,"order":20}
        }}""").jsonObject
        val matches = SillyTavernImport.evaluateBooks(embedded, native, emptyList())
        assertEquals("empty", matches.single { it.excerpt == "<START>" }.status)
        val selected = matches.filter { it.status == "injected" }
        val facts = selected.map {
            mapOf("category" to "sillytavern_lore", "summary" to it.excerpt, "world_book_position" to it.position)
        }
        val payload = mapOf(
            "input" to mapOf("speaker" to "旅人", "participants" to listOf("林晚"), "message" to "试聊"),
            "sillytavern_card" to mapOf("name" to "林晚", "mes_example" to "<START>\n林晚: 原卡示例"),
            "world_book_matches" to selected,
            "memory_context" to mapOf("world_facts" to facts),
        )
        val builder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
        val messages = builder.buildDialogueLlmMessages(payload)
        val text = messages.first().content.orEmpty()
        val lines = listOf("林晚: 角色前高", "林晚: 角色前低", "林晚: 原卡示例", "旅人: 示例后低", "旅人: 示例后高")
        assertContains(text, "【对话示例】\n" + lines.joinToString("\n\n") { "<START>\n$it" })
        assertFalse(messages.drop(1).any { it.content.orEmpty().contains("示例后低") })
        assertContains(
            builder.buildDialogueLlmMessages(payload - "sillytavern_card").first().content.orEmpty(),
            "【对话示例】\n" + lines.filterNot { it == "林晚: 原卡示例" }.joinToString("\n\n") { "<START>\n$it" },
        )
        val card = SillyTavernImport.parseCard(buildJsonObject {
            put("name", "林晚")
            put("first_mes", "欢迎。")
            put("character_book", embedded)
        }.toString().encodeToByteArray())
        val exported = SillyTavernExport.characterCard("林晚", emptyMap(), card)
        val cardEntry = exported.getValue("data").jsonObject.getValue("character_book").jsonObject
            .getValue("entries").jsonArray[1].jsonObject
        assertEquals(5, cardEntry.getValue("extensions").jsonObject.getValue("position").jsonPrimitive.int)
        val exportedNative = SillyTavernExport.worldBook(native).getValue("entries").jsonObject
        assertEquals(6, exportedNative.getValue("8").jsonObject.getValue("position").jsonPrimitive.int)
    }

    @Test
    fun `only referenced world book outlets expand in native card prompts`() = runBlocking {
        val path = File.createTempFile("zaomeng-world-outlet-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val documents = RoomDocumentStore(db)
            val storage = StorageService(path, documents, DomainStore(path, db.domainDao(), documents))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎。",
                "scenario":"门前\n{{OUTLET:: Gate }}\n门后{{outlet::gate}}",
                "post_history_instructions":"保持简洁。",
                "character_book":{"entries":[
                    {"id":1,"constant":true,"content":"{{char}}值夜。","insertion_order":90,
                     "position":"after_char","extensions":{"position":7,"outletName":"Gate"}},
                    {"id":2,"constant":true,"content":"没有引用的内容。","insertion_order":60,"position":7,"outletName":"unused"},
                    {"id":3,"constant":true,"content":"没有名称的内容。","position":7},
                    {"id":4,"constant":true,"content":"{{char}}值夜。","insertion_order":120,"position":7,"outletName":"other"}
                ]}
            }}"""
            val manifest = packages.importPackage(testRequest("card.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val standalone = """{"entries":{"8":{"constant":true,"content":"{{user}}可入。","position":7,"outletName":"Gate","order":30}}}"""
            val updatedManifest = packages.importPackage(testRequest("world.json", standalone, runId))
            val dialogue = DialogueService(storage)
            val session = SessionManagementService(storage, dialogue).openDialogueSession(
                runId, mode = "insert", participants = listOf("林晚"),
                selfProfile = buildJsonObject { put("display_name", "旅人") },
            )
            val input = "当前输入 {{outlet::Gate}}"
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(updatedManifest, session, "turn", input)
            assertEquals(listOf("Gate", "Gate"), dialogue.extractWorldBookMatches(payload).map { it.outletName })
            val request = DialoguePromptBuilder(PromptLoader(JvmPromptSource())).buildDialogueLlmMessages(payload)
            assertContains(request.first().content.orEmpty(), "【场景】\n门前\n林晚值夜。\n旅人可入。\n门后")
            assertEquals(input, request.last { it.role == "user" }.content)
            val body = request.joinToString("\n") { it.content.orEmpty() }
            assertFalse("没有引用的内容" in body)
            assertFalse("没有名称的内容" in body)
            assertFalse("{{outlet::gate}}" in body)
            assertEquals(1, body.split("林晚值夜。").size - 1)
            val trial = packages.sillyTavern.testWorldBooks(runId, "测试")
            assertEquals("missing_outlet", trial.entries.single { it.excerpt == "没有名称的内容。" }.status)
            val exported = packages.sillyTavern.exportWorldBook(runId, "character_book")
                .getValue("entries").jsonObject.getValue("1").jsonObject
            assertEquals(7, exported.getValue("position").jsonPrimitive.int)
            assertEquals("Gate", exported.getValue("outletName").jsonPrimitive.content)
            val exportedCard = PersonaService(storage, relations = RelationsService(storage)).exportSillyTavernCard(runId, "林晚")
            val exportedEntries = exportedCard.getValue("data").jsonObject.getValue("character_book").jsonObject.getValue("entries").jsonArray
            val extensions = exportedEntries[1].jsonObject.getValue("extensions").jsonObject
            assertEquals(7, extensions.getValue("position").jsonPrimitive.int)
            assertEquals("unused", extensions.getValue("outletName").jsonPrimitive.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun `depth lore keeps role order in requests and round trips both export formats`() {
        val embedded = Json.parseToJsonElement("""{"entries":[
            {"id":1,"constant":true,"content":"先注入的用户条目","insertion_order":30,
             "position":"after_char","extensions":{"position":4,"depth":1,"role":1}},
            {"id":2,"constant":true,"content":"后注入的用户条目","insertion_order":80,"position":4,"depth":1,"role":1},
            {"id":3,"constant":true,"content":"零深度助手条目","position":4,"depth":0,"role":2}
        ]}""").jsonObject
        val standalone = Json.parseToJsonElement("""{"entries":{"8":{
            "constant":true,"content":"默认深度系统条目","position":4
        }}}""").jsonObject
        val matches = SillyTavernImport.evaluateBooks(embedded, standalone, emptyList(), collectDiagnostics = false)
        assertEquals(setOf(WorldBookInjectionPosition.AtDepth), matches.map { it.position }.toSet())
        assertEquals(4, matches.single { it.excerpt == "默认深度系统条目" }.injectionDepth)
        assertEquals(WorldBookInjectionRole.System, matches.single { it.excerpt == "默认深度系统条目" }.injectionRole)
        val payload = mapOf(
            "input" to mapOf("message" to "当前输入"),
            "history" to listOf(mapOf("role" to "character", "speaker" to "林晚", "message" to "先前的回复")),
            "sillytavern_card" to mapOf(
                "name" to "林晚", "post_history_instructions" to "后置指令", "depth_prompt" to "默认角色注记",
            ),
            "world_book_matches" to matches,
            "memory_context" to mapOf("world_facts" to matches.map {
                mapOf("category" to "sillytavern_lore", "summary" to it.excerpt, "world_book_position" to it.position)
            }),
        )
        val builder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
        val prompt = builder.buildDialogueLlmMessages(payload)
        assertEquals(
            listOf(
                "system" to "默认角色注记\n默认深度系统条目",
                "assistant" to "先前的回复",
                "user" to "先注入的用户条目\n后注入的用户条目",
                "user" to "当前输入",
                "assistant" to "零深度助手条目",
            ),
            prompt.drop(2).dropLast(1).map { it.role to it.content },
        )
        assertTrue(prompt.last().content.orEmpty().startsWith("后置指令"))
        assertEquals(prompt.last(), DialogueService.applyPacingInstruction(prompt, "brief").last())
        for (entry in matches) {
            assertEquals(1, prompt.sumOf { it.content.orEmpty().split(entry.excerpt).size - 1 })
        }
        val groupPrompt = builder.buildDialogueLlmMessages(payload - "sillytavern_card")
        assertTrue(groupPrompt.none { it.content.orEmpty().contains("默认角色注记") })
        assertEquals("林晚：先前的回复", groupPrompt[3].content)
        val sharedBoundary = matches.map {
            if (it.injectionRole == WorldBookInjectionRole.System) it.copy(injectionDepth = 0) else it
        }
        val sharedPrompt = builder.buildDialogueLlmMessages(payload + ("world_book_matches" to sharedBoundary))
        assertEquals(listOf("assistant", "system"), sharedPrompt.dropLast(1).takeLast(2).map { it.role })

        val nativeBook = SillyTavernExport.worldBook(embedded)
        val native = nativeBook.getValue("entries").jsonObject
        assertEquals(4, native.getValue("1").jsonObject.getValue("position").jsonPrimitive.int)
        assertEquals(1, native.getValue("1").jsonObject.getValue("depth").jsonPrimitive.int)
        val original = buildJsonObject {
            put("name", "林晚")
            put("first_mes", "欢迎。")
            put("character_book", embedded)
        }
        val parsed = SillyTavernImport.parseCard(original.toString().encodeToByteArray())
        val exportedCard = SillyTavernExport.characterCard("林晚", emptyMap(), parsed)
        val book = exportedCard.getValue("data").jsonObject.getValue("character_book").jsonObject
        val depthEntry = book.getValue("entries").jsonArray.last().jsonObject.getValue("extensions").jsonObject
        assertEquals(4, depthEntry.getValue("position").jsonPrimitive.int)
        assertEquals(0, depthEntry.getValue("depth").jsonPrimitive.int)
        assertEquals(2, depthEntry.getValue("role").jsonPrimitive.int)
        val expectedPlacement = matches.filter { it.source == "character_book" }
            .associate { it.excerpt to Triple(it.position, it.injectionDepth, it.injectionRole) }
        val roundTrips = listOf(
            SillyTavernImport.evaluateBooks(book, null, emptyList()),
            SillyTavernImport.evaluateBooks(null, nativeBook, emptyList()),
        )
        for (roundTrip in roundTrips) {
            assertEquals(expectedPlacement, roundTrip.associate {
                it.excerpt to Triple(it.position, it.injectionDepth, it.injectionRole)
            })
        }
    }

    @Test
    fun `world book priority selects entries before insertion order lays out the prompt`() {
        val book = Json.parseToJsonElement("""{"entries":{
            "0":{"constant":true,"content":"后排列的世界书条目","position":0,"order":90},
            "1":{"constant":true,"content":"先排列的世界书条目","position":0,"order":30},
            "2":{"constant":true,"content":"因预算被排除的条目","position":0,"order":10}
        }}""").jsonObject
        val matches = SillyTavernImport.evaluateBooks(
            null, book, emptyList(), availableSlots = 2, collectDiagnostics = false,
        )
        assertEquals(listOf(90, 30), matches.map { it.insertionOrder })
        val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource())).buildDialogueLlmMessages(
            mapOf("world_book_matches" to matches),
        ).first().content.orEmpty()
        val first = prompt.indexOf("先排列的世界书条目")
        val second = prompt.indexOf("后排列的世界书条目")
        assertTrue(first in 0 until second)
        assertTrue(second < prompt.indexOf("STATIC_CHARACTER_CONTEXT"))
        assertFalse("因预算被排除的条目" in prompt)
    }
}
