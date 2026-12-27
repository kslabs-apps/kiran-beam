package com.ks.beam.core.receiver

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates idempotent receiver startup across cold start, `onStartCommand`, network callbacks,
 * and timed retries so the TV never stays stuck offline without a pairing code when Wi-Fi arrives
 * slightly after app launch.
 */
class ReceiverRetry(
    private val tryStart: () -> AutoCloseable?,
    private val onState: (online: Boolean) -> Unit,
    private val runAsync: (() -> Unit) -> Unit = { task -> Thread(task, "ks-beam-receiver-start").apply { isDaemon = true }.start() },
) {
    private val lock = Any()
    private val starting = AtomicBoolean(false)
    @Volatile private var stopped = false
    @Volatile private var active: AutoCloseable? = null

    val isRunning: Boolean get() = active != null

    /** Triggers a start attempt if the receiver is neither running nor already starting. */
    fun ensureStarted() {
        if (stopped || active != null) return
        if (!starting.compareAndSet(false, true)) return
        runAsync {
            try {
                if (stopped || active != null) return@runAsync
                val started = tryStart()
                val closeNow = synchronized(lock) {
                    if (stopped) {
                        true
                    } else if (started != null) {
                        active = started
                        false
                    } else {
                        false
                    }
                }
                if (closeNow) {
                    started?.close()
                } else {
                    onState(started != null)
                }
            } finally {
                starting.set(false)
            }
        }
    }

    /** Stops permanently and returns the active receiver to close off the caller's thread. */
    fun stop(): AutoCloseable? = synchronized(lock) {
        stopped = true
        val prev = active
        active = null
        prev
    }
}
