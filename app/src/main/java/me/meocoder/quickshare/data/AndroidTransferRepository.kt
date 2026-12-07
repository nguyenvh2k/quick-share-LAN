package me.meocoder.quickshare.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import me.meocoder.quickshare.service.TransferService

/** Holds only application context; UI never accesses service commands or file providers directly. */
class AndroidTransferRepository(context: Context) : TransferRepository {
    private val app = context.applicationContext
    private val reader = SelectedFileReader(app)
    override val state = TransferStateStore.state
    init {
        val preferences = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        TransferStateStore.update { it.copy(debugEnabled = preferences.getBoolean("debug", false),
            bleOnlyReceive = preferences.getBoolean(TransferService.BLE_ONLY_SETTING, false)) }
    }
    override fun setBleOnlyReceive(enabled: Boolean) {
        if (state.value.busy) return
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean(TransferService.BLE_ONLY_SETTING, enabled).apply()
        TransferStateStore.update { it.copy(bleOnlyReceive = enabled) }
        if (state.value.receiving || state.value.discovering) command(TransferService.RECEIVE_MODE)
    }
    override fun setDebug(enabled: Boolean) {
        DiagnosticLog.setEnabled(enabled)
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("debug", enabled).apply()
        TransferStateStore.update { it.copy(debugEnabled = enabled) }
    }
    override fun deviceName() = TransferService.deviceName(app)
    override fun rename(name: String) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("name", name.trim()).apply()
    }
    override suspend fun selectFiles(uris: List<Uri>) {
        if (state.value.busy) return
        val files = reader.read(uris)
        if (!state.value.busy) TransferStateStore.update {
            it.copy(selected = files, message = "Đã chọn ${files.size} tệp. Chọn thiết bị để gửi.")
        }
    }
    override fun clearFiles() {
        if (!state.value.busy) TransferStateStore.update { it.copy(selected = emptyList()) }
    }
    override fun start() = command(TransferService.START, foreground = true)
    override fun stop() = command(TransferService.STOP)
    override fun send(peerId: String) = command(TransferService.SEND, peerId)
    override fun cancel() = command(TransferService.CANCEL)
    override fun confirm(accepted: Boolean) = TransferService.confirm(accepted)
    override fun report(message: String) = TransferStateStore.update { it.copy(message = message) }
    private fun command(action: String, peer: String? = null, foreground: Boolean = false) {
        DiagnosticLog.event("USER", "command=$action peer=$peer")
        try {
            val intent = Intent(app, TransferService::class.java).setAction(action).putExtra(TransferService.PEER, peer)
            if (foreground) ContextCompat.startForegroundService(app, intent) else app.startService(intent)
        } catch (e: Exception) { report(e.message ?: "Không thực hiện được thao tác") }
    }
}
