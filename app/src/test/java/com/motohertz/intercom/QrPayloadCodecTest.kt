package com.motohertz.intercom

import com.motohertz.intercom.core.QrPayloadCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPayloadCodecTest {

    @Test
    fun v2FullOfflinePayloadCompressesSsidMacDefaultPortAndStaysUnder120Bytes() {
        val encoded = QrPayloadCodec.encode(
            pin = "4829",
            roomName = "Lembang",
            hostName = "Rayyan",
            p2pSsid = "DIRECT-MH-4829K2",
            p2pPassphrase = "mH8x9Qp2Kt",
            lanIp = "192.168.43.1",
            lanPort = QrPayloadCodec.DEFAULT_LAN_PORT,
            btAddress = "a1:b2:c3:d4:e5:f6",
            internetRoomCode = "mh7k2p"
        )

        assertTrue("Expected v2 URI prefix, got: $encoded", encoded.startsWith("motohertz://v2?p=4829"))
        assertTrue("Expected DIRECT-MH- prefix stripped", encoded.contains("&s=4829K2"))
        assertFalse("Expected default LAN port omitted", encoded.contains(":45679"))
        assertTrue("Expected colon-less BT MAC", encoded.contains("&b=A1B2C3D4E5F6"))
        assertTrue("QR payload must stay <= 120 bytes (got ${encoded.length}): $encoded", encoded.length <= 120)

        val decoded = QrPayloadCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(QrPayloadCodec.VERSION_V2, decoded!!.version)
        assertEquals("4829", decoded.pin)
        assertEquals("Lembang", decoded.roomName)
        assertEquals("Rayyan", decoded.hostName)
        assertEquals("DIRECT-MH-4829K2", decoded.p2pSsid)
        assertEquals("mH8x9Qp2Kt", decoded.p2pPassphrase)
        assertEquals("192.168.43.1", decoded.lanIp)
        assertEquals(QrPayloadCodec.DEFAULT_LAN_PORT, decoded.lanPort)
        assertEquals("A1:B2:C3:D4:E5:F6", decoded.btAddress)
        assertEquals("MH7K2P", decoded.internetRoomCode)
        assertTrue(decoded.hasP2pCredentials)
        assertTrue(decoded.hasLanHint)
        assertTrue(decoded.hasBtHint)
        assertTrue(decoded.hasInternetHint)
    }

    @Test
    fun v2PreservesCustomOemSsidCustomLanPortAndRelayUrl() {
        val payload = QrPayloadCodec.JoinPayload(
            pin = "0091",
            roomName = "Bandung Run",
            hostName = "Alex",
            p2pSsid = "DIRECT-XY-GalaxyS22",
            p2pPassphrase = "Pass1234Word",
            lanIp = "10.0.0.15",
            lanPort = 46000,
            btAddress = "112233445566",
            internetRoomCode = "RIDE99",
            internetRelayUrl = "wss://r.example.io/ws"
        )

        val uri = QrPayloadCodec.encode(payload)
        assertTrue(uri.contains("&s=DIRECT-XY-GalaxyS22"))
        assertTrue(uri.contains("&l=10.0.0.15:46000"))

        val decoded = QrPayloadCodec.decode(uri)
        assertNotNull(decoded)
        assertEquals("0091", decoded!!.pin)
        assertEquals("Bandung Run", decoded.roomName)
        assertEquals("Alex", decoded.hostName)
        assertEquals("DIRECT-XY-GalaxyS22", decoded.p2pSsid)
        assertEquals("Pass1234Word", decoded.p2pPassphrase)
        assertEquals("10.0.0.15", decoded.lanIp)
        assertEquals(46000, decoded.lanPort)
        assertEquals("11:22:33:44:55:66", decoded.btAddress)
        assertEquals("RIDE99", decoded.internetRoomCode)
        assertEquals("wss://r.example.io/ws", decoded.internetRelayUrl)
    }

    @Test
    fun stripsAndroidPlaceholderBluetoothMac() {
        val encoded = QrPayloadCodec.encode(
            pin = "1234",
            btAddress = "02:00:00:00:00:00"
        )
        assertFalse(encoded.contains("&b="))

        val decodedDirect = QrPayloadCodec.decode("motohertz://v2?p=1234&b=020000000000")
        assertNotNull(decodedDirect)
        assertEquals("", decodedDirect!!.btAddress)
        assertFalse(decodedDirect.hasBtHint)
    }

    @Test
    fun decodesLegacyV1QrPayloadsForBackwardsCompatibility() {
        @Suppress("DEPRECATION")
        val v1 = QrPayloadCodec.encodeV1(
            pin = "4821",
            btAddress = "aa:bb:cc:dd:ee:ff",
            hostName = "Samsung S22 Rider"
        )
        assertTrue(v1.startsWith("motohertz://join?v=1&pin=4821"))

        val decoded = QrPayloadCodec.decode(v1)
        assertNotNull(decoded)
        assertEquals(QrPayloadCodec.VERSION_V1, decoded!!.version)
        assertEquals("4821", decoded.pin)
        assertEquals("AA:BB:CC:DD:EE:FF", decoded.btAddress)
        assertEquals("Samsung S22 Rider", decoded.hostName)
    }

    @Test
    fun rejectsMalformedV2AndV1Payloads() {
        assertNull(QrPayloadCodec.decode(""))
        assertNull(QrPayloadCodec.decode("https://example.com/?p=1234"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=12"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=abcd"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=1234&k=short"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=1234&l=999.1.1.1"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=1234&l=192.168.1.1:70000"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=1234&b=not-a-mac"))
        assertNull(QrPayloadCodec.decode("motohertz://v2?p=1234&u=http://insecure.local"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=2&pin=1234"))
        assertNull(QrPayloadCodec.decode("motohertz://join?v=1&pin=1234&bt=not-a-mac"))
    }

    @Test
    fun deterministicP2pPassphraseDerivationAndValidatorsWork() {
        val pass1 = QrPayloadCodec.deriveP2pPassphrase("4829", "K2m9")
        val pass2 = QrPayloadCodec.deriveP2pPassphrase("4829", "K2m9")
        val passDiffPin = QrPayloadCodec.deriveP2pPassphrase("4828", "K2m9")
        val passDiffSalt = QrPayloadCodec.deriveP2pPassphrase("4829", "K2m8")

        assertEquals(12, pass1.length)
        assertTrue(pass1.all { it.isLetterOrDigit() })
        assertEquals(pass1, pass2)
        assertNotEquals(pass1, passDiffPin)
        assertNotEquals(pass1, passDiffSalt)

        assertTrue(QrPayloadCodec.isValidMacAddress("00:11:22:33:44:55"))
        assertTrue(QrPayloadCodec.isValidMacAddress("ab:CD:ef:01:23:45"))
        assertFalse(QrPayloadCodec.isValidMacAddress("00-11-22-33-44-55"))
        assertFalse(QrPayloadCodec.isValidMacAddress("00:11:22:33:44"))

        assertTrue(QrPayloadCodec.isValidIpv4("192.168.43.1"))
        assertTrue(QrPayloadCodec.isValidIpv4("10.0.0.1"))
        assertFalse(QrPayloadCodec.isValidIpv4("192.168.01.1"))
        assertFalse(QrPayloadCodec.isValidIpv4("256.0.0.1"))
        assertFalse(QrPayloadCodec.isValidIpv4("192.168.1"))
    }
}
