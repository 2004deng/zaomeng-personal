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
/** 生图模型候选项：内置推荐自带标题与说明，接口返回的只有 id。 */
@Serializable
data class ImageModelOptionDto(
    val id: String = "",
    val label: String = "",
    val note: String = "",
)

/**
 * 可用的生图模型：内置推荐在前，接口返回的在后。
 *
 * `/models` 是对话模型列表，多数服务商不把生图模型放进去，因此推荐项随版本内置；
 * [notice] 在只有内置推荐时说明原因。
 */
@Serializable
data class ImageModelsDto(
    val models: List<String> = emptyList(),
    val recommended: List<ImageModelOptionDto> = emptyList(),
    val notice: String = "",
)

/**
 * 统一图像资产的目标：章节插图 / 会话场景图 / 每轮配图。
 *
 * [kind] 取 `chapter`、`session`、`turn`；[id] 分别对应章节 ID、会话 ID、回合 ID。
 */
@Serializable
data class ImageTargetDto(
    val kind: String = "",
    val id: String = "",
)

@Serializable
data class GenerateRunImageRequest(
    val target: ImageTargetDto = ImageTargetDto(),
    /** 留空时由服务端按目标内容自动拼画面描述。 */
    val prompt: String = "",
    /** 留空时使用默认尺寸 1024x1024。 */
    val size: String = "",
)

@Serializable
data class ImageAssetDto(
    val kind: String = "",
    val id: String = "",
    /** 文件版本（mtime-size），客户端请求 URL 带它防缓存。 */
    val version: String = "",
)

/** 全局配图策略：off / session / turn。 */
@Serializable
data class ImagePolicyDto(
    val policy: String = "off",
)

/** 会话级覆盖：空字符串表示沿用全局策略。 */
@Serializable
data class UpdateSessionImagePolicyRequest(
    val policy: String = "",
)
