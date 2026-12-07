package me.meocoder.quickshare.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProtocolTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun rfc5869CaseOne() {
        val actual = hkdf(ByteArray(22) { 0x0b }, hex("000102030405060708090a0b0c"),
            hex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), actual)
    }
    @Test fun rfc5869EmptySaltAndInfo() {
        assertArrayEquals(hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"),
            hkdf(ByteArray(22) { 0x0b }, byteArrayOf(), byteArrayOf(), 42))
    }
    @Test fun p256PublicKeyRoundTripAndAgreement() {
        val alice = P256.generate()
        val bob = P256.generate()
        assertArrayEquals(P256.shared(alice, P256.decode(P256.encode(bob.public))),
            P256.shared(bob, P256.decode(P256.encode(alice.public))))
    }
    @Test fun rejectsOffCurvePoint() {
        val key = com.google.security.cryptauth.lib.securemessage.SecureMessageProto.GenericPublicKey.newBuilder()
            .setType(com.google.security.cryptauth.lib.securemessage.SecureMessageProto.PublicKeyType.EC_P256)
            .setEcP256PublicKey(com.google.security.cryptauth.lib.securemessage.SecureMessageProto.EcP256PublicKey.newBuilder()
                .setX(byteArrayOf(1).bs()).setY(byteArrayOf(1).bs())).build()
        assertThrows(IllegalArgumentException::class.java) { P256.decode(key.toByteArray()) }
    }
    private fun keyPair(): Pair<SecureCodec, SecureCodec> {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        return SecureCodec(SessionKeys(a, b, c, d, "0000")) to SecureCodec(SessionKeys(c, d, a, b, "0000"))
    }
    @Test fun encryptedMessagesAreOrderedAndReplayRejected() {
        val (alice, bob) = keyPair()
        val encrypted = alice.encrypt("hello".toByteArray())
        assertArrayEquals("hello".toByteArray(), bob.decrypt(encrypted))
        assertThrows(ProtocolException::class.java) { bob.decrypt(encrypted) }
    }
    @Test fun signatureCheckedBeforeDecryption() {
        val (alice, bob) = keyPair()
        val encrypted = alice.encrypt(ByteArray(400) { 42 })
        val proto = com.google.security.cryptauth.lib.securemessage.SecureMessageProto.SecureMessage.parseFrom(encrypted)
        val body = proto.headerAndBody.toByteArray()
        body[body.lastIndex] = (body.last().toInt() xor 1).toByte()
        val damaged = proto.toBuilder().setHeaderAndBody(body.bs()).build().toByteArray()
        assertThrows(ProtocolException::class.java) { bob.decrypt(damaged) }
    }
    @Test fun discoveryHandlesUtf8AndMalformedRecords() {
        val info = DiscoveryRecord.endpointInfo("Vivo 日本語 rất dài 😀")
        assertTrue(info.size <= 37)
        assertEquals(DiscoveryRecord.deviceName(info),
            DiscoveryRecord.fromTxt(DiscoveryRecord.txt(info).toByteArray()))
        assertFalse(DiscoveryRecord.deviceName(info)!!.contains('\uFFFD'))
        assertNull(DiscoveryRecord.deviceName(byteArrayOf(1, 2)))
        assertNull(DiscoveryRecord.fromTxt("not base64!".toByteArray()))
        val name = java.util.Base64.getUrlDecoder().decode(DiscoveryRecord.serviceName("Ab12"))
        assertEquals(10, name.size)
        assertEquals(0x23, name[0].toInt())
    }
    @Test fun sanitizesRemotePaths() {
        assertEquals("secret.apk", SharingSession.safeName("../../secret.apk"))
        assertEquals("photo.jpg", SharingSession.safeName("C:\\folder\\photo.jpg"))
        assertEquals("received-file", SharingSession.safeName(".."))
        assertEquals("ab", SharingSession.safeName("a\u0000b"))
    }
    @Test fun framingRejectsInvalidLengthBeforeAllocating() {
        for (length in listOf(-1, 0, WireConnection.MAX_FRAME + 1)) {
            ServerSocket(0).use { listener ->
                Socket("127.0.0.1", listener.localPort).use { client ->
                    listener.accept().use { server ->
                        DataOutputStream(client.getOutputStream()).apply { writeInt(length); flush() }
                        WireConnection(server).use { wire ->
                            assertThrows(ProtocolException::class.java) { wire.read() }
                        }
                    }
                }
            }
        }
    }
    private class MemorySink : FileSink {
        val data = mutableMapOf<Long, ByteArrayOutputStream>()
        var committed = false
        var aborted = false
        override fun open(file: SharedFile) = ByteArrayOutputStream().also { data[file.id] = it }
        override fun commit() { committed = true }
        override fun abort() { aborted = true; data.clear() }
    }
    private class Observer(private val approve: Boolean = true) : TransferObserver {
        var offer: Offer? = null
        var lastProgress = 0L
        override fun confirm(offer: Offer): Boolean { this.offer = offer; return approve }
        override fun progress(bytes: Long, total: Long) {
            assertTrue(bytes >= lastProgress && bytes <= total); lastProgress = bytes
        }
    }
    @Test fun encryptedLoopbackTransfersMultipleFilesAndEmptyFile() = roundTrip(false)
    @Test fun encryptedTransferSupportsBluetoothStreamTransport() = roundTrip(true)
    private fun roundTrip(bluetooth: Boolean) {
        val payloads = listOf(byteArrayOf(), byteArrayOf(9), ByteArray(100_003) { (it % 251).toByte() },
            ByteArray(3 * 1024 * 1024) { (it % 233).toByte() })
        val files = payloads.mapIndexed { index, bytes ->
            OutgoingFile(SharedFile(index.toLong() + 100, "file-$index.bin", bytes.size.toLong())) {
                ByteArrayInputStream(bytes)
            }
        }
        val sink = MemorySink()
        val receiver = Observer(); val sender = Observer()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = executor.submit(Callable {
                    val socket = listener.accept()
                    val request = WireConnection.readIncomingRequest(socket)
                    val medium = com.google.location.nearby.connections.proto.OfflineWireFormatsProto
                        .OfflineFrame.parseFrom(request).v1.connectionRequest.mediumsList
                    assertTrue(medium.contains(if (bluetooth)
                        com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionRequestFrame.Medium.BLUETOOTH
                        else com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionRequestFrame.Medium.WIFI_LAN))
                    SharingSession(socket, receiver, request).use { it.receive(sink) }
                })
                Socket("127.0.0.1", listener.localPort).use { socket ->
                    val session = if (bluetooth) SharingSession(
                        WireConnection(socket.getInputStream(), socket.getOutputStream(), { socket.close() }),
                        sender, medium = SharingSession.Medium.BLUETOOTH) else SharingSession(socket, sender)
                    session.use { it.send("Vivo X200 Pro mini", "Receiver", files) }
                }
                result.get(10, TimeUnit.SECONDS)
            }
            assertTrue(sink.committed); assertFalse(sink.aborted)
            assertEquals(sender.offer!!.pin, receiver.offer!!.pin)
            payloads.forEachIndexed { index, bytes ->
                val file = receiver.offer!!.files.single { it.name == "file-$index.bin" }
                assertTrue(file.id > 0)
                assertArrayEquals(bytes, sink.data.getValue(file.id).toByteArray())
            }
        } finally { executor.shutdownNow() }
    }
    @Test fun rejectionCreatesNoFiles() {
        val sink = MemorySink()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = executor.submit(Callable {
                    runCatching { SharingSession(listener.accept(), Observer(false)).use { it.receive(sink) } }.exceptionOrNull()
                })
                Socket("127.0.0.1", listener.localPort).use { socket ->
                    val sender = SharingSession(socket, Observer())
                    assertThrows(TransferRejected::class.java) {
                        sender.send("Sender", "Receiver", listOf(OutgoingFile(SharedFile(1, "one", 1)) {
                            ByteArrayInputStream(byteArrayOf(1))
                        }))
                    }
                }
                assertTrue(result.get(10, TimeUnit.SECONDS) is TransferRejected)
            }
            assertFalse(sink.committed); assertTrue(sink.aborted); assertTrue(sink.data.isEmpty())
        } finally { executor.shutdownNow() }
    }
    @Test fun truncatedSourceAbortsPendingFiles() {
        val sink = MemorySink()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = executor.submit(Callable {
                    runCatching { SharingSession(listener.accept(), Observer()).use { it.receive(sink) } }.exceptionOrNull()
                })
                Socket("127.0.0.1", listener.localPort).use { socket ->
                    assertThrows(ProtocolException::class.java) {
                        SharingSession(socket, Observer()).use {
                            it.send("Sender", "Receiver", listOf(OutgoingFile(SharedFile(1, "broken", 100)) {
                                ByteArrayInputStream(ByteArray(99))
                            }))
                        }
                    }
                }
                assertNotNull(result.get(10, TimeUnit.SECONDS))
            }
            assertFalse(sink.committed); assertTrue(sink.aborted); assertTrue(sink.data.isEmpty())
        } finally { executor.shutdownNow() }
    }

    @Test fun ukey2RejectsChangedClientCommitment() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = executor.submit(Callable {
                    runCatching {
                        WireConnection(listener.accept()).use { Handshake.server(it) }
                    }.exceptionOrNull()
                })
                WireConnection(Socket("127.0.0.1", listener.localPort)).use { wire ->
                    val commitment = com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2ClientInit.CipherCommitment.newBuilder()
                        .setHandshakeCipher(com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2HandshakeCipher.P256_SHA512)
                        .setCommitment(ByteArray(64).bs())
                    val init = com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2ClientInit.newBuilder()
                        .setVersion(1).setRandom(randomBytes(32).bs())
                        .setNextProtocol("AES_256_CBC-HMAC_SHA256").addCipherCommitments(commitment).build()
                    wire.write(com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2Message.newBuilder()
                        .setMessageType(com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2Message.Type.CLIENT_INIT)
                        .setMessageData(init.toByteArray().bs()).build().toByteArray())
                    wire.read()
                    wire.write(com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2Message.newBuilder()
                        .setMessageType(com.google.security.cryptauth.lib.securegcm.UkeyProto.Ukey2Message.Type.CLIENT_FINISH)
                        .setMessageData(byteArrayOf(1, 2, 3).bs()).build().toByteArray())
                    assertTrue(result.get(5, TimeUnit.SECONDS) is ProtocolException)
                }
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun closingSessionInterruptsBlockedHandshake() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                Socket("127.0.0.1", listener.localPort).use {
                    val sink = MemorySink()
                    val session = SharingSession(listener.accept(), Observer())
                    val running = java.util.concurrent.CountDownLatch(1)
                    val result = executor.submit(Callable {
                        running.countDown()
                        runCatching { session.receive(sink) }.exceptionOrNull()
                    })
                    assertTrue(running.await(2, TimeUnit.SECONDS))
                    session.close()
                    assertNotNull(result.get(2, TimeUnit.SECONDS))
                    assertTrue(sink.aborted)
                    assertFalse(sink.committed)
                }
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun acceptsGooglePayloadAckWithoutByteCount() {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { remoteWire ->
                WireConnection(listener.accept()).use { localWire ->
                    SecurePipe(localWire, SessionKeys(a, b, c, d, "0000")).use { pipe ->
                        val peerCodec = SecureCodec(SessionKeys(c, d, a, b, "0000"))
                        val ack = offline(com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame.newBuilder()
                            .setType(com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame.FrameType.PAYLOAD_TRANSFER)
                            .setPayloadTransfer(com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.newBuilder()
                                .setPacketType(com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PacketType.PAYLOAD_ACK)
                                .setPayloadHeader(com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader.newBuilder()
                                    .setId(99).setTotalSize(-1))))
                        remoteWire.write(peerCodec.encrypt(ack.toByteArray()))
                        pipe.awaitAck(SharedFile(99, "large-file", 123456))
                    }
                }
            }
        }
    }
    @Test fun emptyProbeIsDistinctFromTruncatedFrame() {
        for (partial in listOf(false, true)) {
            ServerSocket(0).use { listener ->
                Socket("127.0.0.1", listener.localPort).use { client ->
                    WireConnection(listener.accept()).use { wire ->
                        if (partial) client.getOutputStream().apply { write(0); flush() }
                        client.shutdownOutput()
                        if (partial) assertThrows(java.io.EOFException::class.java) { wire.readOrNull() }
                        else assertNull(wire.readOrNull())
                    }
                }
            }
        }
    }
}
