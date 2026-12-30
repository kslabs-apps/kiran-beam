package com.ks.beam.core.live

/**
 * How much live casting sends, from what the TV's `SEEN` confirmations say about the Wi-Fi: down fast,
 * up slowly, never above [ceiling] (specs/live.md, "The picture follows the Wi-Fi").
 *
 * No platform code and no clock of its own: every call brings the time in milliseconds. Each call
 * returns the new rate in bits per second when it changed, else null. Not thread-safe.
 */
class LiveRate(private val ceiling: Int, floor: Int = FLOOR) {
    private val floor = minOf(floor, ceiling)

    var bitsPerSecond = ceiling; private set

    private var judgeFrom = Long.MIN_VALUE // frames sent before this say nothing about the present rate
    private var warmUntil: Long? = null
    private var lateSince: Long? = null
    private var calmSince: Long? = null
    private var seenAt = 0L
    private var cutAt: Long? = null
    private var upAt: Long? = null
    private var calmWait = CALM_MS
    private var bestNow = Long.MAX_VALUE
    private var bestBefore = Long.MAX_VALUE
    private var bestFrom = 0L

    /** A new connection: the rate stays, what was measured on the old one does not. */
    fun restart() {
        judgeFrom = Long.MIN_VALUE
        warmUntil = null
        lateSince = null
        calmSince = null
        bestNow = Long.MAX_VALUE
        bestBefore = Long.MAX_VALUE
    }

    /** The TV confirmed a frame that was sent at [sentMs]. */
    fun seen(sentMs: Long, nowMs: Long): Int? {
        if (warmUntil == null) { warmUntil = nowMs + WARM_MS; bestFrom = nowMs }
        val age = nowMs - sentMs
        if (nowMs - bestFrom >= BEST_MS) { bestBefore = bestNow; bestNow = Long.MAX_VALUE; bestFrom = nowMs }
        bestNow = minOf(bestNow, age)
        val flowed = nowMs - seenAt <= GAP_MS
        seenAt = nowMs
        if (nowMs < warmUntil!! || sentMs < judgeFrom) return null

        val late = age > minOf(bestNow, bestBefore, MAX_BEST_MS) + LATE_MS
        if (late) {
            calmSince = null
            val since = lateSince ?: nowMs.also { lateSince = it }
            return if (age > STUCK_MS || nowMs - since >= LATE_FOR_MS) down(nowMs) else null
        }
        lateSince = null
        if (calmSince == null || !flowed) calmSince = nowMs
        return up(nowMs)
    }

    /** Called while frames are unconfirmed, with when the oldest of them was sent: a sudden break. */
    fun waiting(oldestSentMs: Long, nowMs: Long): Int? {
        val warm = warmUntil ?: return null
        if (nowMs < warm || oldestSentMs < judgeFrom || nowMs - oldestSentMs <= STUCK_MS) return null
        return down(nowMs)
    }

    private fun down(nowMs: Long): Int? {
        calmSince = null
        lateSince = null
        if (cutAt?.let { nowMs - it < HOLD_MS } == true) return null
        cutAt = nowMs
        judgeFrom = nowMs
        // The last step up was too much: wait longer before the next try.
        if (upAt?.let { nowMs - it <= FAILED_UP_MS } == true) calmWait = minOf(calmWait * 2, MAX_CALM_MS)
        upAt = null
        return change((bitsPerSecond.toLong() * 2 / 3).toInt().coerceAtLeast(floor))
    }

    private fun up(nowMs: Long): Int? {
        val stepped = upAt
        if (stepped != null && nowMs - stepped >= HELD_MS) calmWait = CALM_MS
        if (bitsPerSecond >= ceiling) return null
        if (nowMs - calmSince!! < calmWait) return null
        if (stepped != null && nowMs - stepped < STEP_MS) return null
        upAt = nowMs
        return change(minOf(bitsPerSecond + STEP, ceiling))
    }

    private fun change(to: Int): Int? = if (to == bitsPerSecond) null else to.also { bitsPerSecond = it }

    companion object {
        const val FLOOR = 2_000_000
        private const val STEP = 1_000_000
        private const val LATE_MS = 150L
        private const val MAX_BEST_MS = 250L
        private const val BEST_MS = 15_000L // two such spans are remembered
        private const val LATE_FOR_MS = 200L
        private const val STUCK_MS = 600L
        private const val WARM_MS = 2_000L
        private const val HOLD_MS = 1_000L
        private const val GAP_MS = 1_000L
        private const val CALM_MS = 5_000L
        private const val STEP_MS = 2_000L
        private const val MAX_CALM_MS = 60_000L
        private const val FAILED_UP_MS = 10_000L
        private const val HELD_MS = 30_000L
    }
}
