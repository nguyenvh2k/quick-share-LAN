package me.meocoder.quickshare.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.meocoder.quickshare.MainActivity
import me.meocoder.quickshare.R
import me.meocoder.quickshare.SharingPermissions
import me.meocoder.quickshare.data.DiagnosticLog
import me.meocoder.quickshare.data.TransferStateStore
import me.meocoder.quickshare.model.TransferUi

/** Quick Settings tile: one tap turns sharing on or off without opening the app. */
class QuickShareTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { live ->
            live.launch { TransferStateStore.state.collect(::render) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val state = TransferStateStore.state.value
        when {
            // Never cancel a running transfer from the shade; show it instead.
            state.busy -> openApp(startSharing = false)
            state.receiving || state.discovering -> command(TransferService.STOP, foreground = false)
            SharingPermissions.missing(this).isNotEmpty() -> openApp(startSharing = true)
            !command(TransferService.START, foreground = true) -> openApp(startSharing = true)
        }
    }

    private fun command(action: String, foreground: Boolean): Boolean {
        DiagnosticLog.event("TILE", "command=$action")
        return try {
            val intent = Intent(this, TransferService::class.java).setAction(action)
            if (foreground) ContextCompat.startForegroundService(this, intent) else startService(intent)
            true
        } catch (e: Exception) {
            // Some ROMs refuse foreground-service starts from the shade; the activity can always start it.
            DiagnosticLog.event("TILE", "Could not run $action", e)
            false
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp(startSharing: Boolean) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_START_SHARING, startSharing)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, if (startSharing) 1 else 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(state: TransferUi) {
        val tile = qsTile ?: return
        val active = state.receiving || state.discovering
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_share_notification)
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = when {
            state.busy && state.sending -> "Đang gửi…"
            state.busy -> "Đang nhận…"
            active -> "Đang bật"
            else -> "Tắt"
        }
        tile.updateTile()
    }
}
