package com.ks.beam.mac.live

import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveSink
import com.ks.beam.desktop.live.KsLive
import com.sun.jna.Library
import com.sun.jna.Native
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What only the test build of the library has (`src/test/native/KsLiveTest.m`). */
@Suppress("FunctionName")
internal interface TestNative : Library {
    fun ks_test_push(session: Long, width: Int, height: Int, seed: Int, ptsUs: Long)
    fun ks_test_decode_reset()
    fun ks_test_decode(annexB: ByteArray, length: Int): Int
    fun ks_test_likeness(width: Int, height: Int, seed: Int): Double
    fun ks_test_save(path: String): Int
    fun ks_test_screen_available(prefix: String): Int
    fun ks_test_running(session: Long): Int
    fun ks_test_fit(width: Double, height: Double, scale: Double, out: DoubleArray)
    fun ks_test_clamp(x: Double, y: Double, w: Double, h: Double, displayW: Double, displayH: Double, scale: Double, out: DoubleArray)
    fun ks_test_memory(): Long
    fun ks_test_own_window(): Long
    fun ks_test_outline_drag(area: DoubleArray, pressX: Double, pressY: Double, byX: Double, byY: Double, displayW: Double, displayH: Double, out: DoubleArray): Int
    fun ks_test_outline_strips(area: DoubleArray, displayW: Double, displayH: Double, thick: Double, out: DoubleArray)
    fun ks_test_outline_button(area: DoubleArray, w: Double, h: Double, displayW: Double, displayH: Double, whole: Int, out: DoubleArray)
    fun ks_test_outline_draw(path: String, width: Double, height: Double, area: DoubleArray, movable: Int): Int
    fun ks_test_never_on_screen(): Int
    fun ks_test_panels(out: DoubleArray, room: Int): Int
    fun ks_test_panel_drag(byX: Double, byY: Double): Int
    fun ks_test_panel_stop(): Int

    companion object {
        val lib: TestNative by lazy { Native.load(KsLive.path(), TestNative::class.java) }
    }
}

/** The kind of session a test feeds with its own pictures (KsWhatPushed). */
internal const val PUSHED = 4

internal class Frame(val bytes: ByteArray, val ptsUs: Long, val key: Boolean, val atNs: Long)

/** Keeps everything that arrives. */
internal class Recorder : LiveSink {
    val formats = CopyOnWriteArrayList<LiveFormat>()
    val frames = CopyOnWriteArrayList<Frame>()
    val ends = CopyOnWriteArrayList<LiveEnd>()
    val order = CopyOnWriteArrayList<String>()
    private val over = CountDownLatch(1)

    override fun format(f: LiveFormat) { formats += f; order += "format" }
    override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean) {
        frames += Frame(annexB, ptsUs, key, System.nanoTime()); order += "frame"
    }
    override fun ended(reason: LiveEnd) { ends += reason; order += "ended"; over.countDown() }

    fun awaitFrames(count: Int, ms: Long = 5000): Boolean {
        val until = System.nanoTime() + ms * 1_000_000
        while (frames.size < count && System.nanoTime() < until) Thread.sleep(1)
        return frames.size >= count
    }
    fun awaitEnd(ms: Long = 5000): Boolean = over.await(ms, TimeUnit.MILLISECONDS)
}

/** What a decoder on the TV needs to know from an SPS (H.264, 7.3.2.1.1 and annex E). */
internal class Sps(nal: ByteArray) {
    val profile = nal[1].toInt() and 255
    val level = nal[3].toInt() and 255
    val orderType: Int
    val referenceFrames: Int
    val width: Int
    val height: Int
    /** Pictures that may come in another order than shown; null when the SPS does not say. */
    var reorderFrames: Int? = null
    var bufferedFrames: Int? = null

    private val bits: ByteArray
    private var at = 32

    init {
        // Without the "emulation prevention" bytes: 00 00 03 means 00 00.
        val out = java.io.ByteArrayOutputStream()
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b.toInt() == 3) { zeros = 0; continue }
            zeros = if (b.toInt() == 0) zeros + 1 else 0
            out.write(b.toInt())
        }
        bits = out.toByteArray()
        ue()
        var chroma = 1
        if (profile in setOf(100, 110, 122, 244)) {
            chroma = ue()
            check(chroma != 3)
            ue(); ue(); u(1)
            check(u(1) == 0) { "scaling lists are not read here" }
        }
        ue()
        orderType = ue()
        if (orderType == 0) ue() else check(orderType == 2)
        referenceFrames = ue()
        u(1)
        val mbWidth = ue() + 1
        val mapHeight = ue() + 1
        val framesOnly = u(1)
        if (framesOnly == 0) u(1)
        u(1)
        var cropX = 0
        var cropY = 0
        if (u(1) == 1) { cropX = (ue() + ue()) * 2; cropY = (ue() + ue()) * 2 * (2 - framesOnly) }
        width = mbWidth * 16 - cropX
        height = mapHeight * 16 * (2 - framesOnly) - cropY
        if (u(1) == 1) vui()
    }

    private fun vui() {
        if (u(1) == 1 && u(8) == 255) u(32)
        if (u(1) == 1) u(1)
        if (u(1) == 1) { u(4); if (u(1) == 1) u(24) }
        if (u(1) == 1) { ue(); ue() }
        if (u(1) == 1) { u(32); u(32); u(1) }
        val nal = u(1).also { if (it == 1) hrd() }
        val vcl = u(1).also { if (it == 1) hrd() }
        if (nal == 1 || vcl == 1) u(1)
        u(1)
        if (u(1) == 1) { u(1); ue(); ue(); ue(); ue(); reorderFrames = ue(); bufferedFrames = ue() }
    }

    private fun hrd() { val n = ue() + 1; u(8); repeat(n) { ue(); ue(); u(1) }; u(20) }
    private fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or ((bits[at shr 3].toInt() shr (7 - (at and 7))) and 1); at++ }; return v }
    private fun ue(): Int { var z = 0; while (u(1) == 0) z++; return (1 shl z) - 1 + u(z) }
}

/** The parts of an Annex B picture, split at its 4-byte start codes. */
internal fun parts(b: ByteArray): List<ByteArray> {
    val starts = (0..b.size - 4).filter { b[it].toInt() == 0 && b[it + 1].toInt() == 0 && b[it + 2].toInt() == 0 && b[it + 3].toInt() == 1 }
    return starts.mapIndexed { i, s -> b.copyOfRange(s + 4, starts.getOrElse(i + 1) { b.size }) }
}
