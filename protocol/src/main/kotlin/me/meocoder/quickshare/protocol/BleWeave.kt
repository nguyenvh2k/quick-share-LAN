package me.meocoder.quickshare.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Nearby BLE Weave v1 packet framing. Each instance belongs to exactly one GATT connection. */
class BleWeave {
    private var received = 0
    private var sent = 0
    private var assembling: ByteArrayOutputStream? = null
    private var ready = false
    var packetSize = 20
        private set
    class Result(val reply: ByteArray? = null, val streamBytes: ByteArray? = null, val opened: Boolean = false)

    @Synchronized fun accept(packet: ByteArray, mtu: Int): Result {
        if (packet.isEmpty() || packet.size > 512) throw ProtocolException("Invalid BLE packet length")
        if (ready && packet.size > packetSize) throw ProtocolException("BLE packet exceeds negotiated size")
        val header = packet[0].toInt() and 255
        if ((header shr 4) and 7 != received) throw ProtocolException("BLE packet counter mismatch")
        received = (received + 1) and 7
        if (header and 0x80 != 0) {
            if (header and 15 != 0 || ready || packet.size !in 7..20) throw ProtocolException("Unexpected BLE control packet")
            fun u16(offset: Int) = ((packet[offset].toInt() and 255) shl 8) or (packet[offset + 1].toInt() and 255)
            if (u16(1) > 1 || u16(3) < 1 || u16(5) < 20) throw ProtocolException("Unsupported BLE transport version")
            packetSize = minOf(u16(5), (mtu - 3).coerceAtLeast(20), 512)
            ready = true
            val reply = byteArrayOf((0x81 or (sent shl 4)).toByte(), 0, 1,
                (packetSize shr 8).toByte(), packetSize.toByte())
            sent = (sent + 1) and 7
            return Result(reply = reply, opened = true)
        }
        if (!ready || header and 3 != 0) throw ProtocolException("BLE data before transport setup")
        val first = header and 8 != 0
        val last = header and 4 != 0
        if (first) {
            if (assembling != null) throw ProtocolException("Overlapping BLE message")
            assembling = ByteArrayOutputStream()
        }
        val bytes = assembling ?: throw ProtocolException("Missing first BLE fragment")
        if (bytes.size() + packet.size - 1 > WireConnection.MAX_FRAME + 7)
            throw ProtocolException("BLE message too large")
        bytes.write(packet, 1, packet.size - 1)
        if (!last) return Result()
        val message = bytes.toByteArray()
        assembling = null
        if (message.size < 3) throw ProtocolException("Missing BLE service hash")
        if (message.copyOfRange(0, 3).contentEquals(SERVICE_HASH))
            return Result(streamBytes = message.copyOfRange(3, message.size))
        if (!message.take(3).all { it == 0.toByte() } || message.size !in 5..4096)
            throw ProtocolException("Invalid BLE socket control")
        val input = com.google.protobuf.CodedInputStream.newInstance(message, 3, message.size - 3)
        var type = 0
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 8) type = input.readEnum()
            else if (!input.skipField(tag)) throw ProtocolException("Invalid BLE control field")
        }
        if (type == 2) throw java.io.EOFException("Peer closed BLE socket")
        if (type != 1) throw ProtocolException("Unsupported BLE socket control")
        return Result()
    }

    @Synchronized fun encode(streamBytes: ByteArray): List<ByteArray> {
        if (!ready || streamBytes.isEmpty() || streamBytes.size > WireConnection.MAX_FRAME + 4)
            throw ProtocolException("Invalid BLE stream write")
        val message = SERVICE_HASH + streamBytes
        return buildList {
            var offset = 0
            while (offset < message.size) {
                val count = minOf(packetSize - 1, message.size - offset)
                val header = (sent shl 4) or (if (offset == 0) 8 else 0) or
                    (if (offset + count == message.size) 4 else 0)
                add(byteArrayOf(header.toByte()) + message.copyOfRange(offset, offset + count))
                sent = (sent + 1) and 7
                offset += count
            }
        }
    }

    companion object {
        private val SERVICE_HASH = byteArrayOf(0xfc.toByte(), 0x9f.toByte(), 0x5e)
        fun advertisement(endpointId: String, name: String): ByteArray {
            require(endpointId.length == 4 && endpointId.all { it.code in 33..126 })
            val info = DiscoveryRecord.endpointInfo(name)
            val body = byteArrayOf(0x23) + SERVICE_HASH + endpointId.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(info.size.toByte()) + info + ByteArray(8)
            return ByteArrayOutputStream().apply {
                write(0x48); write(SERVICE_HASH)
                DataOutputStream(this).writeInt(body.size)
                write(body); write(randomBytes(2))
            }.toByteArray()
        }
    }
}
