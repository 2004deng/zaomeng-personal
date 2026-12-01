package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.JsonObject
import top.wkbin.zaomeng.ktor.models.DialogueResponse

/*
 * 读心关闭的隐私语义：关闭时，新提交、流式事件，以及主回复、修正、联想、导演、复核和摘要生成的模型输入都不带 inner_thought；按 sourceHash 复用的旧摘要不会重算。
 * 是否开启以会话的 inner-thoughts 增强器状态为准，见 DialogueService.isInnerThoughtsEnhancerActive；
 * 主回复另接受请求里的 include_inner_thoughts。小说改写按设计保留内心，不经过这里。
 */

internal const val INNER_THOUGHT_KEY = "inner_thought"

/** 读心关闭时丢弃模型输出的 inner_thought；开启时原样返回。 */
internal fun List<DialogueResponse>.stripInnerThoughtsUnless(includeInnerThoughts: Boolean): List<DialogueResponse> =
    if (includeInnerThoughts) this else map { if (it.innerThought == null) it else it.copy(innerThought = null) }

/** 去掉一条 transcript 条目中的 inner_thought；没有该字段时返回原对象。 */
internal fun JsonObject.withoutInnerThought(): JsonObject =
    if (INNER_THOUGHT_KEY in this) JsonObject(this - INNER_THOUGHT_KEY) else this

/** payload 中 Map 形式的条目同理。 */
internal fun Map<String, Any?>.withoutInnerThought(): Map<String, Any?> =
    if (INNER_THOUGHT_KEY in this) this - INNER_THOUGHT_KEY else this
