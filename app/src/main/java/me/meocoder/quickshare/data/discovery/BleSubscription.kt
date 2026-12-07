package me.meocoder.quickshare.data.discovery

/** GATT CCCD is a two-byte little-endian bit field, independently set per peer. */
internal enum class BleSubscription(val bits: Int) {
    DISABLED(0), NOTIFY(1), INDICATE(2), BOTH(3);

    val enabled get() = this != DISABLED
    val confirm get() = bits and 2 != 0
    fun bytes() = byteArrayOf(bits.toByte(), 0)

    companion object {
        fun parse(bytes: ByteArray): BleSubscription? =
            if (bytes.size == 2 && bytes[1] == 0.toByte()) entries.firstOrNull { it.bits == bytes[0].toInt() }
            else null
    }
}
