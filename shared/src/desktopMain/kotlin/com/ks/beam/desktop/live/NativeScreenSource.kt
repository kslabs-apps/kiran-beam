package com.ks.beam.desktop.live

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveCapture
import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveSink
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.ScreenSource
import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * "Show on the TV" on macOS and Windows: a window, a part of a display, a whole display or an added second screen as
 * H.264 (KS-Suite spec 49). The work is in the app's own native library, with the same functions on both:
 * ScreenCaptureKit and VideoToolbox in `desktop/mac/src/main/native`, Windows.Graphics.Capture and Media
 * Foundation in `desktop/windows/src/main/native`. The library is loaded on the first call here, never at app start.
 *
 * - [LiveArea] is in points (on Windows real pixels) from the display's top left corner; what lies outside is pushed inside.
 * - The picture has the shape of what is shown, at most 1920 x 1080; the TV adds the black bars. A new
 *   size (a resized window) is told by a new [LiveSink.format].
 * - `sps` and `pps` are without a start code. Every keyframe also carries both in front, in Annex B.
 * - `ptsUs` is the computer's uptime clock in microseconds, the clock of `System.nanoTime()`.
 * - The sink is called on a native thread, one call at a time, and [LiveSink.ended] exactly once, last.
 * - The second screen (the Mac's only) is always 1920 x 1080 at 60 Hz, and goes when the capture ends or the app quits.
 */
class NativeScreenSource : ScreenSource {
    override fun permitted(): Boolean = native?.ks_live_permitted() == 1

    /** macOS asks once, and the answer counts only after the app was started again. */
    override fun askPermission() { native?.ks_live_ask_permission() }

    override fun canAddScreen(): Boolean = native?.ks_live_can_add_screen() == 1

    /** Windows that can be shown, those in front first; empty without the permission. Not for the event thread. */
    override fun windows(): List<LiveWindow> {
        val lib = native ?: return emptyList()
        val text = lib.ks_live_windows() ?: return emptyList()
        try {
            return parseWindows(text.getString(0, "UTF-8"))
        } finally {
            lib.ks_live_free(text)
        }
    }

    override fun displays(): List<Long> {
        val ids = LongArray(32)
        return ids.take(native?.ks_live_displays(ids, ids.size) ?: 0)
    }

    override fun start(what: LiveWhat, sink: LiveSink): LiveCapture {
        val lib = native
        if (lib == null) {
            sink.ended(LiveEnd.Failed)
            return object : LiveCapture {
                override fun requestKeyframe() {}
                override fun move(area: LiveArea) {}
                override fun close() {}
            }
        }
        return LiveSessions.start(lib, what, sink)
    }

    companion object {
        val native: KsLive? by lazy { runCatching { KsLive.load() }.getOrNull() }
    }
}

fun parseWindows(text: String): List<LiveWindow> = text.lineSequence().mapNotNull { line ->
    val (id, app, title) = line.split('\t', limit = 3).takeIf { it.size == 3 } ?: return@mapNotNull null
    id.toLongOrNull()?.let { LiveWindow(it, app, title) }
}.toList()

/** The running captures. The native side knows them by number, so a late call can never reach a freed object. */
object LiveSessions {
    const val WINDOW = 0
    const val PART = 1
    const val WHOLE = 2
    const val SECOND_SCREEN = 3
    /** What both native encoders start with (`kBitsPerSecond`). */
    const val TOP_BIT_RATE = 8_000_000

    private val sinks = ConcurrentHashMap<Long, LiveSink>()
    private val numbers = AtomicLong()

    // Held for the life of the process: the native library keeps their addresses.
    private val format = object : KsLive.Format {
        override fun invoke(session: Long, width: Int, height: Int, sps: Pointer, spsLength: Int, pps: Pointer, ppsLength: Int) {
            sinks[session]?.format(LiveFormat(width, height, sps.getByteArray(0, spsLength), pps.getByteArray(0, ppsLength)))
        }
    }
    private val frame = object : KsLive.Frame {
        override fun invoke(session: Long, annexB: Pointer, length: Int, ptsUs: Long, key: Int) {
            sinks[session]?.frame(annexB.getByteArray(0, length), ptsUs, key != 0)
        }
    }
    private val end = object : KsLive.End {
        override fun invoke(session: Long, reason: Int) {
            sinks.remove(session)?.ended(LiveEnd.entries.getOrElse(reason) { LiveEnd.Failed })
        }
    }

    init {
        // The capture's threads stay known to Java between two pictures instead of joining again for each.
        val threads = CallbackThreadInitializer(true, false, "beam-live")
        for (callback in listOf(format, frame, end)) Native.setCallbackThreadInitializer(callback, threads)
    }

    fun start(lib: KsLive, what: LiveWhat, sink: LiveSink): LiveCapture = when (what) {
        is LiveWhat.Window -> start(lib, WINDOW, what.id, null, sink)
        is LiveWhat.Part -> start(lib, PART, what.display, what.area, sink)
        is LiveWhat.Whole -> start(lib, WHOLE, what.display, null, sink)
        is LiveWhat.SecondScreen -> start(lib, SECOND_SCREEN, 0, null, sink)
    }

    fun start(lib: KsLive, what: Int, target: Long, area: LiveArea?, sink: LiveSink): Session {
        val number = numbers.incrementAndGet()
        sinks[number] = sink
        val a = area ?: LiveArea(0.0, 0.0, 0.0, 0.0)
        lib.ks_live_start(number, what, target, a.x, a.y, a.width, a.height, format, frame, end)
        return Session(lib, number)
    }

    class Session(private val lib: KsLive, val number: Long) : LiveCapture {
        override fun requestKeyframe() = lib.ks_live_keyframe(number)
        override fun move(area: LiveArea) = lib.ks_live_move(number, area.x, area.y, area.width, area.height)
        override fun close() = lib.ks_live_stop(number)
        override val topBitRate = TOP_BIT_RATE
        override fun setBitRate(bitsPerSecond: Int) = lib.ks_live_bitrate(number, bitsPerSecond)
    }
}

/** `libkslive.dylib` or `kslive.dll`, built by the Gradle task `liveLibrary` into the app's resources folder. */
@Suppress("FunctionName")
interface KsLive : Library {
    fun ks_live_permitted(): Int
    fun ks_live_ask_permission()
    fun ks_live_can_add_screen(): Int
    fun ks_live_displays(out: LongArray, room: Int): Int
    fun ks_live_windows(): Pointer?
    fun ks_live_free(text: Pointer)
    fun ks_live_start(
        session: Long, what: Int, target: Long, x: Double, y: Double, width: Double, height: Double,
        format: Format, frame: Frame, end: End,
    )
    fun ks_live_keyframe(session: Long)
    fun ks_live_bitrate(session: Long, bitsPerSecond: Int)
    fun ks_live_move(session: Long, x: Double, y: Double, width: Double, height: Double)
    fun ks_live_stop(session: Long)
    fun ks_live_display_size(display: Long, out: DoubleArray): Int

    fun ks_outline_show(
        outline: Long, what: Int, target: Long, x: Double, y: Double, width: Double, height: Double, moved: Moved, pressed: Pressed,
    )
    fun ks_outline_move(outline: Long, x: Double, y: Double, width: Double, height: Double)
    fun ks_outline_stop_button(outline: Long, title: ByteArray)
    fun ks_outline_close(outline: Long)

    fun interface Moved : Callback {
        fun invoke(outline: Long, x: Double, y: Double, width: Double, height: Double)
    }
    fun interface Pressed : Callback {
        fun invoke(outline: Long)
    }
    fun interface Format : Callback {
        fun invoke(session: Long, width: Int, height: Int, sps: Pointer, spsLength: Int, pps: Pointer, ppsLength: Int)
    }
    fun interface Frame : Callback {
        fun invoke(session: Long, annexB: Pointer, length: Int, ptsUs: Long, key: Int)
    }
    fun interface End : Callback {
        fun invoke(session: Long, reason: Int)
    }

    companion object {
        /** Compose's packaging puts the resources folder in this property, in the app and in the `run` task. */
        fun path(): String = File(System.getProperty("compose.application.resources.dir") ?: error("no resources folder"), if (System.getProperty("os.name").startsWith("Windows")) "kslive.dll" else "libkslive.dylib").path
        fun load(): KsLive = Native.load(path(), KsLive::class.java)
    }
}
