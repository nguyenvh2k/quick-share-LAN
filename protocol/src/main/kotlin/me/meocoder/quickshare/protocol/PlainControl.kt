package me.meocoder.quickshare.protocol

import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O

/** Narrow compatibility for teardown/keepalive races, never for payloads or receipts. */
internal object PlainControl {
    fun parse(bytes: ByteArray): O.V1Frame? {
        if (bytes.size !in 4..64) return null
        val frame = runCatching { O.OfflineFrame.parseFrom(bytes) }.getOrNull() ?: return null
        if (frame.version != O.OfflineFrame.Version.V1 || !frame.hasV1()) return null
        val v1 = frame.v1
        val clean = O.V1Frame.newBuilder().setType(v1.type)
        when (v1.type) {
            O.V1Frame.FrameType.DISCONNECTION -> {
                if (!v1.hasDisconnection()) return null
                val value = v1.disconnection
                clean.setDisconnection(O.DisconnectionFrame.newBuilder().apply {
                    if (value.hasRequestSafeToDisconnect()) setRequestSafeToDisconnect(value.requestSafeToDisconnect)
                    if (value.hasAckSafeToDisconnect()) setAckSafeToDisconnect(value.ackSafeToDisconnect)
                })
            }
            O.V1Frame.FrameType.KEEP_ALIVE -> {
                if (!v1.hasKeepAlive()) return null
                val value = v1.keepAlive
                clean.setKeepAlive(O.KeepAliveFrame.newBuilder().apply {
                    if (value.hasAck()) setAck(value.ack)
                    if (value.hasSeqNum()) setSeqNum(value.seqNum)
                })
            }
            else -> return null
        }
        // Reject extra fields, mixed frame types, duplicated/noncanonical encodings.
        return clean.build().takeIf { offline(clean).toByteArray().contentEquals(bytes) }
    }
}
