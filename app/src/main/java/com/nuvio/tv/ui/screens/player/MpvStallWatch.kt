package com.nuvio.tv.ui.screens.player

/**
 * Notices a film that waits for data that never comes. mpv has no time limit for a server that stays
 * connected but stops sending, and the startup watchdog is already off by then: on resume mpv reports
 * the resume position before the first picture.
 */
internal class MpvStallWatch {
    private var waitingSinceMs = -1L
    private var positionMs = -1L
    private var cacheSec = 0.0

    /** True while the film is waiting and nothing has arrived since the last check. */
    val isWaiting: Boolean get() = waitingSinceMs >= 0L

    /**
     * Call regularly. [waiting]: the film should be playing but isn't. True once it has waited
     * [TIMEOUT_MS] with neither the position nor the read-ahead moving. With data in hand the wait
     * has another cause (a slow seek, the decoder), which starting the stream again wouldn't solve.
     */
    fun isStalled(nowMs: Long, waiting: Boolean, positionMs: Long, cacheSec: Double): Boolean {
        val moved = positionMs != this.positionMs || cacheSec > this.cacheSec
        this.positionMs = positionMs
        this.cacheSec = cacheSec
        if (!waiting || moved || cacheSec >= DATA_IN_HAND_SEC) {
            waitingSinceMs = -1L
            return false
        }
        if (waitingSinceMs < 0L) waitingSinceMs = nowMs
        return nowMs - waitingSinceMs >= TIMEOUT_MS
    }

    fun reset() {
        waitingSinceMs = -1L
        positionMs = -1L
        cacheSec = 0.0
    }

    companion object {
        const val TIMEOUT_MS = 20_000L
        const val DATA_IN_HAND_SEC = 5.0
    }
}
