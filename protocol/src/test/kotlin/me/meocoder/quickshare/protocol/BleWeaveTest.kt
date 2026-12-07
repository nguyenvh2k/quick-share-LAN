package me.meocoder.quickshare.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class BleWeaveTest {
    private val hash = byteArrayOf(0xfc.toByte(), 0x9f.toByte(), 0x5e)
    private fun open(mtu: Int = 517): BleWeave = BleWeave().apply {
        val result = accept(byteArrayOf(0x80.toByte(), 0, 1, 0, 1, 1, 0xfd.toByte()), mtu)
        assertTrue(result.opened)
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0, 1, (packetSize shr 8).toByte(), packetSize.toByte()), result.reply)
    }
    @Test fun negotiatesPacketSizeForDefaultAndExtendedMtu() {
        assertEquals(20, open(23).packetSize)
        assertEquals(509, open().packetSize)
    }
    @Test fun reassemblesConnectionStreamAndSkipsSocketIntroduction() {
        val weave = open()
        assertNull(weave.accept(byteArrayOf(0x1c, 0, 0, 0, 8, 1), 517).streamBytes)
        assertNull(weave.accept(byteArrayOf(0x28) + hash + byteArrayOf(0, 0), 517).streamBytes)
        val result = weave.accept(byteArrayOf(0x34, 0, 3, 1, 2, 3), 517)
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 1, 2, 3), result.streamBytes)
    }
    @Test fun outputFragmentationAndCounterWrapPreserveBytes() {
        val weave = open(23)
        val bytes = ByteArray(2048) { it.toByte() }
        val packets = weave.encode(bytes)
        val assembled = ByteArrayOutputStream()
        packets.forEachIndexed { index, packet ->
            assertTrue(packet.size <= 20)
            assertEquals((index + 1) and 7, (packet[0].toInt() shr 4) and 7)
            assertEquals(index == 0, packet[0].toInt() and 8 != 0)
            assertEquals(index == packets.lastIndex, packet[0].toInt() and 4 != 0)
            assembled.write(packet, 1, packet.size - 1)
        }
        assertArrayEquals(hash + bytes, assembled.toByteArray())
    }
    @Test fun malformedAndOutOfOrderFragmentsAreRejected() {
        assertThrows(ProtocolException::class.java) { BleWeave().accept(byteArrayOf(), 23) }
        assertThrows(ProtocolException::class.java) { BleWeave().accept(byteArrayOf(0x0c) + hash, 23) }
        assertThrows(ProtocolException::class.java) { open().accept(byteArrayOf(0x2c) + hash, 517) }
        assertThrows(ProtocolException::class.java) { open().accept(byteArrayOf(0x14) + hash, 517) }
        assertThrows(ProtocolException::class.java) { open(23).accept(byteArrayOf(0x1c) + ByteArray(20), 23) }
    }
    @Test fun overlappingMessagesAndUnknownServiceAreRejected() {
        val weave = open()
        weave.accept(byteArrayOf(0x18) + hash, 517)
        assertThrows(ProtocolException::class.java) { weave.accept(byteArrayOf(0x2c) + hash, 517) }
        assertThrows(ProtocolException::class.java) { open().accept(byteArrayOf(0x1c, 1, 2, 3), 517) }
    }
    @Test fun messageSizeIsBoundedBeforeHandshakeAllocation() {
        val weave = open()
        var counter = 1
        weave.accept(byteArrayOf(0x18) + hash, 517)
        counter++
        assertThrows(ProtocolException::class.java) {
            repeat(2200) {
                weave.accept(byteArrayOf(((counter++ and 7) shl 4).toByte()) + ByteArray(508), 517)
            }
        }
    }
    @Test fun advertisementCarriesSameEndpointAsMdnsWithoutInventingClassicMac() {
        val advert = BleWeave.advertisement("ABCD", "V2419A")
        assertEquals(0x48, advert[0].toInt())
        assertArrayEquals(hash, advert.copyOfRange(1, 4))
        assertEquals("ABCD", String(advert.copyOfRange(12, 16), Charsets.US_ASCII))
        assertNull(BluetoothRoute.fromBle(advert))
    }
}
