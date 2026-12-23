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
     */
    fun find(timeoutMs: Int = 3000, onFound: (Renderer) -> Unit) {
        val seen = mutableSetOf<String>()
        val readers = Executors.newFixedThreadPool(READERS) { r -> Thread(r, "ks-beam-find").apply { isDaemon = true } }
        val lock = Any()
        var done = false
        try {
            ssdp.search(timeoutMs = timeoutMs) { reply ->
                if (seen.add(reply.deviceId.ifEmpty { reply.location })) {
                    readers.execute {
                        val renderer = DeviceDescription.fetch(reply.location) ?: return@execute
                        synchronized(lock) { if (!done) onFound(renderer) }
                    }
                }
            }
            readers.shutdown()
            readers.awaitTermination(LAST_DESCRIPTIONS_MS, TimeUnit.MILLISECONDS)
        } finally {
            synchronized(lock) { done = true }
            readers.shutdownNow()
        }
    }

    private companion object {
        /** Descriptions read at the same time, at most. */
        const val READERS = 8
        const val LAST_DESCRIPTIONS_MS = 3000L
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

    /** True once [close] ran and the renderer answered its "stop". */
    @Volatile var stopConfirmed = false; private set

    /**
     * Loads the file on the renderer and starts it. [stopFirst] is false only when the renderer has
     * just confirmed a "stop" ([stopConfirmed] of the cast this one replaces).
     */
    fun start(stopFirst: Boolean = true) {
        // Some renderers refuse a new address while playing; stopping first is harmless.
        if (stopFirst) runCatching { transport.stop() }
        transport.setUri(url, Didl.item(media.name, url, media.mimeType, media.length))
        transport.play()
    }

    fun play() = transport.play()
    fun pause() = transport.pause()
    fun seek(seconds: Long) = transport.seek(seconds)
    fun position(): Position = transport.position()
    fun state(): String = transport.state()

    /** Stops the renderer (best effort) and the file server. */
    override fun close() {
        stopConfirmed = runCatching { transport.stop() }.isSuccess
        server.close()
    }
}
