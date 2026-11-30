package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeAreaTest {
    @Test fun parsesPercentAndFractions() {
        assertEquals(SafeArea(0.05f, 0f, 0f, 0.3f), SafeArea.parse("5,0,0,30"))
        assertEquals(SafeArea(0f, 0.1f, 0f, 0.3f), SafeArea.parse("0, 0.1, 0, 0.3"))
        assertNull(SafeArea.parse("5,0,30"))
        assertNull(SafeArea.parse("a,b,c,d"))
    }

    @Test fun clampsEachSideAndKeepsSomeScreen() {
        val a = SafeArea(-1f, 0.9f, 0.7f, 0.5f).clamped()
        assertEquals(0f, a.left)
        assertEquals(0.8f, a.top)
        assertEquals(0.7f, a.right)
        assertEquals(0f, a.bottom, 1e-6f)  // top already takes the most it may
        val b = SafeArea(left = 0.5f).withSide(2, 0.5f)
        assertTrue(b.left + b.right <= SafeArea.MAX + 1e-6f)
    }

    @Test fun describesAndEncodes() {
        assertEquals("whole screen", SafeArea.NONE.describe())
        assertEquals("left 5 % · bottom 30 %", SafeArea(left = 0.05f, bottom = 0.3f).describe())
        assertEquals("5,0,0,30", SafeArea(left = 0.05f, bottom = 0.3f).encode())
    }
}
