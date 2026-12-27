package com.ks.beam.core.live

import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.MediaServer
import com.ks.beam.core.RecordingTarget
import com.ks.beam.core.Renderer
import com.ks.beam.core.receiver.RendererServer
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The slow way: the transport stream packet by packet, and how it is served (specs/live.md, section 3). */
class LiveTsTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val pattern = TestPattern(20, 12)

    private class Unit(val data: ByteArray, val pts: Long, val pcr: Long, val random: Boolean)

    /** Reads a stream strictly: every rule a player may rely on is checked for every packet. */
    private class TsReader(stream: ByteArray) {
        val units = mutableListOf<Unit>()
        val clocks = mutableListOf<Long>()
        val pids = mutableMapOf<Int, Int>()

        init {
            assertEquals(0, stream.size % 188, "whole packets")
            val counters = mutableMapOf<Int, Int>()
            var pes = byteArrayOf()
            var pcr = 0L
            var random = false
            var tables = 0
            fun flush() { if (pes.isNotEmpty()) units += unit(pes, pcr, random) }
            for (p in 0 until stream.size / 188) {
                val b = stream.copyOfRange(p * 188, p * 188 + 188)
                fun u(i: Int) = b[i].toInt() and 0xFF
                assertEquals(0x47, u(0), "sync byte of packet $p")
                assertEquals(0, u(1) and 0x80, "no error mark")
                val start = u(1) and 0x40 != 0
                val pid = (u(1) and 0x1F shl 8) or u(2)
                val hasField = u(3) and 0x20 != 0
                val hasPayload = u(3) and 0x10 != 0
                assertEquals(0, u(3) and 0xC0, "not scrambled")
                pids.merge(pid, 1, Int::plus)
                val counter = u(3) and 15
                counters[pid]?.let { assertEquals(if (hasPayload) (it + 1) and 15 else it, counter, "counter of packet $p, PID $pid") }
                if (hasPayload || pid in counters) counters[pid] = counter
                var at = 4
                if (hasField) {
                    val length = u(4)
                    assertTrue(if (hasPayload) length <= 182 else length == 183, "field length $length in packet $p")
                    if (length > 0) {
                        val flags = u(5)
                        var i = 6
                        if (flags and 0x10 != 0) {
                            val base = (u(6).toLong() shl 25) or (u(7).toLong() shl 17) or (u(8).toLong() shl 9) or (u(9).toLong() shl 1) or (u(10).toLong() shr 7)
                            clocks.lastOrNull()?.let { assertTrue(base > it, "the clock moves on in packet $p") }
                            clocks += base
                            i = 12
                        }
                        if (start && pid == TsMuxer.VIDEO_PID) assertTrue(flags and 0x10 != 0, "every frame has a clock")
                        for (j in i until 5 + length) assertEquals(0xFF, u(j), "stuffing")
                    }
                    at = 5 + length
                }
                if (!hasPayload) continue
                when (pid) {
                    TsMuxer.PAT_PID, TsMuxer.PMT_PID -> {
                        assertTrue(start)
                        assertEquals(0, u(4))
                        val length = 3 + ((u(6) and 0x0F shl 8) or u(7))
                        val section = b.copyOfRange(5, 5 + length)
                        assertEquals(0, TsMuxer.crc32(section), "checksum")
                        for (j in 5 + length until 188) assertEquals(0xFF, u(j))
                        if (pid == TsMuxer.PAT_PID) {
                            assertEquals(0x00, u(5))
                            assertEquals(TsMuxer.PMT_PID, (section[10].toInt() and 0x1F shl 8) or (section[11].toInt() and 0xFF))
                        } else {
                            assertEquals(0x02, u(5))
                            assertEquals(TsMuxer.VIDEO_PID, (section[8].toInt() and 0x1F shl 8) or (section[9].toInt() and 0xFF), "clock PID")
                            assertEquals(0x1B, section[12].toInt(), "H.264")
                            assertEquals(TsMuxer.VIDEO_PID, (section[13].toInt() and 0x1F shl 8) or (section[14].toInt() and 0xFF))
                        }
                        tables++
                    }
                    TsMuxer.VIDEO_PID -> {
                        assertTrue(tables >= 2, "tables before the picture")
                        if (start) {
                            flush()
                            pes = byteArrayOf()
                            pcr = clocks.last()
                            random = u(5) and 0x40 != 0
                        }
                        pes += b.copyOfRange(at, 188)
                    }
                    else -> throw AssertionError("PID $pid")
                }
            }
            flush()
        }

        private fun unit(pes: ByteArray, pcr: Long, random: Boolean): Unit {
            fun u(i: Int) = pes[i].toLong() and 0xFF
            assertContentEquals(byteArrayOf(0, 0, 1, 0xE0.toByte()), pes.copyOf(4))
            assertEquals(0x80, u(7).toInt(), "a show time only")
            assertEquals(5, u(8).toInt())
            assertEquals(0x21, u(9).toInt() and 0xF1)
            assertTrue(u(11) and 1 == 1L && u(13) and 1 == 1L)
            val pts = (u(9) shr 1 and 7 shl 30) or (u(10) shl 22) or (u(11) shr 1 shl 15) or (u(12) shl 7) or (u(13) shr 1)
            return Unit(pes.copyOfRange(14, pes.size), pts, pcr, random)
        }
    }

    @Test fun everyPacketIsRight() {
        val muxer = TsMuxer()
        val out = java.io.ByteArrayOutputStream()
        // Every length near a packet's edge, so each kind of stuffing comes up.
        val frames = (1..420).map { size -> ByteArray(size) { (it * 31 + size).toByte() } } + (0 until 30).map { pattern.frame(it, it % 10 == 0) }
        frames.forEachIndexed { i, f ->
            out.write(muxer.frame(f, i * 16_667L, i % 10 == 0))
            if (i % 7 == 0) out.write(muxer.clock(i * 16_667L + 5000))
        }
        val ts = TsReader(out.toByteArray())
        assertEquals(frames.size, ts.units.size)
        frames.forEachIndexed { i, f ->
            val u = ts.units[i]
            assertContentEquals(f, u.data, "frame $i")
            assertEquals(i * 16_667L * 9 / 100, u.pcr)
            assertEquals((i * 16_667L + 100_000) * 9 / 100, u.pts)
            assertEquals(i % 10 == 0, u.random)
        }
        // At 60 frames a second: the tables at least every 0.12 s.
        assertTrue(ts.pids.getValue(TsMuxer.PAT_PID) >= frames.size / 7)
    }

    @Test fun timesGoRoundAfterA33BitClock() {
        val muxer = TsMuxer()
        val late = (1L shl 33) * 100 / 9 - 50_000 // the show time is past the end, the clock is not
        val ts = TsReader(muxer.frame(byteArrayOf(1, 2, 3), late, true))
        assertTrue(ts.units.single().pcr > (1L shl 33) - 10_000)
        assertTrue(ts.units.single().pts < 10_000)
    }

    @Test fun keyframesCarryTheirFormat() {
        val key = pattern.frame(0, true)
        val unit = H264.accessUnit(key, true, pattern.format)
        assertEquals(listOf(H264.AUD, H264.SPS, H264.PPS, H264.IDR), H264.headUnits(unit).map { it.second })
        assertContentEquals(unit, H264.accessUnit(unit, true, pattern.format), "nothing is added twice")
        assertEquals(listOf(H264.AUD, 1), H264.headUnits(H264.accessUnit(pattern.frame(1, false), false, pattern.format)).map { it.second })
        // A delimiter is there but the format is not: it goes between them.
        val delimited = byteArrayOf(0, 0, 0, 1, 9, 0x10) + key
        assertEquals(listOf(H264.AUD, H264.SPS, H264.PPS, H264.IDR), H264.headUnits(H264.accessUnit(delimited, true, pattern.format)).map { it.second })
        assertContentEquals(H264.nal(H264.withStart(pattern.format.sps)), pattern.format.sps)
    }

    /** Reads what a player gets from [url] for [ms]. */
    private fun play(url: String, ms: Long): Future<ByteArray> = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }.submit<ByteArray> {
        val out = java.io.ByteArrayOutputStream()
        val c = URL(url).openConnection() as HttpURLConnection
        c.inputStream.use { it.readFor(ms, out) }
        out.toByteArray()
    }

    private fun InputStream.readFor(ms: Long, out: java.io.ByteArrayOutputStream) {
        val end = System.nanoTime() + ms * 1_000_000
        val buffer = ByteArray(8192)
        while (System.nanoTime() < end) {
            val n = read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
    }

    private fun whole(b: ByteArray) = b.copyOf(b.size / 188 * 188)

    @Test fun aPlayerThatJoinsLateGetsAKeyframeAndAStillPictureGoesOn() {
        val ts = LiveTs("Mac.ts", stillAfterMs = 100, clockEveryMs = 20)
        var keys = 0
        MediaServer(loopback).use { server ->
            val url = server.publish(ts)
            ts.format(pattern.format)
            fun nowUs() = System.nanoTime() / 1000 // times as a capture gives them
            ts.frame(pattern.frame(0, true), nowUs(), true)
            ts.frame(pattern.frame(1, false), nowUs(), false)
            ts.needKeyframe = { keys++; ts.frame(pattern.frame(2, true), nowUs(), true) } // as the capture does
            Thread.sleep(300)
            val got = TsReader(whole(play(url, 900).get(5, TimeUnit.SECONDS)))
            assertTrue(keys == 1, "asked once: $keys")
            assertTrue(got.units.size >= 4, "a still picture is repeated: ${got.units.size}")
            assertTrue(got.units.all { it.random })
            val shown = H264.accessUnit(pattern.frame(2, true), true, pattern.format).size
            assertTrue(got.units.dropLast(1).all { it.data.size == shown })
            assertTrue(got.units.zipWithNext().all { (a, b) -> b.pts > a.pts })
            // The clock is never silent for longer than MPEG allows (0.1 s).
            assertTrue(got.clocks.zipWithNext().maxOf { (a, b) -> b - a } < 9000, "clock gaps ${got.clocks.zipWithNext().maxOf { (a, b) -> b - a } / 90} ms")
        }
    }

    @Test fun theStreamIsServedAsLive() {
        val ts = LiveTs("My Mac.ts")
        ts.format(pattern.format)
        ts.frame(pattern.frame(0, true), 0, true)
        MediaServer(loopback).use { server ->
            val url = URL(server.publish(ts))
            Socket(loopback, url.port).use { s ->
                s.soTimeout = 3000
                s.getOutputStream().write("GET ${url.path} HTTP/1.1\r\nHost: x\r\nRange: bytes=0-\r\n\r\n".toByteArray())
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(s.getInputStream().read().toChar())
                assertTrue(head.startsWith("HTTP/1.1 200 OK"), "a range is answered with the stream from now on")
                assertContains(head, "Content-Type: video/mp2t")
                assertContains(head, "DLNA.ORG_OP=00")
                assertContains(head, "DLNA.ORG_FLAGS=8D1000")
                assertFalse("Content-Length" in head)
                assertEquals(0x47, s.getInputStream().read())
            }
            val c = url.openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            assertEquals(200, c.responseCode)
            val end = play(url.toString(), 5000)
            Thread.sleep(200)
            ts.close()
            end.get(2, TimeUnit.SECONDS) // the end of the stream ends the answer
            assertEquals(503, (url.openConnection() as HttpURLConnection).responseCode)
        }
    }

    @Test fun aPlayerThatStopsReadingSkipsAhead() {
        val ts = LiveTs("Mac.ts", waitingFrames = 10)
        ts.format(pattern.format)
        val stream = ts.openAt(0)
        ts.needKeyframe = {}
        for (i in 0 until 200) ts.frame(pattern.frame(i, i % 50 == 0), i * 16_000L, i % 50 == 0)
        val first = ByteArray(188 * 3).also { java.io.DataInputStream(stream).readFully(it) }
        val out = java.io.ByteArrayOutputStream().apply { write(first) }
        ts.frame(pattern.frame(200, true), 200 * 16_000L, true)
        while (out.size() < 60_000) { val b = ByteArray(188); java.io.DataInputStream(stream).readFully(b); out.write(b); if (ts.length == 0L) break }
        val got = TsReader(out.toByteArray())
        assertEquals((200 * 16_000L) * 9 / 100, got.units.first { it.pcr > 150 * 1440 }.pcr.let { if (it >= 200 * 1440) it else 200 * 1440L })
        assertTrue(got.units.size < 20, "old frames are left out: ${got.units.size}")
        stream.close()
        assertTrue(ts.opened)
    }

    private class FakeScreen : ScreenSource {
        val pattern = TestPattern(20, 12)
        @Volatile var closed = false
        @Volatile var sink: LiveSink? = null
        val whats = CopyOnWriteArrayList<LiveWhat>()
        override fun permitted() = true
        override fun askPermission() {}
        override fun canAddScreen() = true
        override fun windows() = listOf(LiveWindow(1, "App", "Window"))
        override fun displays() = listOf(1L)
        override fun start(what: LiveWhat, sink: LiveSink): LiveCapture {
            whats += what
            this.sink = sink
            sink.format(pattern.format)
            sink.frame(pattern.frame(0, true), 0, true)
            return object : LiveCapture {
                override fun requestKeyframe() { sink.frame(pattern.frame(1, true), 100_000, true) }
                override fun move(area: LiveArea) {}
                override fun close() { closed = true }
            }
        }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        repeat(600) { if (check()) return; Thread.sleep(10) }
        throw AssertionError(what)
    }

    @Test fun aScreenIsCastToAPlayerWithoutOurApp() {
        FakeRenderer(fetchAndStop = false).use { projector ->
            val renderer = assertNotNull(DeviceDescription.fetch(projector.location))
            val screen = FakeScreen()
            val ends = CopyOnWriteArrayList<LiveResult>()
            val cast = LiveCast(renderer, screen, LiveWhat.Whole(1), LiveWay.Slow, "My Mac", onEnd = { ends += it }, serverFor = { MediaServer(loopback) }, noPlayerMs = 700)
            cast.start()
            waitFor("play") { projector.actions.any { it.first == "Play" } }
            val body = projector.actions.first { it.first == "SetAVTransportURI" }.second
            assertContains(body, "video/mp2t:DLNA.ORG_OP=00")
            assertContains(body, "videoBroadcast")
            assertFalse("size=" in body)
            val url = Regex("<CurrentURI>(.*?)</CurrentURI>").find(body)!!.groupValues[1]
            assertTrue(TsReader(whole(play(url, 300).get(3, TimeUnit.SECONDS))).units.isNotEmpty())
            waitFor("the player is gone") { ends.toList() == listOf(LiveResult.StoppedOnTv) }
            waitFor("the capture is closed") { screen.closed }
            waitFor("stop") { projector.actions.last().first == "Stop" }
        }
    }

    @Test fun aScreenIsCastToOurApp() {
        val events = CopyOnWriteArrayList<String>()
        val show = object : LiveShow {
            override fun started(name: String) { events += "started $name" }
            override fun format(f: LiveFormat) { events += "format" }
            override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) { events += "frame" }
            override fun lost() {}
            override fun back() {}
            override fun ended(reason: ShowEnd) { events += "ended $reason" }
        }
        QuickReceiver({ DevOnlyCodePairing("000001") }, show).use { quick ->
            RendererServer("TV", "uuid:live", RecordingTarget(), loopback, livePort = quick.port).use { server ->
                val renderer = assertNotNull(DeviceDescription.fetch(server.location))
                assertEquals(quick.port, renderer.livePort)
                assertEquals(LiveWay.Quick, LiveWay.of(renderer, quickAllowed = true))
                assertEquals(LiveWay.Slow, LiveWay.of(renderer, quickAllowed = false), "a release sender uses the TV's player")
                val screen = FakeScreen()
                val ends = CopyOnWriteArrayList<LiveResult>()
                LiveCast(renderer, screen, LiveWhat.Window(1), LiveWay.Quick, "Mac", DevOnlyCodePairing("000001"), onEnd = { ends += it }).start()
                waitFor("a frame") { "frame" in events }
                assertEquals(listOf<LiveWhat>(LiveWhat.Window(1)), screen.whats.toList())
                screen.sink!!.ended(LiveEnd.WindowClosed)
                waitFor("ended") { "ended Stopped" in events && screen.closed }
                assertEquals(listOf(LiveResult.WindowClosed), ends.toList())

                val refused = FakeScreen()
                LiveCast(renderer, refused, LiveWhat.Window(1), LiveWay.Quick, "Mac", DevOnlyCodePairing("000002"), onEnd = { ends += it }).start()
                waitFor("refused") { ends.last() == LiveResult.WrongCode }
                assertTrue(refused.whats.isEmpty(), "nothing is captured before the TV accepts")
            }
        }
    }

    @Test fun waysAreToldApart() {
        val plain = Renderer("id", "TV", "", "", "http://127.0.0.1:1/avt", "avt")
        assertEquals(LiveWay.Slow, LiveWay.of(plain))
        assertNull(plain.livePort)
        assertTrue(LiveWay.playsVideo("http-get:*:audio/mpeg:*,http-get:*:video/mpeg:DLNA.ORG_PN=X"))
        assertTrue(LiveWay.playsVideo("http-get:*:*:*"))
        assertTrue(LiveWay.playsVideo(""), "a device that says nothing may still play")
        assertFalse(LiveWay.playsVideo("http-get:*:audio/mpeg:*,http-get:*:image/jpeg:*"))
        // Versions we do not know are not a quick TV.
        val xml = """<root xmlns="urn:schemas-upnp-org:device-1-0"><device><serviceList><service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/a</controlURL></service></serviceList>
            <k:X_KSLIVE xmlns:k="urn:kslabs-apps:beam-live" version="V">P</k:X_KSLIVE></device></root>"""
        fun port(version: String, port: String) =
            DeviceDescription.parse(xml.replace("\"V\"", "\"$version\"").replace(">P<", ">$port<").toByteArray(), "http://127.0.0.1/desc.xml")!!.livePort
        assertEquals(4000, port("1", "4000"))
        assertNull(port("2", "4000"))
        assertNull(port("1", "70000"))
        assertNull(port("1", "x"))
    }

    /** Writes a sample for a look with another tool: KS_BEAM_TS_OUT=<folder named aiDevTest>. */
    @Test fun writesASample() {
        val folder = System.getenv("KS_BEAM_TS_OUT") ?: return
        val big = TestPattern()
        val muxer = TsMuxer()
        File(folder, "pattern.ts").outputStream().use { out ->
            for (i in 0 until 180) {
                val key = i % 60 == 0
                out.write(muxer.frame(H264.accessUnit(big.frame(i, key), key, big.format), i * 16_667L, key))
            }
        }
    }
}
