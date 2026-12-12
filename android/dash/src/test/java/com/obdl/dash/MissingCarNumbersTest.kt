package com.obdl.dash

import com.obdl.obd.Channels
import com.obdl.obd.Vehicle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MissingCarNumbersTest {
    @After fun reset() { Vehicle.current = Vehicle() }

    @Test fun notesNameWhatIsMissing() {
        val none = Vehicle()
        assertEquals("Add gears in Settings", none.missingNote("gear"))
        assertEquals("Add engine size in Settings", none.missingNote("fuel_lph"))
        assertEquals("Add engine size in Settings", none.missingNote("kmpl"))
        assertNull(none.missingNote("rpm"))
    }

    @Test fun noNoteOnceSet() {
        val car = Vehicle(doubleArrayOf(7.2, 13.6, 20.2), 1.2)
        assertNull(car.missingNote("gear"))
        assertNull(car.missingNote("fuel_lph"))
        assertNull(car.missingNote("kmpl"))
    }

    @Test fun valuesComeOnceSet() {
        Channels.resetDerived()
        val raw = mapOf<String, Any>("rpm" to 2000.0, "speed" to 27.2, "map" to 60.0, "iat" to 30.0)
        val changed = setOf("rpm", "speed", "map")
        val before = Channels.derive(raw, changed, 1.0)
        assertNull(before["gear"]); assertNull(before["fuel_lph"])
        Vehicle.current = Vehicle(doubleArrayOf(7.2, 13.6, 20.2), 1.2)
        val after = Channels.derive(raw, changed, 2.0)
        assertEquals("2", after["gear"])
        assertNotNull(after["fuel_lph"]); assertNotNull(after["kmpl"])
    }
}
