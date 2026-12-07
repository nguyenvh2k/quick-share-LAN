package me.meocoder.quickshare.protocol

import java.util.Base64
import java.util.Locale

/** Public routing metadata; a BLE advertiser address alone is NOT a Classic Bluetooth address. */
object BluetoothRoute {
    data class Advertisement(val endpointId: String, val mac: String)

    fun fromTxt(value: ByteArray?): String? {
        if (value == null || value.isEmpty() || value.size > 128) return null
        if (value.size == 6) return mac(value)
        val text = value.toString(Charsets.US_ASCII).trim()
        if (Regex("[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}").matches(text))
            return mac(text.split(':').map { it.toInt(16).toByte() }.toByteArray())
        if (Regex("[0-9a-fA-F]{12}").matches(text))
            return mac(text.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        for (decoder in listOf(Base64.getUrlDecoder(), Base64.getDecoder())) {
            val decoded = runCatching { decoder.decode(text) }.getOrNull() ?: continue
            if (decoded.size == 6) return mac(decoded)
            // Stock TXT b can be base64 of the 17-byte ASCII colon-separated address (23 chars).
            val decodedText = decoded.toString(Charsets.US_ASCII)
            if (Regex("[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}").matches(decodedText))
                return mac(decodedText.split(':').map { it.toInt(16).toByte() }.toByteArray())
        }
        return null
    }

    fun endpointId(serviceName: String): String? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(serviceName)
        if (bytes.size != 10 || bytes[0] != 0x23.toByte() ||
            !bytes.copyOfRange(5, 8).contentEquals(byteArrayOf(0xfc.toByte(), 0x9f.toByte(), 0x5e))) return null
        String(bytes, 1, 4, Charsets.US_ASCII).takeIf { it.all { c -> c.code in 33..126 } }
    }.getOrNull()

    /** Nearby Connections regular body: version/PCP, service hash, endpoint, info, Classic MAC. */
    fun fromBle(bytes: ByteArray): Advertisement? {
        // BLE v2 fast/regular envelope. Its final device token is outside the body length.
        val body = if (bytes.size >= 2 && (bytes[0].toInt() and 0xff) in listOf(0x48, 0x4a)) {
            val length = bytes[1].toInt() and 0xff
            if (length > bytes.size - 2) return null
            bytes.copyOfRange(2, 2 + length)
        } else bytes
        if (body.size < 15 || body[0] != 0x23.toByte() ||
            !body.copyOfRange(1, 4).contentEquals(byteArrayOf(0xfc.toByte(), 0x9f.toByte(), 0x5e))) return null
        val id = String(body, 4, 4, Charsets.US_ASCII)
        if (!id.all { it.code in 33..126 }) return null
        val infoLength = body[8].toInt() and 0xff
        val offset = 9 + infoLength
        if (infoLength < 17 || offset + 6 > body.size) return null
        return Advertisement(id, mac(body.copyOfRange(offset, offset + 6)) ?: return null)
    }

    private fun mac(bytes: ByteArray): String? {
        if (bytes.size != 6 || bytes.all { it == 0.toByte() } || bytes.all { it == 0xff.toByte() }) return null
        val value = bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
        return value.takeUnless { it == "02:00:00:00:00:00" }
    }
}
