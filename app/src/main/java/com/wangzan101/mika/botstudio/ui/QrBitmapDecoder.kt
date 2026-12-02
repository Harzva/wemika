package com.wangzan101.mika.botstudio.ui

import android.graphics.Bitmap
import android.media.Image
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.max

/**
 * Zero-MLKit QR code decoder backed by bundled `com.google.zxing:core`.
 * Pure-pixel entry points ([decodeRgbaPixels], [decodeYuv420]) run directly on JVM without Android framework stubs.
 */
object QrBitmapDecoder {

    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    fun decodeBitmap(bitmap: Bitmap): String? {
        val scaled = downscaleIfNeeded(bitmap, maxDim = 1280)
        return try {
            val w = scaled.width
            val h = scaled.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            decodeRgbaPixels(pixels, w, h)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun decodeRgbaPixels(pixels: IntArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        return decodeSource(RGBLuminanceSource(width, height, pixels))
    }

    fun decodeYuv420(yPlane: ByteArray, width: Int, height: Int, rotationDegrees: Int = 0): String? {
        if (width <= 0 || height <= 0 || yPlane.size < width * height) return null
        val (rotated, outW, outH) = rotateYPlane(yPlane, width, height, rotationDegrees)
        val source = PlanarYUVLuminanceSource(rotated, outW, outH, 0, 0, outW, outH, false)
        return decodeSource(source)
    }

    fun extractYPlane(image: Image): ByteArray? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val plane = planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(w * h)
        val rowBuffer = ByteArray(rowStride)
        buffer.rewind()
        for (row in 0 until h) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val toRead = minOf(rowStride, remaining)
            buffer.get(rowBuffer, 0, toRead)
            if (pixelStride == 1) {
                System.arraycopy(rowBuffer, 0, out, row * w, minOf(w, toRead))
            } else {
                var colOut = row * w
                var colIn = 0
                while (colIn < toRead && colOut < (row + 1) * w) {
                    out[colOut++] = rowBuffer[colIn]
                    colIn += pixelStride
                }
            }
        }
        return out
    }

    private fun decodeSource(source: LuminanceSource): String? {
        val reader = QRCodeReader()
        val normal = BinaryBitmap(HybridBinarizer(source))
        runCatching { reader.decode(normal, decodeHints).text }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        reader.reset()
        val inverted = BinaryBitmap(HybridBinarizer(source.invert()))
        return runCatching { reader.decode(inverted, decodeHints).text }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxDim) return bitmap
        val scale = maxDim.toFloat() / largest.toFloat()
        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun rotateYPlane(
        y: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): Triple<ByteArray, Int, Int> {
        val norm = ((rotationDegrees % 360) + 360) % 360
        return when (norm) {
            90 -> {
                val out = ByteArray(width * height)
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        val dstRow = col
                        val dstCol = height - 1 - row
                        out[dstRow * height + dstCol] = y[row * width + col]
                    }
                }
                Triple(out, height, width)
            }
            180 -> {
                val out = ByteArray(width * height)
                for (i in 0 until width * height) {
                    out[width * height - 1 - i] = y[i]
                }
                Triple(out, width, height)
            }
            270 -> {
                val out = ByteArray(width * height)
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        val dstRow = width - 1 - col
                        val dstCol = row
                        out[dstRow * height + dstCol] = y[row * width + col]
                    }
                }
                Triple(out, height, width)
            }
            else -> Triple(y, width, height)
        }
    }
}
