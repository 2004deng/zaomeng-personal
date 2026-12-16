package top.wkbin.zaomeng.data.api

import kotlinx.serialization.Serializable

/** 为人物生成立绘：一句画面描述。 */
@Serializable
data class GeneratePortraitRequest(
    val prompt: String = "",
)

/** 读写生图模型名（与对话模型分开存）。 */
@Serializable
data class ImageModelDto(
    val model: String = "",
)
/** 服务商可用的模型列表。 */
@Serializable
data class ImageModelsDto(
    val models: List<String> = emptyList(),
)
