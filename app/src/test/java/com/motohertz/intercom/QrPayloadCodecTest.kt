package com.motohertz.intercom

import com.motohertz.intercom.core.QrPayloadCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPayloadCodecTest {

    @Test
    fun roundTripFullPayloadWithSpacesInHostName() {
        val encoded = QrPayloadCodec.encode(
            pin = "4821",
            btAddress = "aa:bb:cc:dd:ee:ff",
            hostName = "Samsung S22 Rider"
        )
        assertTrue(encoded.startsWith("motohertz://join?v=1&pin=4821"))

        val decoded = QrPayloadCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.version)
        assertEquals("4821", decoded.pin)
        assertEquals("AA:BB:CC:DD:EE:FF", decoded.btAddress)
        assertEquals("Samsung S22 Rider", decoded.hostName)
    }

    @Test
    fun roundTripPinOnlyPayload() {
        val encoded = QrPayloadCodec.encode(pin = "1234")
        val decoded = QrPayloadCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals("1234", decoded!!.pin)
        assertEquals("", decoded.btAddress)
        assertEquals("", decoded.hostName)
    }

    @Test
    fun rejectsInvalidSchemeVersionPinAndMac() {
        assertNull(QrPayloadCodec.decode("https://example.com/?v=1&pin=1234"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=2&pin=1234"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=1&pin=12"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=1&pin=abcd"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=1&pin=1234&bt=not-a-mac"))
        assertNull(QrPayloadCodec.decode(""))
    }

    @Test
    fun macValidationWorks() {
        assertTrue(QrPayloadCodec.isValidMacAddress("00:11:22:33:44:55"))
        assertTrue(QrPayloadCodec.isValidMacAddress("ab:CD:ef:01:23:45"))
        assertFalse(QrPayloadCodec.isValidMacAddress("00-11-22-33-44-55"))
        assertFalse(QrPayloadCodec.isValidMacAddress("00:11:22:33:44"))
    }
}
