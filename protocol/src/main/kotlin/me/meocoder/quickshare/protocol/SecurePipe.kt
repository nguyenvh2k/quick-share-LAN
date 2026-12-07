package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun offline(v1: O.V1Frame.Builder): O.OfflineFrame =
    O.OfflineFrame.newBuilder().setVersion(O.OfflineFrame.Version.V1).setV1(v1).build()

internal class SecurePipe(initialWire: WireConnection, keys: SessionKeys,
                          private val hostingAllowed: Boolean = false,
                          private val diagnostic: (String) -> Unit = {}) : Closeable {
    @Volatile private var wire = initialWire
    @Volatile private var encrypted = true
    private var pendingEncrypted = true
    @Volatile private var upgradeOffers = false
    private val upgradeEvents = ArrayBlockingQueue<O.BandwidthUpgradeNegotiationFrame>(8)
    @Volatile private var pendingWire: WireConnection? = null
    @Volatile private var switching = false
    private var peerLastWrite = false
    private val upgradeFinished = CountDownLatch(1)
    private var upgradeRequested = false
    private val codec = SecureCodec(keys)
    private val incoming = ArrayBlockingQueue<O.V1Frame>(16)
    private val acknowledgements = ConcurrentHashMap.newKeySet<Long>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "quickshare-heartbeat").apply { isDaemon = true }
    }
    @Volatile private var error: IOException? = null
    @Volatile private var closed = false
    private val disconnected = CountDownLatch(1)
    private val readerStopped = CountDownLatch(1)
    private val disconnectRequested = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var safeDisconnectAcknowledged = false
    private var plaintextKeepAlives = 0
    private val reader = Thread({
        try {
            while (!closed) {
                val bytes = wire.read()
                val frame = if (!encrypted) O.OfflineFrame.parseFrom(bytes) else try { O.OfflineFrame.parseFrom(codec.decrypt(bytes)) } catch (e: IOException) {
                    val plain = PlainControl.parse(bytes)
                    if (plain != null) {
                        diagnostic("RX PLAINTEXT CONTROL type=${plain.type} bytes=${bytes.size} authenticated=false" +
                            if (plain.type == O.V1Frame.FrameType.DISCONNECTION)
                                " request=${plain.disconnection.requestSafeToDisconnect} ack=${plain.disconnection.ackSafeToDisconnect}" else "")
                        if (plain.type == O.V1Frame.FrameType.DISCONNECTION)
                            throw java.io.EOFException("Peer sent an unencrypted disconnect; no authenticated receipt")
                        if (++plaintextKeepAlives > 2) throw ProtocolException("Too many plaintext keepalives")
                        if (!plain.keepAlive.ack) answerKeepAlive(plain.keepAlive.seqNum)
                        continue
                    }
                    val candidate = if (bytes.size <= 4096) runCatching { O.OfflineFrame.parseFrom(bytes) }.getOrNull() else null
                    val shape = if (candidate?.version == O.OfflineFrame.Version.V1 && candidate.hasV1())
                        " unauthenticatedType=${candidate.v1.type}" +
                            if (candidate.v1.type == O.V1Frame.FrameType.PAYLOAD_TRANSFER)
                                " packet=${candidate.v1.payloadTransfer.packetType} event=${candidate.v1.payloadTransfer.controlMessage.event}" else ""
                        else ""
                    diagnostic("RX INVALID SECURE ENVELOPE bytes=${bytes.size} error=${e.javaClass.simpleName}$shape")
                    throw e
                }
                if (frame.version != O.OfflineFrame.Version.V1 || !frame.hasV1())
                    throw ProtocolException("Unsupported offline frame")
                val v1 = frame.v1
                when (v1.type) {
                    O.V1Frame.FrameType.DISCONNECTION -> {
                        diagnostic("RX DISCONNECTION request=${v1.disconnection.requestSafeToDisconnect} ack=${v1.disconnection.ackSafeToDisconnect}")
                        if (v1.disconnection.ackSafeToDisconnect && disconnectRequested.get())
                            safeDisconnectAcknowledged = true
                        if (v1.disconnection.requestSafeToDisconnect && !v1.disconnection.ackSafeToDisconnect) send(O.V1Frame.newBuilder()
                            .setType(O.V1Frame.FrameType.DISCONNECTION)
                            .setDisconnection(O.DisconnectionFrame.newBuilder()
                                .setRequestSafeToDisconnect(true).setAckSafeToDisconnect(true)))
                        disconnected.countDown()
                        incoming.offer(v1)
                    }
                    O.V1Frame.FrameType.KEEP_ALIVE -> {
                        if (!v1.keepAlive.ack) answerKeepAlive(v1.keepAlive.seqNum)
                    }
                    O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION -> handleUpgrade(v1.bandwidthUpgradeNegotiation)
                    O.V1Frame.FrameType.PAYLOAD_TRANSFER -> {
                        val payload = v1.payloadTransfer
                        if (payload.packetType != O.PayloadTransferFrame.PacketType.DATA)
                            diagnostic("RX PAYLOAD packet=${payload.packetType} id=${payload.payloadHeader.id} hasId=${payload.payloadHeader.hasId()} event=${payload.controlMessage.event}")
                        if (payload.packetType == O.PayloadTransferFrame.PacketType.PAYLOAD_ACK) {
                            if (acknowledgements.size >= 128) throw ProtocolException("Too many acknowledgements")
                            if (!payload.hasPayloadHeader() || !payload.payloadHeader.hasId())
                                throw ProtocolException("Missing acknowledgement ID")
                            acknowledgements.add(payload.payloadHeader.id)
                        } else if (payload.packetType == O.PayloadTransferFrame.PacketType.CONTROL) {
                            if (payload.controlMessage.event == O.PayloadTransferFrame.ControlMessage.EventType.PAYLOAD_RECEIVED_ACK) {
                                if (acknowledgements.size >= 128) throw ProtocolException("Too many acknowledgements")
                                acknowledgements.add(payload.payloadHeader.id)
                            } else throw TransferRejected("Peer payload event: ${payload.controlMessage.event}, id=${payload.payloadHeader.id}, offset=${payload.controlMessage.offset}")
                        } else if (!incoming.offer(v1, 45, TimeUnit.SECONDS)) {
                            throw ProtocolException("Receive queue stalled")
                        }
                    }
                    else -> if (!incoming.offer(v1, 45, TimeUnit.SECONDS))
                        throw ProtocolException("Receive queue stalled")
                }
            }
        } catch (e: Exception) {
            if (!closed) diagnostic("READER STOP ${e.javaClass.simpleName}: ${e.message}")
            disconnected.countDown()
            if (!closed) {
                error = if (e is IOException) e else ProtocolException(e.message ?: "Invalid peer frame")
                runCatching { wire.close() }
            }
        } finally {
            upgradeFinished.countDown()
            readerStopped.countDown()
        }
    }, "quickshare-reader").apply { isDaemon = true; start() }

    init {
        timer.scheduleAtFixedRate({
            runCatching {
                heartbeat()
            }.onFailure {
                if (error == null) error = IOException("Connection lost", it)
                runCatching { wire.close() }
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    @Synchronized fun send(v1: O.V1Frame.Builder) {
        if (closed) throw TransferCancelled()
        error?.let { throw it }
        if (switching) throw ProtocolException("Writes paused during channel handoff")
        val bytes = offline(v1).toByteArray()
        wire.write(if (encrypted) codec.encrypt(bytes) else bytes)
    }
    @Synchronized private fun heartbeat() {
        if (!switching && !closed) send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.KEEP_ALIVE)
            .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(false)))
    }
    @Synchronized private fun answerKeepAlive(sequence: Int) {
        if (!switching) send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.KEEP_ALIVE)
            .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(true).setSeqNum(sequence)))
    }

    private fun upgradeFrame(event: O.BandwidthUpgradeNegotiationFrame.EventType) =
        O.BandwidthUpgradeNegotiationFrame.newBuilder().setEventType(event)
    private fun upgradeV1(frame: O.BandwidthUpgradeNegotiationFrame.Builder) = O.V1Frame.newBuilder()
        .setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION).setBandwidthUpgradeNegotiation(frame)
    private fun writeUpgrade(frame: O.BandwidthUpgradeNegotiationFrame.Builder) {
        val bytes = offline(upgradeV1(frame)).toByteArray()
        wire.write(if (encrypted) codec.encrypt(bytes) else bytes)
    }

    private fun handleUpgrade(frame: O.BandwidthUpgradeNegotiationFrame) {
        diagnostic("BWU RX event=${frame.eventType} medium=${frame.upgradePathInfo.medium}")
        val safe = synchronized(this) {
            when (frame.eventType) {
                O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL -> {
                    peerLastWrite = true
                    if (switching) writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL))
                    false
                }
                O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL -> {
                    if (!switching || pendingWire == null || !peerLastWrite)
                        throw ProtocolException("Unexpected Wi-Fi channel handoff")
                    true
                }
                O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE,
                O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE -> {
                    if (upgradeOffers) {
                        if (!upgradeEvents.offer(frame)) throw ProtocolException("Too many upgrade offers")
                    } else if (frame.eventType == O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE) {
                        writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE)
                            .setUpgradePathInfo(frame.upgradePathInfo))
                    }
                    false
                }
                O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_REQUEST -> {
                    // The inbound BLE worker is already provisioning its host. Do not reject
                    // a peer's matching request while Android is still creating the group.
                    if (!hostingAllowed && !switching) writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE)
                        .setUpgradePathInfo(frame.upgradePathInfo))
                    false
                }
                else -> {
                    if (!switching) writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE)
                        .setUpgradePathInfo(frame.upgradePathInfo))
                    false
                }
            }
        }
        if (safe) {
            val old = wire
            // This final goodbye is plaintext: it must not consume a crypto sequence number.
            runCatching { old.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
                .setDisconnection(O.DisconnectionFrame.newBuilder())).toByteArray()) }
            old.setReadTimeout(1_500)
            runCatching { old.readOrNull() }
            synchronized(this) {
                if (closed) throw TransferCancelled()
                wire = pendingWire ?: throw ProtocolException("Missing upgraded transport")
                encrypted = pendingEncrypted
                pendingWire = null
                switching = false
                upgradeOffers = false
                runCatching { old.close() }
            }
            diagnostic("BWU COMPLETE medium=WIFI_DIRECT encryption=${if (encrypted) "nearby" else "wifi-direct-wpa2"}")
            upgradeFinished.countDown()
        }
    }

    /** Only called before sharing/file writes. Normal incoming frames stay queued in order. */
    fun tryWifiDirect(endpointId: String, upgrade: WifiDirectUpgrade, waitMillis: Long = 8_000): Boolean {
        var replacement: WireConnection? = null
        var committed = false
        var offered: O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo? = null
        try {
            requestWifiDirect(upgrade.supports5Ghz)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
            var offer: O.BandwidthUpgradeNegotiationFrame? = null
            while (!closed && System.nanoTime() < deadline) {
                error?.let { throw it }
                val event = upgradeEvents.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (event.eventType == O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE) return false
                offer = event
                break
            }
            if (closed) throw TransferCancelled()
            if (offer == null) { diagnostic("BWU NO OFFER; continuing Bluetooth"); return false }
            val path = offer.upgradePathInfo
            offered = path
            diagnostic("BWU OFFER FLAGS canDisableEncryption=${path.supportsDisablingEncryption} introAck=${path.supportsClientIntroductionAck}")
            if (path.medium != O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT ||
                !path.hasWifiDirectCredentials()) throw ProtocolException("Unsupported upgrade medium")
            val credentials = path.wifiDirectCredentials
            val address = credentials.gateway.ifBlank { "0.0.0.0" }
            replacement = upgrade.connect(WifiDirectOffer(credentials.ssid, credentials.password,
                credentials.port, address, credentials.frequency))
            // This authenticated offer describes a password-protected Wi-Fi Direct group.
            // Negotiate the native link-encrypted mode explicitly; never infer it from a
            // decrypt error and never apply it to Bluetooth or shared-LAN sockets.
            val disableNearbyEncryption = path.supportsDisablingEncryption
            replacement.setReadTimeout(5_000)
            replacement.write(offline(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION)
                .setClientIntroduction(O.BandwidthUpgradeNegotiationFrame.ClientIntroduction.newBuilder()
                    .setEndpointId(endpointId).setLastEndpointId(endpointId)
                    .setSupportsDisablingEncryption(disableNearbyEncryption)))).toByteArray())
            if (path.supportsClientIntroductionAck) {
                val introAck = O.OfflineFrame.parseFrom(replacement.read())
                if (introAck.version != O.OfflineFrame.Version.V1 ||
                    introAck.v1.type != O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION ||
                    introAck.v1.bandwidthUpgradeNegotiation.eventType != O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION_ACK)
                    throw ProtocolException("Missing upgrade introduction acknowledgement")
            }
            replacement.setReadTimeout(45_000)
            handoff(replacement, keepNearbyEncryption = !disableNearbyEncryption) { committed = true }
            return true
        } catch (e: IOException) {
            if (committed || closed || error != null) throw e
            diagnostic("BWU NOT ADOPTED reason=${e.javaClass.simpleName}; continuing Bluetooth")
            offered?.let { path -> send(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE)
                .setUpgradePathInfo(path))) }
            upgrade.close()
            return false
        } finally {
            upgradeOffers = false
            if (!committed) replacement?.close()
        }
    }
    private fun handoff(replacement: WireConnection, keepNearbyEncryption: Boolean = true, commit: () -> Unit) {
        synchronized(this) {
            if (closed) throw TransferCancelled()
            error?.let { throw it }
            pendingWire = replacement
            pendingEncrypted = keepNearbyEncryption
            switching = true
            commit()
            writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.LAST_WRITE_TO_PRIOR_CHANNEL))
            if (peerLastWrite) writeUpgrade(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL))
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!upgradeFinished.await(100, TimeUnit.MILLISECONDS)) {
            if (closed) throw TransferCancelled()
            error?.let { throw it }
            if (System.nanoTime() > deadline) throw ProtocolException("Wi-Fi channel handoff timed out")
        }
        if (closed) throw TransferCancelled()
        error?.let { throw it }
        if (switching) throw ProtocolException("Wi-Fi channel handoff failed")
    }

    fun offerWifiDirect(peerEndpointId: String, upgrade: WifiDirectUpgrade): Boolean {
        var replacement: WireConnection? = null
        var committed = false
        var path: O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo? = null
        try {
            val hosted = upgrade.host()
            val offer = hosted.offer
            path = O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.newBuilder()
                .setMedium(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT)
                .setSupportsClientIntroductionAck(true).setSupportsDisablingEncryption(false)
                .setWifiDirectCredentials(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.WifiDirectCredentials.newBuilder()
                    .setSsid(offer.ssid).setPassword(offer.passphrase).setPort(offer.port)
                    .setGateway(offer.gateway).setFrequency(offer.frequency)).build()
            diagnostic("BWU OFFER medium=WIFI_DIRECT bootstrap=BLE")
            send(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE).setUpgradePathInfo(path)))
            replacement = hosted.accept()
            replacement.setReadTimeout(5_000)
            val intro = O.OfflineFrame.parseFrom(replacement.read())
            val negotiation = intro.v1.bandwidthUpgradeNegotiation
            if (intro.version != O.OfflineFrame.Version.V1 || intro.v1.type != O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION ||
                negotiation.eventType != O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION ||
                !negotiation.hasClientIntroduction() ||
                (negotiation.clientIntroduction.endpointId != peerEndpointId && negotiation.clientIntroduction.lastEndpointId != peerEndpointId))
                throw ProtocolException("Upgrade peer introduction mismatch")
            replacement.write(offline(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION_ACK))).toByteArray())
            replacement.setReadTimeout(45_000)
            handoff(replacement) { committed = true }
            return true
        } catch (e: IOException) {
            if (committed || closed || error != null) throw e
            diagnostic("BWU RECEIVE NOT ADOPTED reason=${e.javaClass.simpleName}")
            path?.let { send(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE).setUpgradePathInfo(it))) }
            upgrade.close()
            return false
        } finally {
            if (!committed) replacement?.close()
        }
    }
    @Synchronized fun requestWifiDirect(supports5Ghz: Boolean = false) {
        if (upgradeRequested) return
        upgradeRequested = true
        upgradeOffers = true
        diagnostic("BWU REQUEST medium=WIFI_DIRECT bootstrap=BLUETOOTH")
        send(upgradeV1(upgradeFrame(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_REQUEST)
            .setUpgradePathInfo(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.newBuilder()
                .setMedium(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT)
                .setUpgradePathRequest(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.UpgradePathRequest.newBuilder()
                    .addMediums(O.BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT)
                    .setMediumMetaData(O.MediumMetadata.newBuilder().setSupports5Ghz(supports5Ghz)
                        .setMediumRole(O.MediumRole.newBuilder().setSupportWifiDirectGroupClient(true)
                            .setSupportWifiDirectGroupOwner(false)))))))
    }
    fun next(deadlineNanos: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)): O.V1Frame {
        while (!closed) {
            incoming.poll(250, TimeUnit.MILLISECONDS)?.let {
                if (it.type == O.V1Frame.FrameType.DISCONNECTION) throw TransferRejected("Peer disconnected")
                return it
            }
            error?.let { throw it }
            if (System.nanoTime() > deadlineNanos) throw ProtocolException("Peer response timed out")
        }
        throw TransferCancelled()
    }
    fun chunk(file: SharedFile, type: O.PayloadTransferFrame.PayloadHeader.PayloadType,
              offset: Long, bytes: ByteArray, last: Boolean) {
        send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.PAYLOAD_TRANSFER)
            .setPayloadTransfer(O.PayloadTransferFrame.newBuilder()
                .setPacketType(O.PayloadTransferFrame.PacketType.DATA)
                .setPayloadHeader(O.PayloadTransferFrame.PayloadHeader.newBuilder()
                    .setId(file.id).setType(type).setTotalSize(file.size).apply {
                        if (type == O.PayloadTransferFrame.PayloadHeader.PayloadType.FILE)
                            setFileName(file.name)
                    })
                .setPayloadChunk(O.PayloadTransferFrame.PayloadChunk.newBuilder()
                    .setFlags(if (last) 1 else 0).setOffset(offset).setBody(bytes.bs()))))
    }
    fun ack(header: O.PayloadTransferFrame.PayloadHeader) {
        send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.PAYLOAD_TRANSFER)
            .setPayloadTransfer(O.PayloadTransferFrame.newBuilder()
                .setPacketType(O.PayloadTransferFrame.PacketType.PAYLOAD_ACK)
                // Google Nearby's PAYLOAD_ACK carries an ID, not a byte count.
                .setPayloadHeader(O.PayloadTransferFrame.PayloadHeader.newBuilder()
                    .setId(header.id).setTotalSize(-1))))
    }
    fun awaitAck(file: SharedFile, deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(45),
                 allowSessionAcknowledgement: Boolean = false) {
        diagnostic("WAIT RECEIPT id=${file.id} size=${file.size}")
        while (!closed) {
            if (acknowledgements.remove(file.id)) {
                diagnostic("RECEIPT CONFIRMED id=${file.id}")
                return
            }
            if (allowSessionAcknowledgement && safeDisconnectAcknowledged &&
                (error == null || error is java.io.EOFException)) {
                diagnostic("SESSION DRAIN CONFIRMED id=${file.id} (payload ACK not negotiated)")
                return
            }
            error?.let { throw it }
            if (System.nanoTime() > deadline) throw ProtocolException("No receipt from peer")
            Thread.sleep(20)
        }
        throw TransferCancelled()
    }
    /** Receipts have arrived; allow the peer to drain before closing its TCP stream. */
    fun disconnectSafely() {
        runCatching {
            requestSafeDisconnect()
            awaitDisconnect()
        }
    }
    fun requestSafeDisconnect() {
        if (disconnectRequested.compareAndSet(false, true)) {
            diagnostic("TX DISCONNECTION request=true")
            send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.DISCONNECTION)
                .setDisconnection(O.DisconnectionFrame.newBuilder().setRequestSafeToDisconnect(true)))
        }
    }
    fun awaitDisconnect() {
        disconnected.await(1_500, TimeUnit.MILLISECONDS)
    }
    fun finishOutgoing() {
        awaitDisconnect()
        // Consume a following error/cancel before reporting a successful safe drain.
        readerStopped.await(1_500, TimeUnit.MILLISECONDS)
        error?.let { if (it !is java.io.EOFException) throw it }
    }
    override fun close() {
        closed = true
        disconnected.countDown()
        timer.shutdownNow()
        upgradeFinished.countDown()
        runCatching { pendingWire?.close() }
        runCatching { wire.close() }
        reader.interrupt()
    }
}
