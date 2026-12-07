package me.meocoder.quickshare.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.meocoder.quickshare.model.SelectedFile
import me.meocoder.quickshare.protocol.SharedFile
import me.meocoder.quickshare.protocol.SharingSession
import java.security.SecureRandom

class SelectedFileReader(context: Context) {
    private val contentResolver = context.applicationContext.contentResolver
    suspend fun read(uris: List<Uri>): List<SelectedFile> = withContext(Dispatchers.IO) {
                    require(uris.size in 1..100) { "Mỗi lần chọn tối đa 100 tệp" }
                    uris.distinct().map { uri ->
                        require(uri.scheme == "content") { "Hãy chọn tệp bằng ứng dụng Tệp của Android" }
                        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        var name = "file"
                        var size: Long? = null
                        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val n = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val s = cursor.getColumnIndex(OpenableColumns.SIZE)
                                if (n >= 0 && !cursor.isNull(n)) name = cursor.getString(n)
                                if (s >= 0 && !cursor.isNull(s)) size = cursor.getLong(s)
                            }
                        }
                        require(size != null && size!! >= 0) {
                            "Không đọc được dung lượng của $name. Hãy tải tệp về máy rồi chọn lại."
                        }
                        SelectedFile(uri, SharedFile(SecureRandom().nextLong(), SharingSession.safeName(name),
                            size!!, contentResolver.getType(uri) ?: "application/octet-stream"))
                    }.also { list -> list.fold(0L) { total, file -> Math.addExact(total, file.file.size) } }
    }
}
