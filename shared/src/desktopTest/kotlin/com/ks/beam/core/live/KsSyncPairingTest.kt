package com.ks.beam.core.live

import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.receiver.PlaybackTarget
import com.ks.beam.core.receiver.RendererServer
import com.ks.beam.core.receiver.TransportState
import com.ks.utility.sync.KsSyncNative
import com.ks.utility.sync.PairingGuard
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** End-to-end tests for safe ks-sync J-PAKE pairing, OS-style secret storage, and forget-device. */
class KsSyncPairingTest {
    private class MemoryBox : SecretBox {
        private val xor = 0x5A.toByte()
        override fun wrap(plain: ByteArray): ByteArray = ByteArray(plain.size + 4) { i ->
            if (i < 4) (i + 1).toByte() else (plain[i - 4].toInt() xor xor.toInt()).toByte()
        }
        override fun unwrap(sealed: ByteArray): ByteArray {
            require(sealed.size >= 4)
            return ByteArray(sealed.size - 4) { i -> (sealed[i + 4].toInt() xor xor.toInt()).toByte() }
        }
    }

    private class RecordingShow : LiveShow {
        val events = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<ByteArray>()
        override fun started(name: String) { events += "started:$name" }
        override fun format(f: LiveFormat) {}
        override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) { frames += annexB }
        override fun lost() {}
        override fun back() {}
        override fun ended(reason: ShowEnd) { events += "ended:$reason" }
    }

    @Test fun storeEncryptsSecretsAndRoundTripsAcrossRestart() {
        val dir = Files.createTempDirectory("ks-beam-store-test").toFile()
        try {
            val file = File(dir, "live-pairing.enc")
            val secret = ByteArray(32) { (it * 7 + 3).toByte() }
            val peerKey = ByteArray(32) { (it + 11).toByte() }
            val ownKey = ByteArray(48) { (it + 21).toByte() }

            val first = LivePairingStore(file, MemoryBox())
            assertContentEquals(ownKey, first.ownPkcs8 { ownKey })
            first.put(PairedDevice("tv-1", "Lumio TV", peerKey, secret))

            val onDisk = file.readBytes()
            assertFalse(onDisk.toList().windowed(32).any { it.toByteArray().contentEquals(secret) }, "secret stored in plaintext!")
            assertFalse(onDisk.toList().windowed(32).any { it.toByteArray().contentEquals(peerKey) }, "peerKey stored in plaintext!")

            val reopened = LivePairingStore(file, MemoryBox())
            assertContentEquals(ownKey, reopened.ownPkcs8 { error("must reuse key") })
            val loaded = assertNotNull(reopened.get("tv-1"))
            assertEquals("Lumio TV", loaded.name)
            assertContentEquals(peerKey, loaded.peerKey)
            assertContentEquals(secret, loaded.secret)
            assertEquals(listOf(PairedPeer("tv-1", "Lumio TV")), reopened.peers())

            assertTrue(reopened.forget("tv-1"))
            assertNull(reopened.get("tv-1"))
            assertTrue(LivePairingStore(file, MemoryBox()).peers().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun pairPortIsAnnouncedAndParsed() {
        val dummy = object : PlaybackTarget {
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
        var currentPair: Int? = 43210
        RendererServer("Test TV", "uuid:pair-test", dummy, InetAddress.getLoopbackAddress(), livePort = 41234, pairPort = { currentPair }).use { server ->
            val withPair = assertNotNull(DeviceDescription.fetch(server.location))
            assertEquals(41234, withPair.livePort)
            assertEquals(43210, withPair.pairPort)

            currentPair = null
            val withoutPair = assertNotNull(DeviceDescription.fetch(server.location))
            assertEquals(41234, withoutPair.livePort)
            assertNull(withoutPair.pairPort)
        }
    }

    @Test fun pairingGuardEnforcesTwoMinutesAndThreeTries() {
        var now = 1_000_000L
        val guard = PairingGuard { now }
        guard.show()
        assertTrue(guard.isShown)
        repeat(3) {
            assertTrue(guard.begin())
            assertTrue(guard.spend())
            guard.end(paired = false)
        }
        assertFalse(guard.isShown, "must expire after 3 wrong tries")

        guard.show()
        assertTrue(guard.isShown)
        now += PairingGuard.SHOWN_MS
        assertFalse(guard.isShown, "must expire after 2 minutes")
    }

    @Test fun fullJpakePairingThenReconnectWithoutCodeThenForgetDevice() {
        assertTrue(LiveSyncNative.ensureLoaded(), "libks_sync must load in desktopTest")
        val dir = Files.createTempDirectory("ks-beam-jpake-test").toFile()
        val pool = Executors.newCachedThreadPool()
        try {
            val tvStore = LivePairingStore(File(dir, "tv.enc"), MemoryBox())
            val senderStore = LivePairingStore(File(dir, "sender.enc"), MemoryBox())
            val tvKey = tvStore.ownPkcs8()
            val pin = KsSyncNative.newPin()
            val pinString = pin.toString(StandardCharsets.US_ASCII)
            val pattern = TestPattern(20, 12)
            val show = RecordingShow()

            val receiver = QuickReceiver.forPairings(
                pairings = { tvStore.all().map { PairedLivePairing(it.secret) } },
                show = show,
            )
            FakeRenderer().use { dlna ->
                receiver.use { tv ->
                    val renderer = assertNotNull(DeviceDescription.fetch(dlna.location))
                    KsSyncNative.bindListener("127.0.0.1", 0).use { listener ->
                        val tvRenderer = renderer.copy(livePort = tv.port, pairPort = listener.port)
                        val listenFuture = pool.submit {
                            val res = KsSyncNative.pairListen(listener, tvKey, "Lumio TV", pin, 5_000)
                            tvStore.put(PairedDevice(LivePairingStore.hex(res.peerKey), res.peerName, res.peerKey, res.tokenHash))
                        }

                        val pairer = KsSyncPairer(senderStore, fetchDescription = { null })
                        // Wrong PIN must not pair.
                        val wrongPin = if (pinString == "000000") "000001" else "000000"
                        KsSyncNative.bindListener("127.0.0.1", 0).use { badListener ->
                            val badFuture = pool.submit<Result<Unit>> {
                                runCatching { KsSyncNative.pairListen(badListener, tvKey, "Lumio TV", pin, 3_000); Unit }
                            }
                            val bad = pairer.pair(tvRenderer.copy(pairPort = badListener.port), wrongPin, "Mac")
                            assertEquals(PairAttempt.WrongCode, bad)
                            assertTrue(badFuture.get(10, TimeUnit.SECONDS).isFailure)
                        }

                        // Real PIN pairs once and stores tokenHash securely.
                        val ok = pairer.pair(tvRenderer, pinString, "Mac")
                        assertTrue(ok is PairAttempt.Paired, "expected Paired, got $ok")
                        listenFuture.get(10, TimeUnit.SECONDS)
                        assertTrue(pairer.isPaired(tvRenderer.id))
                        val tvPeerId = tvStore.peers().single().id
                        assertEquals("Mac", tvStore.peers().single().name)

                        // Reconnect WITHOUT any PIN code using the stored secret.
                        val savedPairing = assertNotNull(pairer.pairingFor(tvRenderer.id))
                        val ready = CountDownLatch(1)
                        val ends = CopyOnWriteArrayList<LiveResult>()
                        val sender = QuickSender(
                            InetSocketAddress(InetAddress.getLoopbackAddress(), tv.port),
                            savedPairing, "Mac",
                            onReady = ready::countDown, onEnd = { ends += it },
                        )
                        sender.format(pattern.format)
                        sender.start()
                        assertTrue(ready.await(3, TimeUnit.SECONDS), "paired sender should connect without code; ended=$ends")
                        sender.frame(pattern.frame(0, true), 1000, true)
                        val deadline = System.currentTimeMillis() + 3000
                        while (show.frames.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
                        assertEquals(1, show.frames.size)
                        sender.close()
                        val endDeadline = System.currentTimeMillis() + 3000
                        while (ends.isEmpty() && System.currentTimeMillis() < endDeadline) Thread.sleep(10)

                        // Forget this device on the TV -> sender must be rejected with WrongCode!
                        assertTrue(tvStore.forget(tvPeerId))
                        val rejected = CopyOnWriteArrayList<LiveResult>()
                        val afterForget = QuickSender(
                            InetSocketAddress(InetAddress.getLoopbackAddress(), tv.port),
                            savedPairing, "Mac",
                            onEnd = { rejected += it },
                        )
                        afterForget.start()
                        val rejectDeadline = System.currentTimeMillis() + 3000
                        while (rejected.isEmpty() && System.currentTimeMillis() < rejectDeadline) Thread.sleep(10)
                        assertEquals(listOf(LiveResult.WrongCode), rejected.toList())
                    }
                }
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test fun notPairingAndTooManyTriesAreDistinguishedFromWrongCode() {
        assertTrue(LiveSyncNative.ensureLoaded(), "libks_sync must load in desktopTest")
        val dir = Files.createTempDirectory("ks-beam-pair-reasons").toFile()
        try {
            val store = LivePairingStore(File(dir, "s.enc"), MemoryBox())
            val dummy = object : PlaybackTarget {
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
            RendererServer("Already Paired TV", "uuid:paired-tv", dummy, InetAddress.getLoopbackAddress(), livePort = 41234, pairPort = { null }).use { server ->
                val tv = assertNotNull(DeviceDescription.fetch(server.location)).copy(pairPort = 54321)
                val pairer = KsSyncPairer(store)
                assertEquals(PairAttempt.NotPairing, pairer.pair(tv, "123456", "Mac"))
                // Exhaust the 10-per-hour limit.
                repeat(PairingGuard.JOINS_PER_HOUR - 1) {
                    assertEquals(PairAttempt.NotPairing, pairer.pair(tv, "123456", "Mac"))
                }
                assertEquals(PairAttempt.TooManyTries, pairer.pair(tv, "123456", "Mac"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun deviceNamesAreCappedTo512Utf8BytesAndRoundTrip() {
        val dir = Files.createTempDirectory("ks-beam-name-cap").toFile()
        try {
            val longHindi = "टीवी ".repeat(100) // > 512 UTF-8 bytes
            assertTrue(longHindi.toByteArray(Charsets.UTF_8).size > LivePairingStore.MAX_STRING_BYTES)
            val file = File(dir, "p.enc")
            val store = LivePairingStore(file, MemoryBox())
            store.ownPkcs8 { ByteArray(48) }
            store.put(PairedDevice("tv-long", longHindi, ByteArray(32), ByteArray(32)))

            val reopened = LivePairingStore(file, MemoryBox())
            val savedName = reopened.peers().single().name
            assertTrue(savedName.toByteArray(Charsets.UTF_8).size <= LivePairingStore.MAX_STRING_BYTES)
            assertTrue(savedName.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun windowsStoreLivesUnderAppDataOutsideInstallDir() {
        val prod = com.ks.beam.desktop.DesktopSecretBox.storeDirectory(
            os = "Windows 11", dev = false, userHome = "C:\\Users\\test", appData = "C:\\Users\\test\\AppData\\Roaming",
        )
        val dev = com.ks.beam.desktop.DesktopSecretBox.storeDirectory(
            os = "Windows 11", dev = true, userHome = "C:\\Users\\test", appData = "C:\\Users\\test\\AppData\\Roaming",
        )
        assertEquals("C:\\Users\\test\\AppData\\Roaming" + File.separator + "com.ks.beam", prod?.path)
        assertEquals("C:\\Users\\test\\AppData\\Roaming" + File.separator + "com.ks.beam.dev", dev?.path)
    }
}
