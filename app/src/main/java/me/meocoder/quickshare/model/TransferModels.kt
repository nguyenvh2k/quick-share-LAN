package me.meocoder.quickshare.model

import android.net.Uri
import me.meocoder.quickshare.protocol.Offer
import me.meocoder.quickshare.protocol.SharedFile
import java.net.InetAddress

data class Peer(val id: String, val name: String, val host: InetAddress, val port: Int,
    val network: android.net.Network? = null,
    val addresses: List<InetAddress> = listOf(host), val bluetoothMac: String? = null)
data class SelectedFile(val uri: Uri, val file: SharedFile)
data class TransferUi(
    val receiving: Boolean = false,
    val discovering: Boolean = false,
    val peers: List<Peer> = emptyList(),
    val selected: List<SelectedFile> = emptyList(),
    val busy: Boolean = false,
    val sending: Boolean = false,
    val message: String = "Sẵn sàng chia sẻ trong cùng Wi-Fi",
    val discoveryMessage: String = "",
    val bytes: Long = 0,
    val total: Long = 0,
    val bytesPerSecond: Long = 0,
    val senderPin: String? = null,
    val debugEnabled: Boolean = false,
    val bleOnlyReceive: Boolean = false,
    val discoveryDetails: String = "",
    val errorDetails: String? = null,
    val offer: Offer? = null,
    val saved: List<Uri> = emptyList()
)
