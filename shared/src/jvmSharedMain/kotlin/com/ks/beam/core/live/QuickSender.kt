package com.ks.beam.core.live

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Why showing a screen ended. */
enum class LiveResult {
    Stopped, StoppedOnTv, WindowClosed, NoPermission, Failed,
    /** The code typed is not the one on the TV. */
    WrongCode,
    /** A paired device was not accepted once; keep pairing so the user can retry once. */
    NotAccepted,
    /** A paired device was rejected twice (e.g. forgotten on the TV); local pairing was dropped. */
    PairingForgotten,
    /** The TV is not showing a pairing code right now (already paired or expired). */
    NotPairing,
    /** The sender reached the limit of 10 pairing tries per hour. */
    TooManyTries,
    /** The user cancelled Android's "Choose app to share" dialog. */
    NothingShared,
    /** The TV shows another device's screen. */
    Busy,
    NoConnection, NetworkLost;

    companion object {
        fun of(end: LiveEnd) = when (end) {
            LiveEnd.Stopped -> Stopped
            LiveEnd.WindowClosed -> WindowClosed
            LiveEnd.NoPermission -> NoPermission
            LiveEnd.Failed -> Failed
        }
    }
}

/** A way to the screen: takes the capture's frames and says when it needs a keyframe. */
interface LiveRoute : LiveSink, AutoCloseable {
    /** Called on a network thread. */
    var needKeyframe: () -> Unit

    /** A route that can tell how the connection is doing moves the rate between 2 Mbit/s and [top] through [set]. */
    fun pace(top: Int, set: (Int) -> Unit) {}
}

/**
 * The quick way: sends the frames to our own app on the TV over one encrypted TCP connection
 * (specs/live.md, section 2). [LiveSink] calls never block. [onReady] is called once, when the TV has
 * accepted; [onLost] when the connection breaks (true) and is back (false); [onEnd] once at the end.
 */
class QuickSender(
    private val address: InetSocketAddress,
    private val pairing: LivePairing,
    private val name: String,
    private val onReady: () -> Unit = {},
    private val onLost: (Boolean) -> Unit = {},
    private val onEnd: (LiveResult) -> Unit = {},
    private val limits: LiveLimits = LiveLimits(),
) : LiveRoute {
    @Volatile override var needKeyframe: () -> Unit = {}

    private val session = ByteArray(LiveWire.SESSION_BYTES).also(LiveWire.random::nextBytes)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Under the lock.
    private val waiting = FrameQueue(limits.waitingFrames, limits.waitingMs)
    private var format: LiveFormat? = null
    private var wanted: LiveResult? = null // this side ends it
    private var fromTv: LiveResult? = null // the TV, or the connection, ends it
    private var lost = false
    private var askedAt = 0L
    /** When each frame was sent that the TV has not seen yet. */
    private val onTheWay = ArrayDeque<Long>()

    private var rate: LiveRate? = null
    private val rateLock = ReentrantLock()
    @Volatile private var setRate: (Int) -> Unit = {}

    @Volatile private var socket: Socket? = null
    @Volatile private var accepted = false

    /** Frames dropped because the connection was busy. */
    val dropped: Long get() = lock.withLock { waiting.dropped }

    private val thread = Thread(::run, "ks-beam-live-send").apply { isDaemon = true }

    fun start() = thread.start()

    override fun pace(top: Int, set: (Int) -> Unit) = lock.withLock {
        setRate = set
        rate = if (top > 0) LiveRate(top) else null
    }

    /** Calls [setRate] outside [lock] in order so an older step up cannot overwrite a newer cut. */
    private fun applyRate(changed: Int?) {
        if (changed == null) return
        rateLock.withLock {
            val (latest, callback) = lock.withLock { rate?.bitsPerSecond to setRate }
            if (latest != null) callback(latest)
        }
    }

    override fun format(f: LiveFormat) = lock.withLock {
        format = f
        waiting.restart() // the next keyframe carries the new format
    }

    override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean) = lock.withLock {
        val f = format ?: return
        if (wanted != null || annexB.size > LiveWire.MAX_FRAME) return
        if (waiting.offer(LiveFrame(annexB, ptsUs, key, System.nanoTime(), f))) changed.signalAll()
    }

    override fun ended(reason: LiveEnd) = end(LiveResult.of(reason))

    override fun close() = end(LiveResult.Stopped)

    private fun end(reason: LiveResult) {
        lock.withLock {
            if (wanted != null) return
            wanted = reason
            changed.signalAll()
        }
        // A connection too slow to take the goodbye is simply closed.
        Thread({ Thread.sleep(GOODBYE_MS); socket.closeQuietly() }, "ks-beam-live-bye").apply { isDaemon = true }.start()
    }

    private fun run() {
        var lostAt = 0L
        val result: LiveResult
        while (true) {
            lock.withLock { wanted }?.let { result = it; return finish(it) }
            val outcome = try {
                connection { if (lostAt != 0L) { lostAt = 0; onLost(false) } }
            } catch (e: LiveBrokenException) {
                LiveResult.Failed
            } catch (e: IOException) {
                null
            } finally {
                socket.closeQuietly()
            }
            if (outcome != null) return finish(outcome)
            if (!accepted) return finish(lock.withLock { wanted } ?: LiveResult.NoConnection)
            val now = System.nanoTime()
            if (lostAt == 0L) { lostAt = now; onLost(true) }
            if (now - lostAt > limits.retryMs * 1_000_000) return finish(LiveResult.NetworkLost)
            lock.withLock {
                // Every new frame signals too: wait on, or it would be tried again at each picture.
                var left = limits.retryEveryMs * 1_000_000
                while (wanted == null && left > 0) left = changed.awaitNanos(left)
            }
        }
    }

    private fun finish(result: LiveResult) {
        lock.withLock { if (wanted == null) wanted = result; waiting.restart() }
        onEnd(result)
    }

    /** One connection until it ends: the result, or null (or an [IOException]) when it was lost. */
    private fun connection(back: () -> Unit): LiveResult? {
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.sendBufferSize = limits.sendBuffer
        s.connect(address, limits.connectMs)
        s.soTimeout = limits.silentMs
        val out = s.getOutputStream()
        val input = BufferedInputStream(s.getInputStream())
        val nonce = ByteArray(LiveWire.NONCE_BYTES).also(LiveWire.random::nextBytes)
        out.write(LiveWire.hello(nonce))
        val tvNonce = LiveWire.readHello(input, System.nanoTime() + limits.silentMs * 1_000_000L)
        val keys = pairing.keys(nonce, tvNonce)
        val seal = LiveSeal(keys.toTv)
        val open = LiveSeal(keys.toSender)
        out.write(seal.seal(LiveWire.START, session, shortName()))
        val answer = try {
            LiveWire.read(input, open, LiveWire.MAX_SMALL)
        } catch (e: IOException) {
            // The TV hangs up without a word when it cannot open what we sealed with the code.
            if (!accepted && (e is EOFException || e is SocketException || e is LiveBrokenException) && lock.withLock { wanted } == null) return LiveResult.WrongCode
            throw e
        }
        when (answer[0].toInt()) {
            LiveWire.READY -> {}
            LiveWire.BUSY -> return LiveResult.Busy
            LiveWire.STOP -> return LiveResult.StoppedOnTv
            else -> throw LiveBrokenException("answer ${answer[0]}")
        }
        lock.withLock {
            waiting.restart()
            onTheWay.clear()
            rate?.restart()
            fromTv = null
            lost = false
            askedAt = 0
        }
        if (!accepted) { accepted = true; onReady() }
        back()
        Thread({ listen(s, input, open) }, "ks-beam-live-listen").apply { isDaemon = true }.start()
        return send(out, seal)
    }

    private fun shortName(): ByteArray = LivePairingStore.capUtf8(name, LiveWire.MAX_NAME).toByteArray(Charsets.UTF_8)

    private fun send(out: java.io.OutputStream, seal: LiveSeal): LiveResult? {
        var sentFormat: LiveFormat? = null
        var saidAt = System.nanoTime()
        while (true) {
            var ask = false
            var frame: LiveFrame? = null
            var slower: Int? = null
            lock.withLock {
                val end = wanted
                if (end == null && fromTv == null && !lost) {
                    val now = System.nanoTime()
                    val oldest = onTheWay.firstOrNull()
                    if (oldest != null) slower = rate?.waiting(oldest / 1_000_000, now / 1_000_000)
                    val busy = oldest != null && (now - oldest > limits.waitingMs * 1_000_000 || onTheWay.size >= MAX_ON_THE_WAY)
                    if (!busy) frame = waiting.poll(now)
                    if (frame != null) onTheWay.addLast(now)
                    if (frame == null) {
                        // Asked only when the connection is free again: a keyframe is large, and
                        // asking for one while the last is still on its way would only fill it up more.
                        ask = !busy && waiting.waitingForKey && (askedAt == 0L || now - askedAt > limits.askKeyEveryMs * 1_000_000)
                        if (ask) askedAt = now
                        else changed.await(minOf(limits.askKeyEveryMs, limits.aliveMs) / 4 + 1, TimeUnit.MILLISECONDS)
                    }
                }
            }
            applyRate(slower)
            lock.withLock { fromTv }?.let { return it }
            if (lock.withLock { lost }) return null
            lock.withLock { wanted }?.let {
                runCatching { out.write(seal.seal(LiveWire.END)) }
                return it
            }
            if (ask) needKeyframe()
            val f = frame
            if (f != null) {
                if (f.format !== sentFormat) {
                    out.write(seal.seal(LiveWire.FORMAT, LiveWire.format(f.format!!)))
                    sentFormat = f.format
                }
                out.write(seal.seal(LiveWire.FRAME, LiveWire.frameHead(f), f.data))
                saidAt = System.nanoTime()
            } else if (System.nanoTime() - saidAt > limits.aliveMs * 1_000_000) {
                out.write(seal.seal(LiveWire.ALIVE))
                saidAt = System.nanoTime()
            }
        }
    }

    private fun listen(s: Socket, input: BufferedInputStream, open: LiveSeal) {
        val end: LiveResult? = try {
            var stop: LiveResult? = null
            while (stop == null) {
                when (LiveWire.read(input, open, LiveWire.MAX_SMALL)[0].toInt()) {
                    LiveWire.KEYFRAME -> lock.withLock { waiting.restart(); askedAt = 0; changed.signalAll() }
                    LiveWire.STOP -> stop = LiveResult.StoppedOnTv
                    LiveWire.SEEN -> applyRate(lock.withLock {
                        val sent = onTheWay.removeFirstOrNull()
                        changed.signalAll()
                        sent?.let { rate?.seen(it / 1_000_000, System.nanoTime() / 1_000_000) }
                    })
                    LiveWire.ALIVE -> {}
                    else -> throw LiveBrokenException("unknown message")
                }
            }
            stop
        } catch (e: LiveBrokenException) {
            LiveResult.Failed
        } catch (e: IOException) {
            null
        }
        lock.withLock {
            if (socket !== s) return
            if (end != null) fromTv = end else lost = true
            changed.signalAll()
        }
        s.closeQuietly() // frees a write that is still waiting
    }

    private companion object {
        const val GOODBYE_MS = 500L
        const val MAX_ON_THE_WAY = 32
    }
}

internal fun Socket?.closeQuietly() { runCatching { this?.close() } }
