package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.wkbin.zaomeng.data.api.FactCorrectionCandidateDto
import top.wkbin.zaomeng.data.api.FactCorrectionDto
import top.wkbin.zaomeng.data.api.FactCorrectionPreviewDto
import top.wkbin.zaomeng.data.api.FactCorrectionsResponse
import top.wkbin.zaomeng.data.api.SaveFactCorrectionRequest
import top.wkbin.zaomeng.platform.nowIsoString
import top.wkbin.zaomeng.platform.randomUuid

/**
 * Durable, reversible user canon. Saving/undoing touches this document only, never restores a
 * snapshot over a later user edit. StorageService's process-wide path locks serialize the entire
 * read/validate/write even across service and StorageService instances for the same root/run.
 */
class FactCorrectionService(private val storage: StorageService) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun preview(runId: String, sessionId: String, turnId: String, speaker: String, sourceMessage: String): FactCorrectionPreviewDto {
        val run = factCorrectionId(runId, "书卷ID")
        val session = factCorrectionId(sessionId, "会话ID")
        val turn = factCorrectionId(turnId, "来源轮次ID")
        correctionSourceReference(speaker, sourceMessage)
        val manifest = requireFactCorrectionSession(storage, run, session)
        verifySource(run, session, manifest, turn, speaker, sourceMessage)
        val context = candidates(run, session, manifest)
        return FactCorrectionPreviewDto(turn, speaker, sourceMessage, context.map { it.candidate })
    }

    fun list(runId: String, sessionId: String): FactCorrectionsResponse {
        val run = factCorrectionId(runId, "书卷ID")
        val session = factCorrectionId(sessionId, "会话ID")
        requireFactCorrectionSession(storage, run, session)
        return FactCorrectionsResponse(read(run).filter { correctionIsVisible(it, session) }.map { it.item })
    }

    fun save(runId: String, sessionId: String, request: SaveFactCorrectionRequest): FactCorrectionDto {
        val run = factCorrectionId(runId, "书卷ID")
        val session = factCorrectionId(sessionId, "会话ID")
        val normalized = normalize(request)
        // No nested manifest/world-memory locks: originals are atomically read, never mutated.
        return storage.updateOrCreateText(file(run)) { original ->
            val records = decode(run, original)
            val manifest = requireFactCorrectionSession(storage, run, session)
            val existing = records.firstOrNull { it.item.operationId == normalized.operationId }
            if (existing != null) {
                require(existing.inheritedFrom.isBlank() && existing.targetSessionId == session &&
                    existing.item.sourceSessionId == session && samePayload(existing.item, normalized)) {
                    "操作ID已用于不同的纠错内容，请刷新后重新提交。"
                }
                return@updateOrCreateText (original ?: encode(run, records)) to existing.item
            }
            verifySource(run, session, manifest, normalized.sourceTurnId, normalized.sourceSpeaker, normalized.sourceMessage)
            val visible = candidates(run, session, manifest)
            fun check(ids: List<String>, kind: String, label: String) {
                val allowed = visible.filter { it.candidate.kind == kind }.map { it.candidate.id }.toSet()
                require(ids.all { it in allowed }) { "所选${label}不存在或不属于当前分支可见范围，请刷新后重试。" }
            }
            check(normalized.replacedMemoryIds, "memory", "固定记忆")
            check(normalized.replacedAutomaticMemoryIds, "automatic_memory", "自动记忆")
            check(normalized.replacedWorldFactIds, "world_fact", "世界事实")
            val item = FactCorrectionDto(
                correctionId = "fix-" + randomUuid().replace("-", "").take(20),
                operationId = normalized.operationId,
                sourceSessionId = session,
                sourceTurnId = normalized.sourceTurnId,
                sourceSpeaker = normalized.sourceSpeaker,
                sourceMessage = normalized.sourceMessage,
                text = normalized.text,
                scope = normalized.scope,
                createdAt = nowIsoString(),
                replacedMemoryIds = normalized.replacedMemoryIds,
                replacedAutomaticMemoryIds = normalized.replacedAutomaticMemoryIds,
                replacedWorldFactIds = normalized.replacedWorldFactIds,
            )
            val sources = visible.filter {
                it.candidate.kind == "world_fact" && it.candidate.id in normalized.replacedWorldFactIds
            }.map { it.source.factCorrectionSourceSnapshot() }
            val record = StoredFactCorrection(item, worldFactSources = sources).also(::validateStoredCorrection)
            val updated = records + record
            checkFactCorrectionLimits(updated)
            encode(run, updated) to item
        }
    }

    fun undo(runId: String, sessionId: String, correctionId: String): FactCorrectionDto {
        val run = factCorrectionId(runId, "书卷ID")
        val session = factCorrectionId(sessionId, "会话ID")
        val id = factCorrectionId(correctionId, "纠错ID")
        return storage.updateOrCreateText(file(run)) { original ->
            requireFactCorrectionSession(storage, run, session)
            val records = decode(run, original)
            val index = records.indexOfFirst { it.item.correctionId == id && correctionIsVisible(it, session) }
            if (index < 0) throw NoSuchElementException("纠错记录不存在或不属于当前分支。")
            val record = records[index]
            if (record.item.status == "undone") return@updateOrCreateText (original ?: encode(run, records)) to record.item
            val item = record.item.copy(status = "undone", undoneAt = nowIsoString())
            val updated = records.toMutableList().apply { this[index] = record.copy(item = item) }
            encode(run, updated) to item
        }
    }

    /**
     * Called after persisting a new branch. A branch gets independent copies of applicable session
     * corrections, only if their source turn survived the fork. Book-wide corrections need no copy.
     * Repeated calls, even after an inherited correction was undone, do not resurrect it.
     */
    fun inheritForBranch(runId: String, sourceSessionId: String, targetSessionId: String, retainedTurnIds: Set<String>) {
        val run = factCorrectionId(runId, "书卷ID")
        val source = factCorrectionId(sourceSessionId, "来源会话ID")
        val target = factCorrectionId(targetSessionId, "目标会话ID")
        retainedTurnIds.forEach { factCorrectionId(it, "保留轮次ID") }
        if (source == target) return
        storage.updateOrCreateText(file(run)) { original ->
            requireFactCorrectionSession(storage, run, source)
            requireFactCorrectionSession(storage, run, target)
            val records = decode(run, original)
            val inherited = records.filter {
                it.item.status == "active" && it.item.scope == "session" && it.targetSessionId == source &&
                    it.item.sourceTurnId in retainedTurnIds && records.none { existing ->
                    existing.targetSessionId == target && existing.inheritedFrom == it.item.correctionId
                }
            }.map { record ->
                record.copy(
                    item = record.item.copy(
                        correctionId = "fix-" + randomUuid().replace("-", "").take(20),
                        operationId = "inherit-" + randomUuid().replace("-", "").take(20),
                    ),
                    targetSessionId = target,
                    selectionSessionId = target,
                    inheritedFrom = record.item.correctionId,
                )
            }
            val updated = records + inherited
            checkFactCorrectionLimits(updated)
            (if (inherited.isEmpty() && original != null) original else encode(run, updated)) to Unit
        }
    }

    /** No existence requirement here: old/test books without an overlay retain their exact behavior. */
    internal fun projection(runId: String, sessionId: String? = null): FactCorrectionProjection {
        val run = factCorrectionId(runId, "书卷ID")
        sessionId?.let { factCorrectionId(it, "会话ID") }
        return read(run).activeProjection(sessionId)
    }

    /** Export/import helper: validates the document and rewrites only identifiers, never user text. */
    fun remapImportedDocument(runId: String, sessionIds: Map<String, String> = emptyMap()) {
        val run = factCorrectionId(runId, "书卷ID")
        sessionIds.forEach { (old, new) -> factCorrectionId(old, "旧会话ID"); factCorrectionId(new, "新会话ID") }
        val target = file(run)
        if (!storage.isFile(target)) return
        storage.updateText(target) { original ->
            val payload = try { json.parseToJsonElement(original) as JsonObject } catch (error: Exception) {
                throw IllegalStateException("纠错记录文件损坏，无法安全导入。", error)
            }
            val sourceRunId = payload.factString("run_id").ifBlank { run }
            val records = decode(sourceRunId, original).map { record ->
                fun remap(id: String) = sessionIds[id] ?: id
                record.copy(
                    item = record.item.copy(sourceSessionId = remap(record.item.sourceSessionId)),
                    targetSessionId = remap(record.targetSessionId),
                    selectionSessionId = remap(record.selectionSessionId),
                    worldFactSources = record.worldFactSources.map { source ->
                        if (source.factString("source_session_id").isBlank()) source else JsonObject(source +
                            ("source_session_id" to JsonPrimitive(remap(source.factString("source_session_id")))))
                    },
                )
            }
            encode(run, records) to Unit
        }
    }

    private data class Candidate(val candidate: FactCorrectionCandidateDto, val source: JsonObject)

    private fun candidates(runId: String, sessionId: String, session: JsonObject): List<Candidate> {
        val memoryFile = storage.getDialogueSessionManifestFile(runId, sessionId).parent!! / "long_term_memory.json"
        val automatic = readObject(memoryFile)?.factObjects("entries").orEmpty()
        val world = readObject(storage.getRunDirectory(runId) / "world_memory.json") ?: JsonObject(emptyMap())
        val visibility = WorldMemoryVisibility(session, world)
        return buildList {
            fun addCandidate(entry: JsonObject, idKey: String, textKey: String, kind: String) {
                val id = entry.factString(idKey)
                val text = entry.factString(textKey)
                if (id.isBlank() || text.isBlank()) return
                factCorrectionId(id, "资料ID")
                add(Candidate(FactCorrectionCandidateDto(id, kind, text.take(2000),
                    entry.factString("turn_id").ifBlank { entry.factString("source_turn_id") }, false), entry))
            }
            session.factObjects("memory_ledger").forEach { addCandidate(it, "memory_id", "text", "memory") }
            automatic.forEach { addCandidate(it, "memory_id", "text", "automatic_memory") }
            world.factObjects("facts").filter(visibility::allows).forEach { addCandidate(it, "fact_id", "summary", "world_fact") }
        }.distinctBy { it.candidate.kind to it.candidate.id }
    }

    private fun verifySource(runId: String, sessionId: String, session: JsonObject, turnId: String, speaker: String, sourceMessage: String) {
        // Walk archive chunks lazily, never materialize the full transcript for validation.
        val found = try {
            storage.sessionTranscriptEntries(runId, sessionId, session).any { raw ->
                val entry = raw as? JsonObject ?: return@any false
                entry.factString("turn_id") == turnId && entry.factString("speaker") == speaker &&
                    entry.factString("message").take(FACT_CORRECTION_SOURCE_LIMIT) == sourceMessage
            }
        } catch (error: TranscriptArchiveException) {
            throw IllegalStateException("原消息归档损坏，无法安全核对来源，请先修复或恢复备份。", error)
        }
        require(found) { "找不到匹配的原消息，内容可能已重新生成或删除，请刷新后重新选择。" }
    }

    private fun normalize(request: SaveFactCorrectionRequest): SaveFactCorrectionRequest {
        correctionSourceReference(request.sourceSpeaker, request.sourceMessage)
        require(request.replacedMemoryIds.size + request.replacedAutomaticMemoryIds.size + request.replacedWorldFactIds.size <= FACT_CORRECTION_SELECTION_LIMIT) {
            "每次纠错最多选择60项待替代资料。"
        }
        return request.copy(
            operationId = factCorrectionId(request.operationId, "操作ID"),
            sourceTurnId = factCorrectionId(request.sourceTurnId, "来源轮次ID"),
            text = factCorrectionText(request.text), scope = factCorrectionScope(request.scope),
            replacedMemoryIds = factCorrectionIds(request.replacedMemoryIds, "固定记忆ID"),
            replacedAutomaticMemoryIds = factCorrectionIds(request.replacedAutomaticMemoryIds, "自动记忆ID"),
            replacedWorldFactIds = factCorrectionIds(request.replacedWorldFactIds, "世界事实ID"),
        )
    }

    private fun samePayload(item: FactCorrectionDto, request: SaveFactCorrectionRequest): Boolean =
        item.operationId == request.operationId && item.sourceTurnId == request.sourceTurnId &&
            item.sourceSpeaker == request.sourceSpeaker && item.sourceMessage == request.sourceMessage &&
            item.text == request.text && item.scope == request.scope && item.replacedMemoryIds == request.replacedMemoryIds &&
            item.replacedAutomaticMemoryIds == request.replacedAutomaticMemoryIds && item.replacedWorldFactIds == request.replacedWorldFactIds

    private fun file(runId: String) = storage.getRunDirectory(runId) / FACT_CORRECTIONS_FILE
    private fun read(runId: String): List<StoredFactCorrection> = decode(runId, storage.readTextOrNull(file(runId)))
    private fun readObject(path: okio.Path): JsonObject? = storage.readTextOrNull(path)?.let { text ->
        try { json.parseToJsonElement(text) as JsonObject } catch (error: Exception) {
            throw IllegalStateException("相关资料文件损坏，无法安全读取纠错候选项。", error)
        }
    }

    private fun decode(runId: String, original: String?): List<StoredFactCorrection> {
        if (original == null) return emptyList()
        return try {
            val payload = json.parseToJsonElement(original) as JsonObject
            require(payload.factString("version") == "1") { "不支持的纠错记录版本。" }
            require(payload.factString("run_id").ifBlank { runId } == runId) { "纠错记录不属于当前书卷。" }
            val entries = payload["items"] as? JsonArray ?: error("Missing items")
            entries.map { element ->
                val value = element as JsonObject
                val item = json.decodeFromJsonElement(FactCorrectionDto.serializer(), value)
                StoredFactCorrection(item,
                    targetSessionId = value.factString("target_session_id").ifBlank { item.sourceSessionId },
                    selectionSessionId = value.factString("selection_session_id").ifBlank { item.sourceSessionId },
                    worldFactSources = value.factObjects("replaced_world_fact_sources"),
                    inheritedFrom = value.factString("inherited_from_correction_id"),
                ).also(::validateStoredCorrection)
            }.also { records ->
                checkFactCorrectionLimits(records)
                require(records.map { it.item.correctionId }.distinct().size == records.size &&
                    records.map { it.item.operationId }.distinct().size == records.size) { "纠错记录ID重复。" }
            }
        } catch (error: Exception) {
            throw IllegalStateException("纠错记录文件损坏或版本不兼容，已停止读写以避免覆盖。", error)
        }
    }

    private fun encode(runId: String, records: List<StoredFactCorrection>): String = buildJsonObject {
        put("version", 1)
        put("run_id", runId)
        put("items", buildJsonArray {
            records.forEach { record ->
                val dto = json.encodeToJsonElement(FactCorrectionDto.serializer(), record.item) as JsonObject
                add(buildJsonObject {
                    dto.forEach { (key, value) -> put(key, value) }
                    put("target_session_id", record.targetSessionId)
                    put("selection_session_id", record.selectionSessionId)
                    put("replaced_world_fact_sources", JsonArray(record.worldFactSources))
                    if (record.inheritedFrom.isNotBlank()) put("inherited_from_correction_id", record.inheritedFrom)
                })
            }
        })
    }.let { json.encodeToString(JsonObject.serializer(), it) }
}
