package com.ks.beam.core.live

import java.io.EOFException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.security.SecureRandom

/** Times and sizes of the quick way; tests make them shorter. */
data class LiveLimits(
    val connectMs: Int = 3_000,
    /** Silence after which the connection counts as lost. Each side says something every [aliveMs]. */
    val silentMs: Int = 3_000,
    val aliveMs: Long = 1_000,
    /** How long a lost connection is tried again. */
    val retryMs: Long = 10_000,
    val retryEveryMs: Long = 500,
    val askKeyEveryMs: Long = 500,
    /**
     * Frames waiting for a connection that is still busy: more, or older, and they are dropped. It is
     * busy while the TV has not said within [waitingMs] that a frame arrived: the systems' own
     * buffers can take half a second of video without a word (measured on macOS), so they do not count.
     */
    val waitingFrames: Int = 6,
    val waitingMs: Long = 120,
    /** Small: what waits in the systems' buffers only makes the picture later. */
    val sendBuffer: Int = 128 * 1024,
    val receiveBuffer: Int = 256 * 1024,
)

/** The messages of the quick way (specs/live.md, section 2). */
internal object LiveWire {
    private val MAGIC = "KSLV".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1
    const val NONCE_BYTES = 32
    const val HELLO_BYTES = 4 + 1 + NONCE_BYTES
    const val SESSION_BYTES = 16

    // Sender to TV.
    const val START = 1 // session (16) | name
    const val FORMAT = 2 // width (2) | height (2) | SPS length (2) | SPS | PPS length (2) | PPS
    const val FRAME = 3 // flags (1: keyframe) | time in µs (8) | H.264, Annex B
    const val END = 4
    // TV to sender.
    const val READY = 16
    const val BUSY = 17
    const val KEYFRAME = 18
    const val STOP = 19
    const val SEEN = 20 // one more frame has arrived
    // Both.
    const val ALIVE = 32

    const val FRAME_HEAD = 9
    /** Hard limits on a length read from the network, checked before any memory is taken for it. */
    const val MAX_TO_TV = 4 * 1024 * 1024
    const val MAX_SMALL = 1024
    const val MAX_FRAME = MAX_TO_TV - FRAME_HEAD - 1 - LiveSeal.TAG_BYTES
    const val MAX_SIDE = 8192
    const val MAX_NAME = 200

    val random = SecureRandom()

    fun hello(nonce: ByteArray): ByteArray = MAGIC + byteArrayOf(VERSION.toByte()) + nonce

    /** The other side's nonce. */
    fun readHello(input: InputStream, deadlineNs: Long): ByteArray {
        val b = ByteArray(HELLO_BYTES)
        input.readAll(b, deadlineNs)
        if (!b.copyOf(4).contentEquals(MAGIC)) throw LiveBrokenException("not a live connection")
        if (b[4].toInt() != VERSION) throw LiveBrokenException("live version ${b[4]}")
        return b.copyOfRange(5, HELLO_BYTES)
    }

    /** Reads a framed ciphertext (4-byte length + sealed body) with bounds checked before allocating. */
    fun readSealed(input: InputStream, max: Int, deadlineNs: Long? = null): Pair<ByteArray, ByteArray> {
        val length = ByteArray(4)
        input.readAll(length, deadlineNs)
        val n = getInt(length, 0)
        if (n <= LiveSeal.TAG_BYTES || n > max) throw LiveBrokenException("message length $n")
        val sealed = ByteArray(n)
        input.readAll(sealed, deadlineNs)
        return length to sealed
    }

    /** The next message, opened. [max] is what this side accepts at this point. */
    fun read(input: InputStream, seal: LiveSeal, max: Int, deadlineNs: Long? = null): ByteArray {
        val (length, sealed) = readSealed(input, max, deadlineNs)
        return seal.open(length, sealed)
    }

    fun format(f: LiveFormat): ByteArray {
        val sps = H264.nal(f.sps)
        val pps = H264.nal(f.pps)
        require(f.width in 1..MAX_SIDE && f.height in 1..MAX_SIDE && sps.size in 1..MAX_SMALL && pps.size in 1..MAX_SMALL) { "format" }
        return short(f.width) + short(f.height) + short(sps.size) + sps + short(pps.size) + pps
    }

    fun parseFormat(m: ByteArray): LiveFormat {
        fun bad(): Nothing = throw LiveBrokenException("format")
        if (m.size < 1 + 6) bad()
        val width = getShort(m, 1)
        val height = getShort(m, 3)
        val spsSize = getShort(m, 5)
        val ppsAt = 7 + spsSize
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || spsSize !in 1..MAX_SMALL || m.size < ppsAt + 2) bad()
        val ppsSize = getShort(m, ppsAt)
        if (ppsSize !in 1..MAX_SMALL || m.size != ppsAt + 2 + ppsSize) bad()
        return LiveFormat(width, height, m.copyOfRange(7, ppsAt), m.copyOfRange(ppsAt + 2, m.size))
    }

    fun frameHead(f: LiveFrame): ByteArray = ByteArray(FRAME_HEAD).also {
        it[0] = if (f.key) 1 else 0
        putLong(it, 1, f.ptsUs)
    }

    private fun short(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
}

/** Fills [b]; with a [deadlineNs], a sender that trickles bytes cannot hold the connection open. */
private fun InputStream.readAll(b: ByteArray, deadlineNs: Long?) {
    var at = 0
    while (at < b.size) {
        val n = read(b, at, b.size - at)
        if (n < 0) throw EOFException("connection closed")
        at += n
        if (deadlineNs != null && at < b.size && System.nanoTime() - deadlineNs > 0) throw SocketTimeoutException("too slow")
    }
}
