package com.ks.beam.mac.live

import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.desktop.live.KsLive
import com.ks.beam.desktop.live.LiveSessions
import com.ks.beam.desktop.live.NativeScreenSource
import com.ks.beam.desktop.live.parseWindows
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The real encoder and library with made-up pictures: no screen is read and no permission is asked. */
class MacScreenSourceTest {
    private val mac = System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") == "aarch64"
    private val lib by lazy { KsLive.load() }
    private val test get() = TestNative.lib

    private fun start(r: Recorder) = LiveSessions.start(lib, PUSHED, 0, null, r)
    private fun nowUs() = System.nanoTime() / 1000

    @Test fun encodesInOrderAndTheTvCanReadIt() {
        if (!mac) return
        val r = Recorder()
        val s = start(r)
        val late = mutableListOf<Long>()
        test.ks_test_decode_reset()
        repeat(120) { i ->
            val t = nowUs()
            test.ks_test_push(s.number, 1920, 1080, i, t)
            assertTrue(r.awaitFrames(i + 1, 1000), "picture $i waits for the next one")
            late += r.frames[i].atNs / 1000 - t
            assertEquals(t, r.frames[i].ptsUs)
        }
        assertEquals(1, r.formats.size)
        assertEquals("format", r.order.first())
        assertEquals(listOf(0), r.frames.indices.filter { r.frames[it].key }, "keyframes only when asked for")
        val f = r.formats.single()
        val sps = Sps(f.sps)
        println("SPS: profile ${sps.profile}, level ${sps.level}, order type ${sps.orderType}, reference frames ${sps.referenceFrames}, reorder ${sps.reorderFrames}, buffer ${sps.bufferedFrames}, ${sps.width}x${sps.height}")
        assertEquals(1920 to 1080, sps.width to sps.height)
        assertEquals(1920 to 1080, f.width to f.height)
        assertTrue(sps.orderType == 2 || sps.reorderFrames == 0, "the SPS allows reordering")
        for ((i, frame) in r.frames.withIndex()) {
            val p = parts(frame.bytes)
            val types = p.map { it[0].toInt() and 31 }
            if (frame.key) {
                assertEquals(listOf(7, 8), types.take(2))
                assertContentEquals(f.sps, p[0])
                assertContentEquals(f.pps, p[1])
                assertTrue(5 in types)
            } else assertTrue(5 !in types && 7 !in types && 1 in types)
            assertEquals(0, test.ks_test_decode(frame.bytes, frame.bytes.size), "picture $i cannot be decoded")
        }
        val like = test.ks_test_likeness(1920, 1080, 119)
        val ms = late.sorted().map { it / 1000.0 }
        println("120 pictures 1920x1080: made and encoded in ${ms[60]} ms (middle), ${ms[118]} ms (slowest but one); likeness $like dB; ${r.frames.sumOf { it.bytes.size } / 1024} KB")
        assertTrue(like > 28, "the last picture came out wrong: $like dB")
        s.close()
        assertTrue(r.awaitEnd())
    }

    @Test fun aKeyframeOnRequestAlsoWhileThePictureIsStill() {
        if (!mac) return
        val r = Recorder()
        val s = start(r)
        s.requestKeyframe() // before there is a picture: nothing to send yet
        test.ks_test_push(s.number, 1280, 720, 1, nowUs())
        assertTrue(r.awaitFrames(1))
        Thread.sleep(500)
        assertEquals(1, r.frames.size, "something was sent while the picture was still")
        s.requestKeyframe()
        assertTrue(r.awaitFrames(2, 1000))
        assertTrue(r.frames[1].key)
        assertTrue(r.frames[1].ptsUs > r.frames[0].ptsUs)
        test.ks_test_decode_reset()
        assertEquals(0, test.ks_test_decode(r.frames[1].bytes, r.frames[1].bytes.size), "a keyframe must stand alone")
        assertTrue(test.ks_test_likeness(1280, 720, 1) > 28)
        test.ks_test_push(s.number, 1280, 720, 2, nowUs())
        assertTrue(r.awaitFrames(3))
        assertTrue(!r.frames[2].key)
        s.close()
        assertTrue(r.awaitEnd())
    }

    @Test fun aNewSizeStartsWithItsFormatAndAKeyframe() {
        if (!mac) return
        val r = Recorder()
        val s = start(r)
        test.ks_test_push(s.number, 1920, 1080, 1, nowUs())
        assertTrue(r.awaitFrames(1))
        test.ks_test_push(s.number, 1662, 1080, 1, nowUs()) // the shape of a MacBook's screen
        assertTrue(r.awaitFrames(2))
        assertEquals(listOf("format", "frame", "format", "frame"), r.order.toList())
        assertEquals(1662 to 1080, Sps(r.formats[1].sps).let { it.width to it.height })
        assertTrue(r.frames[1].key)
        s.close()
        assertTrue(r.awaitEnd())
    }

    /** 4 seconds at 60 a second: every picture comes out, and the hardest one stays near 8 Mbit/s. */
    private fun fourSeconds(name: String, seed: (Int) -> Int): Pair<Int, Double> {
        val r = Recorder()
        val s = start(r)
        val began = System.nanoTime()
        repeat(240) { i ->
            val due = began + i * 1_000_000_000L / 60
            while (System.nanoTime() < due) Thread.sleep(1)
            test.ks_test_push(s.number, 1920, 1080, seed(i), nowUs())
        }
        val seconds = (System.nanoTime() - began) / 1e9
        Thread.sleep(300)
        val rate = r.frames.sumOf { it.bytes.size } * 8 / seconds / 1e6
        println("$name: 240 pictures in ${"%.2f".format(seconds)} s, ${r.frames.size} out, ${"%.1f".format(rate)} Mbit/s, largest ${r.frames.maxOf { it.bytes.size } / 1024} KB")
        assertTrue(r.frames.zipWithNext().all { (a, b) -> b.ptsUs > a.ptsUs })
        test.ks_test_decode_reset()
        for (f in r.frames) assertEquals(0, test.ks_test_decode(f.bytes, f.bytes.size))
        s.close()
        assertTrue(r.awaitEnd())
        return r.frames.size to rate
    }

    @Test fun sixtyPicturesASecond() {
        if (!mac) return
        val (out, _) = fourSeconds("a page with a moving bar") { it }
        assertTrue(out >= 228, "only $out of 240 pictures came out")
    }

    @Test fun theRateOfTheRunningEncoderChangesWithoutANewStart() {
        if (!mac) return
        val r = Recorder()
        val s = start(r)
        fun twoSeconds(from: Int): Double {
            val began = System.nanoTime()
            val first = r.frames.size
            repeat(120) { i ->
                val due = began + i * 1_000_000_000L / 60
                while (System.nanoTime() < due) Thread.sleep(1)
                test.ks_test_push(s.number, 1920, 1080, -1 - from - i, nowUs())
            }
            Thread.sleep(200)
            return r.frames.drop(first).filter { !it.key }.sumOf { it.bytes.size } * 8 / 2e6
        }
        val at8 = twoSeconds(0)
        s.setBitRate(2_000_000)
        twoSeconds(120) // the encoder's own control needs a moment
        val at2 = twoSeconds(240)
        println("noise: ${"%.1f".format(at8)} Mbit/s, after the change ${"%.1f".format(at2)} Mbit/s")
        assertTrue(at2 < at8 * 0.6, "$at8 then $at2")
        assertEquals(1, r.formats.size)
        assertEquals(1, r.frames.count { it.key })
        s.close()
        assertTrue(r.awaitEnd())
    }

    @Test fun staysNearTheBitRateWithTheHardestPicture() {
        if (!mac) return
        val (_, rate) = fourSeconds("noise") { -1 - it }
        assertTrue(rate < 12, "$rate Mbit/s")
    }

    @Test fun startsAndStops50TimesInTheSameMemory() {
        if (!mac) return
        fun round() {
            val r = Recorder()
            val s = start(r)
            repeat(5) { test.ks_test_push(s.number, 1920, 1080, it, nowUs()) }
            assertTrue(r.awaitFrames(1))
            s.close()
            s.close() // twice does nothing
            assertTrue(r.awaitEnd())
            test.ks_test_push(s.number, 1920, 1080, 9, nowUs()) // too late: no one there
            s.requestKeyframe()
            assertEquals(0, test.ks_test_running(s.number))
            assertEquals(listOf(LiveEnd.Stopped), r.ends.toList())
            assertEquals("ended", r.order.last())
        }
        fun memory(): Double { System.gc(); Thread.sleep(300); return test.ks_test_memory() / 1048576.0 }
        repeat(10) { round() } // Java and the encoder settle first
        val before = memory()
        repeat(50) { round() }
        val after = memory()
        println("50 starts and stops: ${"%.1f".format(before)} MB before, ${"%.1f".format(after)} MB after")
        assertTrue(after - before < 25, "grew from $before to $after MB")
    }

    @Test fun withoutThePrivateClassesThereIsNoSecondScreenAndNoCrash() {
        if (!mac) return
        assertEquals(0, test.ks_test_screen_available("CGVirtualDisplayThatIsGone"))
        assertEquals(0, test.ks_test_screen_available("NSObject"), "a class without our methods must not count")
        assertEquals(test.ks_test_screen_available("CGVirtualDisplay") == 1, NativeScreenSource().canAddScreen())
        println("this Mac can add a screen: ${NativeScreenSource().canAddScreen()}")
    }

    @Test fun fitsThePictureIntoFullHd() {
        if (!mac) return
        fun fit(w: Double, h: Double, scale: Double) = DoubleArray(2).also { test.ks_test_fit(w, h, scale, it) }.toList()
        assertEquals(listOf(1920.0, 1080.0), fit(1920.0, 1080.0, 1.0))
        assertEquals(listOf(1920.0, 1080.0), fit(1920.0, 1080.0, 2.0))
        assertEquals(listOf(800.0, 600.0), fit(400.0, 300.0, 2.0), "never made larger")
        assertEquals(listOf(1660.0, 1080.0), fit(1280.0, 832.0, 2.0)) // 2560 x 1664
        assertEquals(listOf(540.0, 1080.0), fit(700.0, 1400.0, 2.0))
        assertEquals(listOf(100.0, 100.0), fit(101.0, 101.0, 1.0), "even numbers")
        assertEquals(listOf(64.0, 64.0), fit(0.0, Double.NaN, 1.0))
    }

    @Test fun keepsTheRectangleOnTheScreen() {
        if (!mac) return
        fun clamp(x: Double, y: Double, w: Double, h: Double) =
            DoubleArray(4).also { test.ks_test_clamp(x, y, w, h, 1280.0, 832.0, 2.0, it) }.toList()
        assertEquals(listOf(100.0, 50.0, 640.0, 360.0), clamp(100.0, 50.0, 640.0, 360.0))
        assertEquals(listOf(0.0, 472.0, 640.0, 360.0), clamp(-30.0, 900.0, 640.0, 360.0), "moved back in, same size")
        assertEquals(listOf(0.0, 0.0, 1280.0, 832.0), clamp(10.0, 10.0, 5000.0, 5000.0))
        assertEquals(listOf(10.5, 10.0, 640.0, 360.0), clamp(10.4, 10.1, 640.2, 360.1), "whole pixels")
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), clamp(Double.NaN, 0.0, 10.0, 10.0), "invalid area fails closed")
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), clamp(0.0, 0.0, 0.0, 10.0), "zero width fails closed")
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), clamp(0.0, 0.0, 10.0, -5.0), "negative height fails closed")
        assertEquals(32.0, clamp(0.0, 0.0, 1.0, 1.0)[2])
    }

    @Test fun readsTheWindowList() {
        assertEquals(
            listOf(LiveWindow(12, "Notes", "क, ख"), LiveWindow(7, "Maps", "")),
            parseWindows("12\tNotes\tक, ख\nbroken\n7\tMaps\t"),
        )
        assertTrue(parseWindows("").isEmpty())
    }

    @Test fun theTimeIsTheMacsUptimeClock() {
        if (!mac) return
        val r = Recorder()
        val s = start(r)
        test.ks_test_push(s.number, 640, 360, 1, 1)
        assertTrue(r.awaitFrames(1))
        s.requestKeyframe() // stamped by the library itself
        assertTrue(r.awaitFrames(2))
        assertTrue(abs(r.frames[1].ptsUs - nowUs()) < 1_000_000)
        s.close()
        assertTrue(r.awaitEnd())
    }
}
