package com.obdl.dash

import com.obdl.obd.Vehicle
import org.junit.Assert.assertEquals
import org.junit.Test

class HeadUnitSettingsTest {
    private val all = listOf("charging", "charging-headunit", "drive", "drive-headunit", "my-pc", "o2-test", "o2-test-headunit")

    @Test fun headUnitListHidesPcSizeTwinsAndPutsDriveFirst() {
        assertEquals(listOf("drive-headunit", "charging-headunit", "o2-test-headunit", "my-pc"), LayoutStore.headUnitNames(all))
    }

    @Test fun headUnitLabelsArePlain() {
        assertEquals("Everyday driving", LayoutStore.headUnitLabel("drive-headunit"))
        assertEquals("my-pc", LayoutStore.headUnitLabel("my-pc"))
    }

    @Test fun headUnitUsesItsTwin() {
        assertEquals("drive-headunit", LayoutStore.forHeadUnit("drive", all))
        assertEquals("drive-headunit", LayoutStore.forHeadUnit("drive-headunit", all))
        assertEquals("my-pc", LayoutStore.forHeadUnit("my-pc", all))
    }

    @Test fun engineSizeShowsWithoutFloatNoise() {
        assertEquals("1.2", Vehicle(displacementL = 1.2f.toDouble()).displacementText())
        assertEquals("1.197", Vehicle(displacementL = 1.197f.toDouble()).displacementText())
        assertEquals("2", Vehicle(displacementL = 2.0).displacementText())
        assertEquals("", Vehicle().displacementText())
    }
}
