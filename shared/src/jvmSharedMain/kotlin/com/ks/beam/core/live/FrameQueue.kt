package com.ks.beam.core.live

/** One encoded picture. [atNs] is `System.nanoTime()` when this device got it; [format] is what decodes it. */
class LiveFrame(val data: ByteArray, val ptsUs: Long, val key: Boolean, val atNs: Long, val format: LiveFormat? = null)

/**
 * The few frames that may wait for a connection or a decoder. A frame needs the one before it, so
 * when they wait too long everything goes and nothing is taken until the next keyframe
 * ([waitingForKey]: ask for one). Only a keyframe that is itself still waiting stays, so a slow
 * connection still moves on. Not thread-safe.
 */
class FrameQueue(private val maxFrames: Int, maxAgeMs: Long, private val maxBytes: Int = 8 * 1024 * 1024) {
    private val maxAgeNs = maxAgeMs * 1_000_000
    private val frames = ArrayDeque<LiveFrame>()
    private var bytes = 0

    var waitingForKey = true; private set
    var dropped = 0L; private set
    val isEmpty: Boolean get() = frames.isEmpty()

    /** False when [frame] was dropped. */
    fun offer(frame: LiveFrame): Boolean {
        if (frame.key) {
            // Complete in itself: what still waits before it is old.
            clear()
            waitingForKey = false
        } else {
            val oldest = frames.firstOrNull()
            val late = oldest != null &&
                (frames.size >= maxFrames || frame.atNs - oldest.atNs > maxAgeNs || bytes + frame.data.size > maxBytes)
            if (late) {
                clear()
                if (oldest!!.key) { add(oldest); dropped-- }
                waitingForKey = true
            }
            if (waitingForKey) { dropped++; return false }
        }
        add(frame)
        return true
    }

    /** The next frame, never one that has waited too long by [nowNs] (then nothing until a keyframe). */
    fun poll(nowNs: Long): LiveFrame? {
        val frame = frames.firstOrNull() ?: return null
        if (!frame.key && nowNs - frame.atNs > maxAgeNs) { restart(); return null }
        frames.removeFirst()
        bytes -= frame.data.size
        return frame
    }

    /** What waits is of no use any more (a new connection, a decoder that lost its place). */
    fun restart() { clear(); waitingForKey = true }

    private fun add(frame: LiveFrame) { frames.addLast(frame); bytes += frame.data.size }
    private fun clear() { dropped += frames.size; frames.clear(); bytes = 0 }
}
