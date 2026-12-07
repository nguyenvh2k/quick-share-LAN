package me.meocoder.quickshare.protocol

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class BluetoothRouteTest {
    private val address = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a.toByte(), 0xbc.toByte())
    @Test fun readsExplicitClassicAddressFromTxtEncodings() {
        for (value in listOf(address, "12:34:56:78:9a:bc".toByteArray(), "123456789abc".toByteArray(),
            Base64.getEncoder().encode(address),
            Base64.getUrlEncoder().withoutPadding().encode("12:34:56:78:9A:BC".toByteArray()))) {
            assertEquals("12:34:56:78:9A:BC", BluetoothRoute.fromTxt(value))
        }
    }
    @Test fun rejectsMissingOrPlaceholderAddresses() {
        assertNull(BluetoothRoute.fromTxt(null))
        assertNull(BluetoothRoute.fromTxt(ByteArray(6)))
        assertNull(BluetoothRoute.fromTxt("02:00:00:00:00:00".toByteArray()))
        assertNull(BluetoothRoute.fromTxt("not-an-address".toByteArray()))
    }
    @Test fun extractsEndpointIdentityOnlyForNearbyService() {
        assertEquals("Ab12", BluetoothRoute.endpointId(DiscoveryRecord.serviceName("Ab12")))
        assertNull(BluetoothRoute.endpointId("invalid"))
        assertNull(BluetoothRoute.endpointId(Base64.getUrlEncoder().encodeToString(ByteArray(10))))
    }
    @Test fun regularAdvertisementCarriesClassicAddressButFastAdvertisementDoesNot() {
        val info = DiscoveryRecord.endpointInfo("Tablet")
        val body = byteArrayOf(0x23, 0xfc.toByte(), 0x9f.toByte(), 0x5e) +
            "Ab12".toByteArray() + byteArrayOf(info.size.toByte()) + info + address
        val parsed = BluetoothRoute.fromBle(body)!!
        assertEquals("Ab12", parsed.endpointId)
        assertEquals("12:34:56:78:9A:BC", parsed.mac)
        assertEquals(parsed, BluetoothRoute.fromBle(byteArrayOf(0x4a, body.size.toByte()) + body + byteArrayOf(0, 0)))
        val fast = byteArrayOf(0x23) + "Ab12".toByteArray() + byteArrayOf(info.size.toByte()) + info
        assertNull(BluetoothRoute.fromBle(fast))
        assertNull(BluetoothRoute.fromBle(body.copyOf(body.size - 1)))
        assertNull(BluetoothRoute.fromBle(byteArrayOf(0x4a, 0xff.toByte()) + body))
    }
}
