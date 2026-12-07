package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SafeDisconnectTest {
    @Test(timeout = 5000) fun finalAcknowledgementDoesNotCreateAnAckLoop() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { remote ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                    pipe.requestSafeDisconnect()
                    remote.read()
                    remote.write(codec.encrypt(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
                        .setDisconnection(O.DisconnectionFrame.newBuilder().setRequestSafeToDisconnect(true)
                            .setAckSafeToDisconnect(true))).toByteArray()))
                    pipe.awaitAck(SharedFile(1, "file", 3), allowSessionAcknowledgement = true)
                    remote.setReadTimeout(200)
                    assertThrows(java.net.SocketTimeoutException::class.java) { remote.readOrNull() }
                    remote.close()
                    pipe.finishOutgoing()
                }
            }
        }
    }

    @Test(timeout = 5000) fun androidBluetoothCloseAfterAuthenticatedAckCompletes() = bluetoothEnd(true)
    @Test(timeout = 5000) fun androidBluetoothCloseWithoutAckStillFails() = bluetoothEnd(false)

    private fun bluetoothEnd(ack: Boolean) {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
        val frame = codec.encrypt(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
            .setDisconnection(O.DisconnectionFrame.newBuilder().setAckSafeToDisconnect(ack))).toByteArray())
        val bytes = java.io.ByteArrayOutputStream().apply {
            java.io.DataOutputStream(this).apply { writeInt(frame.size); write(frame) }
        }.toByteArray()
        val requestWritten = java.util.concurrent.CountDownLatch(1)
        val input = object : java.io.InputStream() {
            var offset = 0
            override fun read(): Int {
                requestWritten.await()
                return if (offset < bytes.size) bytes[offset++].toInt() and 255
                    else throw java.io.IOException("bt socket closed, read return: -1")
            }
        }
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) { requestWritten.countDown() }
        }
        SecurePipe(WireConnection.bluetooth(input, output) { requestWritten.countDown() },
            SessionKeys(a, b, c, d, "0000")).use { pipe ->
            pipe.requestSafeDisconnect()
            if (ack) {
                pipe.awaitAck(SharedFile(1, "file", 3), allowSessionAcknowledgement = true)
                pipe.finishOutgoing()
            } else assertThrows(java.io.IOException::class.java) {
                pipe.awaitAck(SharedFile(1, "file", 3), allowSessionAcknowledgement = true)
            }
        }
    }

    @Test(timeout = 5000) fun negotiatedSessionAckCanConfirmAfterPayloadTerminator() =
        sessionConfirmation(true, true)
    @Test(timeout = 5000) fun unrequestedAckCannotConfirmPayload() =
        sessionConfirmation(false, true)
    @Test(timeout = 5000) fun peerCloseRequestWithoutAckCannotConfirmPayload() =
        sessionConfirmation(true, false)

    private fun sessionConfirmation(requestSent: Boolean, peerAcknowledges: Boolean) {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { remote ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                    if (requestSent) {
                        pipe.requestSafeDisconnect()
                        val sent = O.OfflineFrame.parseFrom(codec.decrypt(remote.read()))
                        assertTrue(sent.v1.disconnection.requestSafeToDisconnect)
                    }
                    remote.write(codec.encrypt(offline(O.V1Frame.newBuilder()
                        .setType(O.V1Frame.FrameType.DISCONNECTION)
                        .setDisconnection(O.DisconnectionFrame.newBuilder()
                            .setAckSafeToDisconnect(peerAcknowledges))).toByteArray()))
                    remote.close()
                    if (requestSent && peerAcknowledges) {
                        pipe.awaitAck(SharedFile(1, "file", 3), allowSessionAcknowledgement = true)
                        pipe.finishOutgoing()
                    } else {
                        assertThrows(java.io.IOException::class.java) {
                            pipe.awaitAck(SharedFile(1, "file", 3), allowSessionAcknowledgement = true)
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 5000) fun waitsForPeerAcknowledgementBeforeClosing() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                WireConnection(Socket("127.0.0.1", listener.localPort)).use { remote ->
                    SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                        val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                        val result = pool.submit { pipe.disconnectSafely() }
                        val request = O.OfflineFrame.parseFrom(codec.decrypt(remote.read())).v1
                        assertEquals(O.V1Frame.FrameType.DISCONNECTION, request.type)
                        assertTrue(request.disconnection.requestSafeToDisconnect)
                        assertFalse(result.isDone)
                        remote.write(codec.encrypt(offline(O.V1Frame.newBuilder()
                            .setType(O.V1Frame.FrameType.DISCONNECTION)
                            .setDisconnection(O.DisconnectionFrame.newBuilder()
                                .setAckSafeToDisconnect(true))).toByteArray()))
                        result.get(1, TimeUnit.SECONDS)
                    }
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 5000) fun acknowledgesPeerSafeDisconnectRequest() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { remote ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                    remote.write(codec.encrypt(offline(O.V1Frame.newBuilder()
                        .setType(O.V1Frame.FrameType.DISCONNECTION)
                        .setDisconnection(O.DisconnectionFrame.newBuilder()
                            .setRequestSafeToDisconnect(true))).toByteArray()))
                    val response = O.OfflineFrame.parseFrom(codec.decrypt(remote.read())).v1
                    assertEquals(O.V1Frame.FrameType.DISCONNECTION, response.type)
                    assertTrue(response.disconnection.ackSafeToDisconnect)
                    assertTrue(response.disconnection.requestSafeToDisconnect)
                    pipe.awaitDisconnect()
                }
            }
        }
    }
}
