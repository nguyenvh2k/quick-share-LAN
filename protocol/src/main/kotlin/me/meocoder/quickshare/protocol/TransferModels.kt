package me.meocoder.quickshare.protocol

import java.io.InputStream
import java.io.OutputStream

data class SharedFile(val id: Long, val name: String, val size: Long,
    val mime: String = "application/octet-stream")
data class OutgoingFile(val file: SharedFile, val open: () -> InputStream)
data class Offer(val peerName: String, val pin: String, val files: List<SharedFile>) {
    val totalBytes: Long get() = files.fold(0L) { total, file -> Math.addExact(total, file.size) }
}

/** Keep files private/pending until commit, remove them on abort (including process recovery). */
interface FileSink {
    fun open(file: SharedFile): OutputStream
    fun commit()
    fun abort()
}
interface TransferObserver {
    fun stage(message: String) {}
    fun diagnostic(message: String) {}
    fun confirm(offer: Offer): Boolean
    fun progress(bytes: Long, total: Long) {}
}
class TransferRejected(message: String) : java.io.IOException(message)
class TransferCancelled : java.io.IOException("Transfer cancelled")
class BootstrapFailure(cause: Throwable) : java.io.IOException("Thiết bị nhận chưa phản hồi bước thiết lập kết nối", cause)
class TransferUnconfirmed(cause: Throwable) : java.io.IOException(
    "Đã gửi toàn bộ dữ liệu nhưng chưa nhận xác nhận cuối. Hãy kiểm tra tệp trên thiết bị nhận trước khi gửi lại.", cause)
