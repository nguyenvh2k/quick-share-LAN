package me.meocoder.quickshare

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.meocoder.quickshare.data.AndroidTransferRepository
import me.meocoder.quickshare.ui.home.*
import me.meocoder.quickshare.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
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
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            MyApplicationTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val name by viewModel.name.collectAsStateWithLifecycle()
                var editingName by remember { mutableStateOf(false) }
                var settingsOpen by remember { mutableStateOf(false) }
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
                        onSettings = { settingsOpen = true })
                }
                if (settingsOpen) AlertDialog(
                    onDismissRequest = { settingsOpen = false },
                    title = { Text("Cài đặt") },
                    text = {
                        Column {
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text("Debug · Chi tiết lỗi", Modifier.weight(1f))
                                Switch(checked = state.debugEnabled, onCheckedChange = viewModel::setDebug)
                            }
                            Text("Hiện bước giao thức và chi tiết ngoại lệ để chẩn đoán lỗi.",
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                            }) { Text("Quyền ứng dụng & pin") }
                        }
                    },
                    confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text("Đóng") } }
                )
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
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) viewModel.start() else permissions.launch(needed.toTypedArray())
    }
}
