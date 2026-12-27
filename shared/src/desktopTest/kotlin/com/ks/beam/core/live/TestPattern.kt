package com.ks.beam.core.live

import java.io.ByteArrayOutputStream

/**
 * A made-up H.264 picture without an encoder: vertical grey bars and a square that moves one
 * macroblock a frame, with the frame's number as 16 black or white blocks in the second row. Baseline
 * profile; keyframes hold one row of raw blocks that the rows below repeat, other frames only raw
 * blocks where something changed and "the rest as before".
 */
class TestPattern(private val columns: Int = 80, private val rows: Int = 45) {
    val width = columns * 16
    val height = rows * 16
    val format = LiveFormat(width, height, sps(), pps())
    private var frameNum = 0
    private var idrId = 0
    private var painted = emptySet<Int>()

    /** The picture of [number]; a keyframe stands on its own. */
    fun frame(number: Int, key: Boolean): ByteArray {
        val now = blocks(number)
        val b = Bits()
        if (key) frameNum = 0 else frameNum = (frameNum + 1) and 0xFF
        b.ue(0) // first macroblock
        b.ue(if (key) 7 else 5) // slice type I or P
        b.ue(0) // PPS
        b.u(8, frameNum)
        if (key) b.ue(idrId++ and 1)
        if (!key) { b.u(1, 0); b.u(1, 0) } // reference counts and order as they are
        if (key) { b.u(1, 0); b.u(1, 0) } else b.u(1, 0) // reference marking
        b.se(0) // quantiser
        b.ue(1) // no deblocking
        if (key) keyframe(b, now) else {
            var skipped = 0
            val changed = now.keys + painted
            for (mb in 0 until columns * rows) {
                if (mb !in changed) { skipped++; continue }
                b.ue(skipped); skipped = 0
                b.ue(5 + 25)
                raw(b, now[mb] ?: bar(mb % columns))
            }
            if (skipped > 0) b.ue(skipped)
        }
        painted = now.keys
        b.end()
        return START + byteArrayOf(if (key) 0x65 else 0x41) + protect(b.bytes())
    }

    private fun keyframe(b: Bits, now: Map<Int, Int>) {
        val isRaw = BooleanArray(columns * rows)
        for (mb in isRaw.indices) {
            val x = mb % columns
            val above = mb - columns
            // Raw where the row above does not show the plain bar already.
            if (above < 0 || mb in now || above in now) {
                isRaw[mb] = true
                b.ue(25)
                raw(b, now[mb] ?: bar(x))
                continue
            }
            b.ue(1) // Intra 16x16, vertical, nothing added
            b.ue(2) // chroma: vertical
            b.se(0)
            // "No coefficients", written by how many the neighbours have (raw blocks count as 16).
            val a = if (x > 0) (if (isRaw[mb - 1]) 16 else 0) else -1
            val top = if (isRaw[above]) 16 else 0
            val n = if (a < 0) top else (a + top + 1) / 2
            if (n >= 8) b.u(6, 3) else b.u(1, 1)
        }
    }

    /** The square and the number's blocks: macroblock to brightness. */
    private fun blocks(number: Int): Map<Int, Int> = buildMap {
        for (bit in 0 until 16) put(columns + 2 + bit, if (number shr (15 - bit) and 1 == 1) 235 else 16)
        val left = number % (columns - 4)
        for (y in rows / 2 until rows / 2 + 4) for (x in left until left + 4) put(y * columns + x, 200)
    }

    private fun bar(x: Int) = 40 + x / 8 % 8 * 16

    private fun raw(b: Bits, luma: Int) {
        b.align()
        repeat(256) { b.u(8, luma) }
        repeat(128) { b.u(8, 128) }
    }

    private fun sps() = byteArrayOf(0x67) + protect(Bits().apply {
        u(8, 66); u(8, 0xC0); u(8, 40) // constrained baseline, level 4
        ue(0)
        ue(4) // 8 bits of frame number
        ue(2) // shown in the order sent
        ue(1); u(1, 0)
        ue(columns - 1); ue(rows - 1)
        u(1, 1); u(1, 1); u(1, 0)
        u(1, 1) // extra information: nothing is reordered
        u(1, 0); u(1, 0); u(1, 0); u(1, 0); u(1, 0); u(1, 0); u(1, 0); u(1, 0)
        u(1, 1); u(1, 1); ue(0); ue(0); ue(10); ue(10); ue(0); ue(1)
        end()
    }.bytes())

    private fun pps() = byteArrayOf(0x68) + protect(Bits().apply {
        ue(0); ue(0); u(1, 0); u(1, 0); ue(0); ue(0); ue(0); u(1, 0); u(2, 0); se(0); se(0); se(0); u(1, 1); u(1, 0); u(1, 0)
        end()
    }.bytes())

    private class Bits {
        private val out = ByteArrayOutputStream()
        private var byte = 0
        private var count = 0
        fun u(bits: Int, v: Int) {
            if (count == 0 && bits == 8) { out.write(v); return }
            for (i in bits - 1 downTo 0) {
                byte = (byte shl 1) or (v shr i and 1)
                if (++count == 8) { out.write(byte); byte = 0; count = 0 }
            }
        }
        fun ue(v: Int) {
            val n = 32 - Integer.numberOfLeadingZeros(v + 1)
            u(n - 1, 0); u(n, v + 1)
        }
        fun se(v: Int) = ue(if (v > 0) 2 * v - 1 else -2 * v)
        fun align() { while (count != 0) u(1, 0) }
        fun end() { u(1, 1); align() }
        fun bytes(): ByteArray = out.toByteArray()
    }

    companion object {
        private val START = byteArrayOf(0, 0, 0, 1)

        /** Breaks up byte runs that would look like a start code. */
        private fun protect(b: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(b.size + 16)
            var zeros = 0
            for (x in b) {
                if (zeros >= 2 && x in 0..3) { out.write(3); zeros = 0 }
                out.write(x.toInt())
                zeros = if (x.toInt() == 0) zeros + 1 else 0
            }
            return out.toByteArray()
        }
    }
}
