package me.meocoder.quickshare.protocol

import java.security.SecureRandom
import java.util.Base64

/** Public, temporary discovery data; no device identifiers are persisted. */
object DiscoveryRecord {
    const val SERVICE_TYPE = "_FC9F5ED42C8A._tcp."
    private val random = SecureRandom()
    fun endpointId(): String = buildString {
        repeat(4) { append("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"[random.nextInt(62)]) }
    }
    fun serviceName(id: String): String {
        require(id.length == 4 && id.all { it.isLetterOrDigit() && it.code < 128 })
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            byteArrayOf(0x23) + id.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0xfc.toByte(), 0x9f.toByte(), 0x5e, 0, 0))
    }
    fun endpointInfo(name: String): ByteArray {
        val short = StringBuilder()
        // Never split a UTF-8 code point. Conservative limit for stock peers.
        for (cp in name.trim().ifEmpty { "QuickShare" }.codePoints().toArray()) {
            val next = String(Character.toChars(cp))
            if ((short.toString() + next).toByteArray(Charsets.UTF_8).size > 19) break
            short.append(next)
        }
        val bytes = short.toString().toByteArray(Charsets.UTF_8)
        return byteArrayOf(0x22) + ByteArray(16).also(random::nextBytes) +
            byteArrayOf(bytes.size.toByte()) + bytes
    }
    fun deviceName(info: ByteArray): String? {
        if (info.size < 18 || (info[0].toInt() and 0x10) != 0) return null
        val size = info[17].toInt() and 255
        if (size == 0 || size > info.size - 18) return null
        return String(info, 18, size, Charsets.UTF_8).filterNot { it.isISOControl() }.take(80)
    }
    fun txt(info: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(info)
    fun fromTxt(bytes: ByteArray): String? = runCatching {
        deviceName(Base64.getUrlDecoder().decode(bytes))
    }.getOrNull()
}
