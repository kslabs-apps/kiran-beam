package com.ks.beam.core.live

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Why the TV stopped showing a screen. */
enum class ShowEnd { Stopped, StoppedHere, NetworkLost, Failed }

/** What the TV does with a screen that is sent to it. One call at a time, on network threads: never block. */
interface LiveShow {
    fun started(name: String)
    fun format(f: LiveFormat)
    /** [receivedNs]: `System.nanoTime()` when the whole frame had arrived. */
    fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long)
    /** The connection is lost and may come back; [back] or [ended] follows. */
    fun lost()
    fun back()
    fun ended(reason: ShowEnd)
}

/**
 * The TV's side of the quick way (specs/live.md, section 2): takes one sender at a time. [pairing]
 * is asked for each connection; [onWrongCode] tells of a sender that did not have the right keys.
 */
class QuickReceiver private constructor(
    private val pairings: () -> List<LivePairing>,
    private val show: LiveShow,
    private val onWrongCode: () -> Unit,
    private val limits: LiveLimits,
    private val dummy: Unit,
) : AutoCloseable {
    constructor(
        pairing: () -> LivePairing,
        show: LiveShow,
        onWrongCode: () -> Unit = {},
        limits: LiveLimits = LiveLimits(),
    ) : this(pairings = { listOf(pairing()) }, show = show, onWrongCode = onWrongCode, limits = limits, dummy = Unit)
    private class Session(val id: ByteArray, val pairing: LivePairing) {
        /** Null while the connection is lost. */
        var line: Line? = null
        var lostAt = 0L
    }

    /** An accepted connection; its messages go out on [worker] only. */
    private class Line(val socket: Socket, val seal: LiveSeal)

    private val server = ServerSocket().apply {
        reuseAddress = true
        receiveBufferSize = limits.receiveBuffer // taken over by the accepted connections
        bind(InetSocketAddress(0))
    }
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "ks-beam-live-receive").apply { isDaemon = true } }
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ks-beam-live-answer").apply { isDaemon = true } }
    private val connections = AtomicInteger()
    private val lock = Any()
    private var current: Session? = null
    /** Sessions stopped here or replaced by a newer session from the same pairing (bounded). */
    private val retiredIds = ArrayDeque<ByteArray>()
    @Volatile private var closed = false

    val port: Int get() = server.localPort

    init {
        worker.scheduleWithFixedDelay(::tick, limits.aliveMs, limits.aliveMs, TimeUnit.MILLISECONDS)
        pool.execute {
            while (!closed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (connections.incrementAndGet() > MAX_CONNECTIONS) {
                    connections.decrementAndGet()
                    socket.closeQuietly()
                    continue
                }
                pool.execute {
                    try { socket.use(::serve) } catch (_: IOException) {} finally { connections.decrementAndGet() }
                }
            }
        }
    }

    /** The picture cannot go on without a keyframe. */
    fun requestKeyframe() { synchronized(lock) { current?.line }?.let { say(it, LiveWire.KEYFRAME) } }

    private fun retire(id: ByteArray) {
        if (retiredIds.any { it.contentEquals(id) }) return
        if (retiredIds.size >= MAX_RETIRED) retiredIds.removeFirst()
        retiredIds.addLast(id)
    }

    /** The viewer ends it: tells the sender. */
    fun stop() {
        synchronized(lock) {
            val session = current ?: return
            current = null
            retire(session.id)
            session.line?.let { line -> say(line, LiveWire.STOP) { line.socket.closeQuietly() } }
            show.ended(ShowEnd.StoppedHere)
        }
    }

    override fun close() {
        closed = true
        stop()
        runCatching { server.close() }
        worker.shutdown() // still sends the goodbye
        pool.shutdown()
    }

    private fun say(line: Line, type: Int, then: () -> Unit = {}) {
        try {
            worker.execute {
                try { line.socket.getOutputStream().write(line.seal.seal(type)) } catch (_: IOException) { line.socket.closeQuietly() }
                then()
            }
        } catch (_: RejectedExecutionException) {
            line.socket.closeQuietly()
        }
    }

    private fun tick() {
        synchronized(lock) {
            val session = current ?: return
            val line = session.line
            if (line != null) {
                say(line, LiveWire.ALIVE)
            } else if (System.nanoTime() - session.lostAt > limits.retryMs * 1_000_000) {
                current = null
                show.ended(ShowEnd.NetworkLost)
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = limits.silentMs
        val deadline = System.nanoTime() + limits.silentMs * 1_000_000L
        val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        val senderNonce = LiveWire.readHello(input, deadline)
        val nonce = ByteArray(LiveWire.NONCE_BYTES).also(LiveWire.random::nextBytes)
        socket.getOutputStream().write(LiveWire.hello(nonce))
        val (length, sealed) = LiveWire.readSealed(input, LiveWire.MAX_SMALL, deadline)
        val candidates = pairings()
        var matched: Triple<LiveKeys, ByteArray, LivePairing>? = null
        for (candidate in candidates) {
            val keys = candidate.keys(senderNonce, nonce)
            val opened = runCatching { LiveSeal(keys.toTv).open(length, sealed) }.getOrNull()
            if (opened != null) {
                matched = Triple(keys, opened, candidate)
                break
            }
        }
        val (keys, start, matchedPairing) = matched ?: run {
            onWrongCode()
            throw LiveBrokenException("no matching pairing")
        }
        val open = LiveSeal(keys.toTv).apply { skipFirst() }
        if (start[0].toInt() != LiveWire.START || start.size !in 1 + LiveWire.SESSION_BYTES..1 + LiveWire.SESSION_BYTES + LiveWire.MAX_NAME) return
        val id = start.copyOfRange(1, 1 + LiveWire.SESSION_BYTES)
        val name = String(start, 1 + LiveWire.SESSION_BYTES, start.size - 1 - LiveWire.SESSION_BYTES).filterNot(Char::isISOControl)

        val line = Line(socket, LiveSeal(keys.toSender))
        var refusal: Int? = null
        val session = synchronized(lock) {
            val running = current
            when {
                closed || retiredIds.any { it.contentEquals(id) } -> {
                    refusal = LiveWire.STOP
                    null
                }
                running != null && running.id.contentEquals(id) -> {
                    // The same session coming back: its old connection may not have noticed yet that it is dead.
                    running.line?.socket.closeQuietly()
                    running.line = line
                    say(line, LiveWire.READY)
                    show.back()
                    running
                }
                running != null && running.pairing.sameKeyAs(matchedPairing) -> {
                    // Same pairing starting a new session: retire the old ID so its late reconnects get STOP.
                    retire(running.id)
                    running.line?.socket.closeQuietly()
                    val next = Session(id, matchedPairing).also { it.line = line }
                    current = next
                    show.ended(ShowEnd.Stopped)
                    say(line, LiveWire.READY)
                    show.started(name)
                    next
                }
                running != null -> {
                    refusal = LiveWire.BUSY
                    null
                }
                else -> {
                    val next = Session(id, matchedPairing).also { it.line = line }
                    current = next
                    say(line, LiveWire.READY)
                    show.started(name)
                    next
                }
            }
        }
        val refuse = refusal
        if (session == null) {
            if (refuse != null) runCatching { socket.getOutputStream().write(line.seal.seal(refuse)) }
            return
        }
        try {
            receive(input, open, session, line)
        } catch (e: LiveBrokenException) {
            over(session, line, ShowEnd.Failed)
        } catch (e: IOException) {
            synchronized(lock) {
                if (current === session && session.line === line) {
                    session.line = null
                    session.lostAt = System.nanoTime()
                    show.lost()
                }
            }
        }
    }

    private fun over(session: Session, line: Line, reason: ShowEnd) = synchronized(lock) {
        if (current === session && session.line === line) {
            current = null
            show.ended(reason)
        }
    }

    private fun receive(input: BufferedInputStream, open: LiveSeal, session: Session, line: Line) {
        var formatted = false
        while (true) {
            val m = LiveWire.read(input, open, LiveWire.MAX_TO_TV)
            val now = System.nanoTime()
            when (m[0].toInt()) {
                LiveWire.FORMAT -> {
                    val f = LiveWire.parseFormat(m)
                    formatted = true
                    show(session, line) { format(f) }
                }
                LiveWire.FRAME -> {
                    if (!formatted || m.size <= 1 + LiveWire.FRAME_HEAD) throw LiveBrokenException("frame")
                    val annexB = m.copyOfRange(1 + LiveWire.FRAME_HEAD, m.size)
                    show(session, line) { frame(annexB, getLong(m, 2), m[1].toInt() and 1 == 1, now) }
                    say(line, LiveWire.SEEN)
                }
                LiveWire.ALIVE -> {}
                LiveWire.END -> return over(session, line, ShowEnd.Stopped)
                else -> throw LiveBrokenException("unknown message")
            }
        }
    }

    private inline fun show(session: Session, line: Line, call: LiveShow.() -> Unit) = synchronized(lock) {
        if (current === session && session.line === line) show.call()
    }

    companion object {
        private const val MAX_CONNECTIONS = 4
        private const val MAX_RETIRED = 16

        /** Receiver that authenticates incoming senders against any currently paired device secret. */
        fun forPairings(
            pairings: () -> List<LivePairing>,
            show: LiveShow,
            onWrongCode: () -> Unit = {},
            limits: LiveLimits = LiveLimits(),
        ): QuickReceiver = QuickReceiver(pairings, show, onWrongCode, limits, Unit)
    }
}
