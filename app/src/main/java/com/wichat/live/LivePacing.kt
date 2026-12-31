package com.wichat.live

enum class LiveQuality(val label: String, val width: Int, val height: Int, val bitrate: Int) {
    LOW("Reach (360p)", 640, 360, 400_000),
    MEDIUM("Balanced (480p)", 640, 480, 700_000),
    HIGH("Sharp (720p)", 1280, 720, 1_400_000),
}

/** Lowers the video bitrate quickly when viewers can't keep up, and raises it again slowly. */
class BitrateControl(private val target: Int) {
    var bitrate = target
        private set

    /** Call every couple of seconds. Returns the new bitrate, or null when it stays the same. */
    fun update(congestion: Double): Int? {
        val next = when {
            // One phone in a corner shouldn't lower quality for everybody.
            congestion >= 0.25 -> (bitrate * 0.7).toInt()
            congestion == 0.0 -> (bitrate * 1.08).toInt()
            else -> bitrate
        }.coerceIn(MIN, target)
        if (next == bitrate) return null
        bitrate = next
        return next
    }

    private companion object { const val MIN = 150_000 }
}

/**
 * Decides when each frame should play so that sound and picture stay together: a fixed delay after
 * the fastest packet seen, which absorbs Wi-Fi hiccups. Falls back by starting over after a stall.
 */
class PlaybackClock(private val delayUs: Long = 350_000) {
    private var offset: Long? = null
    private var lastUs = 0L

    /** Local time (us) at which something stamped [ptsUs], arriving at [nowUs], should play. */
    @Synchronized
    fun arrive(ptsUs: Long, nowUs: Long): Long {
        val seen = nowUs - ptsUs
        // Two phones' clocks run at slightly different speeds. Letting the schedule slide a little
        // (0.02 %) follows a slower sender; a faster one pulls it back by itself.
        val current = offset?.plus((nowUs - lastUs).coerceIn(0, 10_000_000) / 5_000)
        lastUs = nowUs
        offset = current
        if (current == null || seen < current || seen - current > RESTART_US) offset = seen
        return ptsUs + offset!! + delayUs
    }

    @Synchronized
    fun reset() { offset = null }

    private companion object { const val RESTART_US = 1_500_000L }
}
