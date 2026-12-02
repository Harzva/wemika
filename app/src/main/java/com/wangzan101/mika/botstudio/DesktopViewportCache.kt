package com.wangzan101.mika.botstudio

/**
 * In-memory synchronized LRU cache for `Stream D` desktop 480p JPEG viewport frames.
 * Strictly isolated from `PersonalReplayStore` (`files/personal/replays`) — never writes to disk.
 * Uses pure-Kotlin access-ordered [LinkedHashMap] so JVM unit tests run without Robolectric.
 */
class DesktopViewportCache(
    private val maxFrames: Int = DEFAULT_MAX_FRAMES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val maxSingleFrameBytes: Int = DEFAULT_MAX_SINGLE_FRAME_BYTES,
) {
    data class Entry(
        val frameId: String,
        val botId: String?,
        val hostId: String?,
        val target: String,
        val width: Int,
        val height: Int,
        val ts: Long,
        val jpegBytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Entry) return false
            return frameId == other.frameId &&
                botId == other.botId &&
                hostId == other.hostId &&
                target == other.target &&
                width == other.width &&
                height == other.height &&
                ts == other.ts &&
                jpegBytes.contentEquals(other.jpegBytes)
        }

        override fun hashCode(): Int {
            var result = frameId.hashCode()
            result = 31 * result + (botId?.hashCode() ?: 0)
            result = 31 * result + (hostId?.hashCode() ?: 0)
            result = 31 * result + target.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + ts.hashCode()
            result = 31 * result + jpegBytes.contentHashCode()
            return result
        }
    }

    private val lock = Any()
    private val map = LinkedHashMap<String, Entry>(maxFrames.coerceAtLeast(4), 0.75f, true)
    private var currentBytes: Long = 0L
    private var latestKey: String? = null

    init {
        require(maxFrames > 0) { "maxFrames must be > 0" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be > 0" }
        require(maxSingleFrameBytes > 0) { "maxSingleFrameBytes must be > 0" }
    }

    fun put(
        frameId: String,
        jpegBytes: ByteArray,
        botId: String? = null,
        hostId: String? = null,
        target: String = "desktop",
        width: Int = 0,
        height: Int = 0,
        ts: Long = System.currentTimeMillis(),
    ): Boolean {
        if (frameId.isBlank()) return false
        if (jpegBytes.size < 4 || jpegBytes.size > maxSingleFrameBytes) return false
        if ((jpegBytes[0].toInt() and 0xFF) != 0xFF ||
            (jpegBytes[1].toInt() and 0xFF) != 0xD8 ||
            (jpegBytes[2].toInt() and 0xFF) != 0xFF
        ) {
            return false
        }
        val copy = jpegBytes.copyOf()
        val entry = Entry(
            frameId = frameId,
            botId = botId,
            hostId = hostId,
            target = target,
            width = width,
            height = height,
            ts = ts,
            jpegBytes = copy,
        )
        synchronized(lock) {
            val prev = map.remove(frameId)
            if (prev != null) {
                currentBytes -= prev.jpegBytes.size.toLong()
            }
            if (copy.size.toLong() > maxTotalBytes) {
                return false
            }
            map[frameId] = entry
            currentBytes += copy.size.toLong()
            latestKey = frameId
            evictLocked()
            return true
        }
    }

    fun get(frameId: String): Entry? = synchronized(lock) {
        map[frameId]
    }

    fun latest(): Entry? = synchronized(lock) {
        latestKey?.let { map[it] } ?: map.values.lastOrNull()
    }

    fun latestForBot(botId: String?): Entry? = synchronized(lock) {
        if (botId == null) return@synchronized latest()
        var found: Entry? = null
        for (entry in map.values) {
            if (entry.botId == botId) found = entry
        }
        found
    }

    fun frameCount(): Int = synchronized(lock) { map.size }

    fun totalBytes(): Long = synchronized(lock) { currentBytes }

    fun clear() {
        synchronized(lock) {
            map.clear()
            currentBytes = 0L
            latestKey = null
        }
    }

    private fun evictLocked() {
        val it = map.entries.iterator()
        while (it.hasNext() && (map.size > maxFrames || currentBytes > maxTotalBytes)) {
            val eldest = it.next()
            if (eldest.key == latestKey && map.size == 1) break
            currentBytes -= eldest.value.jpegBytes.size.toLong()
            it.remove()
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAMES = 24
        const val DEFAULT_MAX_TOTAL_BYTES = 8L * 1024L * 1024L
        const val DEFAULT_MAX_SINGLE_FRAME_BYTES = 256 * 1024
    }
}
