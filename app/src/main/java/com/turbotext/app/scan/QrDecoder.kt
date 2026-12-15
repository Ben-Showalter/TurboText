// From TurboCal (github.com/Ben-Showalter/TurboCal), core/src/main/kotlin/com/turbocal/core/qr/QrDecoder.kt,
// by way of TurboType (branch claude/fireworks-voice, app/src/main/java/com/turbotype/app/scan/QrDecoder.kt).
// Modified for TurboText: package name only.
package com.turbotext.app.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * Finds a QR code in one camera frame. [luminance] is the frame's Y plane (the first
 * `width * height` bytes of an NV21 preview frame). Returns the code's text, or null.
 * One instance per decoding thread: ZXing readers aren't thread-safe.
 */
class QrDecoder {
    private val reader = QRCodeReader()
    private val hints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    fun decode(luminance: ByteArray, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
        return tryDecode(source)
    }

    private fun tryDecode(source: LuminanceSource): String? {
        for (bitmap in listOf(BinaryBitmap(HybridBinarizer(source)), BinaryBitmap(GlobalHistogramBinarizer(source)))) {
            try {
                return reader.decode(bitmap, hints).text
            } catch (e: ReaderException) {
                // not found in this binarisation; try the next
            } finally {
                reader.reset()
            }
        }
        return null
    }
}
