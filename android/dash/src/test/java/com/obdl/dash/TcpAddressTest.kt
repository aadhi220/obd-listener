package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TcpAddressTest {
    @Test fun plainAddressesPass() {
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("192.168.0.10:35000"))
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("  192.168.0.10  "))
        assertEquals("10.0.2.2:35001", TcpAddress.normalise("10.0.2.2:35001"))
        assertEquals("obd.local:23", TcpAddress.normalise("obd.local:23"))
    }

    @Test fun commonTyposAreTidied() {
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("http://192.168.0.10"))
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("http://192.168.0.10:35000/"))
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("192.168.0.10 35000"))
        assertEquals("192.168.0.10:35000", TcpAddress.normalise("192.168.0.10 : 35000"))
    }

    @Test fun wrongAddressesAreRefused() {
        assertNull(TcpAddress.normalise(""))
        assertNull(TcpAddress.normalise("192.168.0.10:abc"))
        assertNull(TcpAddress.normalise("192.168.0.10:0"))
        assertNull(TcpAddress.normalise("192.168.0.10:70000"))
        assertNull(TcpAddress.normalise("192.168.0.10:35000:1"))
        assertNull(TcpAddress.normalise("192.168.0.10:"))
        assertNull(TcpAddress.normalise("my adapter"))
        assertNull(TcpAddress.normalise("192.168.0.10_x"))
    }

    @Test fun parseSplitsHostAndPort() {
        assertEquals("192.168.0.10" to 35000, TcpAddress.parse("192.168.0.10"))
    }
}
