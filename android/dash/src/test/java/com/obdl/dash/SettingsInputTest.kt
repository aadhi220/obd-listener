package com.obdl.dash

import com.obdl.obd.Vehicle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsInputTest {
    private val all = listOf("charging", "charging-headunit", "drive", "drive-headunit", "o2-test", "o2-test-headunit", "my-pc-headunit")

    @Test fun phoneListHidesHeadUnitTwinsAndPutsDriveFirst() {
        assertEquals(listOf("drive", "charging", "o2-test", "my-pc-headunit"), LayoutStore.phoneNames(all))
    }

    @Test fun phoneUsesThePlainTwin() {
        assertEquals("drive", LayoutStore.forPhone("drive-headunit", all))
        assertEquals("my-pc-headunit", LayoutStore.forPhone("my-pc-headunit", all))
        assertEquals("charging", LayoutStore.forPhone("charging", all))
    }

    @Test fun labelsArePlain() {
        assertEquals("Everyday driving", LayoutStore.label("drive"))
        assertEquals("Everyday driving (head unit)", LayoutStore.label("drive-headunit"))
        assertEquals("my-pc", LayoutStore.label("my-pc"))
    }

    @Test fun pcAddressGetsAScheme() {
        assertEquals("http://192.168.1.5:8780", LayoutStore.baseUrl(" 192.168.1.5:8780/ "))
        assertEquals("https://pc.local:8780", LayoutStore.baseUrl("https://pc.local:8780"))
    }

    @Test fun syncErrorsArePlain() {
        assertEquals("Can't reach the PC. Is the PC dashboard running, and is the PC on the same Wi-Fi?",
            LayoutStore.syncError(java.net.ConnectException("failed to connect")))
        assertEquals("That address isn't valid. Type it like http://192.168.1.20:8780.",
            LayoutStore.syncError(java.net.MalformedURLException("no protocol")))
    }

    @Test fun bluetoothAddresses() {
        assertEquals("00:1D:A5:68:98:8B", BtAddress.normalise(" 00:1d:a5:68:98:8b "))
        assertEquals("00:1D:A5:68:98:8B", BtAddress.normalise("00-1D-A5-68-98-8B"))
        assertNull(BtAddress.normalise("1234"))
    }

    @Test fun engineSizeInCcOrLitres() {
        assertEquals(1.197, Vehicle.parseDisplacement("1197")!!, 1e-9)
        assertEquals(1.2, Vehicle.parseDisplacement("1,2")!!, 1e-9)
        assertEquals(1.6, Vehicle.parseDisplacement("1.6 L")!!, 1e-9)
        assertEquals(0.0, Vehicle.parseDisplacement("")!!, 1e-9)
        assertNull(Vehicle.parseDisplacement("12"))
        assertNull(Vehicle.parseDisplacement("big"))
    }

    @Test fun gearboxRatiosAreRefused() {
        assertNull(Vehicle.gearsProblem("7.2 13.6 20.2 28.3 34.0"))
        assertNull(Vehicle.gearsProblem(""))
        assertNotNull(Vehicle.gearsProblem("3.545 1.904 1.31 0.97 0.815"))
        assertNotNull(Vehicle.gearsProblem("7.2 fast 20"))
        assertNotNull(Vehicle.gearsProblem("7,2 13,6"))
    }
}
