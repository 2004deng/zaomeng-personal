package top.wkbin.zaomeng.ktor.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import top.wkbin.zaomeng.data.api.ImageAssetDto
import top.wkbin.zaomeng.data.api.ImageTargetDto
import top.wkbin.zaomeng.platform.PlatformLog
import top.wkbin.zaomeng.platform.SimpleLock
import top.wkbin.zaomeng.platform.platformIoDispatcher

/**
 * 统一图像资产：章节插图、会话场景图、每轮配图。
 *
 * 图片字节落在 `runs/<run>/images/<kind>-<id>.png`；对应 manifest 只记录版本
 * （mtime-size，和头像一致），客户端请求时带版本防缓存。
 */
class ImageAssetService(
    private val storage: StorageService,
    private val generateImage: suspend (prompt: String, size: String) -> ByteArray,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + platformIoDispatcher),
) {
    private val json = Json { prettyPrint = true; isLenient = true; ignoreUnknownKeys = true }
    private val jobsLock = SimpleLock()
    private val turnJobs = HashMap<String, Job>()

    fun globalPolicy(): String = storage.readImagePolicy()

    fun saveGlobalPolicy(policy: String): String {
        storage.writeImagePolicy(policy)
        return storage.readImagePolicy()
    }

    fun effectivePolicy(runId: String, sessionId: String): String {
        val manifest = runCatching { storage.loadSessionManifest(runId, sessionId) }.getOrNull()
        val override = manifest?.get("image_policy")?.jsonPrimitive?.contentOrNull
            ?.trim()?.lowercase().orEmpty()
        return override.takeIf { it in POLICY_VALUES } ?: globalPolicy()
    }

    /**
     * 生成并写入一张图像资产。
     *
     * [prompt] 留空时按目标内容自动拼画面描述；[size] 留空时使用 1024x1024。
     */
    suspend fun generate(
        runId: String,
        target: ImageTargetDto,
        prompt: String = "",
        size: String = "",
    ): ImageAssetDto {
        if (!storage.runExists(runId)) throw NoSuchElementException("Run not found: $runId")
        val kind = target.kind.trim().lowercase()
        require(kind in TARGET_KINDS) { "不支持的图像目标：${target.kind}" }
        val id = PathSafety.validateStorageId(target.id.trim(), "image_target_id")
        val turnSessionId = when (kind) {
            KIND_CHAPTER -> {
                if (!storage.isFile(storage.getChapterFile(runId, id))) {
                    throw NoSuchElementException("Chapter not found: $id")
                }
                null
            }
            KIND_SESSION -> {
                if (!storage.isFile(storage.getDialogueSessionManifestFile(runId, id))) {
                    throw NoSuchElementException("Session not found: $id")
                }
                null
            }
            KIND_TURN -> findSessionForTurn(runId, id)
                ?: throw NoSuchElementException("Turn not found: $id")
            else -> null
        }
        val resolvedPrompt = prompt.trim().ifBlank { buildPrompt(runId, kind, id, turnSessionId) }
        if (resolvedPrompt.isBlank()) throw IllegalArgumentException("缺少画面描述。")
        val bytes = generateImage(resolvedPrompt, size.trim().ifBlank { DEFAULT_SIZE })
        if (bytes.isEmpty()) throw ImageGenerationException("生图接口没有返回图片。")
        val file = storage.imageFile(runId, kind, id)
        storage.mkdirs(requireNotNull(file.parent))
        storage.writeBytesAtomically(file, bytes)
        val version = "${storage.lastModifiedMillis(file)}-${storage.fileSize(file)}"
        recordVersion(runId, kind, id, version, turnSessionId)
        return ImageAssetDto(kind = kind, id = id, version = version)
    }

    fun readImage(runId: String, kind: String, id: String): ByteArray? {
        if (!storage.runExists(runId)) return null
        val normalizedKind = kind.trim().lowercase()
        if (normalizedKind !in TARGET_KINDS) return null
        val safeId = runCatching { PathSafety.validateStorageId(id.trim(), "image_target_id") }.getOrNull()
            ?: return null
        val file = storage.imageFile(runId, normalizedKind, safeId)
        if (!storage.isFile(file)) return null
        return storage.readBytes(file)
    }

    /** 新会话开启后按策略生成场景图；失败静默跳过，不阻断会话创建。 */
    suspend fun generateSessionSceneIfEnabled(runId: String, sessionId: String): ImageAssetDto? {
        if (effectivePolicy(runId, sessionId) != POLICY_SESSION) return null
        return try {
            generate(runId, ImageTargetDto(kind = KIND_SESSION, id = sessionId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PlatformLog.w(TAG, "session scene image skipped: ${error.message?.take(200)}")
            null
        }
    }

    /** 章节归档/转小说时顺手配图；失败静默跳过，不撤销已生成的章节。 */
    suspend fun generateChapterIllustrationIfRequested(runId: String, chapterId: String): ImageAssetDto? =
        try {
            generate(runId, ImageTargetDto(kind = KIND_CHAPTER, id = chapterId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PlatformLog.w(TAG, "chapter illustration skipped: ${error.message?.take(200)}")
            null
        }

    /** 每轮配图：提交后异步生成，失败静默跳过。重复调用同一回合不会重复生图。 */
    fun scheduleTurnImage(runId: String, sessionId: String, turnId: String) {
        val safeTurnId = runCatching { PathSafety.validateStorageId(turnId, "turn_id") }.getOrNull() ?: return
        if (effectivePolicy(runId, sessionId) != POLICY_TURN) return
        val key = "$runId|$sessionId|$safeTurnId"
        jobsLock.withLock {
            if (key !in turnJobs) turnJobs[key] = scope.launch {
                try {
                    val manifest = runCatching { storage.loadSessionManifest(runId, sessionId) }.getOrNull()
                    val existing = manifest?.get("turn_image_versions")?.jsonObject
                        ?.get(safeTurnId)?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (existing.isBlank()) {
                        generate(runId, ImageTargetDto(kind = KIND_TURN, id = safeTurnId))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PlatformLog.w(TAG, "turn image skipped: ${error.message?.take(200)}")
                } finally {
                    jobsLock.withLock { turnJobs.remove(key) }
                }
            }
        }
    }

    private fun recordVersion(
        runId: String,
        kind: String,
        id: String,
        version: String,
        turnSessionId: String?,
    ) {
        when (kind) {
            KIND_CHAPTER -> updateChapterIllustrationVersion(runId, id, version)
            KIND_SESSION -> updateSessionVersion(runId, id, "scene_image_version", version)
            KIND_TURN -> {
                val sessionId = requireNotNull(turnSessionId) { "Turn session not found" }
                storage.updateSessionManifest(runId, sessionId) { current ->
                    val existing = current["turn_image_versions"]?.jsonObject ?: JsonObject(emptyMap())
                    buildJsonObject {
                        current.forEach { (key, value) -> put(key, value) }
                        put("turn_image_versions", buildJsonObject {
                            existing.forEach { (key, value) -> put(key, value) }
                            put(id, version)
                        })
                    }
                }
            }
        }
    }

    private fun updateChapterIllustrationVersion(runId: String, chapterId: String, version: String) {
        val file = storage.getChapterFile(runId, chapterId)
        storage.updateText(file) { content ->
            val chapter = json.parseToJsonElement(content).jsonObject
            val next = buildJsonObject {
                chapter.forEach { (key, value) -> put(key, value) }
                put("illustration_version", version)
            }
            json.encodeToString(JsonObject.serializer(), next) to next
        } ?: throw NoSuchElementException("Chapter not found: $chapterId")
    }

    private fun updateSessionVersion(runId: String, sessionId: String, field: String, version: String) {
        storage.updateSessionManifest(runId, sessionId) { current ->
            buildJsonObject {
                current.forEach { (key, value) -> put(key, value) }
                put(field, version)
            }
        }
    }

    private fun findSessionForTurn(runId: String, turnId: String): String? {
        val sessionIds = runCatching { storage.listDialogueSessionIds(runId) }.getOrNull().orEmpty()
        for (sessionId in sessionIds) {
            val manifest = runCatching { storage.loadSessionManifest(runId, sessionId) }.getOrNull() ?: continue
            if (manifest["current_turn_id"]?.jsonPrimitive?.contentOrNull == turnId) return sessionId
            val turns = manifest["turns"] as? JsonArray
            if (turns?.any { (it as? JsonPrimitive)?.contentOrNull == turnId } == true) return sessionId
            val transcript = manifest["transcript"] as? JsonArray
            if (transcript?.any { element ->
                    (element as? JsonObject)?.get("turn_id")?.jsonPrimitive?.contentOrNull == turnId
                } == true) {
                return sessionId
            }
            val turnFile = storage.getDialogueSessionsDirectory(runId) / sessionId / "turns" / turnId / "turn.json"
            if (storage.exists(turnFile)) return sessionId
        }
        return null
    }

    private fun buildPrompt(runId: String, kind: String, id: String, turnSessionId: String?): String = when (kind) {
        KIND_CHAPTER -> buildChapterPrompt(runId, id)
        KIND_SESSION -> buildScenePrompt(runId, id)
        KIND_TURN -> buildTurnPrompt(runId, requireNotNull(turnSessionId), id)
        else -> ""
    }

    private fun buildChapterPrompt(runId: String, chapterId: String): String {
        val chapter = runCatching {
            json.parseToJsonElement(storage.readText(storage.getChapterFile(runId, chapterId))).jsonObject
        }.getOrNull()
        val title = chapter?.string("title").orEmpty().take(80)
        val goal = chapter?.string("goal").orEmpty().take(160)
        val participants = chapter?.participants().orEmpty().joinToString("、").take(120)
        val content = chapter?.string("content").orEmpty().take(500)
        return listOf(
            "中文小说章节插图",
            title.takeIf(String::isNotBlank)?.let { "章节《$it》" },
            goal.takeIf(String::isNotBlank)?.let { "本章目标：$it" },
            participants.takeIf(String::isNotBlank)?.let { "出场人物：$it" },
            content.takeIf(String::isNotBlank)?.let { "情节：$it" },
            "画面完整，有画面感，不要文字和水印",
        ).filterNotNull().joinToString("。").take(1_200)
    }

    private fun buildScenePrompt(runId: String, sessionId: String): String {
        val manifest = runCatching { storage.loadSessionManifest(runId, sessionId) }.getOrNull()
        val profile = manifest?.get("scene_profile")?.jsonObject ?: JsonObject(emptyMap())
        val sceneBits = listOf("title", "location", "atmosphere", "opening_situation", "scene_drive")
            .mapNotNull { key -> profile[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
            .joinToString("，")
            .take(500)
        val participants = manifest?.participants().orEmpty().joinToString("、").take(160)
        val title = manifest?.string("title").orEmpty().take(80)
        return listOf(
            "中文小说场景插图",
            title.takeIf(String::isNotBlank)?.let { "会话《$it》" },
            sceneBits.takeIf(String::isNotBlank)?.let { "场景：$it" },
            participants.takeIf(String::isNotBlank)?.let { "人物：$it" },
            "交代环境与氛围，不要文字和水印",
        ).filterNotNull().joinToString("。").take(1_200)
    }

    private fun buildTurnPrompt(runId: String, sessionId: String, turnId: String): String {
        val manifest = runCatching { storage.loadSessionManifest(runId, sessionId) }.getOrNull()
        val transcript = manifest?.get("transcript") as? JsonArray
        val dialogue = transcript.orEmpty()
            .mapNotNull { it as? JsonObject }
            .filter { it["turn_id"]?.jsonPrimitive?.contentOrNull == turnId }
            .joinToString("；") { item ->
                val speaker = item.string("speaker").ifBlank { "旁白" }
                val message = item.string("message").take(160)
                "$speaker：$message"
            }
            .take(600)
        val profile = manifest?.get("scene_profile")?.jsonObject ?: JsonObject(emptyMap())
        val scene = listOf("title", "location", "atmosphere")
            .mapNotNull { key -> profile[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
            .joinToString("，")
            .take(200)
        val participants = manifest?.participants().orEmpty().joinToString("、").take(120)
        return listOf(
            "中文小说情节插图",
            scene.takeIf(String::isNotBlank)?.let { "场景：$it" },
            participants.takeIf(String::isNotBlank)?.let { "人物：$it" },
            dialogue.takeIf(String::isNotBlank)?.let { "本轮剧情：$it" },
            "抓住本轮最有画面感的瞬间，不要文字和水印",
        ).filterNotNull().joinToString("。").take(1_200)
    }

    private fun JsonObject.string(key: String): String =
        get(key)?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun JsonObject.participants(): List<String> =
        (get("participants") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank) }

    companion object {
        private const val TAG = "ZaomengImageAsset"
        private const val DEFAULT_SIZE = "1024x1024"
        const val KIND_CHAPTER = "chapter"
        const val KIND_SESSION = "session"
        const val KIND_TURN = "turn"
        const val POLICY_SESSION = "session"
        const val POLICY_TURN = "turn"
        val TARGET_KINDS = setOf(KIND_CHAPTER, KIND_SESSION, KIND_TURN)
        val POLICY_VALUES = setOf("off", POLICY_SESSION, POLICY_TURN)
    }
}
