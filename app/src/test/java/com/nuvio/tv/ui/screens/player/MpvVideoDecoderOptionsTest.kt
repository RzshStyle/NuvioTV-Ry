package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MpvVideoDecoderOptionsTest {
    @Test fun `asks for bigger input buffers on boxes with ffmpeg decoders`() {
        assertEquals("operating_rate=16777216", mpvVideoDecoderOptions(listOf("c2.android.hevc.decoder", "c2.ffmpeg.hevc.decoder")))
    }

    @Test fun `leaves other devices alone`() {
        assertNull(mpvVideoDecoderOptions(listOf("c2.android.hevc.decoder", "OMX.amlogic.hevc.decoder.awesome")))
    }
}
