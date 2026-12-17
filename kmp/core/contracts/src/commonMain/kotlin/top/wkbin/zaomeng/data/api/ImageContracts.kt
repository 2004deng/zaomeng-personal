package top.wkbin.zaomeng.data.api

import kotlinx.serialization.Serializable

/** 为人物生成立绘：画面描述与尺寸；留空时由服务端补默认值。 */
@Serializable
data class GeneratePortraitRequest(
    val prompt: String = "",
    /** 图片尺寸，如 `768x1024`；留空使用默认尺寸 `1024x1024`。 */
    val size: String = "",
)

/** 一次生成多张立绘候选，供用户挑选后再作为头像。 */
@Serializable
data class GeneratePortraitCandidatesRequest(
    /** 留空时按人物档案自动拼画面描述。 */
    val prompt: String = "",
    /** 图片尺寸，留空使用默认尺寸 `1024x1024`。 */
    val size: String = "",
    /** 候选张数，1–4。 */
    val count: Int = 3,
)

/** 一张尚未采用的立绘候选。 */
@Serializable
data class PortraitCandidateDto(
    val id: String = "",
)

/** 立绘候选批次；候选图由 `/avatar/candidates/{candidate_id}` 单独读取。 */
@Serializable
data class PortraitCandidatesDto(
    val character: String = "",
    /** 实际使用的画面描述（留空时由服务端按人物档案自动生成）。 */
    val prompt: String = "",
    val size: String = "",
    val candidates: List<PortraitCandidateDto> = emptyList(),
    /** 部分候选失败时的说明；全部成功为空。 */
    val notice: String = "",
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
