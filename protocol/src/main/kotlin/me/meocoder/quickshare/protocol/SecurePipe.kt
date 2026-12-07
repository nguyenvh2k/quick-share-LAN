package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun offline(v1: O.V1Frame.Builder): O.OfflineFrame =
    O.OfflineFrame.newBuilder().setVersion(O.OfflineFrame.Version.V1).setV1(v1).build()

internal class SecurePipe(private val wire: WireConnection, keys: SessionKeys) : Closeable {
    private val codec = SecureCodec(keys)
    private val incoming = ArrayBlockingQueue<O.V1Frame>(16)
    private val acknowledgements = ConcurrentHashMap.newKeySet<Long>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "quickshare-heartbeat").apply { isDaemon = true }
    }
    @Volatile private var error: IOException? = null
    @Volatile private var closed = false
    private val reader = Thread({
        try {
            while (!closed) {
                val frame = O.OfflineFrame.parseFrom(codec.decrypt(wire.read()))
                if (frame.version != O.OfflineFrame.Version.V1 || !frame.hasV1())
                    throw ProtocolException("Unsupported offline frame")
                val v1 = frame.v1
                when (v1.type) {
                    O.V1Frame.FrameType.KEEP_ALIVE -> {
                        if (!v1.keepAlive.ack) send(O.V1Frame.newBuilder()
                            .setType(O.V1Frame.FrameType.KEEP_ALIVE)
                            .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(true)
                                .setSeqNum(v1.keepAlive.seqNum)))
                    }
                    O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION -> send(O.V1Frame.newBuilder()
                        .setType(O.V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
                        .setBandwidthUpgradeNegotiation(O.BandwidthUpgradeNegotiationFrame.newBuilder()
                            .setEventType(O.BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_FAILURE)))
                    O.V1Frame.FrameType.PAYLOAD_TRANSFER -> {
                        val payload = v1.payloadTransfer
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
            if (!closed) {
                error = if (e is IOException) e else ProtocolException(e.message ?: "Invalid peer frame")
                runCatching { wire.close() }
            }
        }
    }, "quickshare-reader").apply { isDaemon = true; start() }

    init {
        timer.scheduleAtFixedRate({
            runCatching {
                send(O.V1Frame.newBuilder().setType(O.V1Frame.FrameType.KEEP_ALIVE)
                    .setKeepAlive(O.KeepAliveFrame.newBuilder().setAck(false)))
            }.onFailure {
                error = IOException("Connection lost", it)
                runCatching { wire.close() }
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    @Synchronized fun send(v1: O.V1Frame.Builder) {
        if (closed) throw TransferCancelled()
        error?.let { throw it }
        wire.write(codec.encrypt(offline(v1).toByteArray()))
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
    fun awaitAck(file: SharedFile, deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)) {
        while (!closed) {
            if (acknowledgements.remove(file.id)) return
            error?.let { throw it }
            if (System.nanoTime() > deadline) throw ProtocolException("No receipt from peer")
            Thread.sleep(20)
        }
        throw TransferCancelled()
    }
    override fun close() {
        closed = true
        timer.shutdownNow()
        runCatching { wire.close() }
        reader.interrupt()
    }
}
