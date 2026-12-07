package me.meocoder.quickshare.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.meocoder.quickshare.data.DiagnosticLog

/** Dedicated live viewer. Large stack traces scroll independently of the sharing screen. */
@Composable
internal fun DebugLogScreen(enabled: Boolean, onDebugChange: (Boolean) -> Unit,
    exporting: Boolean, onShare: () -> Unit, onSave: () -> Unit, onClose: () -> Unit) {
    var entries by remember { mutableStateOf(emptyList<String>()) }
    var failure by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        DiagnosticLog.revision.collectLatest {
            try {
                entries = withContext(Dispatchers.IO) { DiagnosticLog.readRecent() }
                failure = null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = "Không đọc được log. Thử đóng và mở lại màn hình." }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Log Debug", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onClose) { Text("Đóng") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (enabled) "Đang ghi log" else "Đã tắt ghi log", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = onDebugChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !exporting && !clearing, onClick = onShare) { Text("Chia sẻ") }
                    TextButton(enabled = !exporting && !clearing, onClick = onSave) { Text("Lưu file") }
                    TextButton(enabled = !clearing && !exporting, onClick = {
                        clearing = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { DiagnosticLog.clear() }
                                failure = null
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failure = "Không xóa được log. Hãy thử lại." }
                            finally { clearing = false }
                        }
                    }) { Text(if (clearing) "Đang xóa…" else "Xóa log", color = MaterialTheme.colorScheme.error) }
                }
                Text("Mới nhất ở trên · 250 sự kiện gần nhất · Nhấn giữ để chọn văn bản",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                if (failure != null) Text(failure!!, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 8.dp))
                if (entries.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(if (enabled) "Chưa có log. Thử gửi hoặc nhận tệp để ghi sự kiện mới."
                        else "Bật ghi log rồi thử gửi hoặc nhận tệp.", style = MaterialTheme.typography.bodyMedium)
                } else LazyColumn(Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(entries) { entry ->
                        SelectionContainer {
                            Text(entry.trimEnd(), fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp, lineHeight = 18.sp)
                        }
                        HorizontalDivider(Modifier.padding(top = 12.dp))
                    }
                }
            }
        }
    }
}
