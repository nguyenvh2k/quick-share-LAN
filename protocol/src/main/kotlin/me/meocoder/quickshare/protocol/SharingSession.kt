package me.meocoder.quickshare.protocol

import com.google.android.gms.nearby.sharing.Protocol as P
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Independent LAN-only Nearby Share implementation. No GMS calls.
 * Blocking API: run on a worker and close() to cancel, never on the main thread.
 */
class SharingSession(private val wire: WireConnection, private val observer: TransferObserver,
                     private val incomingRequest: ByteArray? = null,
                     private val medium: Medium = Medium.WIFI_LAN,
                     private val wifiDirect: WifiDirectUpgrade? = null) : Closeable {
    enum class Medium { WIFI_LAN, BLUETOOTH, BLE }
    constructor(socket: Socket, observer: TransferObserver, incomingRequest: ByteArray? = null) :
        this(WireConnection(socket), observer, incomingRequest)
    @Volatile private var pipe: SecurePipe? = null
    @Volatile private var cancelled = false
    private var peerSafeDisconnectVersion = 0
    private val outgoingPayloadIds = mutableSetOf<Long>()
    private fun freshPayloadId(): Long {
        var id: Long
        do { id = SecureRandom().nextLong() and Long.MAX_VALUE } while (id == 0L || !outgoingPayloadIds.add(id))
        return id
    }
    private fun checkActive() { if (cancelled) throw TransferCancelled() }

    fun receive(sink: FileSink) {
        val outputs = mutableMapOf<Long, OutputStream>()
        var committed = false
        try {
            observer.stage("Đang thiết lập kết nối bảo mật…")
            val request = O.OfflineFrame.parseFrom(incomingRequest ?: wire.readOrNull() ?: throw EmptyIncomingConnection())
            if (request.version != O.OfflineFrame.Version.V1 ||
                request.v1.type != O.V1Frame.FrameType.CONNECTION_REQUEST ||
                !request.v1.hasConnectionRequest()) throw ProtocolException("Expected connection request")
            val peerName = DiscoveryRecord.deviceName(request.v1.connectionRequest.endpointInfo.toByteArray())
                ?: "Thiết bị Quick Share"
            observer.stage("Đang bắt tay bảo mật với thiết bị gửi…")
            val keys = Handshake.server(wire)
            acceptConnection()
            readConnectionResponse()
            SecurePipe(wire, keys, hostingAllowed = medium == Medium.BLE && wifiDirect != null,
                diagnostic = observer::diagnostic).use { secure ->
                pipe = secure
                if (medium == Medium.BLE && wifiDirect != null &&
                    request.v1.connectionRequest.mediumsList.contains(O.ConnectionRequestFrame.Medium.WIFI_DIRECT)) {
                    observer.stage("Đang tạo đường nhận Wi-Fi Direct…")
                    val upgraded = secure.offerWifiDirect(request.v1.connectionRequest.endpointId, wifiDirect)
                    observer.diagnostic("RECEIVE TRANSPORT ${if (upgraded) "WIFI_DIRECT" else "BLE"}")
                }
                observer.stage("Đang xác thực phiên chia sẻ…")
                pair(secure)
                observer.stage("Đang nhận danh sách tệp…")
                val intro = awaitIntroduction { nextShare(secure) }
                val metadata = intro.v1.introduction
                if (metadata.textMetadataCount > 0 || metadata.wifiCredentialsMetadataCount > 0 ||
                    metadata.appMetadataCount > 0 || metadata.streamMetadataCount > 0) {
                    respond(secure, P.ConnectionResponseFrame.Status.UNSUPPORTED_ATTACHMENT_TYPE)
                    throw TransferRejected("Bản này chỉ hỗ trợ tệp")
                }
                val files = metadata.fileMetadataList.map {
                    if (!it.hasPayloadId() || !it.hasSize()) throw ProtocolException("Incomplete file metadata")
                    SharedFile(it.payloadId, safeName(it.name), it.size, it.mimeType.take(200))
                }
                validate(files)
                val offer = Offer(peerName, keys.pin, files)
                observer.stage("Đang chờ bạn xác nhận mã…")
                val approved = observer.confirm(offer)
                checkActive()
                respond(secure, if (approved) P.ConnectionResponseFrame.Status.ACCEPT
                    else P.ConnectionResponseFrame.Status.REJECT)
                if (!approved) throw TransferRejected("Đã từ chối nhận tệp")
                observer.stage("Đang nhận tệp…")
                val expected = files.associateBy { it.id }
                val offsets = files.associate { it.id to 0L }.toMutableMap()
                val finished = mutableSetOf<Long>()
                var transferred = 0L
                observer.progress(0, offer.totalBytes)
                while (finished.size < files.size) {
                    checkActive()
                    val v1 = secure.next()
                    if (v1.type != O.V1Frame.FrameType.PAYLOAD_TRANSFER) continue
                    val packet = v1.payloadTransfer
                    if (packet.packetType != O.PayloadTransferFrame.PacketType.DATA ||
                        !packet.hasPayloadHeader() || !packet.hasPayloadChunk())
                        throw ProtocolException("Invalid payload packet")
                    val header = packet.payloadHeader
                    if (header.type == O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES) {
                        val control = nextShare(secure, v1)
                        handleReceiveControl(control)
                        continue
                    }
                    val file = expected[header.id] ?: throw ProtocolException("Unannounced file")
                    if (header.type != O.PayloadTransferFrame.PayloadHeader.PayloadType.FILE ||
                        header.totalSize != file.size || file.id in finished)
                        throw ProtocolException("Invalid file header")
                    val chunk = packet.payloadChunk
                    val offset = offsets.getValue(file.id)
                    if (chunk.offset != offset || chunk.body.size().toLong() > file.size - offset ||
                        chunk.flags and 1.inv() != 0) throw ProtocolException("Invalid file offset or size")
                    val output = outputs.getOrPut(file.id) { sink.open(file) }
                    chunk.body.writeTo(output)
                    offsets[file.id] = offset + chunk.body.size()
                    transferred += chunk.body.size()
                    observer.progress(transferred, offer.totalBytes)
                    if (chunk.flags and 1 != 0) {
                        if (offsets[file.id] != file.size) throw ProtocolException("Truncated file")
                        output.close()
                        outputs.remove(file.id)
                        finished.add(file.id)
                        // The last receipt is sent only after durable application commit.
                        if (finished.size == files.size) {
                            sink.commit()
                            committed = true
                        }
                        secure.ack(header)
                    }
                }
                observer.stage("Đã nhận và lưu ${files.size} tệp")
                secure.awaitDisconnect()
            }
        } finally {
            outputs.values.forEach { runCatching { it.close() } }
            if (!committed) sink.abort()
            close()
        }
    }

    fun send(name: String, peerName: String, files: List<OutgoingFile>) {
        validate(files.map { it.file })
        // Payload IDs are session data, not persistent file identities. Never reuse a selected
        // file's ID on the next send, and avoid negative/zero IDs in stock receiver bookkeeping.
        val prepared = files.map { outgoing ->
            OutgoingFile(outgoing.file.copy(id = freshPayloadId()), outgoing.open)
        }
        var secureEstablished = false
        val endpointId = DiscoveryRecord.endpointId()
        try {
            wire.setReadTimeout(10_000)
            observer.stage("Đang thiết lập kết nối bảo mật…")
            wire.write(offline(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.CONNECTION_REQUEST)
                .setConnectionRequest(O.ConnectionRequestFrame.newBuilder()
                    .setEndpointId(endpointId).setEndpointName(name)
                    .setEndpointInfo(DiscoveryRecord.endpointInfo(name).bs())
                    .setNonce(SecureRandom().nextInt()).addMediums(if (medium == Medium.BLUETOOTH)
                        O.ConnectionRequestFrame.Medium.BLUETOOTH else O.ConnectionRequestFrame.Medium.WIFI_LAN)
                    .apply { if (medium == Medium.BLUETOOTH && wifiDirect != null) {
                        addMediums(O.ConnectionRequestFrame.Medium.WIFI_DIRECT)
                        setMediumMetadata(O.MediumMetadata.newBuilder().setSupports5Ghz(wifiDirect.supports5Ghz)
                            .setMediumRole(O.MediumRole.newBuilder().setSupportWifiDirectGroupClient(true)
                                .setSupportWifiDirectGroupOwner(false)))
                    } }
                    .setKeepAliveIntervalMillis(5_000).setKeepAliveTimeoutMillis(45_000))).toByteArray())
            observer.stage("Đang bắt tay bảo mật với thiết bị nhận…")
            val keys = Handshake.client(wire)
            acceptConnection()
            readConnectionResponse()
            secureEstablished = true
            wire.setReadTimeout(45_000)
            SecurePipe(wire, keys, diagnostic = observer::diagnostic).use { secure ->
                pipe = secure
                if (medium == Medium.BLUETOOTH && wifiDirect != null) {
                    // Let native group setup overlap pairing, metadata and user consent.
                    secure.requestWifiDirect(wifiDirect.supports5Ghz)
                }
                observer.stage("Đang xác thực phiên chia sẻ…")
                pair(secure)
                val introduction = P.IntroductionFrame.newBuilder()
                    .setUseCase(P.IntroductionFrame.SharingUseCase.NEARBY_SHARE)
                prepared.forEach { outgoing ->
                    val file = outgoing.file
                    introduction.addFileMetadata(P.FileMetadata.newBuilder().setId(file.id)
                        .setPayloadId(file.id).setName(file.name).setSize(file.size)
                        .setMimeType(file.mime).setType(fileType(file.mime)))
                }
                observer.stage("Đang gửi danh sách tệp…")
                sendShare(secure, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.INTRODUCTION)
                    .setIntroduction(introduction))
                val offer = Offer(peerName, keys.pin, prepared.map { it.file })
                observer.stage("Đối chiếu mã trên hai thiết bị…")
                if (!observer.confirm(offer)) {
                    sendShare(secure, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.CANCEL))
                    throw TransferRejected("Đã hủy gửi tệp")
                }
                checkActive()
                observer.stage("Đang chờ thiết bị nhận đồng ý…")
                val response = nextShare(secure)
                if (response.v1.type != P.V1Frame.FrameType.RESPONSE ||
                    response.v1.connectionResponse.status != P.ConnectionResponseFrame.Status.ACCEPT)
                    throw TransferRejected("Thiết bị nhận chưa đồng ý hoặc không đủ dung lượng")
                if (medium == Medium.BLUETOOTH && wifiDirect != null) {
                    observer.stage("Đang chuyển đường truyền sang Wi-Fi Direct…")
                    val upgraded = secure.tryWifiDirect(endpointId, wifiDirect)
                    observer.diagnostic("TRANSPORT ${if (upgraded) "WIFI_DIRECT" else "BLUETOOTH"}")
                }
                observer.stage("Đang gửi tệp…")
                var sent = 0L
                observer.progress(sent, offer.totalBytes)
                val buffer = ByteArray(32 * 1024)
                for ((index, outgoing) in prepared.withIndex()) {
                    observer.stage("Đang gửi tệp ${index + 1}/${files.size}…")
                    val file = outgoing.file
                    var offset = 0L
                    outgoing.open().use { input ->
                        while (offset < file.size) {
                            checkActive()
                            val length = input.read(buffer, 0, minOf(buffer.size.toLong(), file.size - offset).toInt())
                            if (length < 0) throw ProtocolException("Source file was truncated")
                            if (length == 0) continue
                            secure.chunk(file, O.PayloadTransferFrame.PayloadHeader.PayloadType.FILE,
                                offset, buffer.copyOf(length), false)
                            offset += length
                            sent += length
                            observer.progress(sent, offer.totalBytes)
                        }
                        if (input.read() != -1) throw ProtocolException("Source file changed size")
                    }
                    secure.chunk(file, O.PayloadTransferFrame.PayloadHeader.PayloadType.FILE,
                        offset, byteArrayOf(), true)
                    observer.diagnostic("TX FILE END id=${file.id} size=${file.size} offset=$offset")
                }
                // Ask a capable peer to drain its incoming pipeline after the last file frame.
                // Keep requiring payload receipts; safe-disconnect ACK alone is not file confirmation.
                if (peerSafeDisconnectVersion >= 1) runCatching { secure.requestSafeDisconnect() }
                // Google's safe-disconnect versions 1..5 do not negotiate per-payload ACKs.
                // We advertise v1: accept its authenticated session-drain ACK after every FILE
                // terminator has been written, but never treat a plain EOF as confirmation.
                val allowSessionAck = minOf(LOCAL_SAFE_DISCONNECT_VERSION, peerSafeDisconnectVersion) in 1..5
                // Receipts can be delayed or reordered. Never block the next file on an ACK.
                // Still require every receipt before reporting a successful batch.
                observer.stage("Đang chờ xác nhận ${files.size} tệp…")
                val receiptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
                for ((index, outgoing) in prepared.withIndex()) {
                    checkActive()
                    observer.stage("Đang kiểm tra xác nhận tệp ${index + 1}/${files.size}…")
                    try { secure.awaitAck(outgoing.file, receiptDeadline, allowSessionAck) }
                    catch (e: java.io.IOException) {
                        checkActive()
                        if (e is java.io.EOFException || e is java.net.SocketTimeoutException ||
                            (e is ProtocolException && e.message == "No receipt from peer"))
                            throw TransferUnconfirmed(e)
                        throw e
                    }
                }
                secure.finishOutgoing()
                checkActive()
                observer.stage("Đã gửi ${files.size} tệp và hoàn tất xác nhận phiên")
            }
        } catch (e: java.io.IOException) {
            checkActive()
            if (!secureEstablished && (e is java.net.SocketTimeoutException ||
                e is java.io.EOFException || e is java.net.SocketException)) throw BootstrapFailure(e)
            throw e
        } finally { close() }
    }

    private fun acceptConnection() = wire.write(offline(O.V1Frame.newBuilder()
        .setType(O.V1Frame.FrameType.CONNECTION_RESPONSE)
        .setConnectionResponse(O.ConnectionResponseFrame.newBuilder().setStatus(0)
            .setResponse(O.ConnectionResponseFrame.ResponseStatus.ACCEPT)
            .setMultiplexSocketBitmask(0).setSafeToDisconnectVersion(LOCAL_SAFE_DISCONNECT_VERSION)
            .setOsInfo(O.OsInfo.newBuilder().setType(O.OsInfo.OsType.ANDROID)))).toByteArray())

    private fun readConnectionResponse() {
        val frame = O.OfflineFrame.parseFrom(wire.read())
        val response = frame.v1.connectionResponse
        if (frame.version != O.OfflineFrame.Version.V1 ||
            frame.v1.type != O.V1Frame.FrameType.CONNECTION_RESPONSE ||
            !frame.v1.hasConnectionResponse() ||
            (!response.hasStatus() && !response.hasResponse()) ||
            (response.hasStatus() && response.status != 0) ||
            (response.hasResponse() && response.response != O.ConnectionResponseFrame.ResponseStatus.ACCEPT))
            throw TransferRejected("Peer rejected connection")
        peerSafeDisconnectVersion = response.safeToDisconnectVersion
        observer.diagnostic("PEER RESPONSE safeDisconnectVersion=$peerSafeDisconnectVersion os=${response.osInfo.type}")
    }
    private fun pair(secure: SecurePipe) {
        sendShare(secure, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
            .setPairedKeyEncryption(P.PairedKeyEncryptionFrame.newBuilder()
                .setSignedData(randomBytes(72).bs()).setSecretIdHash(randomBytes(6).bs())))
        if (nextShare(secure).v1.type != P.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
            throw ProtocolException("Expected paired-key frame")
        sendShare(secure, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.PAIRED_KEY_RESULT)
            .setPairedKeyResult(P.PairedKeyResultFrame.newBuilder()
                .setStatus(P.PairedKeyResultFrame.Status.UNABLE)))
        val result = nextShare(secure)
        if (result.v1.type != P.V1Frame.FrameType.PAIRED_KEY_RESULT ||
            result.v1.pairedKeyResult.status == P.PairedKeyResultFrame.Status.FAIL)
            throw TransferRejected("Peer authentication failed")
    }
    private fun sendShare(secure: SecurePipe, v1: P.V1Frame.Builder) {
        val bytes = P.Frame.newBuilder().setVersion(P.Frame.Version.V1).setV1(v1).build().toByteArray()
        val payload = SharedFile(freshPayloadId(), "", bytes.size.toLong())
        secure.chunk(payload, O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES, 0, bytes, false)
        secure.chunk(payload, O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES, payload.size, byteArrayOf(), true)
    }
    private fun nextShare(secure: SecurePipe, first: O.V1Frame? = null): P.Frame {
        var pending = first
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        var header: O.PayloadTransferFrame.PayloadHeader? = null
        val bytes = ByteArrayOutputStream()
        while (true) {
            checkActive()
            val v1 = pending ?: secure.next(deadline)
            pending = null
            if (v1.type != O.V1Frame.FrameType.PAYLOAD_TRANSFER) continue
            val packet = v1.payloadTransfer
            val h = packet.payloadHeader
            if (packet.packetType != O.PayloadTransferFrame.PacketType.DATA ||
                !packet.hasPayloadChunk() || h.type != O.PayloadTransferFrame.PayloadHeader.PayloadType.BYTES ||
                h.totalSize !in 1..262144) throw ProtocolException("Invalid control payload")
            if (header == null) header = h
            if (header.id != h.id || header.totalSize != h.totalSize) throw ProtocolException("Interleaved control payload")
            val chunk = packet.payloadChunk
            if (chunk.offset != bytes.size().toLong() ||
                chunk.body.size() > h.totalSize - bytes.size() || chunk.flags and 1.inv() != 0)
                throw ProtocolException("Invalid control offset")
            chunk.body.writeTo(bytes)
            if (chunk.flags and 1 != 0) {
                if (bytes.size().toLong() != h.totalSize) throw ProtocolException("Incomplete control payload")
                // A rejecting peer can close immediately after its response.
                runCatching { secure.ack(h) }
                val frame = P.Frame.parseFrom(bytes.toByteArray())
                if (frame.version != P.Frame.Version.V1 || !frame.hasV1()) throw ProtocolException("Unsupported sharing version")
                if (frame.v1.type == P.V1Frame.FrameType.CANCEL) throw TransferRejected("Peer cancelled transfer")
                return frame
            }
        }
    }
    private fun respond(secure: SecurePipe, status: P.ConnectionResponseFrame.Status) =
        sendShare(secure, P.V1Frame.newBuilder().setType(P.V1Frame.FrameType.RESPONSE)
            .setConnectionResponse(P.ConnectionResponseFrame.newBuilder().setStatus(status)))

    override fun close() {
        cancelled = true
        pipe?.close()
        runCatching { wifiDirect?.close() }
        runCatching { wire.close() }
    }
    companion object {
        private const val LOCAL_SAFE_DISCONNECT_VERSION = 1
        /** Samsung can acknowledge consent with RESPONSE before sending file chunks. */
        internal fun handleReceiveControl(frame: P.Frame) {
            when (frame.v1.type) {
                P.V1Frame.FrameType.CERTIFICATE_INFO,
                P.V1Frame.FrameType.PROGRESS_UPDATE -> Unit
                P.V1Frame.FrameType.RESPONSE -> {
                    if (!frame.v1.hasConnectionResponse() ||
                        !frame.v1.connectionResponse.hasStatus())
                        throw ProtocolException("Sharing RESPONSE missing status")
                    val status = frame.v1.connectionResponse.status
                    if (status != P.ConnectionResponseFrame.Status.ACCEPT)
                        throw TransferRejected("Sender sharing RESPONSE: $status")
                }
                P.V1Frame.FrameType.CANCEL -> throw TransferRejected("Peer cancelled transfer")
                else -> throw ProtocolException("Unexpected sharing control during file receive: ${frame.v1.type}")
            }
        }

        internal fun awaitIntroduction(next: () -> P.Frame): P.Frame {
            repeat(16) {
                val frame = next()
                when (frame.v1.type) {
                    P.V1Frame.FrameType.INTRODUCTION -> {
                        if (!frame.v1.hasIntroduction()) throw ProtocolException("Introduction body missing")
                        return frame
                    }
                    P.V1Frame.FrameType.CERTIFICATE_INFO -> Unit
                    P.V1Frame.FrameType.CANCEL -> throw TransferRejected("Peer cancelled transfer before introduction")
                    else -> throw ProtocolException("Expected INTRODUCTION, received ${frame.v1.type} (type=${frame.v1.type.number})")
                }
            }
            throw ProtocolException("Too many optional frames before INTRODUCTION")
        }
        fun safeName(raw: String): String = raw.replace('\\', '/').substringAfterLast('/')
            .filterNot { it.isISOControl() || it in ":*?\"<>|" }.trim().take(120)
            .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "received-file"
        private fun validate(files: List<SharedFile>) {
            if (files.isEmpty() || files.size > 100 || files.map { it.id }.toSet().size != files.size ||
                files.any { it.size < 0 }) throw ProtocolException("Invalid file list (maximum 100 files)")
            try { files.fold(0L) { total, file -> Math.addExact(total, file.size) } }
            catch (_: ArithmeticException) { throw ProtocolException("File sizes overflow") }
        }
        private fun fileType(mime: String): P.FileMetadata.Type = when {
            mime.startsWith("image/") -> P.FileMetadata.Type.IMAGE
            mime.startsWith("video/") -> P.FileMetadata.Type.VIDEO
            mime.startsWith("audio/") -> P.FileMetadata.Type.AUDIO
            else -> P.FileMetadata.Type.DOCUMENT
        }
    }
}
