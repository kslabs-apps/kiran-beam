package com.ks.beam.core.live

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** End-to-end QuickSender <-> QuickReceiver checks for C1 Wi-Fi pacing (spec 67). */
class QuickPacingTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val pattern = TestPattern(20, 12)

    private class CountingShow : LiveShow {
        val frames = AtomicInteger()
        override fun started(name: String) {}
        override fun format(f: LiveFormat) {}
        override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) { frames.incrementAndGet() }
        override fun lost() {}
        override fun back() {}
        override fun ended(reason: ShowEnd) {}
    }

    /** Loopback TCP proxy with a token-bucket byte cap on sender -> TV and optional stall. */
    private class ThrottledProxy(targetPort: Int) : AutoCloseable {
        private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile var bytesPerSecond = 0L // 0 = unlimited
        @Volatile var stalled = false
        @Volatile private var closed = false
        val port: Int get() = server.localPort

        init {
            thread {
                while (!closed) {
                    val sender = try { server.accept() } catch (_: Exception) { break }
                    val tv = try { Socket(InetAddress.getLoopbackAddress(), targetPort) } catch (_: Exception) {
                        sender.closeQuietly(); continue
                    }
                    sender.tcpNoDelay = true
                    tv.tcpNoDelay = true
                    sockets += sender; sockets += tv
                    thread {
                        val buf = ByteArray(16 * 1024)
                        var tokens = 64.0 * 1024
                        var lastNs = System.nanoTime()
                        try {
                            val input = sender.getInputStream()
                            val output = tv.getOutputStream()
                            while (!closed) {
                                while (stalled && !closed) Thread.sleep(10)
                                val rate = bytesPerSecond
                                val maxChunk = if (rate > 0) minOf(buf.size, 4096) else buf.size
                                val n = input.read(buf, 0, maxChunk)
                                if (n < 0) break
                                if (rate > 0) {
                                    while (!closed && !stalled) {
                                        val now = System.nanoTime()
                                        val elapsedS = (now - lastNs).coerceAtLeast(0) / 1e9
                                        lastNs = now
                                        tokens = minOf(64.0 * 1024, tokens + elapsedS * rate)
                                        if (tokens >= n) { tokens -= n; break }
                                        val waitMs = ((n - tokens) / rate * 1000.0).toLong().coerceIn(1, 20)
                                        Thread.sleep(waitMs)
                                    }
                                    if (stalled) continue
                                }
                                output.write(buf, 0, n)
                            }
                        } finally {
                            tv.closeQuietly(); sender.closeQuietly()
                        }
                    }
                    thread {
                        val buf = ByteArray(4096)
                        try {
                            val input = tv.getInputStream()
                            val output = sender.getOutputStream()
                            while (!closed) {
                                val n = input.read(buf)
                                if (n < 0) break
                                while (stalled && !closed) Thread.sleep(10)
                                output.write(buf, 0, n)
                            }
                        } finally {
                            sender.closeQuietly(); tv.closeQuietly()
                        }
                    }
                }
            }
        }

        override fun close() {
            closed = true
            runCatching { server.close() }
            sockets.forEach { it.closeQuietly() }
            sockets.clear()
        }

        private fun thread(block: () -> Unit) = Thread { runCatching(block) }.apply { isDaemon = true }.start()
    }

    @Test fun seenDrivesRateDownOnCongestionAndUpAfterCalmWithoutOscillation() {
        val show = CountingShow()
        val pairing = PairedLivePairing(ByteArray(32) { 7 })
        QuickReceiver.forPairings({ listOf(pairing) }, show).use { tv ->
            ThrottledProxy(tv.port).use { proxy ->
                val ready = CountDownLatch(1)
                val needKey = AtomicBoolean(true)
                val startNs = System.nanoTime()
                val changes = CopyOnWriteArrayList<Pair<Long, Int>>()
                val currentRate = AtomicInteger(8_000_000)

                val sender = QuickSender(
                    InetSocketAddress(loopback, proxy.port), pairing, "Sim",
                    onReady = ready::countDown,
                ).apply {
                    needKeyframe = { needKey.set(true) }
                    pace(8_000_000) { to ->
                        changes += ((System.nanoTime() - startNs) / 1_000_000) to to
                        currentRate.set(to)
                    }
                    format(pattern.format)
                    start()
                }
                sender.use {
                    assertTrue(ready.await(3, TimeUnit.SECONDS))
                    val pts = AtomicLong(0)
                    fun sendFor(ms: Long, stopWhen: () -> Boolean = { false }) {
                        val endNs = System.nanoTime() + ms * 1_000_000
                        var nextNs = System.nanoTime()
                        while (System.nanoTime() < endNs && !stopWhen()) {
                            val key = needKey.getAndSet(false)
                            val bps = currentRate.get()
                            val size = (bps / 8 / 30).let { if (key) it * 2 else it }.coerceAtLeast(1024)
                            sender.frame(ByteArray(size) { 1 }, pts.getAndAdd(33_333L), key)
                            nextNs += 33_333_333L
                            val sleepMs = (nextNs - System.nanoTime()) / 1_000_000
                            if (sleepMs > 0) Thread.sleep(sleepMs)
                        }
                    }

                    // 1. Good link: 3 s at unlimited throughput keeps 8 Mbit/s.
                    sendFor(3_000)
                    assertTrue(changes.isEmpty(), "expected no rate changes on good link, got $changes")
                    assertEquals(8_000_000, currentRate.get())

                    // 2. Throttled to 3 Mbit/s: late SEEN confirmations must pull the rate down.
                    val beforeThrottle = changes.size
                    proxy.bytesPerSecond = 3_000_000L / 8
                    sendFor(15_000) { currentRate.get() <= 5_400_000 }
                    val throttledChanges = changes.drop(beforeThrottle)
                    assertTrue(throttledChanges.isNotEmpty(), "expected rate cut under 3 Mbit/s cap, all changes=$changes")
                    assertTrue(currentRate.get() <= 5_400_000, "expected <= 5.4 Mbit/s, got ${currentRate.get()}, changes=$changes")
                    val lowRate = currentRate.get()

                    // 3. Back to good: unthrottle and verify calm recovery with no downward oscillation.
                    val recoveryStartMs = (System.nanoTime() - startNs) / 1_000_000
                    val beforeRecovery = changes.size
                    proxy.bytesPerSecond = 0L
                    sendFor(25_000) { currentRate.get() == 8_000_000 }
                    val recovery = changes.drop(beforeRecovery)
                    assertEquals(8_000_000, currentRate.get(), "did not recover to 8 Mbit/s; changes=$changes")
                    assertTrue(recovery.isNotEmpty(), "expected step-up changes during recovery; changes=$changes")
                    val firstUp = recovery.first()
                    assertTrue(firstUp.first - recoveryStartMs >= 4_500, "climbed too soon after recovery: ${firstUp.first - recoveryStartMs} ms, changes=$changes")
                    val steps = listOf(lowRate) + recovery.map { it.second }
                    steps.zipWithNext().forEach { (prev, next) ->
                        assertTrue(next > prev, "oscillation during recovery: $recovery")
                        assertTrue(next - prev <= 1_000_000, "step too large: $prev -> $next")
                    }
                    assertTrue(show.frames.get() > 100, "expected frames received, got ${show.frames.get()}")
                }
            }
        }
    }

    @Test fun suddenStallCutsRateWithoutAnySeenConfirmation() {
        val show = CountingShow()
        val pairing = PairedLivePairing(ByteArray(32) { 9 })
        QuickReceiver.forPairings({ listOf(pairing) }, show).use { tv ->
            ThrottledProxy(tv.port).use { proxy ->
                val ready = CountDownLatch(1)
                val currentRate = AtomicInteger(8_000_000)
                val changes = CopyOnWriteArrayList<Int>()
                val sender = QuickSender(
                    InetSocketAddress(loopback, proxy.port), pairing, "Sim",
                    onReady = ready::countDown,
                ).apply {
                    pace(8_000_000) { to -> changes += to; currentRate.set(to) }
                    format(pattern.format)
                    start()
                }
                sender.use {
                    assertTrue(ready.await(3, TimeUnit.SECONDS))
                    // Warm up past LiveRate's 2 s decoder start guard.
                    repeat(80) { i ->
                        sender.frame(pattern.frame(i, i == 0), i * 33_333L, i == 0)
                        Thread.sleep(33)
                    }
                    assertTrue(changes.isEmpty(), "unexpected change during warm-up: $changes")

                    // Cut traffic completely: no SEEN arrives, waiting() must cut by 1/3.
                    proxy.stalled = true
                    sender.frame(pattern.frame(80, false), 80 * 33_333L, false)
                    val deadline = System.nanoTime() + 2_500_000_000L
                    while (System.nanoTime() < deadline && changes.isEmpty()) Thread.sleep(20)
                    assertEquals(8_000_000 * 2 / 3, currentRate.get(), "expected 1/3 cut on stall, changes=$changes")
                }
            }
        }
    }

    @Test fun unpacedSenderStillWorksWithReceiver() {
        val show = CountingShow()
        val pairing = PairedLivePairing(ByteArray(32) { 12 })
        QuickReceiver.forPairings({ listOf(pairing) }, show).use { tv ->
            val ready = CountDownLatch(1)
            val sender = QuickSender(
                InetSocketAddress(loopback, tv.port), pairing, "OldSender",
                onReady = ready::countDown,
            ).apply {
                format(pattern.format)
                start()
            }
            sender.use {
                assertTrue(ready.await(3, TimeUnit.SECONDS))
                repeat(10) { i ->
                    sender.frame(pattern.frame(i, i == 0), i * 33_333L, i == 0)
                    Thread.sleep(15)
                }
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline && show.frames.get() < 10) Thread.sleep(10)
                assertEquals(10, show.frames.get())
            }
        }
    }
}
