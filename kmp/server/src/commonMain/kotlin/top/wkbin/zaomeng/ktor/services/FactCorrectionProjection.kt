package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import top.wkbin.zaomeng.data.api.FactCorrectionDto

internal fun JsonObject.factString(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.factObjects(key: String): List<JsonObject> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

/** One visibility rule shared by generation, correction validation and timeline display. */
internal class WorldMemoryVisibility(session: JsonObject?, payload: JsonObject) {
    private val currentSessionId = session?.factString("session_id").orEmpty()
    private val origin = session?.get("branch_origin") as? JsonObject
    private val sourceSessionId = origin?.factString("source_session_id").orEmpty()
    private val sourceTurnId = origin?.factString("source_turn_id").orEmpty()
    private val fromSwipe = origin?.factString("fork_type") == "imported_swipe"
    private val timeline = payload.factObjects("timeline")
    private val cutoff = timeline.indexOfLast {
        it.factString("source_session_id") == sourceSessionId && it.factString("source_turn_id") == sourceTurnId
    }
    private val enforce = sourceSessionId.isNotBlank() && sourceTurnId.isNotBlank() && (cutoff >= 0 || fromSwipe)
    private val allowedPairs = timeline.take((cutoff + if (fromSwipe) 0 else 1).coerceAtLeast(0))
        .map { it.factString("source_session_id") to it.factString("source_turn_id") }.toSet()

    fun allows(sourceSession: String, sourceTurn: String): Boolean = !enforce ||
        sourceSession.isBlank() || sourceSession == currentSessionId || (sourceSession to sourceTurn) in allowedPairs

    fun allows(entry: JsonObject): Boolean = allows(entry.factString("source_session_id"), entry.factString("source_turn_id"))
}

internal data class StoredFactCorrection(
    val item: FactCorrectionDto,
    val targetSessionId: String = item.sourceSessionId,
    val selectionSessionId: String = item.sourceSessionId,
    val worldFactSources: List<JsonObject> = emptyList(),
    val inheritedFrom: String = "",
)

/** Read-only overlay: original memories, facts, timeline and history are never replaced on save/undo. */
internal class FactCorrectionProjection(
    private val records: List<StoredFactCorrection>,
    private val sessionId: String?,
) {
    val isEmpty: Boolean get() = records.isEmpty()
    fun excludesMemory(id: String): Boolean = records.any {
        sessionId == it.selectionSessionId && id in it.item.replacedMemoryIds
    }
    fun excludesAutomaticMemory(id: String): Boolean = records.any {
        sessionId == it.selectionSessionId && id in it.item.replacedAutomaticMemoryIds
    }
    fun excludesWorldFact(entry: JsonObject): Boolean = excludesWorldFact(entry.factString("fact_id"), entry.factString("source_key"))
    fun excludesWorldFact(entry: Map<String, Any?>): Boolean = excludesWorldFact(
        entry["fact_id"]?.toString().orEmpty(), entry["source_key"]?.toString().orEmpty(),
    )
    private fun excludesWorldFact(id: String, sourceKey: String): Boolean = records.any { record ->
        (id.isNotBlank() && id in record.item.replacedWorldFactIds) ||
            (sourceKey.isNotBlank() && record.worldFactSources.any { it.factString("source_key") == sourceKey })
    }

    /** Also suppress the selected world fact's duplicated secret ledger, including background replays. */
    fun excludesKnowledge(entry: JsonObject): Boolean {
        val text = ((entry["fact"] ?: entry["summary"] ?: entry["secret"]) as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        if (text.isBlank()) return false
        return records.any { record -> record.worldFactSources.any sourceLoop@ { source ->
            if (source.factString("summary").trim() != text) return@sourceLoop false
            val turns = (source["source_turn_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet() + source.factString("source_turn_id")
            val entryTurns = (entry["source_turn_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet() + entry.factString("turn_id")
            turns.none(String::isNotBlank) || entryTurns.none(String::isNotBlank) ||
                turns.any { it.isNotBlank() && it in entryTurns }
        } }
    }

    /** Separate from public facts: correcting a secret does not grant all characters knowledge of it. */
    fun promptFacts(): List<Map<String, Any?>> = records.sortedWith(
        compareBy<StoredFactCorrection> { it.item.scope == "session" }.thenBy { it.item.createdAt },
    ).map { record ->
        val item = record.item
        mapOf("correction_id" to item.correctionId, "text" to item.text, "scope" to item.scope,
            "source_session_id" to item.sourceSessionId, "source_turn_id" to item.sourceTurnId, "created_at" to item.createdAt)
    }

    fun projectWorldMemory(payload: JsonObject, session: JsonObject?): JsonObject {
        val visibility = WorldMemoryVisibility(session, payload)
        val facts = payload.factObjects("facts").filter { visibility.allows(it) && !excludesWorldFact(it) }
        val timeline = payload.factObjects("timeline").filter(visibility::allows).map { entry ->
            val corrected = records.any {
                it.item.sourceSessionId == entry.factString("source_session_id") && it.item.sourceTurnId == entry.factString("source_turn_id")
            }
            if (!corrected) entry else buildJsonObject {
                entry.forEach { (key, value) -> put(key, value) }
                put("title", entry.factString("title").take(140) + "（含已纠正内容）")
            }
        }
        return buildJsonObject {
            payload.forEach { (key, value) -> put(key, value) }
            put("facts", buildJsonArray {
                facts.forEach(::add)
                records.forEach { record ->
                    val item = record.item
                    add(buildJsonObject {
                        put("fact_id", "correction-${item.correctionId}")
                        put("category", "setting")
                        put("summary", item.text)
                        put("source", "user_correction")
                        put("source_session_id", item.sourceSessionId)
                        put("source_turn_id", item.sourceTurnId)
                        put("locked", true)
                        put("active", true)
                        put("created_at", item.createdAt)
                        put("updated_at", item.createdAt)
                    })
                }
            })
            put("timeline", buildJsonArray {
                (timeline + records.map { record ->
                    val item = record.item
                    buildJsonObject {
                        put("timeline_id", "correction-${item.correctionId}")
                        put("turn_key", "correction-${item.correctionId}")
                        put("source_session_id", item.sourceSessionId)
                        put("source_turn_id", item.sourceTurnId)
                        put("title", "事实纠正：${item.text.take(140)}")
                        put("event_types", buildJsonArray { add(JsonPrimitive("fact_correction")) })
                        put("consistency_status", "corrected")
                        put("updated_at", item.createdAt)
                    }
                }).sortedBy { it.factString("updated_at") }.forEach(::add)
            })
        }
    }
}

internal val EmptyFactCorrectionProjection = FactCorrectionProjection(emptyList(), null)
internal const val FACT_CORRECTIONS_FILE = "fact_corrections.json"
internal const val FACT_CORRECTION_TEXT_LIMIT = 1000
internal const val FACT_CORRECTION_SOURCE_LIMIT = 2000
internal const val FACT_CORRECTION_RECORD_LIMIT = 200
internal const val FACT_CORRECTION_ACTIVE_LIMIT = 20
internal const val FACT_CORRECTION_SELECTION_LIMIT = 60

internal fun factCorrectionId(value: String, label: String): String {
    require(value == value.trim()) { "$label 不能包含首尾空白。" }
    return try { PathSafety.validateStorageId(value, label) } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("$label 无效：请使用不超过128位的字母、数字、下划线或连字符。")
    }
}

internal fun correctionIsVisible(record: StoredFactCorrection, sessionId: String?): Boolean =
    record.item.scope == "run" || (sessionId != null && record.targetSessionId == sessionId)

internal fun checkFactCorrectionLimits(records: List<StoredFactCorrection>) {
    require(records.size <= FACT_CORRECTION_RECORD_LIMIT) { "本书纠错记录已达200条上限，请先导出整理；不会自动丢弃记录。" }
    val groups = records.filter { it.item.status == "active" }.groupBy {
        if (it.item.scope == "run") "run" else "session:${it.targetSessionId}"
    }
    require(groups.values.all { it.size <= FACT_CORRECTION_ACTIVE_LIMIT }) {
        "该范围最多保留20条生效纠错，请先撤销不再需要的纠错。"
    }
}

internal fun JsonObject.factCorrectionSourceSnapshot(): JsonObject = buildJsonObject {
    listOf("fact_id", "summary", "source_key", "source_session_id", "source_turn_id", "source_turn_ids").forEach { key ->
        this@factCorrectionSourceSnapshot[key]?.let { put(key, it) }
    }
}

internal fun List<StoredFactCorrection>.activeProjection(sessionId: String?): FactCorrectionProjection =
    FactCorrectionProjection(filter { it.item.status == "active" && correctionIsVisible(it, sessionId) }, sessionId)

internal fun requireFactCorrectionSession(storage: StorageService, runId: String, sessionId: String): JsonObject {
    if (storage.readRunManifest(runId) == null) throw NoSuchElementException("书卷不存在。")
    val path = storage.getDialogueSessionManifestFile(runId, sessionId)
    val raw = storage.readTextOrNull(path) ?: throw NoSuchElementException("会话不存在。")
    // Source validation must not rely on another StorageService instance's mtime/size cache.
    return try {
        kotlinx.serialization.json.Json.parseToJsonElement(raw) as JsonObject
    } catch (error: Exception) {
        throw IllegalStateException("会话资料损坏，无法安全核对纠错来源。", error)
    }
}

internal fun correctionSourceReference(speaker: String, message: String) {
    require(speaker.isNotBlank() && speaker.length <= 120 && speaker == speaker.trim()) { "原消息发言人无效，最多120字。" }
    require(message.isNotBlank() && message.length <= FACT_CORRECTION_SOURCE_LIMIT) { "原消息引用须为1至2000字。" }
}

internal fun factCorrectionText(value: String): String {
    val text = value.trim()
    require(text.isNotBlank() && value.length <= FACT_CORRECTION_TEXT_LIMIT) { "正确事实须为1至1000字。" }
    require(text.none { it == '\u0000' || (it < ' ' && it !in "\n\r\t") }) { "正确事实包含无效控制字符。" }
    return text
}

internal fun factCorrectionScope(value: String): String {
    require(value in setOf("session", "run")) { "纠错范围无效，只能选择当前分支或当前书卷。" }
    return value
}

internal fun factCorrectionIds(values: List<String>, label: String): List<String> =
    values.map { factCorrectionId(it, label) }.distinct().sorted()

internal fun validateStoredCorrection(record: StoredFactCorrection) {
    val item = record.item
    factCorrectionId(item.correctionId, "纠错ID")
    factCorrectionId(item.operationId, "操作ID")
    factCorrectionId(item.sourceSessionId, "来源会话ID")
    factCorrectionId(item.sourceTurnId, "来源轮次ID")
    factCorrectionId(record.targetSessionId, "目标会话ID")
    factCorrectionId(record.selectionSessionId, "记忆归属会话ID")
    if (record.inheritedFrom.isNotBlank()) factCorrectionId(record.inheritedFrom, "继承纠错ID")
    correctionSourceReference(item.sourceSpeaker, item.sourceMessage)
    factCorrectionText(item.text)
    factCorrectionScope(item.scope)
    require(item.status in setOf("active", "undone")) { "纠错记录状态无效。" }
    factCorrectionIds(item.replacedMemoryIds, "固定记忆ID")
    factCorrectionIds(item.replacedAutomaticMemoryIds, "自动记忆ID")
    factCorrectionIds(item.replacedWorldFactIds, "世界事实ID")
    require(item.replacedMemoryIds.size + item.replacedAutomaticMemoryIds.size + item.replacedWorldFactIds.size <= FACT_CORRECTION_SELECTION_LIMIT) {
        "每次纠错最多选择60项待替代资料。"
    }
    require(record.worldFactSources.size <= item.replacedWorldFactIds.size) { "纠错来源资料数量无效。" }
    record.worldFactSources.forEach { source ->
        require(source.factString("fact_id") in item.replacedWorldFactIds) { "纠错来源资料不属于所选世界事实。" }
        require(source.factString("summary").length <= 2000 && source.factString("source_key").length <= 1024) {
            "纠错来源资料过长。"
        }
        source.factString("source_session_id").takeIf(String::isNotBlank)?.let { factCorrectionId(it, "事实来源会话ID") }
        source.factString("source_turn_id").takeIf(String::isNotBlank)?.let { factCorrectionId(it, "事实来源轮次ID") }
    }
}
