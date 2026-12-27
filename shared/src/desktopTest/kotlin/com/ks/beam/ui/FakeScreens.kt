package com.ks.beam.ui

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveCapture
import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveSink
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.ScreenSource
import com.ks.beam.core.live.TestPattern
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** A computer with a made-up screen: nothing real is read, asked for or drawn. */
class FakeScreens(
    @Volatile var allowed: Boolean = true,
    @Volatile var addsScreen: Boolean = true,
    @Volatile var open: List<LiveWindow> = listOf(LiveWindow(7, "Notes", "Shopping"), LiveWindow(8, "Safari", "")),
    private val screens: List<Long> = listOf(1L),
    override val choices: List<LiveChoice> = LiveChoice.entries,
    /** The user's answer to the system's question before a phone's screen is shared. */
    @Volatile var shares: Boolean = true,
    override val connectSecondScreen: (() -> Unit)? = null,
) : LiveScreens {
    /** Everything that was asked of the computer, in order. */
    val calls = CopyOnWriteArrayList<String>()
    val captures = CopyOnWriteArrayList<Capture>()
    val outlines = CopyOnWriteArrayList<Outline>()
    @Volatile var awake = 0
    /** What [prepare] gave out and nobody gave back yet. */
    @Volatile var shared = 0

    override suspend fun prepare(): AutoCloseable? {
        calls += "prepare"
        if (!shares) return null
        shared++
        return AutoCloseable { shared-- }
    }

    inner class Capture(val what: LiveWhat, private val sink: LiveSink) : LiveCapture {
        val moves = CopyOnWriteArrayList<LiveArea>()
        @Volatile var closed = false
        private val over = AtomicBoolean()
        private val pattern = TestPattern(20, 12)
        @Volatile private var key = true

        init {
            Thread {
                sink.format(pattern.format)
                var n = 0
                while (!over.get()) {
                    val k = key
                    key = false
                    sink.frame(pattern.frame(n, k), n * 20_000L, k)
                    n++
                    Thread.sleep(20)
                }
            }.apply { isDaemon = true }.start()
        }

        /** The capture ends by itself, as when the window is closed. */
        fun end(why: LiveEnd) { if (over.compareAndSet(false, true)) sink.ended(why) }
        override fun requestKeyframe() { key = true }
        override fun move(area: LiveArea) { moves += area }
        override fun close() { closed = true; end(LiveEnd.Stopped) }
    }

    inner class Outline(val what: LiveWhat, val onMoved: (LiveArea) -> Unit, val onStop: () -> Unit) : LiveOutline {
        @Volatile var label: String? = null
        @Volatile var closed = false
        @Volatile var area: LiveArea? = (what as? LiveWhat.Part)?.area
        override fun move(area: LiveArea) { this.area = area }
        override fun stopButton(label: String) { this.label = label }
        override fun close() { closed = true }
    }

    override val source: ScreenSource = object : ScreenSource {
        override fun permitted(): Boolean { calls += "permitted"; return allowed }
        override fun askPermission() { calls += "ask" }
        override fun canAddScreen(): Boolean { calls += "canAddScreen"; return addsScreen }
        override fun windows(): List<LiveWindow> { calls += "windows"; return open }
        override fun displays(): List<Long> { calls += "displays"; return screens }
        override fun start(what: LiveWhat, sink: LiveSink): LiveCapture { calls += "start"; return Capture(what, sink).also { captures += it } }
    }

    override fun size(display: Long) = LiveSize(1440.0, 900.0)
    override fun outline(what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit) = Outline(what, onMoved, onStop).also { outlines += it }
    override fun openPermissionSettings() { calls += "settings" }
    override fun keepAwake(): AutoCloseable { awake++; return AutoCloseable { awake-- } }
    override fun deviceName() = "Test Mac"
}
