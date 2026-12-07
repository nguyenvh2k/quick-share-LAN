package me.meocoder.quickshare.data.discovery

import org.junit.Assert.*
import org.junit.Test

class BleSubscriptionTest {
    @Test fun notificationUsesUnconfirmedUpdates() {
        val mode = BleSubscription.parse(byteArrayOf(1, 0))!!
        assertTrue(mode.enabled)
        assertFalse(mode.confirm)
        assertArrayEquals(byteArrayOf(1, 0), mode.bytes())
    }

    @Test fun indicationUsesConfirmedUpdates() {
        val mode = BleSubscription.parse(byteArrayOf(2, 0))!!
        assertTrue(mode.enabled)
        assertTrue(mode.confirm)
        assertArrayEquals(byteArrayOf(2, 0), mode.bytes())
    }

    @Test fun bothBitsPreferIndicationAndRetainReadback() {
        val mode = BleSubscription.parse(byteArrayOf(3, 0))!!
        assertTrue(mode.confirm)
        assertArrayEquals(byteArrayOf(3, 0), mode.bytes())
        assertFalse(BleSubscription.parse(byteArrayOf(0, 0))!!.enabled)
    }

    @Test fun malformedOrReservedBitsAreRejected() {
        for (bytes in listOf(byteArrayOf(), byteArrayOf(2), byteArrayOf(2, 0, 0),
            byteArrayOf(0, 1), byteArrayOf(4, 0), byteArrayOf(-1, 0))) {
            assertNull(BleSubscription.parse(bytes))
        }
    }
}
