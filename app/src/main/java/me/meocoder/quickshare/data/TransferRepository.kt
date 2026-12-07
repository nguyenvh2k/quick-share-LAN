package me.meocoder.quickshare.data

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow
import me.meocoder.quickshare.model.TransferUi

interface TransferRepository {
    val state: StateFlow<TransferUi>
    fun setDebug(enabled: Boolean) {}
    fun setBleOnlyReceive(enabled: Boolean) {}
    fun deviceName(): String
    fun rename(name: String)
    suspend fun selectFiles(uris: List<Uri>)
    fun clearFiles()
    fun start()
    fun stop()
    fun send(peerId: String)
    fun cancel()
    fun confirm(accepted: Boolean)
    fun report(message: String)
}
