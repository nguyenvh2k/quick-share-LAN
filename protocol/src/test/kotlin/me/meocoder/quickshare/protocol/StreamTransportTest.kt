package me.meocoder.quickshare.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class StreamTransportTest {
    private fun bluetoothClosingAfter(bytes: ByteArray, message: String = "bt socket closed, read return: -1"): InputStream =
        object : InputStream() {
            var offset = 0
            override fun read(): Int = if (offset < bytes.size) bytes[offset++].toInt() and 255 else throw IOException(message)
        }

    @Test fun androidBluetoothCloseAtFrameBoundaryIsEof() {
        val encoded = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply { writeInt(3); write(byteArrayOf(1, 2, 3)) }
        }.toByteArray()
        WireConnection.bluetooth(bluetoothClosingAfter(encoded), ByteArrayOutputStream(), {}).use {
            assertArrayEquals(byteArrayOf(1, 2, 3), it.read())
            assertNull(it.readOrNull())
        }
    }

    @Test fun bluetoothCloseCannotHideTruncatedHeaderOrBody() {
        for (partial in listOf(byteArrayOf(0, 0), byteArrayOf(0, 0, 0, 3, 1))) {
            WireConnection.bluetooth(bluetoothClosingAfter(partial), ByteArrayOutputStream(), {}).use {
                assertThrows(IOException::class.java) { it.readOrNull() }
            }
        }
    }

    @Test fun otherBluetoothFailuresAndGenericStreamsAreNotNormalized() {
        WireConnection.bluetooth(bluetoothClosingAfter(byteArrayOf(), "bt socket closed, read return: -2"),
            ByteArrayOutputStream(), {}).use {
            assertThrows(IOException::class.java) { it.readOrNull() }
        }
        WireConnection(bluetoothClosingAfter(byteArrayOf()), ByteArrayOutputStream(), {}).use {
            assertThrows(IOException::class.java) { it.readOrNull() }
        }
    }

    @Test fun framesRoundTripOverNonSocketStreams() {
        val encoded = ByteArrayOutputStream()
        DataOutputStream(encoded).apply { writeInt(3); write(byteArrayOf(1, 2, 3)) }
        val output = ByteArrayOutputStream()
        val closes = AtomicInteger()
        val wire = WireConnection(ByteArrayInputStream(encoded.toByteArray()), output, { closes.incrementAndGet(); Unit })
        assertArrayEquals(byteArrayOf(1, 2, 3), wire.read())
        wire.write(byteArrayOf(1, 2, 3))
        assertArrayEquals(encoded.toByteArray(), output.toByteArray())
        wire.close(); wire.close()
        assertEquals(1, closes.get())
    }
    @Test(timeout = 5000) fun deadlineClosesBlockedStreamAndReturnsTimeout() {
        val closed = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int { closed.await(); return -1 }
        }
        WireConnection(input, ByteArrayOutputStream(), { closed.countDown() }, 100).use {
            assertThrows(SocketTimeoutException::class.java) { it.read() }
            assertEquals(0L, closed.count)
        }
    }
}
