package top.wkbin.zaomeng.data

import top.wkbin.zaomeng.data.api.ImageAssetDto
import top.wkbin.zaomeng.data.api.ImageModelDto
import top.wkbin.zaomeng.data.api.ImageModelsDto
import top.wkbin.zaomeng.data.api.ImagePolicyDto
import top.wkbin.zaomeng.data.api.KtorImageClient

/** 统一图像资产与全局配图策略。 */
interface ImageRepository {
    suspend fun generate(
        runId: String,
        kind: String,
        id: String,
        prompt: String = "",
        size: String = "",
    ): ImageAssetDto

    /** 按版本读取图像字节；文件不存在返回 null。 */
    suspend fun loadImage(runId: String, kind: String, id: String, version: String): ByteArray?

    suspend fun getPolicy(): ImagePolicyDto

    suspend fun savePolicy(policy: String): ImagePolicyDto

    suspend fun getImageModel(): ImageModelDto

    suspend fun saveImageModel(model: String): ImageModelDto

    suspend fun listImageModels(): ImageModelsDto
}

class ImageRepositoryImpl(
    private val client: KtorImageClient,
) : ImageRepository {
    private val cache = LinkedHashMap<String, ByteArray>()

    override suspend fun generate(
        runId: String,
        kind: String,
        id: String,
        prompt: String,
        size: String,
    ): ImageAssetDto = repositoryRequest {
        client.generate(
            runId,
            top.wkbin.zaomeng.data.api.GenerateRunImageRequest(
                target = top.wkbin.zaomeng.data.api.ImageTargetDto(kind = kind, id = id),
                prompt = prompt,
                size = size,
            ),
        ).also {
            cache.keys.removeAll { key -> key.startsWith("$runId|$kind|$id|") }
        }
    }

    override suspend fun loadImage(runId: String, kind: String, id: String, version: String): ByteArray? {
        if (version.isBlank()) return null
        val key = "$runId|$kind|$id|$version"
        cache[key]?.let { return it }
        val bytes = repositoryRequest { client.loadImage(runId, kind, id, version) } ?: return null
        cache[key] = bytes
        while (cache.size > MAX_CACHED_IMAGES) {
            cache.remove(cache.keys.first())
        }
        return bytes
    }

    override suspend fun getPolicy(): ImagePolicyDto = repositoryRequest { client.getPolicy() }

    override suspend fun savePolicy(policy: String): ImagePolicyDto = repositoryRequest { client.savePolicy(policy) }

    override suspend fun getImageModel(): ImageModelDto = repositoryRequest { client.getImageModel() }

    override suspend fun saveImageModel(model: String): ImageModelDto =
        repositoryRequest { client.saveImageModel(model) }

    override suspend fun listImageModels(): ImageModelsDto = repositoryRequest { client.listImageModels() }

    private companion object {
        const val MAX_CACHED_IMAGES = 32
    }
}
