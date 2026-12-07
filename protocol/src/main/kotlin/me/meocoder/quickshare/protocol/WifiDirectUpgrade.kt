package me.meocoder.quickshare.protocol

import java.io.Closeable

/** Credentials arrive only inside the existing authenticated encrypted channel. Never log them. */
class WifiDirectOffer(val ssid: String, val passphrase: String, val port: Int,
    val gateway: String, val frequency: Int) {
    init {
        if (!ssid.startsWith("DIRECT-") || ssid.toByteArray(Charsets.UTF_8).size !in 9..32 ||
            passphrase.length !in 8..63 || passphrase.any { it.code !in 32..126 } ||
            port !in 1..65535 || frequency < -1) throw ProtocolException("Invalid Wi-Fi Direct offer")
        // Only literal IPv4 is accepted; do not resolve arbitrary hostnames from a peer.
        val parts = gateway.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 ||
            it.any { c -> c !in '0'..'9' } || it.toIntOrNull() !in 0..255 })
            throw ProtocolException("Invalid Wi-Fi Direct gateway")
    }
}

/** Android networking is injected, keeping crypto/framing independent of Android. */
interface WifiDirectUpgrade : Closeable {
    val supports5Ghz: Boolean get() = false
    fun connect(offer: WifiDirectOffer): WireConnection
    fun host(): WifiDirectHost = throw java.io.IOException("Wi-Fi Direct hosting unavailable")
}
class WifiDirectHost(val offer: WifiDirectOffer, val accept: () -> WireConnection)
