package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanThrottleTest {
    @Test fun fewStartsWaitNothing() {
        val t = ArrayDeque(listOf(1_000L, 2_000L, 3_000L, 4_000L))
        assertEquals(0L, AdapterScan.waitBeforeStart(5_000L, t))
    }

    @Test fun fiveStartsWaitForTheOldestToAge() {
        val t = ArrayDeque(listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L))
        val w = AdapterScan.waitBeforeStart(10_000L, t)
        assertTrue(w >= 21_000L && w <= 22_000L)
    }

    @Test fun oldStartsAreDropped() {
        val t = ArrayDeque(listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L))
        assertEquals(0L, AdapterScan.waitBeforeStart(31_500L, t))
        assertEquals(4, t.size)
    }
}
