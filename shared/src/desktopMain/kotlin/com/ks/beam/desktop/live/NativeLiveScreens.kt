package com.ks.beam.desktop.live

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.ui.LiveOutline
import com.ks.beam.ui.LiveScreens
import com.ks.beam.ui.LiveSize
import java.util.concurrent.atomic.AtomicLong

/** What "Show on the TV" is the same for on macOS and Windows: [NativeScreenSource], and the library's orange outline. */
abstract class NativeLiveScreens : LiveScreens {
    override val source = NativeScreenSource() // loads nothing yet

    override fun size(display: Long): LiveSize {
        val out = DoubleArray(2)
        NativeScreenSource.native?.ks_live_display_size(display, out)
        return LiveSize(out[0], out[1])
    }

    override fun outline(what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit): LiveOutline =
        Outlines.show(checkNotNull(NativeScreenSource.native) { "no native library" }, what, onMoved, onStop)
}

/** The outline on the screen, one at a time. The native side knows it by number, so a late call finds nothing. */
object Outlines {
    private class Shown(val moved: (LiveArea) -> Unit, val stop: () -> Unit)

    private val numbers = AtomicLong()
    @Volatile private var shown: Pair<Long, Shown>? = null

    // Held for the life of the process: the native library keeps their addresses. Called on the outline's thread.
    private val moved = KsLive.Moved { n, x, y, w, h -> shown?.takeIf { it.first == n }?.second?.moved?.invoke(LiveArea(x, y, w, h)) }
    private val pressed = KsLive.Pressed { n -> shown?.takeIf { it.first == n }?.second?.stop?.invoke() }

    fun show(lib: KsLive, what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit): LiveOutline {
        val n = numbers.incrementAndGet()
        shown = n to Shown(onMoved, onStop)
        val a = (what as? LiveWhat.Part)?.area ?: LiveArea(0.0, 0.0, 0.0, 0.0)
        val (kind, target) = when (what) {
            is LiveWhat.Window -> LiveSessions.WINDOW to what.id
            is LiveWhat.Part -> LiveSessions.PART to what.display
            is LiveWhat.Whole -> LiveSessions.WHOLE to what.display
            is LiveWhat.SecondScreen -> LiveSessions.SECOND_SCREEN to 0L // only the stop button, on the computer's own screen
        }
        lib.ks_outline_show(n, kind, target, a.x, a.y, a.width, a.height, moved, pressed)
        return object : LiveOutline {
            override fun move(area: LiveArea) = lib.ks_outline_move(n, area.x, area.y, area.width, area.height)
            override fun stopButton(label: String) = lib.ks_outline_stop_button(n, label.toByteArray() + 0)
            override fun close() {
                if (shown?.first == n) shown = null
                lib.ks_outline_close(n)
            }
        }
    }
}
