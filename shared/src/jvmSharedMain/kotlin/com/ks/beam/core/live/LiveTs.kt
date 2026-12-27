package com.ks.beam.core.live

import com.ks.beam.core.MediaSource
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The slow way: the frames as an endless MPEG-TS "file" that [com.ks.beam.core.MediaServer] serves
 * and a TV's or projector's own player reads (specs/live.md, section 3). How late the picture is
 * decides the player, by how much it reads before it starts.
 *
 * Players count what they have in seconds of video, and a still screen sends no frames. So while
 * nothing comes the last keyframe is repeated (asked for first, when the last frame was not one):
 * a player starts and stays on a still picture too.
 */
class LiveTs(
    override val name: String,
    override val mimeType: String = "video/mp2t",
    private val stillAfterMs: Long = 500,
    private val clockEveryMs: Long = 80,
    private val waitingFrames: Int = 120,
    private val waitingMs: Long = 2_000,
) : LiveRoute, MediaSource {
    override val length: Long get() = -1
    override val live: Boolean get() = true
    @Volatile override var needKeyframe: () -> Unit = {}

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Under the lock.
    private val readers = mutableListOf<Reader>()
    private var format: LiveFormat? = null
    private var firstPtsUs: Long? = null
    private var latest: LiveFrame? = null
    private var latestUs = 0L
    private var latestAt = System.nanoTime()
    private var over = false
    private var askedAt = 0L
    private var quietSince = System.nanoTime()

    /** How long no player has been reading, in ms; 0 while one is. */
    val quietMs: Long get() = lock.withLock { if (readers.isNotEmpty()) 0 else (System.nanoTime() - quietSince) / 1_000_000 }
    /** True once a player has asked for the stream. */
    @Volatile var opened = false; private set

    override fun format(f: LiveFormat) = lock.withLock {
        format = f
        latest = null
        readers.forEach { it.waiting.restart() }
    }

    override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean) = lock.withLock {
        if (over) return
        val first = firstPtsUs ?: ptsUs.also { firstPtsUs = it }
        val frame = LiveFrame(H264.accessUnit(annexB, key, format), ptsUs - first, key, System.nanoTime(), format)
        latest = frame
        latestUs = frame.ptsUs
        latestAt = frame.atNs
        readers.forEach { it.waiting.offer(frame) }
        changed.signalAll()
    }

    override fun ended(reason: LiveEnd) = close()

    override fun close() = lock.withLock {
        over = true
        changed.signalAll()
    }

    override fun openAt(offset: Long): InputStream = lock.withLock {
        if (over || readers.size >= MAX_READERS) throw IOException("the live stream takes no more players")
        opened = true
        // A player that comes later starts at the stream's present time, not where the last frame was.
        val now = System.nanoTime()
        val nowUs = latestUs + (now - latestAt) / 1000
        Reader(nowUs).also { reader ->
            readers += reader
            // The picture on screen now, when it can be shown on its own.
            latest?.takeIf { it.key }?.let { reader.waiting.offer(LiveFrame(it.data, nowUs, true, now, it.format)) }
        }
    }

    /** Whether it is time to ask for a missing keyframe (again). Under the lock; the asking is done outside it. */
    private fun timeToAsk(): Boolean {
        val now = System.nanoTime()
        if (askedAt != 0L && now - askedAt < ASK_EVERY_NS) return false
        askedAt = now
        return true
    }

    private inner class Reader(private var timeUs: Long) : InputStream() {
        val waiting = FrameQueue(waitingFrames, waitingMs)
        private val muxer = TsMuxer()
        private var chunk = ByteArray(0)
        private var at = 0
        private var closed = false
        /** The last frame sent, and when something was sent and when a frame. [timeUs] is the stream time then. */
        private var sent: LiveFrame? = null
        private var sentAt = System.nanoTime()
        private var frameAt = sentAt

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (at == chunk.size) {
                chunk = next() ?: return -1
                at = 0
            }
            val n = minOf(len, chunk.size - at)
            chunk.copyInto(b, off, at, at + n)
            at += n
            return n
        }

        /** The packets of the next frame, or of the clock while none comes; null at the end. */
        private fun next(): ByteArray? {
            var ask = false
            val frame = lock.withLock {
                if (closed || over) return null
                if (waiting.isEmpty) changed.await(clockEveryMs, TimeUnit.MILLISECONDS)
                if (closed || over) return null
                waiting.poll(System.nanoTime()).also {
                    val still = System.nanoTime() - frameAt > stillAfterMs * 1_000_000
                    if (it == null && (waiting.waitingForKey || (still && sent?.key == false))) ask = timeToAsk()
                }
            }
            if (ask) needKeyframe()
            val now = System.nanoTime()
            val elapsed = timeUs + (now - sentAt) / 1000
            val last = sent
            val repeat = frame == null && last != null && last.key && now - frameAt > stillAfterMs * 1_000_000
            // The stream's time never goes back, also when a frame was taken before the last clock.
            timeUs = maxOf(if (frame != null) frame.ptsUs else elapsed, timeUs + 1000)
            sentAt = now
            val show = frame ?: if (repeat) last else null
            if (show == null) return muxer.clock(timeUs)
            sent = show
            frameAt = now
            return muxer.frame(show.data, timeUs, show.key)
        }

        override fun close() = lock.withLock {
            closed = true
            if (readers.remove(this) && readers.isEmpty()) quietSince = System.nanoTime()
        }
    }

    private companion object {
        /** Players open the address twice or so to look at it first. */
        const val MAX_READERS = 4
        const val ASK_EVERY_NS = 500_000_000L
    }
}
