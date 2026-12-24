package com.ks.beam.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

/** The computer is kept awake only while the TV needs it (specs/casting.md, section 2). */
class AwakeWhileTest {
    private var taken = 0
    private var released = 0
    private val awake = AwakeWhile { taken++; AutoCloseable { released++ } }

    // issue: BM-009
    @Test fun theComputerMayRestWithTheTvAndWakesWithIt() {
        awake.set(true)
        awake.set(true)
        assertEquals(1 to 0, taken to released)
        awake.set(false)
        awake.set(false)
        assertEquals(1 to 1, taken to released)
        awake.set(true)
        awake.close()
        awake.close()
        assertEquals(2 to 2, taken to released)
    }
}
