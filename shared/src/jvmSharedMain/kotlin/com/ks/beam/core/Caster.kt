package com.ks.beam.core

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Finds renderers: SSDP search, then each new device's description (specs/casting.md, section 1). */
class RendererFinder(private val ssdp: SsdpDiscovery = SsdpDiscovery()) {
    /**
     * Blocks for about [timeoutMs], and up to [LAST_DESCRIPTIONS_MS] more for descriptions still
     * being read. Calls [onFound] once per renderer as soon as its description is read: one call at
     * a time, on a thread of its own, never after this returns. Descriptions are read side by side,
     * so one slow device does not hold up the others.
     *
     * [onOnly] is called at most once, with the one renderer that answered, when [aloneAfterMs] have
     * passed and no other device has answered (one whose description is still unread counts as another).
     */
    fun find(
        timeoutMs: Int = 3000,
        aloneAfterMs: Long = ALONE_AFTER_MS,
        onOnly: (Renderer) -> Unit = {},
        onFound: (Renderer) -> Unit,
    ) {
        val seen = mutableSetOf<String>()
        val readers = Executors.newFixedThreadPool(READERS) { r -> Thread(r, "ks-beam-find").apply { isDaemon = true } }
        val lock = Any()
        var done = false
        var waited = false
        var told = false
        val found = mutableListOf<Renderer>()
        fun tellIfAlone() = synchronized(lock) {
            if (waited && !done && !told && seen.size == 1 && found.size == 1) { told = true; onOnly(found.single()) }
        }
        val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ks-beam-alone").apply { isDaemon = true } }
        try {
            timer.schedule({ synchronized(lock) { waited = true }; tellIfAlone() }, aloneAfterMs, TimeUnit.MILLISECONDS)
            ssdp.search(timeoutMs = timeoutMs) { reply ->
                if (synchronized(lock) { seen.add(reply.deviceId.ifEmpty { reply.location }) }) {
                    readers.execute {
                        val renderer = DeviceDescription.fetch(reply.location) ?: return@execute
                        synchronized(lock) { if (!done) { found += renderer; onFound(renderer) } }
                        tellIfAlone()
                    }
                }
            }
            readers.shutdown()
            readers.awaitTermination(LAST_DESCRIPTIONS_MS, TimeUnit.MILLISECONDS)
        } finally {
            synchronized(lock) { done = true }
            readers.shutdownNow()
            timer.shutdownNow()
        }
    }

    private companion object {
        /** Descriptions read at the same time, at most. */
        const val READERS = 8
        const val LAST_DESCRIPTIONS_MS = 3000L
        /** The search asks devices to answer within 1 second (MX); half a second more for the network. */
        const val ALONE_AFTER_MS = 1500L
    }
}

/**
 * One cast: serves [media] and drives [renderer]. Blocking calls; the interface runs them off the
 * main thread. [serverFor] is replaceable in tests.
 */
class Cast(
    val renderer: Renderer,
    val media: MediaSource,
    serverFor: (Renderer) -> MediaServer = { MediaServer(MediaServer.localAddressFor(it.host)) },
) : AutoCloseable {
    private val server = serverFor(renderer)
    private val transport = AvTransport(renderer)
    private val rendering = RenderingControl.of(renderer)

    /** Whether the TV's volume can be read and set (it has a RenderingControl service). */
    val hasVolume: Boolean get() = rendering != null
    fun volume(): Int? = rendering?.volume()
    fun setVolume(level: Int) { rendering?.setVolume(level) }
    val url: String = server.publish(media)

    /** True once the renderer has asked this device for the file. */
    val fetched: Boolean get() = server.asked

    /** True once [close] ran and the renderer answered its "stop". */
    @Volatile var stopConfirmed = false; private set
    private var closed = false

    /**
     * Loads the file on the renderer and starts it. [stopFirst] is false only when the renderer has
     * just confirmed a "stop" ([stopConfirmed] of the cast this one replaces). [close] waits for a
     * start that is under way, so its "stop" is the last command; after [close] nothing starts.
     */
    @Synchronized fun start(stopFirst: Boolean = true) {
        check(!closed) { "The cast was stopped before it started" }
        // Some renderers refuse a new address while playing; stopping first is harmless.
        if (stopFirst) runCatching { transport.stop() }
        transport.setUri(url, Didl.item(media.name, url, media.mimeType, media.length, media.live))
        transport.play()
    }

    fun play() = transport.play()
    fun pause() = transport.pause()
    fun seek(seconds: Long) = transport.seek(seconds)
    fun position(): Position = transport.position()
    fun transportInfo(): TransportInfo = transport.transportInfo()
    fun state(): String = transport.state()

    /** Stops the renderer (best effort) and the file server. */
    @Synchronized override fun close() {
        closed = true
        stopConfirmed = runCatching { transport.stop() }.isSuccess
        server.close()
    }

    /** Ends a cast that never reached the renderer: only the file server. */
    fun discard() = server.close()

    /**
     * [close] when no other file follows on this renderer. Some (Whale OS projectors) report
     * "stopped" and a third of a second later play or pause again, so the renderer is watched for a
     * moment and told once more if it does. Ends early when [followed] is set.
     */
    fun closeForGood() {
        close()
        repeat(WATCH_CHECKS) {
            Thread.sleep(WATCH_EVERY_MS)
            if (followed) return
            val state = runCatching { transport.state() }.getOrNull() ?: return
            if (state in STILL_SHOWING && !followed) runCatching { transport.stop() }
        }
    }

    /** Set when a new cast to the same renderer waits for this one to be out of the way. */
    @Volatile var followed = false

    private companion object {
        const val WATCH_CHECKS = 4
        const val WATCH_EVERY_MS = 200L
        val STILL_SHOWING = setOf("PLAYING", "PAUSED_PLAYBACK")
    }
}
