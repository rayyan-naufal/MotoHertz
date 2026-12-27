package com.motohertz.intercom

import com.motohertz.intercom.core.PacketProtocol
import com.motohertz.intercom.transport.BluetoothRfcommTransport
import com.motohertz.intercom.transport.BluetoothRfcommTransport.BondedDeviceCandidate
import com.motohertz.intercom.transport.BluetoothRfcommTransport.BoundedFrameQueue
import com.motohertz.intercom.transport.BluetoothRfcommTransport.RfcommFramer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.UUID

class BluetoothRfcommTransportTest {

    @Test
    fun selectProbeCandidatesSkipsTwsAndWearablesAndFollowsPriorityOrder() {
        val twsEarbuds = BondedDeviceCandidate(
            address = "11:22:33:44:55:01",
            name = "Galaxy Buds2 Pro",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_AUDIO_VIDEO,
            cachedUuids = setOf(BluetoothRfcommTransport.APP_UUID_SECURE) // even if spoofed, must skip!
        )
        val smartWatch = BondedDeviceCandidate(
            address = "11:22:33:44:55:02",
            name = "Galaxy Watch 6",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_WEARABLE
        )
        val keyboard = BondedDeviceCandidate(
            address = "11:22:33:44:55:03",
            name = "BT Keyboard",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_PERIPHERAL
        )
        val laptop = BondedDeviceCandidate(
            address = "11:22:33:44:55:04",
            name = "Work Laptop",
            majorDeviceClass = 0x0100 // COMPUTER
        )
        val phonePlain = BondedDeviceCandidate(
            address = "AA:BB:CC:DD:EE:01",
            name = "Redmi Note 12",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_PHONE
        )
        val phoneCachedUuid = BondedDeviceCandidate(
            address = "AA:BB:CC:DD:EE:02",
            name = "Galaxy S22",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_PHONE,
            cachedUuids = setOf(BluetoothRfcommTransport.APP_UUID_INSECURE)
        )
        val phoneLastConnected = BondedDeviceCandidate(
            address = "AA:BB:CC:DD:EE:03",
            name = "Partner Phone",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_PHONE
        )

        val candidates = BluetoothRfcommTransport.selectProbeCandidates(
            bondedDevices = listOf(
                twsEarbuds,
                smartWatch,
                keyboard,
                laptop,
                phonePlain,
                phoneCachedUuid,
                phoneLastConnected
            ),
            qrHintMac = "AA:BB:CC:DD:EE:99",
            lastConnectedMac = "aa:bb:cc:dd:ee:03"
        )

        // Expected strict order:
        // 1. QR hint MAC
        // 2. Last connected MAC (normalized uppercase)
        // 3. Cached MotoHertz UUID phone
        // 4. Remaining bonded PHONE
        assertEquals(
            listOf(
                "AA:BB:CC:DD:EE:99",
                "AA:BB:CC:DD:EE:03",
                "AA:BB:CC:DD:EE:02",
                "AA:BB:CC:DD:EE:01"
            ),
            candidates.map { it.address }
        )
    }

    @Test
    fun selectProbeCandidatesIgnoresPlaceholderAndDeduplicatesHints() {
        val phone = BondedDeviceCandidate(
            address = "DE:AD:BE:EF:00:01",
            name = "Pillion Phone",
            majorDeviceClass = BluetoothRfcommTransport.MAJOR_CLASS_PHONE,
            cachedUuids = setOf(BluetoothRfcommTransport.APP_UUID_SECURE)
        )

        val candidates = BluetoothRfcommTransport.selectProbeCandidates(
            bondedDevices = listOf(phone),
            qrHintMac = "02:00:00:00:00:00",
            lastConnectedMac = "DEADBEEF0001"
        )

        assertEquals(1, candidates.size)
        assertEquals("DE:AD:BE:EF:00:01", candidates[0].address)
    }

    @Test
    fun selectProbeCandidatesReturnsEmptyWhenOnlyTwsAndAccessoriesArePaired() {
        val candidates = BluetoothRfcommTransport.selectProbeCandidates(
            bondedDevices = listOf(
                BondedDeviceCandidate("11:11:11:11:11:01", "AirPods", BluetoothRfcommTransport.MAJOR_CLASS_AUDIO_VIDEO),
                BondedDeviceCandidate("11:11:11:11:11:02", "Watch", BluetoothRfcommTransport.MAJOR_CLASS_WEARABLE),
                BondedDeviceCandidate("11:11:11:11:11:03", "HeartMonitor", BluetoothRfcommTransport.MAJOR_CLASS_HEALTH),
                BondedDeviceCandidate("11:11:11:11:11:04", "Unknown", 0x1F00, setOf(UUID.randomUUID()))
            )
        )
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun rfcommFramerRoundtripsMultiplePacketsAndRejectsMalformedLengths() {
        val pkt1 = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_AUDIO_ADPCM,
            flags = PacketProtocol.FLAG_TALKING,
            senderId = 2,
            seq = 101,
            timestampMs = 5_000,
            payload = ByteArray(164) { (it * 3).toByte() }
        )
        val pkt2 = PacketProtocol.Packet(
            type = PacketProtocol.TYPE_NUDGE,
            flags = PacketProtocol.FLAG_URGENT,
            senderId = 1,
            seq = 102,
            timestampMs = 5_020,
            payload = PacketProtocol.buildNudgePayload(
                sessionTag = PacketProtocol.pinToSessionTag("4829"),
                targetPeerId = 2,
                nudgeKind = PacketProtocol.NUDGE_PULL_OVER_ALERT,
                nudgeNonce = 77
            )
        )

        val raw1 = PacketProtocol.encode(pkt1)
        val raw2 = PacketProtocol.encode(pkt2)

        val out = ByteArrayOutputStream()
        val headerScratch = ByteArray(RfcommFramer.LENGTH_PREFIX_BYTES)
        RfcommFramer.writeFrame(out, raw1, 0, raw1.size, headerScratch)
        RfcommFramer.writeFrame(out, raw2, 0, raw2.size, headerScratch)

        val input = ByteArrayInputStream(out.toByteArray())
        val rxBuf = ByteArray(PacketProtocol.MAX_PACKET_SIZE)

        val len1 = RfcommFramer.readFrameInto(input, rxBuf)
        assertEquals(raw1.size, len1)
        assertEquals(pkt1, PacketProtocol.decode(rxBuf, len1))

        val len2 = RfcommFramer.readFrameInto(input, rxBuf)
        assertEquals(raw2.size, len2)
        assertEquals(pkt2, PacketProtocol.decode(rxBuf, len2))

        // Clean EOF returns -1
        assertEquals(-1, RfcommFramer.readFrameInto(input, rxBuf))

        // Invalid undersized length prefix throws IOException
        val badLenStream = ByteArrayInputStream(byteArrayOf(0x00, 0x05, 1, 2, 3, 4, 5))
        try {
            RfcommFramer.readFrameInto(badLenStream, rxBuf)
            fail("Expected IOException for frame shorter than HEADER_SIZE")
        } catch (_: IOException) {
            // Expected
        }

        // Truncated payload throws EOFException
        val truncatedStream = ByteArrayInputStream(byteArrayOf(0x00, 0x10, 0x4D, 0x02, 0x01))
        try {
            RfcommFramer.readFrameInto(truncatedStream, rxBuf)
            fail("Expected EOFException for truncated payload")
        } catch (_: EOFException) {
            // Expected
        }
    }

    @Test
    fun boundedFrameQueueDropsOldestAudioAndPreservesUrgentControlPackets() {
        val queue = BoundedFrameQueue(capacity = 3, maxFrameBytes = 64)

        // Enqueue: [A1 (audio), U1 (urgent), A2 (audio)] -> queue is now full (3/3)
        assertTrue(queue.enqueue(byteArrayOf(1, 1), 0, 2, urgent = false))
        assertTrue(queue.enqueue(byteArrayOf(9, 9, 9), 0, 3, urgent = true))
        assertTrue(queue.enqueue(byteArrayOf(2, 2), 0, 2, urgent = false))
        assertEquals(3, queue.queuedCount)
        assertEquals(0L, queue.droppedCount)

        // Enqueue A3 (audio): must evict oldest non-urgent (A1), preserving U1!
        assertTrue(queue.enqueue(byteArrayOf(3, 3), 0, 2, urgent = false))
        assertEquals(3, queue.queuedCount)
        assertEquals(1L, queue.droppedCount)

        // Enqueue A4 (audio): must evict A2, preserving U1 and A3!
        assertTrue(queue.enqueue(byteArrayOf(4, 4), 0, 2, urgent = false))
        assertEquals(3, queue.queuedCount)
        assertEquals(2L, queue.droppedCount)

        val out = ByteArray(64)
        // Expected FIFO order remaining: U1, A3, A4
        val l1 = queue.pollInto(out)
        assertEquals(3, l1)
        assertArrayEquals(byteArrayOf(9, 9, 9), out.copyOf(l1))

        val l2 = queue.pollInto(out)
        assertEquals(2, l2)
        assertArrayEquals(byteArrayOf(3, 3), out.copyOf(l2))

        val l3 = queue.pollInto(out)
        assertEquals(2, l3)
        assertArrayEquals(byteArrayOf(4, 4), out.copyOf(l3))

        assertEquals(-1, queue.pollInto(out))

        // When filled entirely with urgent packets, incoming non-urgent audio is dropped rather than evicting urgent!
        assertTrue(queue.enqueue(byteArrayOf(10), 0, 1, urgent = true))
        assertTrue(queue.enqueue(byteArrayOf(11), 0, 1, urgent = true))
        assertTrue(queue.enqueue(byteArrayOf(12), 0, 1, urgent = true))
        assertFalse(queue.enqueue(byteArrayOf(99), 0, 1, urgent = false))
        assertEquals(3L, queue.droppedCount)

        // Closing unblocks takeInto cleanly
        queue.close()
        assertFalse(queue.enqueue(byteArrayOf(13), 0, 1, urgent = true))
    }
}
