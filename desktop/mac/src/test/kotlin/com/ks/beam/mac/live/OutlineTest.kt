package com.ks.beam.mac.live

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.desktop.live.KsLive
import com.ks.beam.desktop.live.Outlines
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The orange outline: where it lies, how it moves, and that it never covers the inside. No window comes onto the screen. */
class OutlineTest {
    private val mac = System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") == "aarch64"
    private val test get() = TestNative.lib
    private val area = doubleArrayOf(200.0, 150.0, 800.0, 450.0)

    private fun drag(x: Double, y: Double, byX: Double, byY: Double): Pair<Int, List<Double>> {
        val out = DoubleArray(4)
        val edges = test.ks_test_outline_drag(area, x, y, byX, byY, 1440.0, 900.0, out)
        return edges to out.toList()
    }

    @Test fun theEdgeMovesAndTheHandlesResize() {
        if (!mac) return
        assertEquals(0 to listOf(230.0, 140.0, 800.0, 450.0), drag(400.0, 145.0, 30.0, -10.0), "the edge between two handles")
        assertEquals(5 to listOf(210.0, 170.0, 790.0, 430.0), drag(195.0, 145.0, 10.0, 20.0), "top left corner")
        assertEquals(10 to listOf(200.0, 150.0, 900.0, 550.0), drag(1005.0, 605.0, 100.0, 100.0), "bottom right corner")
        assertEquals(2 to listOf(200.0, 150.0, 700.0, 450.0), drag(1005.0, 375.0, -100.0, 50.0), "right edge, middle")
        assertEquals(4 to listOf(200.0, 100.0, 800.0, 500.0), drag(600.0, 145.0, 99.0, -50.0), "top edge, middle")
    }

    @Test fun theFrameStaysOnTheScreenAndLargeEnough() {
        if (!mac) return
        assertEquals(listOf(640.0, 450.0, 800.0, 450.0), drag(400.0, 145.0, 9000.0, 9000.0).second)
        assertEquals(listOf(0.0, 0.0, 800.0, 450.0), drag(400.0, 145.0, -9000.0, -9000.0).second)
        assertEquals(listOf(200.0, 150.0, 160.0, 90.0), drag(1005.0, 605.0, -9000.0, -9000.0).second)
        assertEquals(listOf(200.0, 150.0, 1240.0, 750.0), drag(1005.0, 605.0, 9000.0, 9000.0).second)
        assertEquals(listOf(840.0, 510.0, 160.0, 90.0), drag(195.0, 145.0, 9000.0, 9000.0).second)
    }

    private fun strips(a: DoubleArray, displayW: Double = 1440.0, displayH: Double = 900.0, thick: Double = 12.0): List<LiveArea> {
        val out = DoubleArray(16)
        test.ks_test_outline_strips(a, displayW, displayH, thick, out)
        return (0..3).map { LiveArea(out[4 * it], out[4 * it + 1], out[4 * it + 2], out[4 * it + 3]) }
    }

    @Test fun nothingLiesOverTheInside() {
        if (!mac) return
        for (display in listOf(1440.0, 0.0)) for (s in strips(area, display)) {
            val over = s.x < 1000 && s.x + s.width > 200 && s.y < 600 && s.y + s.height > 150
            assertTrue(!over, "$s covers the inside")
        }
        // A whole screen, and a frame pushed into a corner: the line stays on the screen.
        for (a in listOf(doubleArrayOf(0.0, 0.0, 1440.0, 900.0), doubleArrayOf(0.0, 0.0, 400.0, 300.0))) for (s in strips(a, thick = 4.0))
            assertTrue(s.x >= 0 && s.y >= 0 && s.x + s.width <= 1440 && s.y + s.height <= 900 && s.width > 0 && s.height > 0, "$s")
    }

    @Test fun theStopButtonIsAlwaysOnTheScreen() {
        if (!mac) return
        fun button(whole: Int, vararg a: Double): List<Double> = DoubleArray(4).also { test.ks_test_outline_button(a, 140.0, 34.0, 1440.0, 900.0, whole, it) }.toList()
        assertEquals(listOf(860.0, 98.0, 140.0, 34.0), button(0, 200.0, 150.0, 800.0, 450.0), "over the top right corner")
        assertEquals(listOf(650.0, 40.0, 140.0, 34.0), button(1, 0.0, 0.0, 1440.0, 900.0), "a whole screen: under the menu bar")
        for (a in listOf(doubleArrayOf(-500.0, -300.0, 600.0, 400.0), doubleArrayOf(1300.0, 850.0, 800.0, 600.0), doubleArrayOf(0.0, 0.0, 1440.0, 900.0), doubleArrayOf(-900.0, 0.0, 300.0, 300.0))) {
            val (x, y, w, h) = button(0, *a)
            assertTrue(x >= 0 && y >= 30 && x + w <= 1440 && y + h <= 900, "${a.toList()}: $x $y")
        }
    }

    @Test fun draws() {
        if (!mac) return
        val folder = File(System.getProperty("java.io.tmpdir"), "ks-beam-outline").apply { mkdirs() }
        val out = System.getenv("KS_BEAM_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)?.apply { mkdirs() } ?: folder
        for ((name, movable) in listOf("60-outline-part" to 1, "61-outline-window" to 0)) {
            val file = File(out, "$name.png")
            assertEquals(1, test.ks_test_outline_draw(file.path, 640.0, 400.0, doubleArrayOf(80.0, 60.0, 480.0, 270.0), movable))
            assertTrue(file.length() > 1000)
        }
        folder.deleteRecursively()
    }

    /** The real windows of the outline, held off the screen by the test library. */
    @Test fun windowsAreMadeMovedAndTakenAway() {
        if (!mac) return
        assertEquals(1, test.ks_test_never_on_screen(), "AppKit's thread does not answer")
        val lib = KsLive.load()
        fun panels(): Triple<List<DoubleArray>, Int, Int> {
            val out = DoubleArray(6 * 20 + 1)
            val n = test.ks_test_panels(out, 20)
            return Triple((0 until n).map { out.copyOfRange(6 * it, 6 * it + 6) }, n, out[6 * n].toInt())
        }
        val display = LongArray(1).also { lib.ks_live_displays(it, 1) }[0]
        val moves = CopyOnWriteArrayList<LiveArea>()
        val stops = CopyOnWriteArrayList<Int>()
        val outline = Outlines.show(lib, LiveWhat.Part(display, LiveArea(100.0, 100.0, 400.0, 225.0)), { moves += it }, { stops += 1 })
        var (list, n, asked) = panels()
        assertEquals(4, n)
        assertEquals(4, asked, "all four come onto the screen")
        assertTrue(list.all { it[4] == 0.0 }, "the frame's own edge takes the mouse")
        assertTrue(list.all { it[5] == 0.0 }, "it takes the keyboard from the app one works in, or is visible in this test")
        assertContentEquals(doubleArrayOf(88.0, 88.0, 424.0, 12.0), list.minBy { it[1] }.copyOf(4))
        assertEquals(1, test.ks_test_panel_drag(50.0, 30.0))
        assertEquals(LiveArea(150.0, 130.0, 400.0, 225.0), moves.single())
        outline.move(LiveArea(10.0, 200.0, 400.0, 225.0))
        assertEquals(188.0, panels().first.minOf { it[1] })
        outline.stopButton("दिखाना बंद करें")
        assertEquals(5, panels().second)
        assertEquals("दिखाना बंद करें".length, test.ks_test_panel_stop())
        assertEquals(listOf(1), stops.toList())
        outline.close()
        assertEquals(0, panels().second, "a window stays")

        // Around a whole screen the line lets every click through; a window that is gone shows nothing.
        val whole = Outlines.show(lib, LiveWhat.Whole(display), {}, {})
        list = panels().first
        assertEquals(4, list.size)
        assertTrue(list.all { it[4] == 1.0 })
        val second = Outlines.show(lib, LiveWhat.SecondScreen(1920, 1080), {}, {}) // takes the other's place
        second.stopButton("Stop")
        assertEquals(1, panels().second, "only the button")
        whole.close() // too late: must not take the new one away
        assertEquals(1, panels().second)
        second.close()
        val before = panels().third
        val window = Outlines.show(lib, LiveWhat.Window(0xFFFFFFF), {}, {})
        assertEquals(4, panels().second)
        Thread.sleep(500)
        assertEquals(before, panels().third, "an outline without a window")
        window.close()
        assertEquals(0, panels().second)
    }
}
