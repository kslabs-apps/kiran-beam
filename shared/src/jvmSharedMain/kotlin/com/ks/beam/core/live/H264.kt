package com.ks.beam.core.live

/** The little of H.264's byte format (Annex B) that sending and packing need. */
object H264 {
    private val START = byteArrayOf(0, 0, 0, 1)
    private val DELIMITER = byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())
    const val IDR = 5
    const val SPS = 7
    const val PPS = 8
    const val AUD = 9

    /** [unit] without a start code, whether it had one or not. */
    fun nal(unit: ByteArray): ByteArray {
        val at = startCodeEnd(unit, 0)
        return if (at < 0) unit else unit.copyOfRange(at, unit.size)
    }

    /** [unit] with a start code, as MediaCodec's `csd-0` and `csd-1` want it. */
    fun withStart(unit: ByteArray): ByteArray = START + nal(unit)

    /**
     * One frame as a stream that can be joined at any time needs it: a delimiter first, and the SPS
     * and PPS with every keyframe. What [annexB] already has is not added again.
     */
    fun accessUnit(annexB: ByteArray, key: Boolean, format: LiveFormat?): ByteArray {
        val head = headUnits(annexB)
        val delimited = head.firstOrNull()?.second == AUD
        val rest = if (delimited) head.getOrNull(1)?.first ?: annexB.size else 0
        val sets = if (key && format != null && head.none { it.second == SPS }) withStart(format.sps) + withStart(format.pps) else ByteArray(0)
        if (delimited && sets.isEmpty()) return annexB
        val out = ByteArray(DELIMITER.size + sets.size + annexB.size - rest)
        DELIMITER.copyInto(out)
        sets.copyInto(out, DELIMITER.size)
        annexB.copyInto(out, DELIMITER.size + sets.size, rest)
        return out
    }

    /** Offset (of the start code) and type of each unit up to and including the first slice. */
    internal fun headUnits(b: ByteArray): List<Pair<Int, Int>> {
        val units = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i + 3 < b.size) {
            if (b[i] == ZERO && b[i + 1] == ZERO && b[i + 2] == ONE) {
                val type = b[i + 3].toInt() and 0x1F
                units += (if (i > 0 && b[i - 1] == ZERO) i - 1 else i) to type
                if (type in 1..IDR) break
                i += 3
            } else {
                i++
            }
        }
        return units
    }

    private fun startCodeEnd(b: ByteArray, at: Int): Int = when {
        b.size > at + 3 && b[at] == ZERO && b[at + 1] == ZERO && b[at + 2] == ONE -> at + 3
        b.size > at + 4 && b[at] == ZERO && b[at + 1] == ZERO && b[at + 2] == ZERO && b[at + 3] == ONE -> at + 4
        else -> -1
    }

    private const val ZERO: Byte = 0
    private const val ONE: Byte = 1
}
