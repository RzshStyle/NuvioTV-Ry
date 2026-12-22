package com.nuvio.tv.core.player

import com.nuvio.tv.core.debrid.StreamTextSizeParser
import com.nuvio.tv.domain.model.Stream

/**
 * "Largest file size" (Settings > Playback > Stream Selection), kept as the Quality rules' size maximum.
 * Unlike the other rules it applies to every source list and every auto-play mode, whatever the sort order.
 */
object StreamSizeLimit {

    /** The sizes offered, in GB; 0 is no limit. */
    val CHOICES_GB = listOf(0, 2, 5, 10, 15, 20, 25, 30, 40, 50, 60, 80, 100)

    private const val BYTES_PER_GB = 1_000_000_000L
    private const val FILM_SECONDS = 2 * 60 * 60

    /** Share of the measured speed a film may need on average: busy scenes need well above the average. */
    private const val USABLE_SHARE = 0.6

    fun exceeds(sizeBytes: Long?, maxGb: Int): Boolean =
        maxGb > 0 && sizeBytes != null && sizeBytes > maxGb * BYTES_PER_GB

    /** Links within the limit. A link that doesn't say its size is kept. */
    fun within(streams: List<Stream>, maxGb: Int): List<Stream> =
        if (maxGb <= 0) streams
        else streams.filterNot { exceeds(StreamTextSizeParser.effectiveSizeBytes(it), maxGb) }

    /** For a list: links within the limit, or all of them when every one is larger. */
    fun forList(streams: List<Stream>, maxGb: Int): List<Stream> = within(streams, maxGb).ifEmpty { streams }

    /** For auto-play: links within the limit, or only the smallest when every one is larger. */
    fun forAutoPlay(streams: List<Stream>, maxGb: Int): List<Stream> =
        within(streams, maxGb).ifEmpty {
            listOfNotNull(streams.minByOrNull { StreamTextSizeParser.effectiveSizeBytes(it) ?: Long.MAX_VALUE })
        }

    /** The largest choice a two-hour film can have and still stream comfortably at [mbps]; null without a speed. */
    fun suggestedMaxGb(mbps: Double?): Int? {
        if (mbps == null || mbps <= 0.0) return null
        val gb = mbps * USABLE_SHARE * 1_000_000 / 8 * FILM_SECONDS / BYTES_PER_GB
        val sizes = CHOICES_GB.filter { it > 0 }
        return sizes.lastOrNull { it <= gb } ?: sizes.first()
    }
}
