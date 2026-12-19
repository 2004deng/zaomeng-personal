package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.data.api.RunManifestDto
import top.wkbin.zaomeng.data.api.ImportRunPackageRequest
import top.wkbin.zaomeng.data.api.SillyTavernPreviewRequest
import top.wkbin.zaomeng.data.api.TranscriptItemDto
import top.wkbin.zaomeng.data.api.WorldBookInjectionPosition
import top.wkbin.zaomeng.data.api.WorldBookInjectionRole
import top.wkbin.zaomeng.data.api.UpdateCardGreetingRequest
import top.wkbin.zaomeng.data.api.UpdateSillyTavernCardMetadataRequest
import top.wkbin.zaomeng.data.api.SillyTavernCharacterNoteDto
import top.wkbin.zaomeng.db.DomainStore
import top.wkbin.zaomeng.db.RoomDocumentStore
import top.wkbin.zaomeng.db.buildZaomengDatabase
import top.wkbin.zaomeng.db.getDatabaseBuilder
import top.wkbin.zaomeng.ktor.models.DialogueResponse
import top.wkbin.zaomeng.platform.JvmPromptSource
import top.wkbin.zaomeng.platform.SillyTavernPng
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import kotlin.test.*

class SillyTavernCardImportTest {
    @Test
    fun `updating card metadata preserves omitted data and clears legacy notes on request`() = runBlocking {
        val path = File.createTempFile("zaomeng-card-meta-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val documents = RoomDocumentStore(db)
            val storage = StorageService(path, documents, DomainStore(path, db.domainDao(), documents))
            val importer = RunPackageService(storage)
            val tags = List(33) { JsonPrimitive("Tag $it") }
            val source = """{"name":"守夜人","description":"看守渡口。","creator":"旧作者",
                 "creatorcomment":"旧说明","tags":${JsonArray(tags)},"first_mes":"旧首句"}"""
            val runId = importer.importPackage(testRequest("metadata.json", source)).getValue("run_id").jsonPrimitive.content
            val persona = PersonaService(storage, relations = RelationsService(storage))
            val original = assertNotNull(persona.getReview(runId, "守夜人").cardMetadata)
            assertTrue(original.tagsTruncated)
            val saved = persona.updateCardMetadata(runId, "守夜人", UpdateSillyTavernCardMetadataRequest(
                original.revision, creator = "新作者", creatorNotes = "", characterVersion = "2.0",
            ))
            assertEquals("新作者", saved.creator)
            assertEquals("", saved.creatorNotes)
            assertTrue(saved.tagsTruncated)
            assertFailsWith<CardMetadataChangedException> {
                persona.updateCardMetadata(runId, "守夜人", UpdateSillyTavernCardMetadataRequest(original.revision, creator = "冲突"))
            }
            val exported = persona.exportSillyTavernCard(runId, "守夜人").getValue("data").jsonObject
            assertEquals("新作者", exported.getValue("creator").jsonPrimitive.content)
            assertEquals("2.0", exported.getValue("character_version").jsonPrimitive.content)
            assertEquals("", exported.getValue("creator_notes").jsonPrimitive.content)
            assertEquals(JsonArray(tags), exported.getValue("tags"))
            assertEquals("旧首句", exported.getValue("first_mes").jsonPrimitive.content)

            val updated = persona.updateCardMetadata(runId, "守夜人", UpdateSillyTavernCardMetadataRequest(
                saved.revision, tags = listOf(" 港口 ", "港口", "旅行"),
            ))
            assertEquals(listOf("港口", "旅行"), updated.tags)
            assertFalse(updated.tagsTruncated)
        } finally {
            db.close()
        }
    }

    @Test
    fun `editing card openings preserves slots and existing sessions while updating exports`() = runBlocking {
        val path = File.createTempFile("zaomeng-openings-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val documents = RoomDocumentStore(db)
            val storage = StorageService(path, documents, DomainStore(path, db.domainDao(), documents))
            val packages = RunPackageService(storage)
            val card = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"守夜人",
                "first_mes":"旧首句","alternate_greetings":["","旧备用"],
                "nickname":"阿夜","group_only_greetings":["大家好"],"creator_notes_multilingual":{"en":"Port setting"},
                "extensions":{"foreign":"保留"},"character_book":{"entries":[{"content":"旧码头","id":1}]}}}"""
            val runId = packages.importPackage(testRequest("opening.json", card)).getValue("run_id").jsonPrimitive.content
            val sessions = SessionManagementService(storage, DialogueService(storage))
            val original = sessions.getCardGreetings(runId)
            assertEquals(1, original.nextAlternateIndex)
            val old = sessions.openDialogueSession(runId, "insert", listOf("守夜人"), cardGreetingIndex = 2)
            val saved = sessions.updateCardGreeting(runId, UpdateCardGreetingRequest(original.revision, 1, "新增备用"))
            assertEquals(listOf(0, 1, 2), saved.options.map { it.index })
            assertEquals(3, saved.nextAlternateIndex)
            assertFailsWith<CardGreetingChangedException> {
                sessions.updateCardGreeting(runId, UpdateCardGreetingRequest(original.revision, 2, "过期修改"))
            }
            val primary = sessions.updateCardGreeting(runId, UpdateCardGreetingRequest(saved.revision, 0, "新首句"))
            val cleared = sessions.updateCardGreeting(runId, UpdateCardGreetingRequest(primary.revision, 2, ""))
            assertEquals(listOf(0, 1), cleared.options.map { it.index })
            assertEquals(2, cleared.nextAlternateIndex)
            val fresh = sessions.openDialogueSession(runId, "insert", listOf("守夜人"), cardGreetingIndex = 1)
            fun opening(session: JsonObject) = session.getValue("transcript").jsonArray.single().jsonObject
                .getValue("message").jsonPrimitive.content
            assertEquals("新增备用", opening(fresh))
            val oldId = old.getValue("session_id").jsonPrimitive.content
            assertEquals("旧备用", opening(sessions.getDialogueSession(runId, oldId)))
            val json = PersonaService(storage, relations = RelationsService(storage)).exportSillyTavernCard(runId, "守夜人")
            assertEquals("chara_card_v3", json.getValue("spec").jsonPrimitive.content)
            assertEquals("3.0", json.getValue("spec_version").jsonPrimitive.content)
            val png = SillyTavernPng.writeCard(testCardPng("chara" to card), json.toString().encodeToByteArray(), isV3 = true)
            assertContains(png.toString(Charsets.ISO_8859_1), "tEXtccv3\u0000")
            assertFalse(png.toString(Charsets.ISO_8859_1).contains("tEXtchara\u0000"))
            val exported = SillyTavernImport.parseCard(SillyTavernImport.readPngCard(png)).data
            assertEquals(json.getValue("data").jsonObject, exported)
            assertEquals("阿夜", exported.getValue("nickname").jsonPrimitive.content)
            assertEquals("大家好", exported.getValue("group_only_greetings").jsonArray.single().jsonPrimitive.content)
            assertEquals("Port setting", exported.getValue("creator_notes_multilingual").jsonObject.getValue("en").jsonPrimitive.content)
            assertEquals("新首句", exported.getValue("first_mes").jsonPrimitive.content)
            assertEquals(listOf("新增备用", ""), exported.getValue("alternate_greetings").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("保留", exported.getValue("extensions").jsonObject.getValue("foreign").jsonPrimitive.content)
            assertTrue("character_book" in exported)
        } finally {
            db.close()
        }
    }

    @Test
    fun `legacy card metadata uses creatorcomment and bounds display without shortening exports`() {
        val notes = "旧渡口".repeat(5_400)
        val card = """{"name":"守夜人","description":"看守旧渡口。","creatorcomment":"$notes"}"""
        val parsed = SillyTavernImport.parseCard(card.encodeToByteArray())
        val metadata = SillyTavernImport.cardMetadata(parsed)
        assertEquals(notes.take(16_000), metadata.creatorNotes)
        assertTrue(metadata.creatorNotesTruncated)
        assertEquals(emptyList(), metadata.tags)
        val exported = SillyTavernExport.characterCard("守夜人", emptyMap(), parsed).getValue("data").jsonObject
        assertEquals(notes, exported.getValue("creator_notes").jsonPrimitive.content)
    }

    @Test
    fun `JSON card is playable and both lore formats feed turn context`() = runBlocking {
        val path = File.createTempFile("zaomeng-card-", ".db").apply { deleteOnExit() }
            .absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val importer = RunPackageService(storage)
            val card = """
                {"spec":"chara_card_v2","data":{"name":"林晚","description":"{{char}}是掌柜 --- 也是画师。",
                 "creator":"北港工作室","character_version":"1.2","creator_notes":"从客栈开场。\n随时可以查看世界书。",
                 "tags":["客栈","旅行","客栈",3,""],
                 "scenario":"{{user}}来到客栈。","mes_example":"<START>\n{{user}}: 有空房吗？\n{{char}}: 请稍等。",
                 "system_prompt":"{{original}}\n以{{char}}的口吻应答。","post_history_instructions":"让{{user}}自行决定下一步。",
                 "extensions":{"depth_prompt":{"prompt":"{{char}}等{{user}}提问。","depth":0,"role":"assistant","custom":true},"keep":"扩展原值"},
                 "first_mes":"{{user}}，欢迎进店。","alternate_greetings":["","{{char}}向{{user}}点头。"],"character_book":{"entries":[
                   {"keys":["客栈"],"content":"客栈后院有一口井。","enabled":true,"position":"before_char","extensions":{"position":1}},
                   {"keys":["秘道"],"content":"隐藏的内容","enabled":true,"position":"before_char"}
                 ]}}}
            """.trimIndent()
            val cardPreview = importer.previewSillyTavern(
                SillyTavernPreviewRequest("card.json", testRequest("card.json", card).contentBase64, testText = "客栈"),
            )
            assertEquals("林晚", cardPreview.characterName)
            assertEquals("你，欢迎进店。", cardPreview.greeting)
            assertEquals(1, cardPreview.alternateGreetingCount)
            assertEquals(2, cardPreview.entryCount)
            assertEquals(listOf("injected", "no_keyword"), cardPreview.testedEntries?.map { it.status })
            assertEquals(
                listOf(WorldBookInjectionPosition.AfterCharacter, WorldBookInjectionPosition.BeforeCharacter),
                cardPreview.testedEntries?.map { it.position },
            )
            assertFalse("高级插入位置" in cardPreview.unsupportedRules)
            assertTrue(storage.listRunIds().isEmpty())
            val manifest = importer.importPackage(testRequest("card.json", card))
            val runId = manifest.getValue("run_id").jsonPrimitive.content
            val profile = manifest.getValue("artifact_index").jsonObject.getValue("characters").jsonArray
                .single().jsonObject.getValue("profile_file").jsonPrimitive.content.toPath()
            assertTrue(storage.readText(profile).startsWith("---\n"))
            assertEquals("ready", manifest.getValue("status").jsonPrimitive.content)

            val book = """{"name":"客栈规则","entries":{
                "0":{"key":["客栈"],"content":"今晚客栈打烊。","order":99,"position":0},
                "1":{"key":["客栈"],"content":"不该注入的设定。","order":100,"probability":0,"useProbability":true,"position":8}
            }}"""
            val upload = testRequest("book.json", book, runId)
            val trial = importer.previewSillyTavern(
                SillyTavernPreviewRequest(upload.filename, upload.contentBase64, worldBook = true, targetRunId = runId, testText = "客栈"),
            )
            val blocked = trial.testedEntries.orEmpty().single { it.status == "probability" }
            assertEquals(0.0, blocked.triggerProbability)
            assertEquals(listOf("客栈"), blocked.keywords)
            assertFalse("概率触发" in trial.unsupportedRules)
            assertContains(trial.unsupportedRules, "高级插入位置")
            importer.importPackage(upload)
            val replacement = testRequest("book.json", """{"name":"新书","entries":{}}""")
            val replacementPreview = importer.previewSillyTavern(
                SillyTavernPreviewRequest("book.json", replacement.contentBase64, worldBook = true, targetRunId = runId),
            )
            assertEquals("客栈规则", replacementPreview.previousBookName)
            assertEquals(2, replacementPreview.previousEntryCount)
            assertEquals(0, replacementPreview.entryCount)
            assertFailsWith<IllegalArgumentException> { importer.importPackage(testRequest("invalid.json", "{}", runId)) }
            val dialogue = DialogueService(storage)
            val sessions = SessionManagementService(storage, dialogue)
            assertEquals(listOf(0, 2), sessions.getCardGreetings(runId).options.map { it.index })
            val alternate = sessions.openDialogueSession(
                runId = runId,
                mode = "insert",
                participants = listOf("林晚"),
                selfProfile = buildJsonObject { put("display_name", "旅人") },
                cardGreetingIndex = 2,
            )
            assertEquals("林晚向旅人点头。", alternate.getValue("transcript").jsonArray.single().jsonObject.getValue("message").jsonPrimitive.content)
            assertEquals(2, alternate.getValue("card_greeting_index").jsonPrimitive.int)
            val alternateId = alternate.getValue("session_id").jsonPrimitive.content
            assertEquals(2, sessions.listDialogueSessions(runId, offset = 0, limit = 10).items
                .single { it.sessionId == alternateId }.cardGreetingIndex)
            assertFailsWith<IllegalArgumentException> {
                sessions.openDialogueSession(runId, mode = "insert", participants = listOf("林晚"), cardGreetingIndex = 1)
            }
            assertFailsWith<IllegalArgumentException> {
                sessions.openDialogueSession(
                    runId, mode = "insert", participants = listOf("林晚"), sceneCardId = "custom", cardGreetingIndex = 2,
                )
            }
            assertEquals(1, storage.listDialogueSessionManifests(runId).size)
            val session = sessions.openDialogueSession(
                runId = runId,
                mode = "insert",
                participants = listOf("林晚"),
                selfProfile = buildJsonObject {
                    put("display_name", "旅人")
                    put("scene_identity", "来店避雨的旅人")
                },
            )
            val greeting = session.getValue("transcript").jsonArray.single().jsonObject
            assertEquals("旅人，欢迎进店。", greeting.getValue("message").jsonPrimitive.content)
            val payload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "next", "客栈有空房吗？")
            val prompt = DialoguePromptBuilder(PromptLoader(JvmPromptSource())).buildDialogueLlmMessages(payload)
            assertEquals(listOf("system", "system", "assistant", "user", "assistant", "system"), prompt.map { it.role })
            assertContains(prompt.first().content.orEmpty(), "以林晚的口吻应答。")
            assertContains(prompt.first().content.orEmpty(), "旅人来到客栈。")
            assertContains(prompt.first().content.orEmpty(), "林晚: 请稍等。")
            assertContains(prompt.first().content.orEmpty(), "来店避雨的旅人")
            val rolePrompt = prompt.first().content.orEmpty()
            assertTrue(rolePrompt.indexOf("今晚客栈打烊。") in 0 until rolePrompt.indexOf("【角色描述】"))
            assertTrue(rolePrompt.indexOf("客栈后院有一口井。") in
                (rolePrompt.indexOf("【角色描述】") + 1) until rolePrompt.indexOf("【对话示例】"))
            for (text in listOf("今晚客栈打烊。", "客栈后院有一口井。")) {
                assertEquals(1, prompt.sumOf { message -> message.content.orEmpty().split(text).size - 1 })
            }
            assertFalse("{{original}}" in prompt.first().content.orEmpty())
            assertEquals("旅人，欢迎进店。", prompt[2].content)
            assertEquals("客栈有空房吗？", prompt[3].content)
            assertEquals("林晚等旅人提问。", prompt[4].content)
            assertEquals(1, prompt.count { it.content.orEmpty().contains("林晚等旅人提问。") })
            assertContains(prompt.last().content.orEmpty(), "让旅人自行决定下一步。")
            assertContains(prompt.last().content.orEmpty(), "NDJSON")
            assertEquals(prompt.last(), DialogueService.applyPacingInstruction(prompt, "brief").last())
            val plot = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "plot", "转到次日", messageKind = "plot")
            assertNull(plot["sillytavern_card"])
            val facts = (payload.getValue("memory_context") as Map<*, *>)["world_facts"] as List<*>
            assertEquals(
                listOf("今晚客栈打烊。", "客栈后院有一口井。"),
                facts.map { (it as Map<*, *>)["summary"] },
            )
            val matches = dialogue.extractWorldBookMatches(payload)
            assertEquals(listOf("world_book", "character_book"), matches.map { it.source })
            assertEquals(
                listOf(WorldBookInjectionPosition.BeforeCharacter, WorldBookInjectionPosition.AfterCharacter),
                matches.map { it.position },
            )
            assertEquals(listOf("客栈"), matches.first().keywords)
            val committed = dialogue.commitTurn(
                runId = runId,
                sessionId = session.getValue("session_id").jsonPrimitive.content,
                turnId = "next",
                message = "客栈有空房吗？",
                messageKind = "dialogue",
                inputSpeaker = "旅人",
                responses = listOf(DialogueResponse("林晚", "今晚打烊了。")),
                worldBookMatches = matches,
            )
            val reply = Json.decodeFromJsonElement<TranscriptItemDto>(
                committed.getValue("transcript").jsonArray.last(),
            )
            assertEquals(matches, reply.worldBookMatches)
            val newest = pageTranscript(committed, offset = 0, limit = 1, order = "desc").items.single()
            assertEquals(matches, newest.worldBookMatches)

            val worldBooks = importer.sillyTavern
            val listed = worldBooks.listWorldBooks(runId).books
            val embedded = listed.single { it.source == "character_book" }
            val standalone = listed.single { it.source == "world_book" }
            assertEquals(listOf("客栈"), embedded.entries.first().keywords)
            assertEquals(2, worldBooks.testWorldBooks(runId, "客栈").injectedCount)
            val disabled = worldBooks.setEntryEnabled(runId, embedded.source, 0, embedded.revision, false)
                .books.single { it.source == embedded.source }
            assertFalse(disabled.entries.first().enabled)
            assertEquals("隐藏的内容", disabled.entries[1].content)
            assertEquals(1, worldBooks.testWorldBooks(runId, "客栈").injectedCount)
            assertFailsWith<WorldBookChangedException> {
                worldBooks.setEntryEnabled(runId, embedded.source, 0, embedded.revision, true)
            }
            val changedRun = requireNotNull(storage.readRunManifest(runId))
            val disabledContext = DialoguePayloadBuilder(storage).buildTurnPayload(changedRun, committed, "later", "客栈")
            assertEquals(listOf("world_book"), dialogue.extractWorldBookMatches(disabledContext).map { it.source })
            val standaloneDisabled = worldBooks.setEntryEnabled(runId, standalone.source, 0, standalone.revision, false)
                .books.single { it.source == standalone.source }
            assertFalse(standaloneDisabled.entries.first().enabled)
            assertEquals(0, worldBooks.testWorldBooks(runId, "客栈").injectedCount)
            val persona = PersonaService(storage, relations = RelationsService(storage))
            assertFalse(persona.getQualityReport(runId, "林晚").applicable)
            val review = persona.getReview(runId, "林晚")
            assertEquals("{{char}}是掌柜 --- 也是画师。", review.cardFields?.get("description"))
            assertEquals("{{original}}\n以{{char}}的口吻应答。", review.cardFields?.get("system_prompt"))
            assertEquals("让{{user}}自行决定下一步。", review.cardFields?.get("post_history_instructions"))
            val metadata = assertNotNull(review.cardMetadata)
            assertEquals("北港工作室", metadata.creator)
            assertEquals("1.2", metadata.characterVersion)
            assertEquals("从客栈开场。\n随时可以查看世界书。", metadata.creatorNotes)
            assertEquals(listOf("客栈", "旅行"), metadata.tags)
            assertFalse(metadata.creatorNotesTruncated)
            val unchangedCard = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
            assertEquals("{{char}}是掌柜 --- 也是画师。", unchangedCard.getValue("description").jsonPrimitive.content)
            assertEquals(
                "{{char}}等{{user}}提问。",
                unchangedCard.getValue("extensions").jsonObject.getValue("depth_prompt").jsonObject.getValue("prompt").jsonPrimitive.content,
            )
            persona.saveReview(runId, "林晚", mapOf("temperament_type" to "沉稳"))
            val personalityEdited = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
            assertEquals("{{char}}是掌柜 --- 也是画师。", personalityEdited.getValue("description").jsonPrimitive.content)
            assertEquals("沉稳", personalityEdited.getValue("personality").jsonPrimitive.content)
            persona.saveReview(runId, "林晚", mapOf("core_identity" to "改过的人物设定"))
            val exportedCard = persona.exportSillyTavernCard(runId, "林晚")
            val cardData = SillyTavernImport.parseCard(exportedCard.toString().encodeToByteArray()).data
            assertEquals("chara_card_v2", exportedCard.getValue("spec").jsonPrimitive.content)
            assertEquals("改过的人物设定", cardData.getValue("description").jsonPrimitive.content)
            assertEquals("沉稳", cardData.getValue("personality").jsonPrimitive.content)
            assertEquals("{{user}}，欢迎进店。", cardData.getValue("first_mes").jsonPrimitive.content)
            assertEquals("{{char}}向{{user}}点头。", cardData.getValue("alternate_greetings").jsonArray[1].jsonPrimitive.content)
            val cardBook = cardData.getValue("character_book").jsonObject
            assertFalse(cardBook.getValue("entries").jsonArray.first().jsonObject.getValue("enabled").jsonPrimitive.boolean)
            val editedDescription = "{{char}}看守旧桥。\n\n" + "保留卡片原文".repeat(260) + "末尾"
            val saved = persona.saveReview(runId, "林晚", mapOf("description" to editedDescription, "scenario" to "雨后的桥头"))
            assertEquals(editedDescription, saved.cardFields?.get("description"))
            assertEquals("沉稳", saved.cardFields?.get("personality"))
            assertTrue(saved.fields.getValue("core_identity").startsWith("林晚看守旧桥。"))
            val editedCard = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
            assertEquals(editedDescription, editedCard.getValue("description").jsonPrimitive.content)
            assertEquals("雨后的桥头", editedCard.getValue("scenario").jsonPrimitive.content)
            assertEquals("{{user}}，欢迎进店。", editedCard.getValue("first_mes").jsonPrimitive.content)
            assertEquals(metadata.creator, editedCard.getValue("creator").jsonPrimitive.content)
            assertEquals(metadata.creatorNotes, editedCard.getValue("creator_notes").jsonPrimitive.content)
            assertEquals(metadata.characterVersion, editedCard.getValue("character_version").jsonPrimitive.content)
            assertEquals(listOf("客栈", "旅行", "客栈", ""), editedCard.getValue("tags").jsonArray.map { it.jsonPrimitive.content })
            val editedSystem = "{{original}}\n\n请用{{char}}的短句。"
            val editedInstruction = "等{{user}}先开口。"
            persona.saveReview(runId, "林晚", mapOf("system_prompt" to editedSystem, "post_history_instructions" to editedInstruction))
            val updatedProfile = requireNotNull(persona.getReview(runId, "林晚").cardFields)
            assertEquals(editedSystem, updatedProfile["system_prompt"])
            assertEquals(editedInstruction, updatedProfile["post_history_instructions"])
            val editedPromptPayload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "edited-prompt", "有人吗？")
            val promptBuilder = DialoguePromptBuilder(PromptLoader(JvmPromptSource()))
            val editedPrompt = promptBuilder.buildDialogueLlmMessages(editedPromptPayload)
            assertContains(editedPrompt.first().content.orEmpty(), "请用林晚的短句。")
            assertContains(editedPrompt.last().content.orEmpty(), "等旅人先开口。")
            val exportedPrompts = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
            assertEquals(editedSystem, exportedPrompts.getValue("system_prompt").jsonPrimitive.content)
            assertEquals(editedInstruction, exportedPrompts.getValue("post_history_instructions").jsonPrimitive.content)

            persona.saveReview(runId, "林晚", mapOf("post_history_instructions" to ""))
            val clearedPayload = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, session, "cleared-prompt", "有人吗？")
            val clearedPrompt = promptBuilder.buildDialogueLlmMessages(clearedPayload)
            assertContains(clearedPrompt.first().content.orEmpty(), "请用林晚的短句。")
            assertTrue(clearedPrompt.none { it.content.orEmpty().contains("等旅人先开口。") })
            assertTrue(clearedPrompt.none { it.content.orEmpty().contains("让旅人自行决定下一步。") })
            val exportedCleared = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
            assertEquals("", exportedCleared.getValue("post_history_instructions").jsonPrimitive.content)
            assertEquals(editedSystem, exportedCleared.getValue("system_prompt").jsonPrimitive.content)
            val note = metadata.characterNote
            assertEquals(SillyTavernCharacterNoteDto("{{char}}等{{user}}提问。", 0, WorldBookInjectionRole.Assistant), note)
            val changedNote = SillyTavernCharacterNoteDto("等{{user}}敲门。", 1, WorldBookInjectionRole.User)
            assertFailsWith<IllegalArgumentException> {
                persona.updateCardMetadata(runId, "林晚", UpdateSillyTavernCardMetadataRequest(
                    metadata.revision, characterNote = changedNote.copy(depth = -1),
                ))
            }
            val refreshed = persona.updateCardMetadata(runId, "林晚", UpdateSillyTavernCardMetadataRequest(
                metadata.revision, characterNote = changedNote,
            ))
            assertEquals(changedNote, refreshed.characterNote)
            assertFailsWith<CardMetadataChangedException> {
                persona.updateCardMetadata(runId, "林晚", UpdateSillyTavernCardMetadataRequest(
                    metadata.revision, characterNote = note,
                ))
            }
            suspend fun notePrompt() = promptBuilder.buildDialogueLlmMessages(
                DialoguePayloadBuilder(storage).buildTurnPayload(
                    requireNotNull(storage.readRunManifest(runId)), session, "note-edit", "还营业吗？",
                )
            )
            assertEquals(
                listOf("user" to "等旅人敲门。", "user" to "还营业吗？"),
                notePrompt().takeLast(2).map { it.role to it.content },
            )
            val extensions = persona.exportSillyTavernCard(runId, "林晚").getValue("data").jsonObject
                .getValue("extensions").jsonObject
            assertEquals("扩展原值", extensions.getValue("keep").jsonPrimitive.content)
            val exportedNote = extensions.getValue("depth_prompt").jsonObject
            assertTrue(exportedNote.getValue("custom").jsonPrimitive.boolean)
            assertEquals(changedNote.text, exportedNote.getValue("prompt").jsonPrimitive.content)
            assertEquals(1, exportedNote.getValue("depth").jsonPrimitive.int)
            assertEquals("user", exportedNote.getValue("role").jsonPrimitive.content)
            persona.updateCardMetadata(runId, "林晚", UpdateSillyTavernCardMetadataRequest(
                refreshed.revision, characterNote = changedNote.copy(text = ""),
            ))
            assertTrue(notePrompt().none { it.content.orEmpty().contains("等旅人敲门。") })
            val exportedEmbedded = worldBooks.exportWorldBook(runId, "character_book")
            val exportedStandalone = worldBooks.exportWorldBook(runId, "world_book")
            assertTrue(exportedEmbedded.getValue("entries").jsonObject.getValue("0").jsonObject.getValue("disable").jsonPrimitive.boolean)
            assertTrue(exportedStandalone.getValue("entries").jsonObject.getValue("0").jsonObject.getValue("disable").jsonPrimitive.boolean)
            assertEquals("disabled", SillyTavernImport.evaluateBooks(null, exportedEmbedded, listOf("客栈"))
                .single { it.excerpt == "客栈后院有一口井。" }.status)
            val latestEmbedded = worldBooks.listWorldBooks(runId).books.single { it.source == embedded.source }
            worldBooks.setEntryEnabled(runId, embedded.source, 0, latestEmbedded.revision, true)
            // A refresh could replace a book with another book whose first index also exists.
            importer.importPackage(replacement.copy(targetRunId = runId))
            assertFailsWith<WorldBookChangedException> { worldBooks.removeStandaloneBook(runId, standaloneDisabled.revision) }
            val replacementBook = worldBooks.listWorldBooks(runId).books.single { it.source == "world_book" }
            val remaining = worldBooks.removeStandaloneBook(runId, replacementBook.revision)
            assertEquals(listOf("character_book"), remaining.books.map { it.source })
            assertEquals(listOf("character_book"), worldBooks.testWorldBooks(runId, "客栈").entries
                .filter { it.status == "injected" }.map { it.source })

            val lockedFacts = buildJsonArray {
                repeat(DialoguePromptRules.WORLD_FACT_LIMIT) { index ->
                    add(buildJsonObject {
                        put("fact_id", "locked-$index")
                        put("summary", "锁定设定 $index")
                        put("locked", true)
                    })
                }
            }
            storage.writeTextAtomically(
                storage.getRunDirectory(runId) / "world_memory.json",
                buildJsonObject { put("facts", lockedFacts) }.toString(),
            )
            val fullContext = DialoguePayloadBuilder(storage).buildTurnPayload(manifest, committed, "later", "客栈")
            assertTrue(dialogue.extractWorldBookMatches(fullContext).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `restoring a role card book keeps its chat entry point greetings and world books`() = runBlocking {
        val path = File.createTempFile("zaomeng-card-package-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val packages = RunPackageService(storage)
            val runs = RunManagementService(storage)
            val exporter = RunOperationsService(storage, runs, packages, DistillExecutor(storage, llm = null, promptLoader = null))
            val sessions = SessionManagementService(storage, DialogueService(storage))
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎进店。",
                "alternate_greetings":["{{char}}向{{user}}点头。"],"character_book":{"entries":[
                {"keys":["客栈"],"content":"后院有一口井。"}]}}}"""
            val avatar = testCardPng("chara" to card)
            val original = packages.importPackage(ImportRunPackageRequest("card.png", Base64.getEncoder().encodeToString(avatar)))
            val originalId = original.getValue("run_id").jsonPrimitive.content
            packages.importPackage(testRequest("world.json", """{"name":"关门时间","entries":[{"key":["客栈"],"content":"今天打烊了。"}]}""", originalId))
            sessions.openDialogueSession(runId = originalId, mode = "insert", participants = listOf("林晚"))

            val (archive, filename) = exporter.exportRunPackage(originalId, builtin = false, includeDialogue = false)
            val restored = packages.importPackage(ImportRunPackageRequest(filename, Base64.getEncoder().encodeToString(archive)))
            val restoredId = restored.getValue("run_id").jsonPrimitive.content
            assertNotEquals(originalId, restoredId)
            assertTrue(Json { ignoreUnknownKeys = true }.decodeFromJsonElement<RunManifestDto>(restored).isSillyTavernCharacterCard)
            assertEquals(filename, restored.getValue("imported_from").jsonObject.getValue("package_filename").jsonPrimitive.content)
            assertContentEquals(avatar, storage.readBytes(storage.avatarFile(restoredId, "林晚")))
            assertTrue(storage.listDialogueSessionManifests(restoredId).isEmpty())
            assertEquals(listOf(0, 1), sessions.getCardGreetings(restoredId).options.map { it.index })
            assertEquals(setOf("world_book", "character_book"), packages.sillyTavern.testWorldBooks(restoredId, "客栈")
                .entries.filter { it.status == "injected" }.map { it.source }.toSet())
            val firstChat = sessions.openDialogueSession(
                runId = restoredId,
                mode = "insert",
                participants = listOf("林晚"),
                selfProfile = buildJsonObject { put("display_name", "旅人") },
                cardGreetingIndex = 1,
            )
            assertEquals("林晚向旅人点头。", firstChat.getValue("transcript").jsonArray.single().jsonObject.getValue("message").jsonPrimitive.content)

            // Book packages restored before this change stored only the generic import entry point.
            storage.updateRunManifest(restoredId) { JsonObject(it + ("entrypoint" to JsonPrimitive("import"))) }
            assertEquals("sillytavern", runs.getRun(restoredId).getValue("entrypoint").jsonPrimitive.content)
            val listed = runs.listRuns().single { it["run_id"]?.jsonPrimitive?.content == restoredId }
            assertEquals("sillytavern", listed.getValue("entrypoint").jsonPrimitive.content)

            val (archiveWithDialogue, fullFilename) = exporter.exportRunPackage(originalId, builtin = false, includeDialogue = true)
            val restoredWithDialogue = packages.importPackage(
                ImportRunPackageRequest(fullFilename, Base64.getEncoder().encodeToString(archiveWithDialogue)),
            )
            val fullId = restoredWithDialogue.getValue("run_id").jsonPrimitive.content
            val restoredSession = storage.listDialogueSessionManifests(fullId).single()
            assertEquals(fullId, restoredSession.getValue("run_id").jsonPrimitive.content)
            assertEquals("欢迎进店。", restoredSession.getValue("transcript").jsonArray.single().jsonObject.getValue("message").jsonPrimitive.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun `importing a package rewrites operation receipts to the new run`() = runBlocking {
        val path = File.createTempFile("zaomeng-package-receipts-", ".db").apply { deleteOnExit() }.absolutePath.toPath()
        val db = buildZaomengDatabase(getDatabaseBuilder(path))
        try {
            val store = RoomDocumentStore(db)
            val storage = StorageService(path, store, DomainStore(path, db.domainDao(), store))
            val packages = RunPackageService(storage)
            val runs = RunManagementService(storage)
            val exporter = RunOperationsService(storage, runs, packages, DistillExecutor(storage, llm = null, promptLoader = null))
            val sessions = SessionManagementService(storage, DialogueService(storage))
            val card = """{"spec":"chara_card_v2","data":{"name":"林晚","first_mes":"欢迎进店。"}}"""
            val original = packages.importPackage(
                ImportRunPackageRequest("card.png", Base64.getEncoder().encodeToString(testCardPng("chara" to card))),
            )
            val originalId = original.getValue("run_id").jsonPrimitive.content
            val opened = sessions.openDialogueSession(runId = originalId, mode = "insert", participants = listOf("林晚"))
            val sessionId = opened.getValue("session_id").jsonPrimitive.content
            val sessionDir = storage.getDialogueSessionsDirectory(originalId) / sessionId
            val receipt = """{"run_id":"$originalId","session_id":"$sessionId","operation_id":"op-1","turn_id":"turn-1","status":"failed"}"""
            storage.writeTextAtomically(sessionDir / "operations/op-1/receipt.json", receipt)
            storage.writeTextAtomically(sessionDir / "derived-operations/turn-1--1/receipt.json", receipt)

            val (archive, filename) = exporter.exportRunPackage(originalId, builtin = false, includeDialogue = true)
            val restored = packages.importPackage(
                ImportRunPackageRequest(filename, Base64.getEncoder().encodeToString(archive)),
            )
            val restoredId = restored.getValue("run_id").jsonPrimitive.content
            val restoredDir = storage.getDialogueSessionsDirectory(restoredId) / sessionId

            val replyReceipt = Json.parseToJsonElement(storage.readText(restoredDir / "operations/op-1/receipt.json")).jsonObject
            assertEquals(restoredId, replyReceipt.getValue("run_id").jsonPrimitive.content)
            assertEquals(sessionId, replyReceipt.getValue("session_id").jsonPrimitive.content)
            val derivedReceipt = Json.parseToJsonElement(storage.readText(restoredDir / "derived-operations/turn-1--1/receipt.json")).jsonObject
            assertEquals(restoredId, derivedReceipt.getValue("run_id").jsonPrimitive.content)
            // 导入只改新书卷副本，原书卷回执保持不变。
            val sourceReceipt = Json.parseToJsonElement(storage.readText(sessionDir / "operations/op-1/receipt.json")).jsonObject
            assertEquals(originalId, sourceReceipt.getValue("run_id").jsonPrimitive.content)
        } finally {
            db.close()
        }
    }

    @Test
    fun `PNG ccv3 metadata precedes chara and truncated chunks fail`() {
        val png = testCardPng(
            "chara" to """{"name":"旧卡","description":"旧描述"}""",
            "ccv3" to """{"spec":"chara_card_v3","data":{"name":"新卡"}}""",
        )
        assertEquals(
            "新卡",
            SillyTavernImport.parseCard(SillyTavernImport.readPngCard(png)).data.getValue("name").jsonPrimitive.content,
        )
        assertFailsWith<IllegalArgumentException> { SillyTavernImport.readPngCard(png.copyOf(png.size - 1)) }
    }

    @Test
    fun `PNG export keeps image pixels and replaces both old card payloads`() {
        val png = testCardPng(
            "chara" to """{"name":"旧版角色","description":"旧描述"}""",
            "ccv3" to """{"spec":"chara_card_v3","data":{"name":"过期版本"}}""",
        )
        val json = """{"spec":"chara_card_v2","data":{"name":"新角色","description":"已保存的人设",
            "first_mes":"你好","alternate_greetings":["请进"],"character_book":{"entries":[{"content":"北港"}]}}}"""
            .encodeToByteArray()
        val updated = SillyTavernPng.writeCard(png, json)
        assertContentEquals(json, SillyTavernImport.readPngCard(updated))
        assertContentEquals(updated, SillyTavernPng.writeCard(updated, json))

        val sourceImage = ImageIO.read(png.inputStream())
        val exportedImage = ImageIO.read(updated.inputStream())
        assertEquals(sourceImage.width, exportedImage.width)
        assertEquals(sourceImage.height, exportedImage.height)
        assertContentEquals(
            sourceImage.getRGB(0, 0, sourceImage.width, sourceImage.height, null, 0, sourceImage.width),
            exportedImage.getRGB(0, 0, exportedImage.width, exportedImage.height, null, 0, exportedImage.width),
        )
        assertFailsWith<IllegalArgumentException> { SillyTavernPng.writeCard(png.copyOf(png.size - 1), json) }
        assertFailsWith<IllegalArgumentException> { SillyTavernPng.writeCard(png, ByteArray(SillyTavernPng.MAX_JSON_BYTES + 1)) }
    }

    @Test
    fun `export converts native persona fields and world info extensions`() {
        val native = SillyTavernExport.characterCard("沈照", mapOf(
            "core_identity" to "书院先生",
            "story_role" to "在书院教书",
            "key_bonds" to "林晚",
        ), original = null).getValue("data").jsonObject
        assertEquals("书院先生\n重要关系：林晚", native.getValue("description").jsonPrimitive.content)
        assertEquals("在书院教书", native.getValue("scenario").jsonPrimitive.content)
        assertEquals("", native.getValue("first_mes").jsonPrimitive.content)
        assertTrue(native.getValue("extensions").jsonObject.isEmpty())
        val playable = SillyTavernExport.characterCard("沈照", mapOf(
            "core_identity" to "书院先生",
            "speech_style" to "说话简短",
            "card_first_mes" to "庭院里灯还亮着。\\n“请进。”",
            "card_mes_example" to "<START>\\n{{user}}: 读什么？\\n{{char}}: 从第一页读起。",
        ), original = null).getValue("data").jsonObject
        assertEquals("庭院里灯还亮着。\n“请进。”", playable.getValue("first_mes").jsonPrimitive.content)
        assertEquals("<START>\n{{user}}: 读什么？\n{{char}}: 从第一页读起。", playable.getValue("mes_example").jsonPrimitive.content)
        assertContains(playable.getValue("description").jsonPrimitive.content, "说话方式：说话简短")
        val authored = SillyTavernExport.characterCard("沈照", mapOf(
            "core_identity" to "蒸馏档案身份",
            "key_bonds" to "蒸馏档案关系",
            "card_description" to "{{char}}在书院守夜。",
            "card_personality" to "克制寡言",
            "card_scenario" to "{{user}}来借书。",
        ), original = null).getValue("data").jsonObject
        assertEquals("{{char}}在书院守夜。", authored.getValue("description").jsonPrimitive.content)
        assertEquals("克制寡言", authored.getValue("personality").jsonPrimitive.content)
        assertEquals("{{user}}来借书。", authored.getValue("scenario").jsonPrimitive.content)

        val source = Json.parseToJsonElement("""
            {"name":"客栈","scan_depth":9,"entries":[
                {"id":9,"keys":["inn"],"secondary_keys":["rain"],"content":"屋内","enabled":true,
                 "position":"before_char","insertion_order":5,"extensions":{"match_whole_words":true,"group":"setting","probability":75,"exclude_recursion":true}},
                {"id":9,"keys":["hall"],"content":"门厅","enabled":false}
            ]}
        """.trimIndent()).jsonObject
        val world = SillyTavernExport.worldBook(source)
        val entries = world.getValue("entries").jsonObject
        assertEquals(setOf("9", "0"), entries.keys)
        val main = entries.getValue("9").jsonObject
        assertEquals(0, main.getValue("position").jsonPrimitive.int)
        assertEquals(9, main.getValue("scanDepth").jsonPrimitive.int)
        assertEquals("setting", main.getValue("group").jsonPrimitive.content)
        assertEquals(75, main.getValue("probability").jsonPrimitive.int)
        assertTrue(main.getValue("matchWholeWords").jsonPrimitive.boolean)
        assertTrue(main.getValue("excludeRecursion").jsonPrimitive.boolean)
        assertEquals(listOf("屋内"), SillyTavernImport.evaluateBooks(null, world, listOf("rain", "(inn)!"), probabilitySeed = "export-2")
            .filter { it.status == "injected" }.map { it.excerpt })
    }

    @Test
    fun `bundled SillyTavern export shapes are accepted`() {
        val checkout = System.getenv("SILLYTAVERN_CHECKOUT")?.let(::File)
        assumeTrue("Set SILLYTAVERN_CHECKOUT to run against real upstream fixtures", checkout != null)
        val content = requireNotNull(checkout).resolve("default/content")
        val png = content.resolve("default_Seraphina.png").readBytes()
        val card = SillyTavernImport.parseCard(SillyTavernImport.readPngCard(png))
        assertTrue(SillyTavernImport.cardGreetings(card).options.any { it.index == 0 })
        val standalone = Json.parseToJsonElement(content.resolve("Eldoria.json").readText(Charsets.UTF_8)).jsonObject
        assertTrue(SillyTavernImport.loreEntries(standalone).isNotEmpty())
        val exportedWorld = SillyTavernExport.worldBook(standalone)
        assertEquals(SillyTavernImport.loreEntries(standalone).size, exportedWorld.getValue("entries").jsonObject.size)

        val name = card.data.getValue("name").jsonPrimitive.content.trim()
        val edited = SillyTavernExport.characterCard(name, SillyTavernImport.profileFields(card.data), card)
        assertEquals(card.original.getValue("spec"), edited.getValue("spec"))
        val native = SillyTavernExport.characterCard("沈照", mapOf(
            "card_description" to "{{char}}是书院先生。",
            "card_personality" to "沉静",
            "card_scenario" to "{{user}}到书院借书。",
            "card_first_mes" to "“进来吧。”",
            "card_mes_example" to "<START>\\n{{user}}: 可以借阅吗？\\n{{char}}: 请先登记。",
        ), null)
        val withBook = SillyTavernImport.parseCard(
            """{"spec":"chara_card_v2","data":{"name":"林晚","character_book":{"entries":[]}}}""".encodeToByteArray(),
        )
        val looseBook = SillyTavernExport.characterCard("林晚", emptyMap(), withBook)
        val validator = checkout.resolve("src/validator/TavernCardValidator.js").toURI().toASCIIString()
        val node = ProcessBuilder("node", "--input-type=module", "-e", """
            const { TavernCardValidator } = await import(process.argv[1]);
            const chunks = [];
            for await (const chunk of process.stdin) chunks.push(chunk);
            for (const card of JSON.parse(Buffer.concat(chunks).toString('utf8'))) {
                const checker = new TavernCardValidator(card);
                const valid = card.spec === 'chara_card_v3' ? checker.validateV3() : checker.validateV2();
                if (!valid) throw new Error(card.data.name + ': ' + checker.lastValidationError);
            }
        """.trimIndent(), validator).redirectErrorStream(true).start()
        try {
            node.outputStream.use { it.write(JsonArray(listOf(edited, native, looseBook)).toString().encodeToByteArray()) }
            assertTrue(node.waitFor(15, TimeUnit.SECONDS), "SillyTavern validator did not finish")
            assertEquals(0, node.exitValue(), node.inputStream.bufferedReader().use { it.readText() })
        } finally {
            if (node.isAlive) node.destroyForcibly()
        }
    }
}
