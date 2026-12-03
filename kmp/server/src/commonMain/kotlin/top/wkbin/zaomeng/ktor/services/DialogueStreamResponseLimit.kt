package top.wkbin.zaomeng.ktor.services

import top.wkbin.zaomeng.ktor.utils.StreamEvent

/** 与提示词默认值一致；生产 payload 的上限由本轮模式和必须回应的人物共同决定。 */
internal fun dialogueResponseLimit(payload: Map<String, Any?>): Int =
    ((payload["host_action"] as? Map<*, *>)?.get("response_limit_hint") as? Number)
        ?.toInt()?.takeIf { it > 0 } ?: 2

/** 每次生成独立计数；在白名单过滤后调用，一条回复的多个字段/分块只占一个名额。 */
internal class DialogueStreamResponseLimit(private val responseLimit: Int) {
    init {
        require(responseLimit > 0) { "responseLimit must be positive" }
    }

    private val acceptedIndices = mutableSetOf<Int>()
    private val rejectedIndices = mutableSetOf<Int>()
    private var lastSpeaker: String? = null

    fun filter(events: List<StreamEvent>): List<StreamEvent> = events.filter { event ->
        when {
            event.index in acceptedIndices -> true
            event.index in rejectedIndices -> false
            acceptedIndices.size >= responseLimit || event.speaker == lastSpeaker -> {
                rejectedIndices += event.index
                false
            }
            else -> {
                acceptedIndices += event.index
                lastSpeaker = event.speaker
                true
            }
        }
    }
}
