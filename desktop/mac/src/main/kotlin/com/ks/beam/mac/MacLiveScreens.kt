package com.ks.beam.mac

import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.ui.LiveOutline
import com.ks.beam.ui.LiveScreens
import com.ks.beam.ui.LiveSize
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** "Show on the TV" on macOS: [MacScreenSource], and the orange outline of `KsOutline.m` in the same library. */
class MacLiveScreens : LiveScreens {
    override val source = MacScreenSource() // loads nothing yet

    override fun size(display: Long): LiveSize {
        val out = DoubleArray(2)
        MacScreenSource.native?.ks_live_display_size(display, out)
        return LiveSize(out[0], out[1])
    }

    override fun outline(what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit): LiveOutline =
        Outlines.show(checkNotNull(MacScreenSource.native) { "no native library" }, what, onMoved, onStop)

    override fun openPermissionSettings() {
        runCatching { ProcessBuilder("open", "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture").start() }
    }

    override fun keepAwake() = keepAwake("Kiran Beam is showing this screen on a TV", display = true)

    /** The Mac's name from System Settings > General > About. */
    override fun deviceName(): String = runCatching {
        val process = ProcessBuilder("scutil", "--get", "ComputerName").start()
        val text = process.inputStream.bufferedReader().readText().trim()
        process.waitFor(2, TimeUnit.SECONDS)
        text
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "Mac"
}

/** The outline on the screen, one at a time. The native side knows it by number, so a late call finds nothing. */
internal object Outlines {
    private class Shown(val moved: (LiveArea) -> Unit, val stop: () -> Unit)

    private val numbers = AtomicLong()
    @Volatile private var shown: Pair<Long, Shown>? = null

    // Held for the life of the process: the native library keeps their addresses. Called on AppKit's thread.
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
            is LiveWhat.SecondScreen -> LiveSessions.SECOND_SCREEN to 0L // only the stop button, on the Mac's own screen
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
