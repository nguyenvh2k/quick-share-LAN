package me.meocoder.quickshare.ui.home

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

import me.meocoder.quickshare.R
import me.meocoder.quickshare.model.*

private enum class HomeTab(val label: String) { SEND("Gửi"), RECEIVE("Nhận") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickShareScreen(state: TransferUi, name: String, onToggle: () -> Unit,
    onChoose: () -> Unit, onClear: () -> Unit, onSend: (Peer) -> Unit, onCancel: () -> Unit,
    onEditName: () -> Unit, onDownloads: () -> Unit, onSettings: () -> Unit, onLogs: () -> Unit) {
    val active = state.receiving || state.discovering
    var tab by rememberSaveable { mutableStateOf(HomeTab.SEND) }
    // Follow what the user is doing: shared files open Send, an incoming transfer opens Receive.
    LaunchedEffect(state.selected.isNotEmpty()) { if (state.selected.isNotEmpty()) tab = HomeTab.SEND }
    LaunchedEffect(state.busy, state.sending) {
        if (state.busy) tab = if (state.sending) HomeTab.SEND else HomeTab.RECEIVE
    }
    LazyColumn(modifier = Modifier.fillMaxSize().safeDrawingPadding(),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Image(painterResource(R.drawable.ic_share_brand), contentDescription = null,
                    modifier = Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("QuickShare", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    Text("Chia sẻ tệp", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = onSettings) { Text("Cài đặt") }
            }
        }
        item {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Chia sẻ nhanh", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(if (active) "Đang bật · tìm và nhận trong cùng Wi-Fi" else "Đang tắt",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = active, onCheckedChange = { onToggle() }, enabled = !state.busy)
                }
            }
        }
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                HomeTab.entries.forEachIndexed { index, entry ->
                    SegmentedButton(selected = tab == entry, onClick = { tab = entry },
                        shape = SegmentedButtonDefaults.itemShape(index, HomeTab.entries.size)) {
                        Text(entry.label)
                    }
                }
            }
        }
        if (state.busy || state.message.isNotBlank()) item { StatusCard(state, onCancel, onLogs) }
        when (tab) {
            HomeTab.SEND -> sendTab(state, active, onChoose, onClear, onSend)
            HomeTab.RECEIVE -> receiveTab(state, active, name, onEditName, onDownloads)
        }
    }
}

@Composable
private fun StatusCard(state: TransferUi, onCancel: () -> Unit, onLogs: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(state.message, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (state.busy && state.sending && state.senderPin != null)
                Text("Mã đối chiếu: ${state.senderPin} · Chờ máy nhận đồng ý",
                    style = MaterialTheme.typography.bodyMedium)
            if (state.busy) {
                if (state.total > 0) {
                    LinearProgressIndicator(progress = {
                        (state.bytes.toDouble() / state.total).toFloat().coerceIn(0f, 1f)
                    }, modifier = Modifier.fillMaxWidth())
                    Text("${formatSize(state.bytes)} / ${formatSize(state.total)}",
                        style = MaterialTheme.typography.labelMedium)
                    Text(if (state.bytesPerSecond > 0) "${formatSize(state.bytesPerSecond)}/s" else "Đang tính tốc độ…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onCancel) { Text("Hủy truyền") }
            }
            if (state.debugEnabled) TextButton(onClick = onLogs) { Text("Xem log Debug") }
        }
    }
}

private fun LazyListScope.sendTab(state: TransferUi, active: Boolean, onChoose: () -> Unit,
    onClear: () -> Unit, onSend: (Peer) -> Unit) {
    item {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text("Tệp đã chọn", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(if (state.selected.isEmpty()) "Chọn tệp để bắt đầu"
                    else "${state.selected.size} tệp · ${formatSize(state.selected.sumOf { it.file.size })}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FilledTonalButton(onClick = onChoose, enabled = !state.busy) {
                Text(if (state.selected.isEmpty()) "Chọn tệp" else "Đổi tệp")
            }
        }
    }
    items(state.selected.take(5), key = { it.file.id }) { selected ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Text("↑", Modifier.padding(horizontal = 14.dp, vertical = 8.dp), fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(selected.file.name, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                Text(formatSize(selected.file.size), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (state.selected.isNotEmpty()) item {
        TextButton(onClick = onClear, enabled = !state.busy) {
            Text(if (state.selected.size > 5) "Và ${state.selected.size - 5} tệp khác · Bỏ chọn tất cả" else "Bỏ chọn tất cả")
        }
    }
    item {
        HorizontalDivider()
        Spacer(Modifier.height(18.dp))
        Text("Thiết bị gần đây", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(if (active) state.discoveryMessage else "Bật chia sẻ nhanh để tìm thiết bị.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state.peers.isEmpty()) item {
        OutlinedCard(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (active) "Chưa tìm thấy thiết bị" else "Chia sẻ đang tắt", fontWeight = FontWeight.Medium)
                Text("Kết nối cùng Wi-Fi và mở Quick Share trên thiết bị kia.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    items(state.peers, key = Peer::id) { peer ->
        OutlinedCard(shape = RoundedCornerShape(16.dp)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(peer.name, fontWeight = FontWeight.SemiBold)
                    Text(if (state.selected.isEmpty()) "Chọn tệp trước khi gửi" else "Sẵn sàng kết nối",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Button(onClick = { onSend(peer) }, enabled = state.selected.isNotEmpty() && !state.busy) { Text("Gửi") }
            }
        }
    }
}

private fun LazyListScope.receiveTab(state: TransferUi, active: Boolean, name: String,
    onEditName: () -> Unit, onDownloads: () -> Unit) {
    item {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Thiết bị khác thấy bạn là", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (state.bleOnlyReceive) "BLE $name" else name, Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onEditName, enabled = !state.busy) { Text("Đổi tên") }
                }
                Text(if (active) "Sẵn sàng nhận tệp" else "Bật chia sẻ nhanh để thiết bị khác thấy bạn.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    item {
        OutlinedCard(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Cách nhận tệp", fontWeight = FontWeight.Medium)
                Text("1. Hai máy cùng Wi-Fi và đã bật Bluetooth.", style = MaterialTheme.typography.bodySmall)
                Text("2. Trên máy gửi, mở Quick Share và chọn tên của bạn.", style = MaterialTheme.typography.bodySmall)
                Text("3. Đối chiếu mã trên hai màn hình rồi bấm nhận.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (state.saved.isNotEmpty()) item {
        Card(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Đã nhận ${state.saved.size} tệp", fontWeight = FontWeight.Medium)
                Text(if (Build.VERSION.SDK_INT >= 29) "Đã lưu vào Download/QuickShare"
                    else "Đã lưu vào thư mục Downloads riêng của ứng dụng",
                    style = MaterialTheme.typography.bodySmall)
                if (Build.VERSION.SDK_INT >= 29) TextButton(onClick = onDownloads) { Text("Mở tệp tải xuống") }
            }
        }
    }
}

internal fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val unit = when {
        bytes >= 1024L * 1024 * 1024 -> "GB" to 1024.0 * 1024 * 1024
        bytes >= 1024L * 1024 -> "MB" to 1024.0 * 1024
        else -> "KB" to 1024.0
    }
    return String.format(Locale.getDefault(), "%.1f %s", bytes / unit.second, unit.first)
}
