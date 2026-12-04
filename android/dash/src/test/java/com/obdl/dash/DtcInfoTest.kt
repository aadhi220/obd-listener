package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DtcInfoTest {
    /** The real file the app ships (unit tests run in the module folder). */
    private val text = File("src/main/assets/dtc/en.txt").readText()
    private val info = DtcInfo.parse(text)

    @Test fun everyLineOfTheFileParses() {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        for (line in lines) {
            val f = line.split('|')
            assertEquals("five fields: $line", 5, f.size)
            assertTrue("severity 1-3: $line", f[1].toIntOrNull() in 1..3)
            for (code in f[0].split(',')) assertEquals("five-character code: $line", 5, code.trim().length)
            assertTrue("title, meaning and advice: $line", f[2].isNotBlank() && f[3].isNotBlank() && f[4].isNotBlank())
        }
    }

    @Test fun noCodeIsListedTwice() {
        val codes = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .flatMap { it.substringBefore('|').split(',').map { c -> c.trim() } }
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test fun exactCodeWins() {
        val i = info.describe("P0133")
        assertTrue(i.exact)
        assertEquals(2, i.severity)
        assertTrue(i.title.contains("slow"))
    }

    @Test fun familyIsTheFallback() {
        val i = info.describe("P0399")
        assertFalse(i.exact)
        assertEquals("Ignition system or misfire", i.title)
        assertEquals("Carmaker-specific engine or gearbox code", info.describe("p1234").title)
        assertEquals("Communication between modules", info.describe("U0100").title)
    }

    @Test fun moreExactFamilyBeatsWider() {
        assertEquals("Airbag or seat belt system", info.describe("B0012").title)
        assertEquals("Body electronics", info.describe("B1234").title)
    }

    @Test fun fillsCylinderAndCoilNumbers() {
        assertEquals("Misfire in cylinder 3", info.describe("P0303").title)
        assertEquals("Misfire in cylinder 12", info.describe("P0312").title)
        assertEquals("Ignition coil 2 circuit", info.describe("P0352").title)
        assertEquals("Injector circuit, cylinder 4", info.describe("P0204").title)
    }

    @Test fun anythingElseIsUnknown() {
        assertEquals("Unknown code", info.describe("Z9999").title)
    }
}
