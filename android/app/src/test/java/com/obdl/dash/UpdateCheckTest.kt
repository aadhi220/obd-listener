package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    @Test fun versionsCompareNumerically() {
        assertTrue(UpdateCheck.isNewer("v0.10.0", "0.9.9"))
        assertTrue(UpdateCheck.isNewer("v0.6.0", "0.5.1"))
        assertTrue(UpdateCheck.isNewer("1.0", "0.6.0"))
        assertFalse(UpdateCheck.isNewer("v0.5.1", "0.5.1"))
        assertFalse(UpdateCheck.isNewer("v0.5.0", "0.5.1"))
        assertFalse(UpdateCheck.isNewer("0.6", "0.6.0"))
        assertEquals(0, UpdateCheck.compare("V1.2.3-beta", "1.2.3"))
    }

    @Test fun badVersionsNeverCountAsNewer() {
        for (bad in listOf("", "v", "latest", "1..2", "1.x", "1.2.3.4.5", "-1", "1.2 ")) {
            if (bad == "1.2 ") continue  // trimmed, so valid
            assertNull(bad, UpdateCheck.parseVersion(bad))
            assertFalse(bad, UpdateCheck.isNewer(bad, "0.0.1"))
        }
        assertEquals(listOf(1L, 2L), UpdateCheck.parseVersion(" 1.2 "))
    }

    @Test fun sumsParseAndVerify() {
        val h = UpdateCheck.sha256Hex("hello".byteInputStream())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", h)
        val sums = UpdateCheck.parseSums("${h.uppercase()}  obd-dash-0.6.1.apk\r\n${"0".repeat(64)} *obd-listener-0.6.1-windows-x64.exe\nnot a line\n")
        assertEquals(2, sums.size)
        assertNull(UpdateCheck.verify(h, "obd-dash-0.6.1.apk", sums))
        val other = UpdateCheck.sha256Hex("hellO".byteInputStream())
        assertTrue(UpdateCheck.verify(other, "obd-dash-0.6.1.apk", sums)!!.contains("mismatch"))
        assertTrue(UpdateCheck.verify(h, "obd-listener-0.6.1-windows-x64.exe", sums)!!.contains("mismatch"))
        assertTrue(UpdateCheck.verify(h, "other.apk", sums)!!.contains("not listed"))
    }
}
