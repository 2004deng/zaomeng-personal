package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.*

/** Terminal state is derived from persisted checkpoints, never an in-memory batch snapshot. */
internal fun finishDistillManifest(
    manifest: JsonObject,
    now: String,
    stopped: Boolean = false,
    fatalError: String = "",
): JsonObject {
    val progress = manifest["progress"] as? JsonObject ?: JsonObject(emptyMap())
    val plan = manifest["locked_characters"].stringList()
    val completed = plan.filter { it in progress["completed_characters"].stringList().toSet() }
    val unfinished = plan.filterNot(completed::contains)
    val failed = progress["failed_characters"].stringList().filter { it in unfinished }
    val oldGraph = progress["graph_status"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "pending" }
    val graph = when {
        oldGraph == "running" -> if (stopped) "stopped" else "failed"
        else -> oldGraph
    }
    val graphOk = graph in setOf("complete", "skipped")
    val hasProfiles = completed.isNotEmpty() ||
        (manifest["artifact_index"] as? JsonObject)?.get("characters")?.jsonArray?.isNotEmpty() == true
    val status = when {
        stopped -> "stopped"
        !hasProfiles -> "failed"
        else -> "ready"
    }
    val success = !stopped && fatalError.isBlank() && unfinished.isEmpty() && graphOk
    val partial = !stopped && status == "ready" && !success
    val stage = when {
        stopped -> "stopped"
        status == "failed" -> "failed"
        partial -> "partial"
        else -> "completed"
    }
    val message = when {
        stopped -> "蒸馏已停止，已保留 ${completed.size}/${plan.size} 名人物；未完成部分可继续。"
        fatalError.isNotBlank() -> "本次整理未完成：${fatalError.take(300)}。已完成资料已保留。"
        else -> buildString {
            append(if (partial) "部分完成：" else "蒸馏完成：")
            append("${completed.size}/${plan.size} 名人物")
            if (unfinished.isNotEmpty()) append("，${unfinished.size} 名待重试")
            if (!graphOk) append(if (graph == "failed") "；关系图失败，可单独重试" else "；关系图未完成，可单独继续")
            append("。")
        }
    }
    val profileStatus = when {
        unfinished.isEmpty() -> "complete"
        stopped -> "stopped"
        completed.isNotEmpty() -> "partial"
        else -> "failed"
    }
    fun capability(state: String, ok: Boolean, text: String) = buildJsonObject {
        put("status", state)
        put("success", ok)
        put("updated_at", now)
        put("message", text)
    }
    return buildJsonObject {
        manifest.forEach { (key, value) -> put(key, value) }
        put("status", status)
        put("success", success)
        put("updated_at", now)
        put("control", buildJsonObject {
            (manifest["control"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
            put("stop_requested", false)
        })
        put("progress", buildJsonObject {
            progress.forEach { (key, value) -> put(key, value) }
            put("stage", stage)
            put("message", message)
            put("current_character", "")
            put("completed_count", completed.size)
            put("total_characters", plan.size)
            put("completed_characters", completed.toJsonArray())
            put("failed_characters", failed.toJsonArray())
            put("graph_status", graph)
            if (fatalError.isNotBlank()) put("error", fatalError.take(300))
            put("updated_at", now)
        })
        put("summary", buildJsonObject {
            (manifest["summary"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
            put("characters_total", plan.size)
            put("characters_completed", completed.size)
            put("graph_status", graph)
            put("status_text", when { stopped -> "已停止"; status == "failed" -> "失败"; partial -> "部分完成"; else -> "可使用" })
        })
        put("capabilities", buildJsonObject {
            (manifest["capabilities"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
            put("distill", capability(profileStatus, unfinished.isEmpty(), "已完成 ${completed.size}/${plan.size} 名人物"))
            put("materialize", capability(profileStatus, unfinished.isEmpty(), "已完成资料已保留"))
            put("export_graph", capability(graph, graphOk, progress["graph_error"]?.jsonPrimitive?.contentOrNull.orEmpty()))
            put("verify_workflow", capability(if (success) "complete" else stage, success, message))
        })
    }
}

internal fun JsonElement?.stringList(): List<String> =
    (this as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }?.distinct().orEmpty()

internal fun List<String>.toJsonArray(): JsonArray = buildJsonArray { forEach { add(JsonPrimitive(it)) } }
