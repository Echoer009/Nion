package com.echonion.nion.agent

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码配对用的 CameraX 分析器（协议 §5：二维码内容是 `nion://pair?…`）。
 *
 * 只认二维码，识别到以 `nion://pair` 开头的内容就回调一次并停止再识别（避免同一个码连发几十次）。
 * 条码模型用 ML Kit 的 bundled 版，不依赖 Google Play 服务。UI 负责预览、权限与生命周期。
 *
 * @param onPairLink 识别到配对链接时回调（在 ML Kit 的主线程回调里执行）
 */
class QrAnalyzer(private val onPairLink: (String) -> Unit) : ImageAnalysis.Analyzer {

    /** 只扫二维码，速度更快 */
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build(),
    )

    /** 已经回调过一次（配对链接只需要一次） */
    private val delivered = AtomicBoolean(false)

    /**
     * CameraX 每帧回调：交给 ML Kit 识别，识别完关掉这一帧。
     *
     * @param image 预览帧
     */
    override fun analyze(image: ImageProxy) {
        if (delivered.get()) {
            image.close()
            return
        }
        val media = image.image
        if (media == null) {
            image.close()
            return
        }
        scanner.process(InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees))
            .addOnSuccessListener { barcodes -> deliver(barcodes) }
            .addOnCompleteListener { image.close() }
    }

    /**
     * 从识别结果里找第一条配对链接，只回调一次。
     *
     * @param barcodes ML Kit 的识别结果
     */
    private fun deliver(barcodes: List<Barcode>) {
        val link = barcodes.firstNotNullOfOrNull { barcode ->
            barcode.rawValue?.trim()?.takeIf { it.startsWith("nion://pair") }
        } ?: return
        if (delivered.compareAndSet(false, true)) onPairLink(link)
    }

    /**
     * 释放 ML Kit 客户端 —— 离开扫码页时调用。
     */
    fun close() {
        scanner.close()
    }
}
