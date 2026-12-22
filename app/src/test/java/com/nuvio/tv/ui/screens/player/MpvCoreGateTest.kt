package com.nuvio.tv.ui.screens.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvCoreGateTest {
    private val release = CountDownLatch(1)

    private fun stuckGate(nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) =
        MpvCoreGate(nowMs) { release.await(10, TimeUnit.SECONDS) }

    @Test
    fun `calls run on the caller's thread while mpv answers`() {
        val gate = MpvCoreGate {}
        val ranOn = AtomicReference<Thread>()
        gate.run { ranOn.set(Thread.currentThread()) }
        assertSame(Thread.currentThread(), ranOn.get())
        gate.close { ranOn.set(null) }
        assertNull(ranOn.get())
    }

    @Test
    fun `a check that is out but answered in time still counts as responsive`() {
        val gate = MpvCoreGate { Thread.sleep(30) }
        assertEquals(0L, gate.unresponsiveMs())
        assertTrue(gate.isResponsive(waitMs = 5_000L))
        gate.close {}
    }

    @Test
    fun `a stuck mpv never holds up the caller and its calls run later in order`() {
        val gate = stuckGate()
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val closed = CountDownLatch(1)
        val startedAt = System.nanoTime()
        assertFalse(gate.isResponsive(waitMs = 50L))
        gate.run { order += "pause" }
        gate.run { order += "seek" }
        gate.close { order += "destroy"; closed.countDown() }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) < 3_000L)
        assertTrue(order.isEmpty())

        release.countDown()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("pause", "seek", "destroy"), order.toList())
    }

    @Test
    fun `time without an answer grows until mpv answers`() {
        var now = 1_000L
        val gate = stuckGate { now }
        assertEquals(0L, gate.unresponsiveMs())
        now += 15_000L
        assertEquals(15_000L, gate.unresponsiveMs())
        release.countDown()
        gate.executor.submit {}.get(5, TimeUnit.SECONDS)
        assertEquals(0L, gate.unresponsiveMs())
        gate.close {}
    }

    @Test
    fun `the cache forgets a value mpv reports as unavailable`() {
        val cache = MpvPropertyCache()
        cache.eventProperty("duration/full", 120.0)
        assertEquals(120.0, cache.double("duration/full")!!, 0.0)
        cache.eventProperty("duration/full")
        assertNull(cache.double("duration/full"))
    }
}
