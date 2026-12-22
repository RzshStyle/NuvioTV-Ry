package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvStallWatchTest {
    private val watch = MpvStallWatch()

    /** Checks every half second for [seconds] and tells whether it ever reported a stall. */
    private fun run(seconds: Int, waiting: Boolean = true, position: (Int) -> Long = { 5_000L }, cache: (Int) -> Double = { 0.0 }) =
        (0..seconds * 2).any { watch.isStalled(it * 500L, waiting, position(it), cache(it)) }

    @Test fun `no data for twenty seconds is a stall`() {
        assertFalse(run(19))
        watch.reset()
        assertTrue(run(21))
    }

    @Test fun `paused or finished films are left alone`() = assertFalse(run(120, waiting = false))

    @Test fun `slow data is not a stall`() = assertFalse(run(120, cache = { it * 0.01 }))

    @Test fun `a moving position is not a stall`() = assertFalse(run(120, position = { it * 500L }))

    @Test fun `a full read-ahead is not a stall`() = assertFalse(run(120, cache = { 60.0 }))
}
