package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Bitmap
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine

/** Bot Studio flavor excludes ML Kit OCR dependencies and falls back to tree/vision grounding. */
internal object PhoneOcr {
    suspend fun read(bitmap: Bitmap): List<VisibleTextLine> {
        bitmap.recycle()
        return emptyList()
    }
}
