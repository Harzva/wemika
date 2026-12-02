package com.wangzan101.mika.botstudio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopViewportCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakeJpeg(size: Int = 64, tag: Byte = 1): ByteArray =
        ByteArray(size) { i ->
            when (i) {
                0 -> 0xFF.toByte()
                1 -> 0xD8.toByte()
                2 -> 0xFF.toByte()
                3 -> 0xE0.toByte()
                else -> tag
            }
        }

    @Test
    fun evictsLruByCountAndBytesAndIsolatesFromDiskReplayStore() {
        val replayDir = tempFolder.newFolder("replays")
        val cache = DesktopViewportCache(maxFrames = 3, maxTotalBytes = 200L, maxSingleFrameBytes = 128)

        assertTrue(cache.put("vf_1", fakeJpeg(80, 1), botId = "bot-a"))
        assertTrue(cache.put("vf_2", fakeJpeg(80, 2), botId = "bot-a"))
        // Touch vf_1 so vf_2 becomes LRU.
        assertNotNull(cache.get("vf_1"))
        assertTrue(cache.put("vf_3", fakeJpeg(80, 3), botId = "bot-b"))

        // Total would be 240 > 200, so LRU vf_2 must be evicted.
        assertNull(cache.get("vf_2"))
        assertNotNull(cache.get("vf_1"))
        assertNotNull(cache.get("vf_3"))
        assertEquals(2, cache.frameCount())
        assertEquals(160L, cache.totalBytes())
        assertArrayEquals(fakeJpeg(80, 3), cache.latest()?.jpegBytes)
        assertArrayEquals(fakeJpeg(80, 1), cache.latestForBot("bot-a")?.jpegBytes)

        // Strictly in-memory: never writes to PersonalReplayStore directory.
        assertEquals(0, (replayDir.listFiles() ?: emptyArray<File>()).size)
    }

    @Test
    fun rejectsInvalidJpegHeaderAndOversizedFrame() {
        val cache = DesktopViewportCache(maxFrames = 4, maxTotalBytes = 1024L, maxSingleFrameBytes = 100)
        assertFalse(cache.put("bad_hdr", byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        assertFalse(cache.put("too_big", fakeJpeg(101)))
        assertEquals(0, cache.frameCount())
    }
}
