package me.meocoder.quickshare.protocol

import com.google.android.gms.nearby.sharing.Protocol as P
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Independent scripted peer: receipts arrive after the entire batch, in reverse order. */
class BatchTransferTest {
    @Test fun sendsEntireBatchBeforeWaitingForReceipts() = runBatch(false)
    @Test fun requestsSafeDisconnectBeforeWaitingForFinalReceiptsWhenPeerSupportsIt() = runBatch(false, true)
    @Test fun versionFourPeerCanConfirmWholeBatchWithoutPayloadAcks() =
        runBatch(false, true, omitAllReceipts = true, peerVersion = 4)
    @Test fun resendingSelectedFilesUsesFreshPositivePayloadIds() {
        val first = mutableSetOf<Long>()
        val second = mutableSetOf<Long>()
        runBatch(false, true, first)
        runBatch(false, true, second)
        assertEquals(3, first.size)
        assertEquals(3, second.size)
        assertTrue(first.all { it > 0 } && second.all { it > 0 })
        assertTrue(first.intersect(second).isEmpty())
    }

    @Test fun missingFinalReceiptDoesNotReportSuccess() {
        val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { runBatch(true) }
        assertTrue(error.cause is java.io.IOException)
        assertFalse(error.cause is BootstrapFailure)
    }

    private fun runBatch(omitFinalReceipt: Boolean, waitForDisconnectFirst: Boolean = false,
                         ids: MutableSet<Long>? = null, omitAllReceipts: Boolean = false,
                         peerVersion: Int = if (waitForDisconnectFirst) 1 else 0) {
        val pool = Executors.newFixedThreadPool(2)
        val files = listOf(byteArrayOf(1, 2), byteArrayOf(), ByteArray(70000) { (it % 251).toByte() })
        ServerSocket(0).use { server ->
            val client = Socket("127.0.0.1", server.localPort)
            val peer = server.accept()
            try {
                val received = pool.submit(Callable {
                    WireConnection(peer).use { wire ->
                        wire.read() // Connection request
                        val keys = Handshake.server(wire)
                        // Strict stock peer: waits for our response before sending its own.
                        val connection = O.OfflineFrame.parseFrom(wire.read()).v1.connectionResponse
                        assertEquals(O.ConnectionResponseFrame.ResponseStatus.ACCEPT, connection.response)
                        assertTrue(connection.hasMultiplexSocketBitmask())
                        assertEquals(0, connection.multiplexSocketBitmask)
                        assertEquals(1, connection.safeToDisconnectVersion)
                        wire.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.CONNECTION_RESPONSE)
                            .setConnectionResponse(O.ConnectionResponseFrame.newBuilder()
                                .setSafeToDisconnectVersion(peerVersion)
                                .setResponse(O.ConnectionResponseFrame.ResponseStatus.ACCEPT))).toByteArray())
                        val disconnectSeen = java.util.concurrent.CountDownLatch(1)
                        SecurePipe(wire, keys) { event ->
                            if (event == "RX DISCONNECTION request=true ack=false") disconnectSeen.countDown()
                        }.use { pipe ->
                            readShare(pipe)
                            sendShare(pipe, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
                                .setPairedKeyEncryption(P.PairedKeyEncryptionFrame.newBuilder()
                                    .setSignedData(randomBytes(72).bs()).setSecretIdHash(randomBytes(6).bs())), 800)
                            readShare(pipe)
                            sendShare(pipe, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.PAIRED_KEY_RESULT)
                                .setPairedKeyResult(P.PairedKeyResultFrame.newBuilder().setStatus(P.PairedKeyResultFrame.Status.UNABLE)), 801)
                            val intro = readShare(pipe).v1.introduction
                            assertEquals(P.IntroductionFrame.SharingUseCase.NEARBY_SHARE, intro.useCase)
                            assertTrue(intro.fileMetadataList.all { it.id > 0L && it.id == it.payloadId })
                            ids?.addAll(intro.fileMetadataList.map { it.payloadId })
                            sendShare(pipe, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.RESPONSE)
                                .setConnectionResponse(P.ConnectionResponseFrame.newBuilder()
                                    .setStatus(P.ConnectionResponseFrame.Status.ACCEPT)), 802)
                            val names = intro.fileMetadataList.associate { it.payloadId to it.name }
                            val data = intro.fileMetadataList.associate { it.payloadId to ByteArrayOutputStream() }
                            val finished = mutableListOf<O.PayloadTransferFrame.PayloadHeader>()
                            while (finished.size < files.size) {
                                val frame = pipe.next().payloadTransfer
                                assertEquals(names.getValue(frame.payloadHeader.id), frame.payloadHeader.fileName)
                                assertTrue(frame.payloadHeader.fileName.endsWith(".jpg"))
                                frame.payloadChunk.body.writeTo(data.getValue(frame.payloadHeader.id))
                                if (frame.payloadChunk.flags and 1 != 0) finished.add(frame.payloadHeader)
                            }
                            val receipts = if (omitFinalReceipt) finished.dropLast(1) else finished
                            if (waitForDisconnectFirst) assertTrue(disconnectSeen.await(1, TimeUnit.SECONDS))
                            if (!omitAllReceipts) receipts.reversed().forEach { pipe.ack(it) }
                            if (!omitFinalReceipt) pipe.awaitDisconnect()
                            data.mapKeys { names.getValue(it.key) }.mapValues { it.value.toByteArray() }
                        }
                    }
                })
                val sent = pool.submit(Callable {
                    SharingSession(client, object : TransferObserver {
                        override fun confirm(offer: Offer) = true
                    }).use { session ->
                        session.send("Sender", "Receiver", files.mapIndexed { index, bytes ->
                            OutgoingFile(SharedFile(index.toLong(), "file-$index.jpg", bytes.size.toLong())) {
                                ByteArrayInputStream(bytes)
                            }
                        })
                    }
                })
                sent.get(5, TimeUnit.SECONDS)
                val result = received.get(5, TimeUnit.SECONDS)
                files.forEachIndexed { index, bytes -> assertArrayEquals(bytes, result["file-$index.jpg"]) }
            } finally {
                client.close()
                peer.close()
                pool.shutdownNow()
            }
        }
    }
    private fun readShare(pipe: SecurePipe): P.Frame {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val packet = pipe.next().payloadTransfer
            packet.payloadChunk.body.writeTo(bytes)
            if (packet.payloadChunk.flags and 1 != 0) return P.Frame.parseFrom(bytes.toByteArray())
        }
    }
    private fun sendShare(pipe: SecurePipe, frame: P.V1Frame.Builder, id: Long) {
        val bytes = P.Frame.newBuilder().setVersion(P.Frame.Version.V1).setV1(frame).build().toByteArray()
        val file = SharedFile(id, "", bytes.size.toLong())
        pipe.chunk(file, O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES, 0, bytes, false)
        pipe.chunk(file, O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES, file.size, byteArrayOf(), true)
    }
}
