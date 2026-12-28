package com.ks.beam.core.live

import com.ks.beam.core.AvTransport
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.MediaServer
import com.ks.beam.core.Renderer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Sends the made-up moving picture to a running TV app of a DEV build, by the quick way using safe
 * ks-sync J-PAKE pairing:
 *   KS_BEAM_LIVE=<address>:<live port from logcat> KS_BEAM_LIVE_CODE=<code on the TV> \
 *     KS_BEAM_RENDERER=<description url> (or KS_BEAM_PAIR_PORT=<pair port>) KS_BEAM_HOLD_MS=20000 \
 *     ./gradlew :shared:desktopTest --tests '*EmulatorLiveTest*'
 * or by the slow way to any player: KS_BEAM_LIVE=slow KS_BEAM_RENDERER=<description address>
 * (KS_BEAM_MEDIA_HOST=10.0.2.2 for an emulator). Skipped when KS_BEAM_LIVE is not set.
 */
class EmulatorLiveTest {
    private val hold = System.getenv("KS_BEAM_HOLD_MS")?.toLongOrNull() ?: 5000

    private val rate = System.getenv("KS_BEAM_LIVE_RATE")?.toIntOrNull() ?: 60

    /** 60 (or KS_BEAM_LIVE_RATE) pictures a second, 1280 x 720, a keyframe when asked. */
    private inner class Moving : ScreenSource {
        private val pattern = TestPattern()
        override fun permitted() = true
        override fun askPermission() {}
        override fun canAddScreen() = false
        override fun windows() = emptyList<LiveWindow>()
        override fun displays() = listOf(1L)
        override fun start(what: LiveWhat, sink: LiveSink): LiveCapture {
            val capture = object : LiveCapture {
                @Volatile var key = true
                @Volatile var closed = false
                override fun requestKeyframe() { key = true }
                override fun move(area: LiveArea) {}
                override fun close() { closed = true }
            }
            sink.format(pattern.format)
            Thread {
                var n = 0
                val start = System.nanoTime()
                while (!capture.closed) {
                    val key = capture.key
                    capture.key = false
                    sink.frame(pattern.frame(n, key), System.nanoTime() / 1000, key)
                    n++
                    val wait = start + n * 1_000_000_000L / rate - System.nanoTime()
                    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
                }
            }.apply { isDaemon = true }.start()
            return capture
        }
    }

    @Test fun showsAMovingPicture() {
        val to = System.getenv("KS_BEAM_LIVE") ?: return
        val ends = java.util.concurrent.LinkedBlockingQueue<LiveResult>()
        if (to == "slow") {
            val renderer = assertNotNull(DeviceDescription.fetch(assertNotNull(System.getenv("KS_BEAM_RENDERER"))))
            assertEquals(LiveWay.Slow, LiveWay.of(renderer, quickAllowed = false))
            val host = System.getenv("KS_BEAM_MEDIA_HOST")
            val from = System.nanoTime()
            val cast = LiveCast(
                renderer, Moving(), LiveWhat.Whole(1), LiveWay.Slow, "aiDevTest", onEnd = ends::add,
                serverFor = { if (host != null) MediaServer(InetAddress.getByName("0.0.0.0"), host) else MediaServer(MediaServer.localAddressFor(it.host)) },
            )
            cast.start()
            val transport = AvTransport(renderer)
            while (ends.isEmpty() && transport.state() != "PLAYING") { Thread.sleep(50); assertTrue(System.nanoTime() - from < 30_000_000_000) }
            println("slow way: PLAYING after ${(System.nanoTime() - from) / 1_000_000} ms")
            ends.poll(hold, TimeUnit.MILLISECONDS)?.let { throw AssertionError("ended: $it") }
            println("slow way: at ${transport.position().seconds} s after ${(System.nanoTime() - from) / 1_000_000} ms")
            cast.close()
            return
        }
        assertTrue(LiveSyncNative.ensureLoaded(), "libks_sync must load to pair with the TV")
        val host = to.substringBeforeLast(':')
        val livePort = to.substringAfterLast(':').toInt()
        val pin = assertNotNull(System.getenv("KS_BEAM_LIVE_CODE"), "KS_BEAM_LIVE_CODE is required")
        val rendererUrl = System.getenv("KS_BEAM_RENDERER")?.takeIf { it.isNotBlank() }
        val explicitPairPort = System.getenv("KS_BEAM_PAIR_PORT")?.toIntOrNull()
        val tvRenderer = when {
            rendererUrl != null -> assertNotNull(DeviceDescription.fetch(rendererUrl), "could not fetch $rendererUrl")
            explicitPairPort != null -> Renderer(
                id = "emulator-tv",
                name = "TV",
                manufacturer = "",
                model = "",
                avTransportUrl = "http://$host:$livePort/",
                avTransportType = "",
                livePort = livePort,
                pairPort = explicitPairPort,
            )
            else -> throw AssertionError("Set KS_BEAM_RENDERER=<description url> or KS_BEAM_PAIR_PORT=<pair port> for safe ks-sync pairing")
        }
        val tmpDir = Files.createTempDirectory("ks-beam-emulator-live-").toFile()
        val pairing = try {
            val memoryBox = object : SecretBox {
                override fun wrap(plain: ByteArray): ByteArray = plain.copyOf()
                override fun unwrap(sealed: ByteArray): ByteArray = sealed.copyOf()
            }
            val store = LivePairingStore(File(tmpDir, "live-pairing.enc"), memoryBox)
            val attempt = KsSyncPairer(store).pair(tvRenderer, pin, "aiDevTest")
            assertTrue(attempt is PairAttempt.Paired, "safe ks-sync pairing failed: $attempt")
            attempt.pairing
        } finally {
            tmpDir.deleteRecursively()
        }
        val source = Moving()
        val ready = CountDownLatch(1)
        val from = System.nanoTime()
        val sender = QuickSender(
            InetSocketAddress(host, livePort),
            pairing, "aiDevTest", onReady = ready::countDown, onEnd = ends::add,
        )
        sender.start()
        assertTrue(ready.await(5, TimeUnit.SECONDS), "ended: $ends")
        println("quick way: accepted after ${(System.nanoTime() - from) / 1_000_000} ms")
        val capture = source.start(LiveWhat.Whole(1), sender)
        sender.needKeyframe = capture::requestKeyframe
        val end = ends.poll(hold, TimeUnit.MILLISECONDS)
        println("quick way: ${sender.dropped} dropped, end: ${end ?: "ours"}")
        capture.close()
        sender.close()
        assertEquals(end ?: LiveResult.Stopped, end ?: ends.poll(3, TimeUnit.SECONDS))
    }
}
