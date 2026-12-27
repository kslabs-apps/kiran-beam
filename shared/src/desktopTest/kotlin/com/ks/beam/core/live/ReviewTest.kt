package com.ks.beam.core.live

import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.receiver.PlaybackTarget
import com.ks.beam.core.receiver.RendererServer
import com.ks.beam.core.receiver.TransportState
import com.ks.utility.sync.KsSyncNative
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ReviewTest {
    private open class Box : SecretBox {
        override fun wrap(plain: ByteArray) = plain.copyOf()
        override fun unwrap(sealed: ByteArray) = sealed.copyOf()
    }

    private object Idle : PlaybackTarget {
        override fun load(url: String, title: String, mimeType: String?) {}
        override fun play() {}
        override fun pause() {}
        override fun stop() {}
        override fun seek(positionMs: Long) {}
        override val positionMs = 0L
        override val durationMs = 0L
        override val state = TransportState.NO_MEDIA_PRESENT
        override var volume = 50
        override var muted = false
    }

    private fun dir() = Files.createTempDirectory("ks-beam-review").toFile()

    /** The TV was found while code 1 was shown; now it shows code 2 on another port. */
    @Test fun aNewCodeOnTheTvPairsWithoutANewSearch() {
        LiveSyncNative.ensureLoaded()
        val d = dir()
        val pool = Executors.newCachedThreadPool()
        try {
            val old = KsSyncNative.bindListener("127.0.0.1", 0)
            var port: Int? = old.port
            RendererServer("TV", "uuid:r", Idle, InetAddress.getLoopbackAddress(), livePort = 41234, pairPort = { port }).use { s ->
                val found = DeviceDescription.fetch(s.location)!!
                old.close()
                KsSyncNative.bindListener("127.0.0.1", 0).use { l ->
                    port = l.port
                    val tv = LivePairingStore(File(d, "tv"), Box())
                    val pin = KsSyncNative.newPin()
                    val f = pool.submit { runCatching { KsSyncNative.pairListen(l, tv.ownPkcs8(), "TV", pin, 4000) } }
                    val r = KsSyncPairer(LivePairingStore(File(d, "s"), Box())).pair(found, pin.decodeToString(), "Mac")
                    runCatching { java.net.Socket("127.0.0.1", l.port).close() }
                    f.get(6, TimeUnit.SECONDS)
                    assertTrue(r is PairAttempt.Paired, "got $r")
                }
            }
        } finally {
            pool.shutdownNow()
            d.deleteRecursively()
        }
    }

    /** The secure store cannot open the file once: the pairings must still be there afterwards. */
    @Test fun oneFailedReadDoesNotEraseThePairings() {
        val d = dir()
        try {
            val f = File(d, "p")
            LivePairingStore(f, Box()).apply {
                ownPkcs8 { ByteArray(48) }
                put(PairedDevice("a", "Mac", ByteArray(32), ByteArray(32) { 1 }))
            }
            LivePairingStore(f, object : Box() {
                override fun unwrap(sealed: ByteArray): ByteArray = throw java.security.GeneralSecurityException("busy")
            }).let { s -> runCatching { s.ownPkcs8 { ByteArray(48) { 2 } } } }
            assertEquals(1, LivePairingStore(f, Box()).peers().size)
        } finally {
            d.deleteRecursively()
        }
    }

    /** "Forget" must not come back after a restart without a word. */
    @Test fun aForgetThatCannotBeSavedIsReported() {
        val d = dir()
        try {
            val f = File(d, "p")
            var broken = false
            val s = LivePairingStore(f, object : Box() {
                override fun wrap(plain: ByteArray): ByteArray =
                    if (broken) throw java.io.IOException("full") else super.wrap(plain)
            })
            s.ownPkcs8 { ByteArray(48) }
            s.put(PairedDevice("a", "Mac", ByteArray(32), ByteArray(32)))
            broken = true
            val said = runCatching { s.forget("a") }.getOrNull() == true
            assertFalse(said && LivePairingStore(f, Box()).peers().isNotEmpty(), "said forgotten, but it is back after a restart")
        } finally {
            d.deleteRecursively()
        }
    }

    /** A TV that hangs up for another reason (restarting, too many connections) is not a wrong code. */
    @Test fun aTvThatHangsUpIsNotAWrongCode() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Thread { runCatching { while (true) server.accept().close() } }.apply { isDaemon = true }.start()
            val end = CompletableFuture<LiveResult>()
            QuickSender(InetSocketAddress(server.inetAddress, server.localPort), PairedLivePairing(ByteArray(32)), "Mac", onEnd = { end.complete(it) }).start()
            assertNotEquals(LiveResult.WrongCode, end.get(15, TimeUnit.SECONDS))
        }
    }
}
