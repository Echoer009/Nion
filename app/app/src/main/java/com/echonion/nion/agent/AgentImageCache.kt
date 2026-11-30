package com.echonion.nion.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Agent 图片的本地缓存与压缩（协议 §7.7）。
 *
 * 轨迹（`worker.event`）里只存 blob id，图片字节放在 `cacheDir/agent-images/<blob>.jpg`：
 * - 发出去之前先压好写进来，本机气泡能立刻显示；
 * - daemon 回显 user 块里的图片引用时，按同一个 blob id 取回同一张图。
 *
 * 这样一条消息的正文最多几十字节，反复同步轨迹也不会反复搬运几 MB 的 base64。
 */
object AgentImageCache {
    /** 长边上限：再大对 agent 没意义，传输还慢。 */
    const val MAX_EDGE = 2560

    /** 压缩后单张上限；超了先降质量再缩尺寸。 */
    const val MAX_BYTES = 2 * 1024 * 1024

    /** 起始 JPEG 质量。 */
    const val QUALITY = 85

    /** 缓存目录名（在 cacheDir 下，系统空间紧张时可以清掉，我们的图本来也是临时的）。 */
    private const val DIR = "agent-images"

    /**
     * 缓存目录。
     *
     * @param context 任意 Context
     * @return `cacheDir/agent-images`，已创建
     */
    fun dir(context: Context): File = File(context.cacheDir, DIR).apply { mkdirs() }

    /**
     * 一张图在本机的缓存文件。
     *
     * @param context 任意 Context
     * @param blob blob id（`b_<uuid 去横线>`）
     * @return `<blob>.jpg`
     */
    fun file(context: Context, blob: String): File = File(dir(context), "$blob.jpg")

    /**
     * 存一份图片字节（压缩后的 JPEG）。
     *
     * 先写临时文件再改名，避免半张图被别的协程读到。
     *
     * @param context 任意 Context
     * @param blob blob id
     * @param bytes JPEG 字节
     */
    fun save(context: Context, blob: String, bytes: ByteArray) {
        val target = file(context, blob)
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
    }

    /**
     * 读一张缩略图（按需采样，长边不超过 [maxPx]）。
     *
     * @param context 任意 Context
     * @param blob blob id
     * @param maxPx 解码后的长边上限（默认 512）
     * @return 位图；文件不存在或解码失败时返回 null
     */
    suspend fun load(context: Context, blob: String, maxPx: Int = 512): Bitmap? = withContext(Dispatchers.IO) {
        val file = file(context, blob)
        if (!file.exists()) return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxPx)
        }
        BitmapFactory.decodeFile(file.path, options)
    }

    /**
     * 把相册选的一张图压成 JPEG：长边 ≤ [MAX_EDGE]（按 EXIF 方向摆正），总大小 ≤ [MAX_BYTES]。
     *
     * HEIC / PNG / WebP 都转成 JPEG（GIF 暂不支持，直接报错给用户）。
     *
     * @param context 任意 Context
     * @param uri 相册返回的 content Uri
     * @return 压缩结果
     * @throws IOException 读不出图或格式不支持时抛出（消息给用户看）
     */
    suspend fun compress(context: Context, uri: Uri): OutgoingImage = withContext(Dispatchers.IO) {
        if (context.contentResolver.getType(uri) == "image/gif") {
            throw IOException("暂不支持发送 GIF")
        }
        val bounds = readBounds(context, uri) ?: throw IOException("读不出这张图片")
        val decoded = decode(context, uri, bounds, MAX_EDGE) ?: throw IOException("读不出这张图片")
        var bitmap = orient(context, uri, decoded)
        var quality = QUALITY
        var bytes = encode(bitmap, quality)
        while (bytes.size > MAX_BYTES) {
            if (quality > 50) {
                quality -= 10
            } else {
                // 质量已经够低还是超限：等比缩小后按原质量重来
                bitmap = scale(bitmap, 0.75f)
                quality = QUALITY
            }
            bytes = encode(bitmap, quality)
        }
        OutgoingImage(bytes)
    }

    /**
     * 只读尺寸。
     *
     * @param context 任意 Context
     * @param uri 图片 Uri
     * @return 尺寸；读不出来时返回 null
     */
    private fun readBounds(context: Context, uri: Uri): BitmapFactory.Options? =
        try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            if (options.outWidth > 0 && options.outHeight > 0) options else null
        } catch (_: Exception) {
            null
        }

    /**
     * 采样解码到长边 ≤ [maxEdge]。
     *
     * @param context 任意 Context
     * @param uri 图片 Uri
     * @param bounds [readBounds] 的结果
     * @param maxEdge 长边上限
     * @return 位图；解码失败时返回 null
     */
    private fun decode(context: Context, uri: Uri, bounds: BitmapFactory.Options, maxEdge: Int): Bitmap? =
        try {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (_: Exception) {
            null
        }

    /**
     * 按 EXIF 方向把位图摆正（手机竖拍的照片常常是「横着存 + 方向标记」）。
     *
     * @param context 任意 Context
     * @param uri 图片 Uri
     * @param bitmap 解码后的位图
     * @return 摆正后的位图；方向正常或读不到 EXIF 时原样返回
     */
    private fun orient(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val degrees = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Exception) {
            0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * 等比缩小。
     *
     * @param bitmap 原位图
     * @param factor 缩放比例（0 < factor < 1）
     * @return 缩小后的位图
     */
    private fun scale(bitmap: Bitmap, factor: Float): Bitmap =
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * factor).toInt().coerceAtLeast(1),
            (bitmap.height * factor).toInt().coerceAtLeast(1),
            true,
        )

    /**
     * 编成 JPEG。
     *
     * @param bitmap 位图
     * @param quality 0–100
     * @return JPEG 字节
     */
    private fun encode(bitmap: Bitmap, quality: Int): ByteArray =
        java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    /**
     * 算出 `inSampleSize`，让解码后的长边不超过 [maxPx]。
     *
     * @param width 原宽
     * @param height 原高
     * @param maxPx 长边上限
     * @return 2 的幂的采样比（至少 1）
     */
    private fun sampleSize(width: Int, height: Int, maxPx: Int): Int {
        var sample = 1
        if (width <= 0 || height <= 0) return sample
        while (maxOf(width, height) / (sample * 2) >= maxPx) sample *= 2
        return sample
    }
}
