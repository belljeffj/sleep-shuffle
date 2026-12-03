package cloud.jefflab.sleepshuffle

/**
 * Picks stream quality so playback never stalls. Built for falling asleep, so it leans hard
 * toward "lower but uninterrupted": the original file only when the connection has plenty of
 * headroom, otherwise a server transcode sized to half the measured speed, and a big step down
 * the moment playback stalls. It only steps back up between episodes, never mid-episode.
 */
object Quality {
    data class Rung(val videoBps: Int, val maxHeight: Int, val audioBps: Int) {
        val totalBps: Long get() = (videoBps + audioBps).toLong()
        val label: String get() = "${maxHeight}p · ${mbps(totalBps)}"
    }

    /** Transcode ladder, best first. Index 0 is the top rung. */
    val ladder = listOf(
        Rung(8_000_000, 1080, 192_000),
        Rung(5_000_000, 1080, 160_000),
        Rung(3_000_000, 720, 128_000),
        Rung(2_000_000, 720, 128_000),
        Rung(1_200_000, 540, 96_000),
        Rung(700_000, 480, 96_000),
        Rung(400_000, 360, 64_000),
        Rung(200_000, 240, 48_000),
    )
    val lowest: Int get() = ladder.lastIndex

    /** A transcode may use at most this share of the measured bandwidth. */
    private const val TRANSCODE_SHARE = 0.5

    /** The original file plays only if the connection is at least this many times its bitrate. */
    private const val DIRECT_HEADROOM = 1.6

    /** With the file's bitrate unknown, play it as-is only on a connection at least this fast. */
    private const val DIRECT_UNKNOWN_BPS = 25_000_000L

    sealed interface Choice {
        data object Direct : Choice
        data class Transcode(val rung: Int) : Choice
    }

    /** Best rung (lowest index) at or below [ceiling] that fits the bandwidth. */
    fun rungFor(bandwidthBps: Long, ceiling: Int = 0): Int =
        ladder.indices.firstOrNull { it >= ceiling && ladder[it].totalBps <= bandwidthBps * TRANSCODE_SHARE }
            ?: lowest

    fun choose(bandwidthBps: Long, sourceBps: Long?, ceiling: Int, directAllowed: Boolean): Choice {
        if (directAllowed) {
            if (sourceBps != null && sourceBps > 0 && bandwidthBps >= sourceBps * DIRECT_HEADROOM) return Choice.Direct
            if (sourceBps == null && bandwidthBps >= DIRECT_UNKNOWN_BPS) return Choice.Direct
        }
        var r = rungFor(bandwidthBps, ceiling)
        // Never transcode up to or above the file's own bitrate; that only costs quality.
        if (sourceBps != null && sourceBps > 0) {
            while (r < lowest && ladder[r].totalBps >= sourceBps) r++
        }
        return Choice.Transcode(r)
    }

    fun describe(c: Choice?): String = when (c) {
        null -> ""
        Choice.Direct -> "Original quality"
        is Choice.Transcode -> ladder[c.rung].label
    }

    fun mbps(bps: Long): String =
        if (bps >= 1_000_000) "%.1f Mbps".format(bps / 1_000_000.0) else "${bps / 1000} kbps"
}
