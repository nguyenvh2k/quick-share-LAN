package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test

class PlainControlTest {
    private fun disconnect(ack: Boolean) = offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
        .setDisconnection(O.DisconnectionFrame.newBuilder().setRequestSafeToDisconnect(true).setAckSafeToDisconnect(ack))).toByteArray()

    @Test fun onlyCanonicalSmallControlFramesAreRecognized() {
        assertEquals(O.V1Frame.FrameType.DISCONNECTION, PlainControl.parse(disconnect(true))?.type)
        assertNull(PlainControl.parse(disconnect(true) + byteArrayOf(0x18, 1)))
        assertNull(PlainControl.parse(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.PAYLOAD_TRANSFER)
            .setPayloadTransfer(O.PayloadTransferFrame.newBuilder().setPacketType(O.PayloadTransferFrame.PacketType.PAYLOAD_ACK))).toByteArray()))
        assertNull(PlainControl.parse(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
            .setDisconnection(O.DisconnectionFrame.newBuilder()).setKeepAlive(O.KeepAliveFrame.newBuilder())).toByteArray()))
    }

    @Test(timeout = 5000) fun plaintextAckCannotConfirmAnOutgoingFile() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { peer ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    pipe.requestSafeDisconnect()
                    peer.read()
                    peer.write(disconnect(true))
                    val failure = assertThrows(java.io.EOFException::class.java) {
                        pipe.awaitAck(SharedFile(123, "file", 3), allowSessionAcknowledgement = true)
                    }
                    assertTrue(failure.message!!.contains("unencrypted"))
                }
            }
        }
    }

    @Test(timeout = 5000) fun plaintextFinalGoodbyeDoesNotUndoAnAuthenticatedAcknowledgement() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { peer ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                    pipe.requestSafeDisconnect()
                    peer.read()
                    peer.write(codec.encrypt(disconnect(true)))
                    peer.write(disconnect(false))
                    pipe.awaitAck(SharedFile(123, "file", 3), allowSessionAcknowledgement = true)
                    pipe.finishOutgoing()
                }
            }
        }
    }

    @Test(timeout = 5000) fun plaintextKeepaliveDoesNotConsumeEncryptedSequence() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { peer ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    val codec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                    peer.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.KEEP_ALIVE)
                        .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(false).setSeqNum(3))).toByteArray())
                    assertTrue(O.OfflineFrame.parseFrom(codec.decrypt(peer.read())).v1.keepAlive.ack)
                    peer.write(codec.encrypt(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.PAYLOAD_TRANSFER)
                        .setPayloadTransfer(O.PayloadTransferFrame.newBuilder().setPacketType(O.PayloadTransferFrame.PacketType.DATA)
                            .setPayloadHeader(O.PayloadTransferFrame.PayloadHeader.newBuilder().setId(99)))).toByteArray()))
                    assertEquals(99L, pipe.next().payloadTransfer.payloadHeader.id)
                }
            }
        }
    }
}
