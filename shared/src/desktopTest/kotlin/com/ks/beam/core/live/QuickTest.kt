package com.ks.beam.core.live

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The quick way over loopback, with a made-up picture (specs/live.md, section 2). */
class QuickTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val limits = LiveLimits(connectMs = 1000, silentMs = 600, aliveMs = 100, retryMs = 1500, retryEveryMs = 100, askKeyEveryMs = 100)
    private val pattern = TestPattern(20, 12)

    private class Got(val data: ByteArray, val ptsUs: Long, val key: Boolean, val atNs: Long)

    private class Screen(private val frameMs: Long = 0) : LiveShow {
        val events = CopyOnWriteArrayList<String>()
        val frames = CopyOnWriteArrayList<Got>()
        @Volatile var format: LiveFormat? = null
        override fun started(name: String) { events += "started $name" }
        override fun format(f: LiveFormat) { format = f }
        override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) {
            frames += Got(annexB, ptsUs, key, receivedNs)
            if (frameMs > 0) Thread.sleep(frameMs)
        }
        override fun lost() { events += "lost" }
        override fun back() { events += "back" }
        override fun ended(reason: ShowEnd) { events += "ended $reason" }
    }

    private inner class Pair(
        screen: Screen, codeTyped: String = "123456", port: (Int) -> Int = { it }, name: String = "Mac", limits: LiveLimits = this.limits,
        tv: QuickReceiver? = null, val wrong: MutableList<Int> = CopyOnWriteArrayList(),
    ) : AutoCloseable {
        val tv = tv ?: QuickReceiver({ DevOnlyCodePairing("123456") }, screen, { wrong += 1 }, limits)
        val ready = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val ends = CopyOnWriteArrayList<LiveResult>()
        val losses = CopyOnWriteArrayList<Boolean>()
        @Volatile var keysAsked = 0
        val sender = QuickSender(
            InetSocketAddress(loopback, port(this.tv.port)), DevOnlyCodePairing(codeTyped), name,
            onReady = ready::countDown, onLost = { losses += it }, onEnd = { ends += it }, limits = limits,
        ).also { it.needKeyframe = { keysAsked++; asked.countDown() }; it.format(pattern.format); it.start() }

        fun awaitReady() = assertTrue(ready.await(3, TimeUnit.SECONDS), "ready; ended $ends")
        override fun close() { sender.close(); tv.close() }
    }

    private fun waitFor(what: String, ms: Long = 5000, check: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (check()) return; Thread.sleep(5) }
        throw AssertionError("not in $ms ms: $what")
    }

    @Test fun framesArriveWholeAndInOrder() {
        val screen = Screen()
        Pair(screen).use { p ->
            p.awaitReady()
            assertTrue(p.asked.await(1, TimeUnit.SECONDS), "a keyframe is asked for at the start")
            val sent = (0 until 300).map { pattern.frame(it, it == 0) }
            sent.forEachIndexed { i, f -> p.sender.frame(f, i * 1000L, i == 0); waitFor("frame $i") { screen.frames.size == i + 1 } }
            sent.forEachIndexed { i, f ->
                assertContentEquals(f, screen.frames[i].data)
                assertEquals(i * 1000L, screen.frames[i].ptsUs)
                assertEquals(i == 0, screen.frames[i].key)
            }
            assertContentEquals(pattern.format.sps, screen.format!!.sps)
            assertEquals(pattern.width, screen.format!!.width)
            p.sender.close()
            waitFor("the end") { screen.events.toList() == listOf("started Mac", "ended Stopped") }
            waitFor("the sender's end") { p.ends.toList() == listOf(LiveResult.Stopped) }
        }
    }

    @Test fun aStillPictureKeepsTheConnection() {
        val screen = Screen()
        Pair(screen).use { p ->
            p.awaitReady()
            p.sender.frame(pattern.frame(0, true), 0, true)
            Thread.sleep(1500) // more than twice the silence that counts as lost
            assertEquals(listOf("started Mac"), screen.events.toList())
            p.sender.frame(pattern.frame(1, false), 1, false)
            waitFor("the next frame") { screen.frames.size == 2 }
        }
    }

    @Test fun aSlowTvGetsNewFramesNotOldOnes() {
        val screen = Screen(frameMs = 40)
        val small = limits.copy(sendBuffer = 8 * 1024, receiveBuffer = 8 * 1024, silentMs = 3000)
        Pair(screen, limits = small).use { p ->
            p.awaitReady()
            // 60 a second, 60 KB each, to a TV that takes 25: far more than it can take.
            var keyWanted = true
            p.sender.needKeyframe = { keyWanted = true }
            val filler = ByteArray(60_000) { 7 }
            val start = System.nanoTime()
            var number = 0
            while (number < 240) {
                val at = (System.nanoTime() - start) / 1000
                val key = keyWanted
                keyWanted = false
                p.sender.frame(filler, at, key)
                number++
                Thread.sleep(16)
            }
            val got = screen.frames.toList()
            assertTrue(p.sender.dropped > 50, "dropped ${p.sender.dropped}")
            assertTrue(got.size in 20..200, "arrived ${got.size}")
            assertEquals(got.map { it.ptsUs }.sorted(), got.map { it.ptsUs }, "in order")
            // Every gap is followed by a keyframe, and the delay does not grow.
            assertTrue(got.count { it.key } > 2)
            val late = got.drop(got.size / 2).map { (it.atNs - start) / 1000 - it.ptsUs }.sorted()
            println("slow TV: ${got.size} of $number shown, ${p.sender.dropped} dropped, ${late[late.size / 2] / 1000} ms late (median), ${late.last() / 1000} ms (most)")
            assertTrue(late.last() < 450_000, "latest: ${late.last()} us")
        }
    }

    @Test fun afterAGapOnlyAKeyframeIsTaken() {
        val q = FrameQueue(maxFrames = 2, maxAgeMs = 100)
        fun f(n: Long, key: Boolean = false, ms: Long = n) = LiveFrame(byteArrayOf(n.toByte()), n, key, ms * 1_000_000)
        assertFalse(q.offer(f(0)), "nothing before the first keyframe")
        assertTrue(q.offer(f(1, key = true)))
        assertTrue(q.offer(f(2)))
        assertFalse(q.offer(f(3)), "too many wait")
        assertTrue(q.waitingForKey)
        assertEquals(1, q.poll(0)?.ptsUs, "the waiting keyframe is still sent")
        assertNull(q.poll(0))
        assertFalse(q.offer(f(4)))
        assertTrue(q.offer(f(5, key = true)))
        assertEquals(5, q.poll(0)?.ptsUs)
        assertTrue(q.offer(f(6)))
        assertFalse(q.offer(f(7, ms = 200)), "the waiting frame is too old")
        assertTrue(q.isEmpty)
        assertEquals(6, q.dropped, "0, 2, 3, 4, 6 and 7")
        assertTrue(q.offer(f(8, key = true)) && q.poll(0) != null && q.offer(f(9)))
        assertNull(q.poll(200 * 1_000_000L), "it has become too old while it waited")
        assertTrue(q.waitingForKey)
    }

    @Test fun aWrongCodeShowsNothing() {
        val screen = Screen()
        Pair(screen, codeTyped = "123457").use { p ->
            waitFor("the end") { p.ends.isNotEmpty() }
            assertEquals(listOf(LiveResult.WrongCode), p.ends.toList())
            assertEquals(1, p.wrong.size)
            assertTrue(screen.events.isEmpty() && screen.frames.isEmpty())
        }
    }

    @Test fun nothingListensThere() {
        // Held but never listening: a port that was only given back can be somebody else's by now.
        java.net.Socket().use { held ->
            held.bind(InetSocketAddress(loopback, 0))
            Pair(Screen(), port = { held.localPort }).use { p ->
                waitFor("the end") { p.ends.toList() == listOf(LiveResult.NoConnection) }
            }
        }
    }

    @Test fun aSecondDeviceIsRefusedWhileOneShows() {
        val screen = Screen()
        val firstPairing = PairedLivePairing(ByteArray(32) { 1 })
        val secondPairing = PairedLivePairing(ByteArray(32) { 2 })
        QuickReceiver.forPairings({ listOf(firstPairing, secondPairing) }, screen, limits = limits).use { tv ->
            val firstReady = CountDownLatch(1)
            val secondEnds = CopyOnWriteArrayList<LiveResult>()
            val first = QuickSender(InetSocketAddress(loopback, tv.port), firstPairing, "First", onReady = firstReady::countDown, limits = limits)
            val second = QuickSender(InetSocketAddress(loopback, tv.port), secondPairing, "Other", onEnd = { secondEnds += it }, limits = limits)
            try {
                first.format(pattern.format); first.start()
                assertTrue(firstReady.await(3, TimeUnit.SECONDS))
                second.format(pattern.format); second.start()
                waitFor("busy") { secondEnds.toList() == listOf(LiveResult.Busy) }
                second.close()
                first.frame(pattern.frame(0, true), 0, true)
                waitFor("the first goes on") { screen.frames.size == 1 }
                assertEquals(listOf("started First"), screen.events.toList())
            } finally {
                second.close(); first.close()
            }
        }
    }

    @Test fun stopOnTheTvEndsBothAndStaysEnded() {
        val screen = Screen()
        Pair(screen).use { p ->
            p.awaitReady()
            p.tv.stop()
            assertEquals(listOf("started Mac", "ended StoppedHere"), screen.events.toList())
            waitFor("the sender's end") { p.ends.toList() == listOf(LiveResult.StoppedOnTv) }
        }
    }

    @Test fun theTvAsksForAKeyframe() {
        Pair(Screen()).use { p ->
            p.awaitReady()
            p.sender.frame(pattern.frame(0, true), 0, true)
            Thread.sleep(150)
            val before = p.keysAsked
            p.tv.requestKeyframe()
            waitFor("asked again") { p.keysAsked > before }
        }
    }

    @Test fun aChangedMessageEndsTheSession() = broken { message -> listOf(message.clone().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }) }

    @Test fun aRepeatedMessageEndsTheSession() = broken { message -> listOf(message, message) }

    @Test fun aLeftOutMessageEndsTheSession() = broken { emptyList() }

    /** Changes one frame on its way with [change]: the TV must stop, and show nothing after it. */
    private fun broken(change: (ByteArray) -> List<ByteArray>) {
        val screen = Screen()
        Middle(change).use { middle ->
            Pair(screen, port = middle::to).use { p ->
                p.awaitReady()
                p.sender.frame(pattern.frame(0, true), 0, true)
                waitFor("a frame") { screen.frames.size == 1 }
                middle.armed = true
                var n = 1
                waitFor("the end") {
                    p.sender.frame(pattern.frame(n, false), n++.toLong(), false)
                    Thread.sleep(10)
                    "ended Failed" in screen.events
                }
                val shown = screen.frames.size
                assertTrue(shown <= 2 + n)
                assertEquals((0 until shown).map { it.toLong() }, screen.frames.map { it.ptsUs }, "nothing changed or repeated was shown")
            }
        }
    }

    @Test fun aLostConnectionComesBack() {
        val screen = Screen()
        Middle { listOf(it) }.use { middle ->
            Pair(screen, port = middle::to).use { p ->
                p.awaitReady()
                p.sender.frame(pattern.frame(0, true), 0, true)
                waitFor("a frame") { screen.frames.size == 1 }
                middle.cut()
                waitFor("lost and back") { screen.events.toList().let { "back" in it } && p.losses.toList() == listOf(true, false) }
                p.sender.frame(pattern.frame(1, false), 1, false) // cannot be shown on its own
                p.sender.frame(pattern.frame(2, true), 2, true)
                waitFor("the next keyframe") { screen.frames.size == 2 }
                assertEquals(2, screen.frames[1].ptsUs)
                assertTrue(p.ends.isEmpty())
            }
        }
    }

    @Test fun aConnectionLostForLongEndsOnBothSides() {
        val screen = Screen()
        val middle = Middle { listOf(it) }
        Pair(screen, port = middle::to).use { p ->
            p.awaitReady()
            val from = System.nanoTime()
            middle.close()
            waitFor("the sender's end") { p.ends.toList() == listOf(LiveResult.NetworkLost) }
            val ms = (System.nanoTime() - from) / 1_000_000
            assertTrue(ms in 1400..3500, "after $ms ms")
            waitFor("the TV's end") { "ended NetworkLost" in screen.events }
        }
    }

    /** A cable pulled out: no goodbye, only silence. */
    @Test fun silenceCountsAsLost() {
        val screen = Screen()
        Middle { listOf(it) }.use { middle ->
            Pair(screen, port = middle::to).use { p ->
                p.awaitReady()
                middle.silent = true
                waitFor("lost on both sides") { "lost" in screen.events && true in p.losses }
            }
        }
    }

    @Test fun hugeAndTinyLengthsAreRefused() {
        val screen = Screen()
        QuickReceiver({ DevOnlyCodePairing("123456") }, screen, limits = limits).use { tv ->
            for (length in listOf(Int.MAX_VALUE, -1, 0, 16, LiveWire.MAX_SMALL + 1)) {
                Socket(loopback, tv.port).use { s ->
                    s.soTimeout = 2000
                    s.getOutputStream().write(LiveWire.hello(ByteArray(32)))
                    DataInputStream(s.getInputStream()).readFully(ByteArray(LiveWire.HELLO_BYTES))
                    s.getOutputStream().write(ByteArray(4).also { putInt(it, 0, length) })
                    assertTrue(runCatching { s.getInputStream().read() }.getOrDefault(-1) == -1, "hung up on length $length")
                }
            }
            // Not our protocol at all, and one that says nothing.
            Socket(loopback, tv.port).use { s ->
                s.soTimeout = 2000
                s.getOutputStream().write("GET / HTTP/1.1\r\nHost: tv.example.local\r\n\r\n".toByteArray())
                assertTrue(runCatching { s.getInputStream().read() }.getOrDefault(-1) == -1)
            }
            Socket(loopback, tv.port).use { s ->
                s.soTimeout = 2000
                assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
            }
        }
        assertTrue(screen.events.isEmpty())
    }

    @Test fun oversizedLengthInARunningSessionEndsIt() {
        val open = LiveSeal(ByteArray(16))
        val tooLong = ByteArray(4).also { putInt(it, 0, LiveWire.MAX_TO_TV + 1) }
        assertFailsWith<LiveBrokenException> { LiveWire.read(tooLong.inputStream(), open, LiveWire.MAX_TO_TV) }
        assertFailsWith<IllegalArgumentException> { LiveSeal(ByteArray(16)).seal(LiveWire.FRAME, ByteArray(LiveWire.MAX_TO_TV)) }
    }

    @Test fun brokenFormatsAreRefused() {
        val good = byteArrayOf(LiveWire.FORMAT.toByte()) + LiveWire.format(pattern.format)
        assertEquals(pattern.height, LiveWire.parseFormat(good).height)
        for (n in 1 until good.size) assertFailsWith<LiveBrokenException>("cut to $n") { LiveWire.parseFormat(good.copyOf(n)) }
        assertFailsWith<LiveBrokenException> { LiveWire.parseFormat(good + 0) }
        assertFailsWith<LiveBrokenException> { LiveWire.parseFormat(good.clone().also { it[5] = 0x7F }) }
    }

    @Test fun eachDirectionAndConnectionHasItsOwnKey() {
        val pairing = DevOnlyCodePairing("123456")
        val a = pairing.keys(ByteArray(32), ByteArray(32))
        val b = pairing.keys(ByteArray(32) { 1 }, ByteArray(32))
        assertEquals(4, listOf(a.toTv, a.toSender, b.toTv, b.toSender).map { it.toList() }.toSet().size)
        assertEquals(16, a.toTv.size)
        val seal = LiveSeal(a.toTv)
        assertFalse(seal.seal(1).contentEquals(seal.seal(1)), "the same message is never sealed the same way twice")
    }

    private fun rawStart(port: Int, pairing: LivePairing, sessionId: ByteArray, name: String): Triple<Socket, LiveSeal, LiveSeal> {
        val s = Socket(loopback, port)
        s.soTimeout = 2000
        val n1 = ByteArray(LiveWire.NONCE_BYTES).also(LiveWire.random::nextBytes)
        s.getOutputStream().write(LiveWire.hello(n1))
        val n2 = LiveWire.readHello(s.getInputStream(), System.nanoTime() + 2_000_000_000L)
        val keys = pairing.keys(n1, n2)
        val seal = LiveSeal(keys.toTv)
        val open = LiveSeal(keys.toSender)
        s.getOutputStream().write(seal.seal(LiveWire.START, sessionId, name.toByteArray()))
        return Triple(s, seal, open)
    }

    @Test fun samePairingReplacesLostSession() {
        val screen = Screen()
        val secret = ByteArray(32) { 11 }
        val pairing = PairedLivePairing(secret)
        val samePairingFreshInstance = PairedLivePairing(secret.copyOf())
        QuickReceiver.forPairings({ listOf(pairing) }, screen, limits = limits).use { tv ->
            val (oldSocket, _, oldOpen) = rawStart(tv.port, pairing, ByteArray(LiveWire.SESSION_BYTES) { 1 }, "Old")
            assertEquals(LiveWire.READY, LiveWire.read(oldSocket.getInputStream(), oldOpen, LiveWire.MAX_SMALL)[0].toInt())
            waitFor("first started") { "started Old" in screen.events }
            oldSocket.close()
            waitFor("connection marked lost") { "lost" in screen.events }

            val ready = CountDownLatch(1)
            val ends = CopyOnWriteArrayList<LiveResult>()
            val next = QuickSender(
                InetSocketAddress(loopback, tv.port), samePairingFreshInstance, "New",
                onReady = ready::countDown, onEnd = { ends += it }, limits = limits,
            ).also { it.format(pattern.format); it.start() }
            try {
                assertTrue(ready.await(3, TimeUnit.SECONDS), "expected READY replacing lost session; ends=$ends")
                next.frame(pattern.frame(0, true), 0, true)
                waitFor("frame from replacement") { screen.frames.size == 1 }
                assertEquals(listOf("started Old", "lost", "ended Stopped", "started New"), screen.events.toList())
            } finally {
                next.close()
            }
        }
    }

    @Test fun samePairingReplacesLiveSessionAndIgnoresLateOldMessages() {
        val screen = Screen()
        val secret = ByteArray(32) { 22 }
        val pairing = PairedLivePairing(secret)
        val samePairingFreshInstance = PairedLivePairing(secret.copyOf())
        QuickReceiver.forPairings({ listOf(pairing) }, screen, limits = limits).use { tv ->
            val oldId = ByteArray(LiveWire.SESSION_BYTES) { 5 }
            val (oldSocket, oldSeal, oldOpen) = rawStart(tv.port, pairing, oldId, "Old")
            try {
                assertEquals(LiveWire.READY, LiveWire.read(oldSocket.getInputStream(), oldOpen, LiveWire.MAX_SMALL)[0].toInt())
                waitFor("old started") { "started Old" in screen.events }

                val (newSocket, newSeal, newOpen) = rawStart(tv.port, samePairingFreshInstance, ByteArray(LiveWire.SESSION_BYTES) { 6 }, "New")
                try {
                    assertEquals(LiveWire.READY, LiveWire.read(newSocket.getInputStream(), newOpen, LiveWire.MAX_SMALL)[0].toInt())
                    waitFor("replaced") { screen.events.toList() == listOf("started Old", "ended Stopped", "started New") }

                    // Late END on the replaced socket must not stop the new session.
                    runCatching { oldSocket.getOutputStream().write(oldSeal.seal(LiveWire.END)) }
                    Thread.sleep(150)

                    // New session still receives format + frames cleanly.
                    newSocket.getOutputStream().write(newSeal.seal(LiveWire.FORMAT, LiveWire.format(pattern.format)))
                    newSocket.getOutputStream().write(newSeal.seal(LiveWire.FRAME, LiveWire.frameHead(LiveFrame(byteArrayOf(), 1234L, true, 0L)), pattern.frame(0, true)))
                    waitFor("new frame arrives") { screen.frames.size == 1 }
                    assertEquals(1234L, screen.frames[0].ptsUs)
                    assertEquals(listOf("started Old", "ended Stopped", "started New"), screen.events.toList())
                } finally {
                    newSocket.close()
                }
            } finally {
                oldSocket.close()
            }
        }
    }

    @Test fun replacedSessionReconnectIsRefusedWithStop() {
        val screen = Screen()
        val secret = ByteArray(32) { 33 }
        val pairing = PairedLivePairing(secret)
        QuickReceiver.forPairings({ listOf(pairing) }, screen, limits = limits).use { tv ->
            val oldId = ByteArray(LiveWire.SESSION_BYTES) { 8 }
            val (oldSocket, _, oldOpen) = rawStart(tv.port, pairing, oldId, "Old")
            try {
                assertEquals(LiveWire.READY, LiveWire.read(oldSocket.getInputStream(), oldOpen, LiveWire.MAX_SMALL)[0].toInt())
                waitFor("old started") { "started Old" in screen.events }

                val (newSocket, newSeal, newOpen) = rawStart(tv.port, pairing, ByteArray(LiveWire.SESSION_BYTES) { 9 }, "New")
                try {
                    assertEquals(LiveWire.READY, LiveWire.read(newSocket.getInputStream(), newOpen, LiveWire.MAX_SMALL)[0].toInt())
                    waitFor("replaced") { screen.events.toList() == listOf("started Old", "ended Stopped", "started New") }

                    // Reconnecting with the replaced old session ID must get STOP and leave New intact.
                    val (retrySocket, _, retryOpen) = rawStart(tv.port, pairing, oldId, "Old")
                    try {
                        assertEquals(LiveWire.STOP, LiveWire.read(retrySocket.getInputStream(), retryOpen, LiveWire.MAX_SMALL)[0].toInt())
                    } finally {
                        retrySocket.close()
                    }
                    newSocket.getOutputStream().write(newSeal.seal(LiveWire.FORMAT, LiveWire.format(pattern.format)))
                    newSocket.getOutputStream().write(newSeal.seal(LiveWire.FRAME, LiveWire.frameHead(LiveFrame(byteArrayOf(), 42L, true, 0L)), pattern.frame(0, true)))
                    waitFor("new frame after refused reconnect") { screen.frames.size == 1 }
                    assertEquals(listOf("started Old", "ended Stopped", "started New"), screen.events.toList())
                } finally {
                    newSocket.close()
                }
            } finally {
                oldSocket.close()
            }
        }
    }

    @Test fun aStoppedSessionIsRefusedOutsideTheLock() {
        val screen = Screen()
        val firstPairing = PairedLivePairing(ByteArray(32) { 41 })
        val otherPairing = PairedLivePairing(ByteArray(32) { 42 })
        QuickReceiver.forPairings({ listOf(firstPairing, otherPairing) }, screen, limits = limits).use { tv ->
            val ready = CountDownLatch(1)
            val asked = CountDownLatch(1)
            val keysAsked = java.util.concurrent.atomic.AtomicInteger()
            val first = QuickSender(
                InetSocketAddress(loopback, tv.port), firstPairing, "First",
                onReady = ready::countDown, limits = limits,
            ).also { it.needKeyframe = { keysAsked.incrementAndGet(); asked.countDown() }; it.format(pattern.format); it.start() }
            try {
                assertTrue(ready.await(3, TimeUnit.SECONDS))
                val secondEnds = CopyOnWriteArrayList<LiveResult>()
                val second = QuickSender(
                    InetSocketAddress(loopback, tv.port), otherPairing, "Other",
                    onEnd = { secondEnds += it }, limits = limits,
                ).also { it.format(pattern.format); it.start() }
                try {
                    waitFor("busy") { secondEnds.toList() == listOf(LiveResult.Busy) }
                    val before = keysAsked.get()
                    tv.requestKeyframe()
                    waitFor("first still gets keyframe requests") { keysAsked.get() > before }
                } finally {
                    second.close()
                }
                val (busySocket, _, busyOpen) = rawStart(tv.port, otherPairing, ByteArray(LiveWire.SESSION_BYTES) { 9 }, "Raw")
                busySocket.use {
                    assertEquals(LiveWire.BUSY, LiveWire.read(it.getInputStream(), busyOpen, LiveWire.MAX_SMALL)[0].toInt())
                }
                tv.stop()
                val (afterSocket, _, afterOpen) = rawStart(tv.port, otherPairing, ByteArray(LiveWire.SESSION_BYTES) { 7 }, "Other")
                afterSocket.use {
                    assertEquals(LiveWire.READY, LiveWire.read(it.getInputStream(), afterOpen, LiveWire.MAX_SMALL)[0].toInt())
                }
            } finally {
                first.close()
            }
        }
    }

    @Test fun thisBuildCannotPairByCode() {
        // Only -PksVariant=dev turns the trial pairing on, and the tests run without it.
        assertFalse(DevOnlyCodePairing.allowed)
        assertNull(DevOnlyCodePairing.create("123456"))
    }

    /** Between sender and TV: passes everything on, or with [armed] puts the next frame through [change] once. */
    private inner class Middle(private val change: (ByteArray) -> List<ByteArray>) : AutoCloseable {
        private val server = ServerSocket(0, 5, loopback)
        private val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile private var tvPort = 0
        @Volatile var armed = false
        @Volatile var silent = false

        fun to(port: Int): Int {
            tvPort = port
            thread {
                while (true) {
                    val sender = server.accept()
                    val tv = Socket(loopback, tvPort)
                    sockets += sender; sockets += tv
                    thread {
                        try {
                            val input = DataInputStream(sender.getInputStream())
                            tv.getOutputStream().write(ByteArray(LiveWire.HELLO_BYTES).also(input::readFully))
                            while (true) {
                                val length = input.readInt()
                                val message = ByteArray(4 + length).also { putInt(it, 0, length); input.readFully(it, 4, length) }
                                val pass = if (armed && length > 100) { armed = false; change(message) } else listOf(message)
                                if (!silent) pass.forEach(tv.getOutputStream()::write)
                            }
                        } finally { tv.close(); sender.close() }
                    }
                    thread {
                        val buffer = ByteArray(4096)
                        try {
                            while (true) {
                                val n = tv.getInputStream().read(buffer)
                                if (n < 0) break
                                if (!silent) sender.getOutputStream().write(buffer, 0, n)
                            }
                        } finally { sender.close(); tv.close() }
                    }
                }
            }
            return server.localPort
        }

        fun cut() { sockets.forEach { it.close() }; sockets.clear() }
        override fun close() { server.close(); cut() }
        private fun thread(block: () -> Unit) = Thread { runCatching(block) }.apply { isDaemon = true }.start()
    }
}
