package me.meocoder.quickshare.data.storage

import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.discovery.*
import me.meocoder.quickshare.data.storage.*
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import me.meocoder.quickshare.protocol.FileSink
import me.meocoder.quickshare.protocol.SharedFile
import me.meocoder.quickshare.protocol.SharingSession
import java.io.File
import java.io.OutputStream
import java.util.UUID

/** Pending MediaStore rows are invisible until the complete transfer is validated. */
class DownloadsSink(private val context: Context) : FileSink {
    private val resolver = context.contentResolver
    private val rows = mutableListOf<Uri>()
    private val legacy = mutableListOf<Pair<File, File>>()
    val saved: List<Uri> get() = rows.toList() + legacy.map { Uri.fromFile(it.second) }

    override fun open(file: SharedFile): OutputStream {
        val name = SharingSession.safeName(file.name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, file.mime.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Không tạo được tệp tải xuống")
            rows.add(uri)
            return resolver.openOutputStream(uri, "w") ?: error("Không mở được tệp tải xuống")
        }
        // Android 9 uses app-specific Downloads, avoiding broad storage permissions.
        val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "QuickShare")
            .apply { check(mkdirs() || isDirectory) }
        val unique = UUID.randomUUID().toString().take(8)
        val target = File(directory, "$unique-$name")
        val pending = File(directory, ".$unique.part")
        legacy.add(pending to target)
        return pending.outputStream()
    }
    override fun commit() {
        if (Build.VERSION.SDK_INT >= 29) {
            rows.forEach { uri ->
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }, null, null) == 1) { "Không thể hoàn tất tệp tải xuống" }
            }
        } else {
            legacy.forEach { (pending, target) -> check(pending.renameTo(target)) }
            MediaScannerConnection.scanFile(context, legacy.map { it.second.absolutePath }.toTypedArray(), null, null)
        }
    }
    override fun abort() {
        rows.forEach { runCatching { resolver.delete(it, null, null) } }
        legacy.forEach { (pending, target) -> pending.delete(); target.delete() }
    }
    companion object {
        private const val RELATIVE = "Download/QuickShare/"
        /** Scoped storage exposes our pending rows without broad file access. */
        fun recover(context: Context) {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                resolver.query(collection, arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.IS_PENDING}=1 AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                    arrayOf(RELATIVE), null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        resolver.delete(android.content.ContentUris.withAppendedId(collection, cursor.getLong(0)), null, null)
                    }
                }
            } else {
                File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "QuickShare")
                    .listFiles()?.filter { it.name.startsWith(".") && it.name.endsWith(".part") }
                    ?.forEach { it.delete() }
            }
        }
    }
}
