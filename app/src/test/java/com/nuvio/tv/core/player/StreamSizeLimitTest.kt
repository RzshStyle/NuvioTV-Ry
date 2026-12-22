package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamSizeLimitTest {

    private val big = stream("big", 56)
    private val medium = stream("medium", 28)
    private val small = stream("small", 8)
    private val unknown = stream("unknown", null)

    @Test
    fun listLeavesOutLargerFilesAndKeepsUnknownSizes() {
        assertEquals(listOf(medium, unknown, small), StreamSizeLimit.forList(listOf(big, medium, unknown, small), 40))
        assertEquals(listOf(big, medium), StreamSizeLimit.forList(listOf(big, medium), 0))
        assertEquals(listOf(big, medium), StreamSizeLimit.forList(listOf(big, medium), 10))
    }

    @Test
    fun sizeInTheTextCounts() {
        val text = stream("text", null).copy(description = "👤 12 💾 56.2 GB")
        assertEquals(listOf(small), StreamSizeLimit.within(listOf(text, small), 40))
    }

    @Test
    fun everyAutoPlayModeKeepsToTheLimit() {
        val streams = listOf(big, medium, small)
        assertEquals(medium, pick(streams, StreamAutoPlayMode.FIRST_STREAM, 40))
        assertEquals(medium, pick(streams, StreamAutoPlayMode.QUALITY_RANK, 40))
        assertEquals(medium, pick(streams, StreamAutoPlayMode.REGEX_MATCH, 40))
        assertEquals(big, pick(streams, StreamAutoPlayMode.FIRST_STREAM, 0))
    }

    @Test
    fun autoPlayTakesTheSmallestWhenEveryFileIsLarger() {
        assertEquals(medium, pick(listOf(big, medium), StreamAutoPlayMode.FIRST_STREAM, 10))
        assertEquals(medium, pick(listOf(big, medium), StreamAutoPlayMode.QUALITY_RANK, 10))
    }

    @Test
    fun sameReleaseGroupDoesNotBringBackALargerFile() {
        val group = big.copy(behaviorHints = big.behaviorHints!!.copy(bingeGroup = "g"))
        assertNull(pick(listOf(group, small), StreamAutoPlayMode.MANUAL, 40, bingeGroup = "g"))
        assertEquals(group, pick(listOf(group, small), StreamAutoPlayMode.MANUAL, 60, bingeGroup = "g"))
    }

    @Test
    fun suggestionFollowsTheSpeed() {
        assertNull(StreamSizeLimit.suggestedMaxGb(null))
        assertNull(StreamSizeLimit.suggestedMaxGb(0.0))
        assertEquals(2, StreamSizeLimit.suggestedMaxGb(1.0))
        assertEquals(25, StreamSizeLimit.suggestedMaxGb(50.0)) // 27 GB
        assertEquals(50, StreamSizeLimit.suggestedMaxGb(100.0)) // 54 GB
        assertEquals(100, StreamSizeLimit.suggestedMaxGb(900.0))
    }

    private fun pick(streams: List<Stream>, mode: StreamAutoPlayMode, maxGb: Int, bingeGroup: String? = null) =
        StreamAutoPlaySelector.selectAutoPlayStream(
            streams = streams,
            mode = mode,
            regexPattern = "2160p",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = setOf("Addon"),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet(),
            preferredBingeGroup = bingeGroup,
            preferBingeGroupInSelection = bingeGroup != null,
            qualityRules = QualityRules.DEFAULT.copy(sizeMaxGb = maxGb)
        )

    private fun stream(id: String, gb: Int?) = Stream(
        name = "Movie.2024.2160p.WEB-DL.HEVC-$id.mkv",
        title = null, description = null, url = "https://example.test/$id.mkv", ytId = null, infoHash = null,
        fileIdx = null, externalUrl = null,
        behaviorHints = StreamBehaviorHints(null, null, null, null, videoSize = gb?.let { it * 1_000_000_000L }),
        addonName = "Addon", addonLogo = null
    )
}
