package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class IncomingRequestTest {
    private fun request() = offline(O.V1Frame.newBuilder()
        .setType(O.V1Frame.FrameType.CONNECTION_REQUEST)
        .setConnectionRequest(O.ConnectionRequestFrame.newBuilder().setEndpointId("abcd"))).toByteArray()

    @Test(timeout = 6000) fun idleProbeDoesNotPreventReadingRealRequestAndPreservesFollowingFrame() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            ServerSocket(0).use { listener ->
                Socket("127.0.0.1", listener.localPort).use { probe ->
                    listener.accept().use { pending ->
                        val idle = pool.submit(Callable { WireConnection.readIncomingRequest(pending) })
                        Socket("127.0.0.1", listener.localPort).use { sender ->
                            listener.accept().use { receiver ->
                                val first = request()
                                // Both frames may arrive in one TCP read. Precheck must consume only the first.
                                DataOutputStream(sender.getOutputStream()).apply {
                                    writeInt(first.size); write(first)
                                    writeInt(3); write(byteArrayOf(1, 2, 3)); flush()
                                }
                                val real = pool.submit(Callable { WireConnection.readIncomingRequest(receiver) })
                                assertArrayEquals(first, real.get(1, TimeUnit.SECONDS))
                                assertFalse(idle.isDone)
                                WireConnection(receiver).use { assertArrayEquals(byteArrayOf(1, 2, 3), it.read()) }
                            }
                        }
                        probe.shutdownOutput()
                        assertNull(idle.get(1, TimeUnit.SECONDS))
                    }
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 6000) fun idleSocketTimesOutWithoutReservingTransfer() {
        ServerSocket(0).use { listener ->
            Socket("127.0.0.1", listener.localPort).use {
                listener.accept().use { receiver ->
                    receiver.soTimeout = 12345
                    assertThrows(SocketTimeoutException::class.java) { WireConnection.readIncomingRequest(receiver) }
                    assertEquals(12345, receiver.soTimeout)
                }
            }
        }
    }

    @Test(timeout = 5000) fun rejectsOversizedRequestBeforeReadingBody() {
        ServerSocket(0).use { listener ->
            Socket("127.0.0.1", listener.localPort).use { sender ->
                listener.accept().use { receiver ->
                    DataOutputStream(sender.getOutputStream()).apply { writeInt(65537); flush() }
                    assertThrows(ProtocolException::class.java) { WireConnection.readIncomingRequest(receiver) }
                }
            }
        }
    }
}
