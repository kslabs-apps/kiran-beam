package com.ks.beam.core.live

import java.io.ByteArrayOutputStream

/**
 * Packs H.264 frames as an MPEG transport stream (ISO/IEC 13818-1) for players without our app:
 * one program with one video stream, no sound yet. Times are in µs and must grow with every call.
 */
class TsMuxer {
    private val counters = mutableMapOf(PAT_PID to 0, PMT_PID to 0, VIDEO_PID to 0)
    private var tablesAt = Long.MIN_VALUE

    /** One access unit ([H264.accessUnit]), with the tables before it where they are due. */
    fun frame(accessUnit: ByteArray, timeUs: Long, key: Boolean): ByteArray {
        val out = ByteArrayOutputStream(accessUnit.size + accessUnit.size / 40 + 4 * PACKET)
        tables(out, timeUs, force = key)
        val pes = pesHead(ticks(timeUs + LEAD_US)) + accessUnit
        var at = 0
        while (at < pes.size) {
            val first = at == 0
            val packet = ByteArray(PACKET) { 0xFF.toByte() }
            // The first packet carries the clock; the last is filled up inside its adaptation field.
            var field = if (first) 8 else 0
            val left = pes.size - at
            if (left < PACKET - 4 - field) field = PACKET - 4 - left
            head(packet, VIDEO_PID, start = first, field = field > 0, payload = true)
            if (field > 0) packet[4] = (field - 1).toByte()
            if (field > 1) packet[5] = ((if (first) 0x10 else 0) or (if (first && key) 0x40 else 0)).toByte()
            if (first) clock(packet, 6, ticks(timeUs))
            val n = minOf(left, PACKET - 4 - field)
            pes.copyInto(packet, 4 + field, at, at + n)
            at += n
            out.write(packet)
        }
        return out.toByteArray()
    }

    /** Only the clock (and the tables when due): keeps a player going while the picture is still. */
    fun clock(timeUs: Long): ByteArray {
        val out = ByteArrayOutputStream(3 * PACKET)
        tables(out, timeUs, force = false)
        val packet = ByteArray(PACKET) { 0xFF.toByte() }
        head(packet, VIDEO_PID, start = false, field = true, payload = false)
        packet[4] = (PACKET - 5).toByte()
        packet[5] = 0x10
        clock(packet, 6, ticks(timeUs))
        out.write(packet)
        return out.toByteArray()
    }

    private fun tables(out: ByteArrayOutputStream, timeUs: Long, force: Boolean) {
        if (!force && tablesAt != Long.MIN_VALUE && timeUs - tablesAt < TABLES_EVERY_US) return
        tablesAt = timeUs
        out.write(table(PAT_PID, PAT))
        out.write(table(PMT_PID, PMT))
    }

    private fun table(pid: Int, section: ByteArray) = ByteArray(PACKET) { 0xFF.toByte() }.also {
        head(it, pid, start = true, field = false, payload = true)
        it[4] = 0
        section.copyInto(it, 5)
    }

    private fun head(p: ByteArray, pid: Int, start: Boolean, field: Boolean, payload: Boolean) {
        p[0] = 0x47
        p[1] = ((if (start) 0x40 else 0) or (pid ushr 8)).toByte()
        p[2] = pid.toByte()
        // A packet without payload repeats the counter of the one before it.
        val next = counters.getValue(pid)
        val counter = if (payload) next else (next + 15) and 15
        if (payload) counters[pid] = (next + 1) and 15
        p[3] = ((if (field) 0x20 else 0) or (if (payload) 0x10 else 0) or counter).toByte()
    }

    private fun clock(p: ByteArray, at: Int, t: Long) {
        p[at] = (t ushr 25).toByte()
        p[at + 1] = (t ushr 17).toByte()
        p[at + 2] = (t ushr 9).toByte()
        p[at + 3] = (t ushr 1).toByte()
        p[at + 4] = (((t and 1) shl 7).toInt() or 0x7E).toByte()
        p[at + 5] = 0
    }

    private fun pesHead(pts: Long) = byteArrayOf(
        0, 0, 1, 0xE0.toByte(), 0, 0, // video; the length may stay open
        0x84.toByte(), 0x80.toByte(), 5,
        (0x21 or ((pts ushr 29).toInt() and 0x0E)).toByte(),
        (pts ushr 22).toByte(), ((pts ushr 14).toInt() or 1).toByte(),
        (pts ushr 7).toByte(), ((pts shl 1).toInt() or 1).toByte(),
    )

    companion object {
        const val PACKET = 188
        const val PAT_PID = 0
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        /** A frame is shown this long after its clock time, so all of it has arrived by then. */
        const val LEAD_US = 100_000L
        private const val TABLES_EVERY_US = 100_000L

        private fun ticks(us: Long) = (us * 9 / 100) and 0x1FFFFFFFFL

        private val PAT = section(0x00, 1, byteArrayOf(0, 1, (0xE0 or (PMT_PID ushr 8)).toByte(), PMT_PID.toByte()))
        private val PMT = section(
            0x02, 1,
            byteArrayOf(
                (0xE0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0, // the clock's stream
                0x1B, (0xE0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0, // H.264
            ),
        )

        private fun section(table: Int, id: Int, body: ByteArray): ByteArray {
            val length = 5 + body.size + 4
            val s = byteArrayOf(
                table.toByte(), (0xB0 or (length ushr 8)).toByte(), length.toByte(),
                (id ushr 8).toByte(), id.toByte(), 0xC1.toByte(), 0, 0,
            ) + body
            val crc = crc32(s)
            return s + ByteArray(4).also { putInt(it, 0, crc) }
        }

        /** CRC-32/MPEG-2. */
        internal fun crc32(b: ByteArray): Int {
            var crc = -1
            for (x in b) {
                crc = crc xor (x.toInt() shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            return crc
        }
    }
}
