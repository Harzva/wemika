package com.wangzan101.mika.botstudio

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wangzan101.mika.botstudio.ui.QrBitmapDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrBitmapDecoderTest {

    @Test fun decodesRgbaAndRotatedYuvQrCodesRoundTrip() {
        val payload = "https://100.77.10.2:3847/phone/#pair=ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijk012345&spki=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val size = 240
        val matrix = QRCodeWriter().encode(
            payload,
            BarcodeFormat.QR_CODE,
            size,
            size,
            mapOf(EncodeHintType.MARGIN to 2),
        )

        val rgba = IntArray(size * size)
        val yPlane = ByteArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dark = matrix[x, y]
                rgba[y * size + x] = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                yPlane[y * size + x] = if (dark) 0x10.toByte() else 0xEB.toByte()
            }
        }

        assertEquals(payload, QrBitmapDecoder.decodeRgbaPixels(rgba, size, size))
        assertEquals(payload, QrBitmapDecoder.decodeYuv420(yPlane, size, size, rotationDegrees = 0))
        assertEquals(payload, QrBitmapDecoder.decodeYuv420(yPlane, size, size, rotationDegrees = 90))
        assertEquals(payload, QrBitmapDecoder.decodeYuv420(yPlane, size, size, rotationDegrees = 180))
        assertEquals(payload, QrBitmapDecoder.decodeYuv420(yPlane, size, size, rotationDegrees = 270))
    }

    @Test fun returnsNullOnBlankOrInvalidBuffers() {
        val blank = IntArray(64 * 64) { 0xFFFFFFFF.toInt() }
        assertNull(QrBitmapDecoder.decodeRgbaPixels(blank, 64, 64))
        assertNull(QrBitmapDecoder.decodeRgbaPixels(IntArray(4), 10, 10))
        assertNull(QrBitmapDecoder.decodeYuv420(ByteArray(4), 10, 10, 90))
    }
}
