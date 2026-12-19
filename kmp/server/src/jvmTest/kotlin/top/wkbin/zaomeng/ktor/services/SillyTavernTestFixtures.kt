package top.wkbin.zaomeng.ktor.services

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO
import top.wkbin.zaomeng.data.api.ImportRunPackageRequest

internal fun testRequest(filename: String, json: String, targetRunId: String? = null) = ImportRunPackageRequest(
    filename,
    Base64.getEncoder().encodeToString(json.encodeToByteArray()),
    targetRunId = targetRunId,
)

internal fun testCardPng(vararg cards: Pair<String, String>): ByteArray {
    val image = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", it)
    }.toByteArray()
    val metadata = cards.fold(ByteArray(0)) { bytes, (key, card) ->
        val encoded = Base64.getEncoder().encodeToString(card.encodeToByteArray())
        bytes + testChunk("tEXt", "$key\u0000$encoded".encodeToByteArray())
    }
    return image.copyOf(image.size - 12) + metadata + testChunk("IEND", byteArrayOf())
}

private fun testChunk(type: String, data: ByteArray): ByteArray {
    val name = type.encodeToByteArray()
    val crc = CRC32().apply { update(name); update(data) }
    return ByteBuffer.allocate(12 + data.size).putInt(data.size).put(name).put(data).putInt(crc.value.toInt()).array()
}
