package com.nuvio.tv.ui.screens.player

import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Tells whether one mpv instance's core answers, without letting the caller hang when it doesn't.
 *
 * [probe] is a call that waits for mpv's core. It runs on this gate's own thread, which also runs
 * everything queued with [run] while the core is stuck, in order. The instance must only be
 * destroyed through [close], so that nothing on that thread still uses it.
 *
 * Every method is called from the main thread.
 */
internal class MpvCoreGate(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val probe: () -> Unit
) {
    val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "NuvioMpvGate").apply { isDaemon = true }
    }
    private var pending: Future<*>? = null
    private var pendingSinceMs = 0L

    /**
     * False when mpv gave no answer within [waitMs]. A check that is already out counts from when it
     * started, so a stuck mpv costs the caller that wait once, not on every call.
     */
    fun isResponsive(waitMs: Long = PROBE_WAIT_MS): Boolean {
        if (executor.isShutdown) return false
        val earlier = pending
        if (earlier != null && !earlier.isDone &&
            !answered(earlier, waitMs - (nowMs() - pendingSinceMs))
        ) {
            return false
        }
        // Always a new check: it also waits for anything queued after the earlier one.
        return answered(startProbe(), waitMs)
    }

    private fun answered(check: Future<*>, waitMs: Long): Boolean = try {
        check.get(waitMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: ExecutionException) {
        true
    }

    /** How long mpv has left the current check unanswered. Never waits; call it regularly. */
    fun unresponsiveMs(): Long {
        if (executor.isShutdown) return 0L
        if (pending?.isDone != false) {
            startProbe()
            return 0L
        }
        return (nowMs() - pendingSinceMs).coerceAtLeast(0L)
    }

    /** Runs [action] here and now when mpv answers, otherwise as soon as it does. */
    fun run(action: () -> Unit) {
        if (isResponsive()) action() else if (!executor.isShutdown) executor.execute { runCatching(action) }
    }

    /** Runs [destroy] last: here when mpv answers, otherwise off the main thread, however long it takes. */
    fun close(destroy: () -> Unit) {
        if (executor.isShutdown) return
        if (isResponsive()) {
            executor.shutdown()
            destroy()
        } else {
            executor.execute { runCatching(destroy) }
            executor.shutdown()
        }
    }

    private fun startProbe(): Future<*> {
        pendingSinceMs = nowMs()
        return executor.submit { probe() }.also { pending = it }
    }

    companion object {
        const val PROBE_WAIT_MS = 300L
        /** mpv is given up on after this long without an answer. */
        const val STUCK_TIMEOUT_MS = 15_000L
    }
}
