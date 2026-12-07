package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class WifiDirectUpgradeTest {
    private fun frame(event: O.BandwidthUpgradeNegotiationFrame.EventType) = O.V1Frame.newBuilder()
        .setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
        .setBandwidthUpgradeNegotiation(O.BandwidthUpgradeNegotiationFrame.newBuilder().setEventType(event))
    private fun offer(disableEncryption: Boolean = false) = O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
        .setBandwidthUpgradeNegotiation(O.BandwidthUpgradeNegotiationFrame.newBuilder()
            .setEventType(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE)
            .setUpgradePathInfo(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.newBuilder()
                .setMedium(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT)
                .setSupportsClientIntroductionAck(true)
                .setSupportsDisablingEncryption(disableEncryption)
                .setWifiDirectCredentials(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.WifiDirectCredentials.newBuilder()
                    .setSsid("DIRECT-ab-Tablet").setPassword("test-password").setPort(12345)
                    .setGateway("192.168.49.1").setFrequency(5180))))
    private fun payload(id: Long) = O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.PAYLOAD_TRANSFER)
        .setPayloadTransfer(O.PayloadTransferFrame.newBuilder().setPacketType(O.PayloadTransferFrame.PacketType.DATA)
            .setPayloadHeader(O.PayloadTransferFrame.PayloadHeader.newBuilder().setId(id)))
    private fun runPeer(test: (SecurePipe, WireConnection, SecureCodec) -> Unit) {
        val a = randomBytes(32); val b = randomBytes(32)
        val c = randomBytes(32); val d = randomBytes(32)
        ServerSocket(0).use { listener ->
            WireConnection(Socket("127.0.0.1", listener.localPort)).use { remote ->
                SecurePipe(WireConnection(listener.accept()), SessionKeys(a, b, c, d, "0000")).use { pipe ->
                    test(pipe, remote, SecureCodec(SessionKeys(c, d, a, b, "0000")))
                }
            }
        }
    }
    private fun send(remote: WireConnection, codec: SecureCodec, body: O.V1Frame.Builder) =
        remote.write(codec.encrypt(offline(body).toByteArray()))
    private fun read(remote: WireConnection, codec: SecureCodec) =
        O.OfflineFrame.parseFrom(codec.decrypt(remote.read())).v1

    @Test(timeout = 10000) fun handoffPreservesEncryptedSequenceAndQueuedSharingFrames() = migrate(false)
    @Test(timeout = 10000) fun negotiatedWpa2LinkModeHandlesPayloadKeepalivesAndFinalReceipt() = migrate(true)

    private fun migrate(linkMode: Boolean) = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { upgradedListener ->
                val connector = object : WifiDirectUpgrade {
                    override fun connect(offer: WifiDirectOffer): WireConnection {
                        assertEquals("DIRECT-ab-Tablet", offer.ssid)
                        return WireConnection(Socket("127.0.0.1", upgradedListener.localPort))
                    }
                    override fun close() {}
                }
                val result = pool.submit<Boolean> { pipe.tryWifiDirect("ABCD", connector) }
                assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_REQUEST,
                    read(old, codec).bandwidthUpgradeNegotiation.eventType)
                // Native peers send PKE before their upgrade offer. It must survive migration.
                send(old, codec, payload(42))
                send(old, codec, offer(linkMode))
                WireConnection(upgradedListener.accept()).use { next ->
                    val intro = O.OfflineFrame.parseFrom(next.read()).v1.bandwidthUpgradeNegotiation
                    assertEquals("ABCD", intro.clientIntroduction.endpointId)
                    assertEquals(linkMode, intro.clientIntroduction.supportsDisablingEncryption)
                    next.write(offline(frame(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION_ACK)).toByteArray())
                    // Native LAST can arrive before the local worker has registered the new wire.
                    send(old, codec, frame(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL))
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    send(old, codec, frame(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL))
                    assertEquals(O.V1Frame.FrameType.DISCONNECTION, O.OfflineFrame.parseFrom(old.read()).v1.type)
                    old.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)).toByteArray())
                    assertTrue(result.get(3, TimeUnit.SECONDS))
                    assertEquals(42L, pipe.next().payloadTransfer.payloadHeader.id)
                    fun sendNew(body: O.V1Frame.Builder) {
                        if (linkMode) next.write(offline(body).toByteArray()) else send(next, codec, body)
                    }
                    fun readNew(): O.V1Frame = if (linkMode) O.OfflineFrame.parseFrom(next.read()).v1 else read(next, codec)
                    pipe.send(payload(43))
                    assertEquals(43L, readNew().payloadTransfer.payloadHeader.id)
                    sendNew(payload(44))
                    assertEquals(44L, pipe.next().payloadTransfer.payloadHeader.id)
                    repeat(4) { sequence ->
                        sendNew(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.KEEP_ALIVE)
                            .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(false).setSeqNum(sequence)))
                        assertTrue(readNew().keepAlive.ack)
                    }
                    pipe.requestSafeDisconnect()
                    assertTrue(readNew().disconnection.requestSafeToDisconnect)
                    sendNew(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
                        .setDisconnection(O.DisconnectionFrame.newBuilder().setRequestSafeToDisconnect(true).setAckSafeToDisconnect(true)))
                    pipe.awaitAck(SharedFile(43, "file", 3), allowSessionAcknowledgement = true)
                    next.close()
                    pipe.finishOutgoing()
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 5000) fun noUpgradeOfferKeepsBluetoothUsable() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<Boolean> { pipe.tryWifiDirect("ABCD", object : WifiDirectUpgrade {
                override fun connect(offer: WifiDirectOffer): WireConnection = throw AssertionError("No offer")
                override fun close() {}
            }, 250) }
            read(old, codec)
            send(old, codec, payload(1))
            assertFalse(result.get(1, TimeUnit.SECONDS))
            assertEquals(1L, pipe.next().payloadTransfer.payloadHeader.id)
            pipe.send(payload(2))
            assertEquals(2L, read(old, codec).payloadTransfer.payloadHeader.id)
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 5000) fun failedWifiJoinRejectsOfferAndKeepsBluetoothUsable() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            var released = false
            val result = pool.submit<Boolean> { pipe.tryWifiDirect("ABCD", object : WifiDirectUpgrade {
                override fun connect(offer: WifiDirectOffer): WireConnection = throw IOException("Unavailable")
                override fun close() { released = true }
            }) }
            read(old, codec)
            send(old, codec, offer())
            assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE,
                read(old, codec).bandwidthUpgradeNegotiation.eventType)
            assertFalse(result.get(1, TimeUnit.SECONDS))
            assertTrue(released)
            pipe.send(payload(2))
            assertEquals(2L, read(old, codec).payloadTransfer.payloadHeader.id)
        } finally { pool.shutdownNow() }
    }

    @Test fun credentialsRejectHostnamesAndOutOfRangePorts() {
        assertThrows(ProtocolException::class.java) { WifiDirectOffer("DIRECT-ab-Test", "password", 80, "example.com", -1) }
        assertThrows(ProtocolException::class.java) { WifiDirectOffer("DIRECT-ab-Test", "password", 0, "192.168.49.1", -1) }
        assertThrows(ProtocolException::class.java) { WifiDirectOffer("home-wifi", "password", 80, "192.168.49.1", -1) }
    }

    @Test(timeout = 10000) fun receiverHostedHandoffKeepsCryptoAndVerifiesClientIdentity() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = pool.submit<Boolean> { pipe.offerWifiDirect("PEER", object : WifiDirectUpgrade {
                    override fun connect(offer: WifiDirectOffer): WireConnection = throw AssertionError("Host only")
                    override fun host() = WifiDirectHost(WifiDirectOffer("DIRECT-ab-Vivo", "password", listener.localPort,
                        "127.0.0.1", -1)) { WireConnection(listener.accept()) }
                    override fun close() {}
                }) }
                assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE,
                    read(old, codec).bandwidthUpgradeNegotiation.eventType)
                WireConnection(Socket("127.0.0.1", listener.localPort)).use { next ->
                    next.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
                        .setBandwidthUpgradeNegotiation(O.BandwidthUpgradeNegotiationFrame.newBuilder()
                            .setEventType(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION)
                            .setClientIntroduction(O.BandwidthUpgradeNegotiationFrame.ClientIntroduction.newBuilder().setEndpointId("PEER")))).toByteArray())
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION_ACK,
                        O.OfflineFrame.parseFrom(next.read()).v1.bandwidthUpgradeNegotiation.eventType)
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    send(old, codec, frame(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL))
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    send(old, codec, frame(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL))
                    assertEquals(O.V1Frame.FrameType.DISCONNECTION, O.OfflineFrame.parseFrom(old.read()).v1.type)
                    old.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)).toByteArray())
                    assertTrue(result.get(3, TimeUnit.SECONDS))
                    send(next, codec, payload(321))
                    assertEquals(321L, pipe.next().payloadTransfer.payloadHeader.id)
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 5000) fun requestCanOverlapPairingWithoutDiscardingTheLaterOffer() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            pipe.requestWifiDirect(true)
            val request = read(old, codec).bandwidthUpgradeNegotiation
            assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_REQUEST, request.eventType)
            assertEquals(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT, request.upgradePathInfo.medium)
            assertTrue(request.upgradePathInfo.upgradePathRequest.mediumMetaData.supports5Ghz)
            assertTrue(request.upgradePathInfo.upgradePathRequest.mediumMetaData.mediumRole.supportWifiDirectGroupClient)
            assertFalse(request.upgradePathInfo.upgradePathRequest.mediumMetaData.mediumRole.supportWifiDirectGroupOwner)
            send(old, codec, payload(99))
            assertEquals(99L, pipe.next().payloadTransfer.payloadHeader.id)
            send(old, codec, offer())
            val result = pool.submit<Boolean> { pipe.tryWifiDirect("ABCD", object : WifiDirectUpgrade {
                override fun connect(offer: WifiDirectOffer): WireConnection = throw IOException("No P2P radio")
                override fun close() {}
            }) }
            // No duplicate request: the next outgoing frame rejects the queued offer.
            assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE,
                read(old, codec).bandwidthUpgradeNegotiation.eventType)
            assertFalse(result.get(1, TimeUnit.SECONDS))
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 5000) fun hostedUpgradeRejectsAnotherEndpointBeforeSwitchingChannels() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = pool.submit<Boolean> { pipe.offerWifiDirect("PEER", object : WifiDirectUpgrade {
                    override fun connect(offer: WifiDirectOffer): WireConnection = throw AssertionError("Host only")
                    override fun host() = WifiDirectHost(WifiDirectOffer("DIRECT-ab-Vivo", "password", listener.localPort,
                        "127.0.0.1", -1)) { WireConnection(listener.accept()) }
                    override fun close() {}
                }) }
                read(old, codec)
                WireConnection(Socket("127.0.0.1", listener.localPort)).use { next ->
                    next.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
                        .setBandwidthUpgradeNegotiation(O.BandwidthUpgradeNegotiationFrame.newBuilder()
                            .setEventType(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION)
                            .setClientIntroduction(O.BandwidthUpgradeNegotiationFrame.ClientIntroduction.newBuilder().setEndpointId("WRNG")))).toByteArray())
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    assertFalse(result.get(1, TimeUnit.SECONDS))
                    pipe.send(payload(123))
                    assertEquals(123L, read(old, codec).payloadTransfer.payloadHeader.id)
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test(timeout = 8000) fun losingOldChannelAfterLastWriteAbortsInsteadOfResendingOnBluetooth() = runPeer { pipe, old, codec ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val result = pool.submit<Boolean> { pipe.tryWifiDirect("ABCD", object : WifiDirectUpgrade {
                    override fun connect(offer: WifiDirectOffer) = WireConnection(Socket("127.0.0.1", listener.localPort))
                    override fun close() {}
                }) }
                read(old, codec)
                send(old, codec, offer())
                WireConnection(listener.accept()).use { next ->
                    next.read()
                    next.write(offline(frame(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION_ACK)).toByteArray())
                    assertEquals(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL,
                        read(old, codec).bandwidthUpgradeNegotiation.eventType)
                    old.close()
                    val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                        result.get(3, TimeUnit.SECONDS)
                    }
                    assertTrue(failure.cause is IOException)
                }
            }
        } finally { pool.shutdownNow() }
    }
}
