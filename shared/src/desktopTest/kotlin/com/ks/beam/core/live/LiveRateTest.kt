package com.ks.beam.core.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Made-up rows of a link, fed to [LiveRate] with a clock of their own (spec 67). */
class LiveRateTest {
    private val rate = LiveRate(8_000_000)
    private var now = 1_000L
    private val changes = mutableListOf<Pair<Long, Int>>()

    private fun note(to: Int?) { if (to != null) changes += now to to }

    /** [seconds] of 30 pictures a second, each confirmed after [age] ms (which may follow the rate). */
    private fun feed(seconds: Int, age: (Int) -> Long) = repeat(seconds * 30) {
        now += 33
        val a = age(rate.bitsPerSecond)
        note(rate.seen(now - a, now))
    }

    private fun ups() = changes.zipWithNext().count { (a, b) -> b.second > a.second }

    @Test fun `good Wi-Fi keeps today's rate`() {
        feed(120) { 30 }
        assertTrue(changes.isEmpty())
        assertEquals(8_000_000, rate.bitsPerSecond)
    }

    @Test fun `slowly worse goes down and settles under what the link takes`() {
        feed(10) { 30 }
        // Above 4 Mbit/s the queue grows: the frames come late.
        feed(60) { if (it > 4_000_000) 400 else 40 }
        assertTrue(rate.bitsPerSecond in 2_000_000..5_000_000, "${rate.bitsPerSecond}")
    }

    @Test fun `a sudden break cuts at once without a single confirmation`() {
        feed(10) { 30 }
        val last = now
        while (now - last < 700) { now += 50; note(rate.waiting(last, now)) }
        assertEquals(1, changes.size)
        assertEquals(8_000_000 * 2 / 3, rate.bitsPerSecond)
        // The same old frames do not cut again and again.
        repeat(100) { now += 50; note(rate.waiting(last, now)) }
        assertEquals(1, changes.size)
    }

    @Test fun `a longer break ends at the floor, never below`() {
        feed(10) { 30 }
        repeat(20) {
            val sent = now
            repeat(30) { now += 50; note(rate.waiting(sent, now)) }
        }
        assertEquals(LiveRate.FLOOR, rate.bitsPerSecond)
    }

    @Test fun `a short disturbance changes nothing`() {
        feed(10) { 30 }
        repeat(20) {
            repeat(4) { now += 33; note(rate.seen(now - 300, now)) } // 130 ms of late ones
            feed(3) { 30 }
        }
        assertTrue(changes.isEmpty(), "$changes")
    }

    @Test fun `recovered, it climbs in small steps back to today's rate and no higher`() {
        feed(10) { 30 }
        feed(20) { 400 }
        val low = rate.bitsPerSecond
        changes.clear()
        val from = now
        feed(90) { 30 }
        assertEquals(8_000_000, rate.bitsPerSecond)
        assertTrue(changes.first().first - from >= 5_000, "calm first: ${changes.first().first - from}")
        assertTrue(changes.map { it.second }.fold(low to true) { (was, ok), r -> r to (ok && r - was <= 1_000_000) }.second)
    }

    @Test fun `short Wi-Fi jitter of 30 to 60 ms keeps the rate`() {
        feed(10) { 30 }
        // Alternate 30-60 ms jitter spikes on top of a 30 ms baseline; must never trigger a cut.
        val jitter = longArrayOf(30, 45, 60, 35, 55, 40)
        repeat(60) { burst ->
            repeat(6) { k ->
                now += 33
                val spike = jitter[(burst + k) % jitter.size]
                note(rate.seen(now - (30 + spike), now))
            }
            feed(1) { 30 }
        }
        assertTrue(changes.isEmpty(), "$changes")
        assertEquals(8_000_000, rate.bitsPerSecond)
    }

    @Test fun `a slow TV on good Wi-Fi keeps the rate`() {
        feed(120) { 220 } // steady: the TV is slow, the link is not
        assertTrue(changes.isEmpty(), "$changes")
    }

    @Test fun `it does not swing - tries that fail get rarer`() {
        feed(10) { 30 }
        feed(600) { if (it > 4_000_000) 400 else 40 }
        val late = changes.filter { it.first > now - 300_000 }
        // At most one try a minute: a step up or a few, and the cut after them.
        assertTrue(late.size <= 5 * 4, "${late.size} changes in the last five minutes: $late")
        assertTrue(rate.bitsPerSecond >= 2_600_000, "${rate.bitsPerSecond}")
        assertTrue(ups() > 0)
    }

    @Test fun `a still screen does not raise the rate`() {
        feed(10) { 30 }
        feed(10) { 400 }
        changes.clear()
        repeat(100) { now += 3_000; note(rate.seen(now - 30, now)) }
        assertTrue(changes.isEmpty(), "$changes")
    }

    @Test fun `a new connection keeps the rate and forgets the old measurements`() {
        feed(10) { 30 }
        feed(10) { 400 }
        val low = rate.bitsPerSecond
        rate.restart()
        note(rate.waiting(now - 5_000, now))
        assertEquals(low, rate.bitsPerSecond)
    }
}
