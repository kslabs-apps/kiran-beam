package com.ks.beam.core.live

import com.ks.beam.core.Cast
import com.ks.beam.core.MediaServer
import com.ks.beam.core.Renderer
import com.ks.beam.core.soapCall
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** How a renderer can show this device's screen (specs/live.md, section 1). */
enum class LiveWay {
    /** Our own app on the TV: a short delay. */
    Quick,
    /** The device's own player, some seconds late: for watching only. */
    Slow,
    /** It plays no video (a speaker). */
    None;

    companion object {
        /**
         * Asks [renderer]; blocking. The quick way needs our app there and safe pairing (`ks-sync`
         * J-PAKE in release builds; `DevOnlyCodePairing` remains DEV-only). A device is refused only
         * when it says that it plays sound or photos alone: the owner's projector names far fewer
         * video formats than it plays.
         */
        fun of(renderer: Renderer, quickAllowed: Boolean = LiveSyncNative.isAvailable() || DevOnlyCodePairing.allowed): LiveWay {
            if (quickAllowed && renderer.livePort != null) return Quick
            val url = renderer.connectionManagerUrl ?: return Slow
            val type = renderer.connectionManagerType ?: return Slow
            val sink = runCatching { soapCall(url, type, "GetProtocolInfo", emptyList(), 3000, instance = false)["Sink"] }.getOrNull()
            return if (playsVideo(sink.orEmpty())) Slow else None
        }

        internal fun playsVideo(sink: String): Boolean {
            val mimes = sink.split(',').mapNotNull { it.trim().split(':').getOrNull(2)?.trim()?.lowercase() }.filter { it.isNotEmpty() }
            return mimes.isEmpty() || mimes.any { it == "*" || it.startsWith("video/") || it.startsWith("application/") }
        }
    }
}

/**
 * Shows [what] of this computer on [renderer] until [close], the TV's Stop or a failure. Nothing is
 * captured before the TV has accepted. [onEnd] is called once, on some thread.
 */
class LiveCast(
    private val renderer: Renderer,
    private val source: ScreenSource,
    private val what: LiveWhat,
    private val way: LiveWay,
    private val name: String,
    /** Only for [LiveWay.Quick]. */
    private val pairing: LivePairing? = null,
    private val onLost: (Boolean) -> Unit = {},
    private val onEnd: (LiveResult) -> Unit = {},
    private val serverFor: (Renderer) -> MediaServer = { MediaServer(MediaServer.localAddressFor(it.host)) },
    private val noPlayerMs: Long = 15_000,
    /** Called once, on some thread, when the first picture of the screen is on its way to the TV. */
    private val onShown: () -> Unit = {},
) : AutoCloseable {
    private val over = AtomicBoolean()
    private val shown = AtomicBoolean()
    private val closed = CountDownLatch(1)
    private val captureEnded = CountDownLatch(1)
    @Volatile private var captureStarted = false
    @Volatile private var currentArea: LiveArea? = (what as? LiveWhat.Part)?.area
    @Volatile private var capture: LiveCapture? = null
    @Volatile private var route: LiveRoute? = null
    @Volatile private var cast: Cast? = null

    /** Returns at once. */
    fun start() = background("ks-beam-live-start") {
        when (way) {
            LiveWay.Quick -> quick()
            LiveWay.Slow -> slow()
            LiveWay.None -> end(LiveResult.Failed)
        }
    }

    /** Moves the shown part of the screen. */
    fun move(area: LiveArea) {
        currentArea = area
        capture?.move(area)
    }

    override fun close() = end(LiveResult.Stopped)

    /** Waits until everything has stopped and the TV was told, at most [ms]; for what comes next on that TV. */
    fun awaitClosed(ms: Long) { closed.await(ms, TimeUnit.MILLISECONDS) }

    private fun quick() {
        val port = renderer.livePort
        if (port == null || pairing == null) return end(LiveResult.Failed)
        lateinit var sender: QuickSender
        sender = QuickSender(
            InetSocketAddress(renderer.host, port), pairing, name,
            // On its own thread: starting a capture takes a moment, and the connection must stay alive.
            onReady = { background("ks-beam-live-capture") { capture(sender) } },
            onLost = onLost, onEnd = ::end,
        )
        route = sender
        sender.start()
        if (over.get()) sender.close()
    }

    private fun slow() {
        val ts = LiveTs("$name.ts")
        route = ts
        val started = runCatching { Cast(renderer, ts, serverFor).also { cast = it } }.getOrNull() ?: return end(LiveResult.NoConnection)
        // The capture first: some players read the stream before they answer "play".
        capture(ts)
        if (over.get()) return started.close()
        if (runCatching { started.start() }.isFailure) return end(LiveResult.NoConnection)
        while (!over.get()) {
            Thread.sleep(500)
            // The player went away (its own Stop, another cast), or never came.
            if (ts.quietMs > noPlayerMs) return end(if (ts.opened) LiveResult.StoppedOnTv else LiveResult.NoConnection)
        }
    }

    private fun capture(to: LiveRoute) {
        // The capture's own end (its window was closed) ends the cast on either way.
        val sink = object : LiveSink by to {
            override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean) {
                to.frame(annexB, ptsUs, key)
                if (!over.get() && shown.compareAndSet(false, true)) onShown()
            }
            override fun ended(reason: LiveEnd) {
                captureEnded.countDown()
                to.ended(reason)
                end(LiveResult.of(reason))
            }
        }
        val startWhat = if (what is LiveWhat.Part) LiveWhat.Part(what.display, currentArea ?: what.area) else what
        captureStarted = true
        val running = try {
            source.start(startWhat, sink)
        } catch (e: Exception) {
            captureEnded.countDown()
            to.ended(LiveEnd.Failed)
            return end(LiveResult.Failed)
        }
        capture = running
        if (startWhat is LiveWhat.Part) {
            val latest = currentArea
            if (latest != null && latest != startWhat.area) running.move(latest)
        }
        to.needKeyframe = running::requestKeyframe
        to.pace(running.topBitRate, running::setBitRate)
        if (over.get()) running.close()
    }

    private fun end(result: LiveResult) {
        if (!over.compareAndSet(false, true)) return
        background("ks-beam-live-end") {
            runCatching { capture?.close() }
            if (captureStarted) captureEnded.await(2000, TimeUnit.MILLISECONDS)
            runCatching { route?.close() }
            runCatching { cast?.close() }
            closed.countDown()
        }
        onEnd(result)
    }

    private fun background(name: String, block: () -> Unit) { Thread(block, name).apply { isDaemon = true }.start() }
}
