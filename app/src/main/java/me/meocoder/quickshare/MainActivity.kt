package me.meocoder.quickshare

import android.content.Intent
import android.content.ClipData
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.meocoder.quickshare.data.AndroidTransferRepository
import me.meocoder.quickshare.data.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.meocoder.quickshare.ui.home.*
import me.meocoder.quickshare.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
    private var exportingLogs by mutableStateOf(false)
    private val saveLog = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) exportLogs(uri)
    }
    private val viewModel by lazy {
        ViewModelProvider(this, HomeViewModel.Factory(AndroidTransferRepository(applicationContext)))[HomeViewModel::class.java]
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) viewModel.selectFiles(uris)
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.start()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleShare(intent)
            handleTileStart(intent)
        }
        setContent {
            MyApplicationTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val name by viewModel.name.collectAsStateWithLifecycle()
                var editingName by remember { mutableStateOf(false) }
                var settingsOpen by remember { mutableStateOf(false) }
                var logsOpen by remember { mutableStateOf(false) }
                Surface(color = MaterialTheme.colorScheme.background) {
                    QuickShareScreen(state, name,
                        onToggle = {
                            if (state.receiving || state.discovering) viewModel.stop()
                            else requestSharingPermissions()
                        },
                        onChoose = { picker.launch(arrayOf("*/*")) },
                        onClear = { viewModel.clearFiles() },
                        onSend = { peer -> viewModel.send(peer.id) },
                        onCancel = { viewModel.cancel() },
                        onEditName = { editingName = true },
                        onDownloads = {
                            runCatching { startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                                .onFailure { viewModel.report("Mở ứng dụng Tệp → Download/QuickShare để xem tệp") }
                        },
                        onSettings = { settingsOpen = true }, onLogs = { logsOpen = true })
                }
                if (settingsOpen) AlertDialog(
                    onDismissRequest = { settingsOpen = false },
                    title = { Text("Cài đặt") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text("Debug · Chi tiết lỗi", Modifier.weight(1f))
                                Switch(checked = state.debugEnabled, onCheckedChange = viewModel::setDebug)
                            }
                            Text("Hiện bước giao thức và chi tiết ngoại lệ để chẩn đoán lỗi.",
                                style = MaterialTheme.typography.bodySmall)
                            Text("Bật Debug trước khi thử gửi/nhận. Log được lưu cả khi đóng app; không cần USB debugging.",
                                style = MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text("Thử nhận từ tablet qua BLE", Modifier.weight(1f))
                                Switch(checked = state.bleOnlyReceive, enabled = !state.busy,
                                    onCheckedChange = viewModel::setBleOnlyReceive)
                            }
                            Text("Hiện tên bắt đầu bằng BLE để chọn đúng bộ nhận Bluetooth. " +
                                "Chế độ này tạm ẩn quảng bá nhận qua LAN; tắt để máy tính tìm lại như trước.",
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { settingsOpen = false; logsOpen = true }) { Text("Xem log Debug") }
                            TextButton(enabled = !exportingLogs, onClick = { exportLogs() }) {
                                Text(if (exportingLogs) "Đang xuất log…" else "Chia sẻ file log")
                            }
                            TextButton(enabled = !exportingLogs, onClick = {
                                saveLog.launch("quickshare-log.txt")
                            }) { Text("Lưu file log…") }
                            TextButton(onClick = {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                            }) { Text("Quyền ứng dụng & pin") }
                            if (Build.VERSION.SDK_INT >= 33) TextButton(onClick = { requestQuickSettingsTile() }) {
                                Text("Thêm nút vào bảng thao tác nhanh")
                            }
                            Text("Hoặc kéo thanh thông báo xuống, bấm biểu tượng bút chì và kéo ô QuickShare vào.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text("Đóng") } }
                )
                if (logsOpen) DebugLogScreen(
                    enabled = state.debugEnabled, onDebugChange = viewModel::setDebug,
                    exporting = exportingLogs, onShare = { exportLogs() },
                    onSave = { saveLog.launch("quickshare-log.txt") }, onClose = { logsOpen = false })
                state.offer?.let { offer ->
                    AlertDialog(onDismissRequest = {}, title = {
                        Text(if (state.sending) "Xác nhận thiết bị nhận" else "Có tệp gửi đến")
                    }, text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(offer.peerName, fontWeight = FontWeight.SemiBold)
                            Text("Đối chiếu mã này trên cả hai thiết bị trước khi đồng ý.")
                            Text(offer.pin, style = MaterialTheme.typography.displayMedium,
                                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text("${offer.files.size} tệp · ${formatSize(offer.totalBytes)}")
                            offer.files.take(4).forEach { Text(it.name, maxLines = 2) }
                            if (offer.files.size > 4) Text("Và ${offer.files.size - 4} tệp khác")
                            Text("Yêu cầu tự hết hạn sau 90 giây.", style = MaterialTheme.typography.bodySmall)
                        }
                    }, confirmButton = {
                        Button(onClick = { viewModel.confirm(true) }) {
                            Text(if (state.sending) "Mã khớp, gửi" else "Mã khớp, nhận")
                        }
                    }, dismissButton = {
                        TextButton(onClick = { viewModel.confirm(false) }) { Text("Từ chối") }
                    })
                }
                if (editingName) {
                    var draft by remember { mutableStateOf(name) }
                    AlertDialog(onDismissRequest = { editingName = false },
                        title = { Text("Tên thiết bị") },
                        text = { Column {
                            OutlinedTextField(value = draft, onValueChange = { draft = it.take(40) },
                                singleLine = true, label = { Text("Hiển thị với thiết bị gần đây") })
                            Text("Tên mới có hiệu lực khi bật lại chia sẻ.", style = MaterialTheme.typography.bodySmall)
                        } },
                        confirmButton = {
                            TextButton(enabled = draft.isNotBlank(), onClick = {
                                viewModel.rename(draft)
                                editingName = false
                            }) { Text("Lưu") }
                        }, dismissButton = { TextButton(onClick = { editingName = false }) { Text("Hủy") } })
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleTileStart(intent)
    }
    /** The Quick Settings tile opens the app when it cannot start sharing itself (permissions, ROM limits). */
    private fun handleTileStart(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_START_SHARING, false)) return
        intent.removeExtra(EXTRA_START_SHARING)
        val state = viewModel.uiState.value
        if (!state.receiving && !state.discovering) requestSharingPermissions()
    }
    @androidx.annotation.RequiresApi(33)
    private fun requestQuickSettingsTile() {
        val manager = getSystemService(android.app.StatusBarManager::class.java) ?: return
        manager.requestAddTileService(
            android.content.ComponentName(this, me.meocoder.quickshare.service.QuickShareTileService::class.java),
            getString(R.string.tile_label),
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_share_notification),
            mainExecutor) { result ->
            val message = when (result) {
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Đã thêm nút QuickShare"
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Nút QuickShare đã có sẵn"
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                else -> "Máy không hỗ trợ thêm tự động. Hãy thêm thủ công từ bảng thao tác nhanh."
            }
            if (message != null) android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    private fun exportLogs(destination: Uri? = null) {
        if (exportingLogs) return
        exportingLogs = true
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val exported = DiagnosticLog.export()
                    if (destination != null) {
                        val output = contentResolver.openOutputStream(destination, "wt")
                            ?: error("Không mở được nơi lưu log")
                        output.use { sink -> exported.inputStream().use { it.copyTo(sink) } }
                    }
                    exported
                }
                if (destination == null) {
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.diagnostics", file)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("QuickShare log", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "Chia sẻ log QuickShare"))
                } else android.widget.Toast.makeText(this@MainActivity, "Đã lưu file log", android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticLog.event("EXPORT", "Could not export log", e)
                android.widget.Toast.makeText(this@MainActivity, "Không xuất được log: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            } finally {
                exportingLogs = false
            }
        }
    }
    @Suppress("DEPRECATION")
    private fun handleShare(intent: Intent) {
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.toList().orEmpty()
            else -> return
        }
        if (uris.isEmpty()) viewModel.report("Bản LAN hiện hỗ trợ chia sẻ tệp. Hãy chọn tệp đính kèm.")
        else viewModel.selectFiles(uris)
    }
    private fun requestSharingPermissions() {
        val needed = SharingPermissions.missing(this)
        if (needed.isEmpty()) viewModel.start() else permissions.launch(needed.toTypedArray())
    }
    companion object {
        const val EXTRA_START_SHARING = "me.meocoder.quickshare.START_SHARING"
    }
}
