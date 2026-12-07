package me.meocoder.quickshare.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-owned diagnostics only. Disk access is serialized and never runs on the UI thread. */
internal object DiagnosticLog {
    private val writer = Executors.newSingleThreadExecutor()
    private lateinit var app: Context
    @Volatile private var enabled = false
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val directory get() = File(app.filesDir, "diagnostics").apply { mkdirs() }
    private val current get() = File(directory, "current.log")
    private val previous get() = File(directory, "previous.log")

    fun initialize(context: Context) {
        app = context.applicationContext
        enabled = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("debug", false)
        event("APP", "Process started\n${environment()}")
    }

    fun setEnabled(value: Boolean) {
        if (value) {
            enabled = true
            event("LOG", "Debug enabled\n${environment()}")
        } else {
            event("LOG", "Debug disabled")
            enabled = false
        }
    }

    fun event(source: String, message: String, error: Throwable? = null) {
        if (!enabled || !::app.isInitialized) return
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.ROOT).format(Date())
        val entry = "$time [$source] ${message.take(8000)}" +
            (error?.let { "\n${it.stackTraceToString().take(12000)}" } ?: "") + "\n"
        writer.execute { runCatching { append(entry) } }
    }

    private fun append(entry: String) {
        if (current.length() + entry.toByteArray(Charsets.UTF_8).size > 512 * 1024) {
            previous.delete()
            if (!current.renameTo(previous)) current.writeText("")
        }
        current.appendText(entry, Charsets.UTF_8)
        changes.value += 1
    }

    /** Worker-thread only; bound the viewer while retaining the full log for export. */
    fun readRecent(): List<String> = writer.submit<List<String>> {
        listOf(previous, current).filter { it.exists() }
            .joinToString("") { it.readText(Charsets.UTF_8) }
            .split(Regex("(?m)(?=^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})"))
            .filter(String::isNotBlank).takeLast(250).asReversed()
    }.get(15, TimeUnit.SECONDS)

    /** Ordered with writes so events queued before clear cannot reappear in the next export. */
    fun clear() = writer.submit {
        for (file in listOf(previous, current)) {
            if (file.exists() && !file.delete()) throw java.io.IOException("Không xóa được log")
        }
        TransferStateStore.update { it.copy(discoveryDetails = "", errorDetails = null) }
        changes.value += 1
    }.get(15, TimeUnit.SECONDS)

    /** Worker-thread only. Queued after all earlier events so the export includes the failure. */
    fun export(): File = writer.submit<File> {
        val state = TransferStateStore.state.value
        val exports = File(app.cacheDir, "diagnostic-exports").apply { mkdirs() }
        // Keep each shared file immutable, and retain a few recent exports for share targets.
        exports.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?.drop(4)?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        File(exports, "quickshare-$stamp-${UUID.randomUUID().toString().take(6)}.txt").apply {
            bufferedWriter(Charsets.UTF_8).use { output ->
                output.appendLine("QuickShare diagnostic report")
                output.appendLine("exportedAt=${Date()}")
                output.appendLine(environment())
                output.appendLine("debug=$enabled receiving=${state.receiving} discovering=${state.discovering} busy=${state.busy} sending=${state.sending}")
                output.appendLine("status=${state.message}")
                output.appendLine("\n--- Persistent events (oldest first) ---")
                for (file in listOf(previous, current)) {
                    if (file.exists()) file.bufferedReader(Charsets.UTF_8).use { it.copyTo(output) }
                }
                output.appendLine("\n--- Recent on-screen events ---")
                output.appendLine(state.discoveryDetails)
                state.errorDetails?.let { output.appendLine("\n--- Last failure ---\n$it") }
            }
        }
    }.get(15, TimeUnit.SECONDS)

    private fun environment(): String = buildString {
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        appendLine("app=$version manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} Android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} targetSdk=${app.applicationInfo.targetSdkVersion}")
        appendLine("receiveMode=" + if (app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(me.meocoder.quickshare.service.TransferService.BLE_ONLY_SETTING, false)) "BLE_ONLY" else "LAN_AND_BLE")
        if (Build.VERSION.SDK_INT >= 37 && app.applicationInfo.targetSdkVersion < 37)
            appendLine("lanPermissionMode=legacy-target; LAN access uses INTERNET implicit grant (ACCESS_LOCAL_NETWORK not declared/requested)")
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 31) addAll(listOf(Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (Build.VERSION.SDK_INT >= 37 && app.applicationInfo.targetSdkVersion >= 37)
                add("android.permission.ACCESS_LOCAL_NETWORK")
        }
        permissions.forEach { permission -> appendLine("permission=$permission granted=" +
            (app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)) }
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        appendLine("activeNetwork=${connectivity.activeNetwork}")
        runCatching {
            @Suppress("DEPRECATION")
            val networks = connectivity.allNetworks
            for (network in networks) {
                appendLine("network=$network capabilities=${connectivity.getNetworkCapabilities(network)}")
                val link = connectivity.getLinkProperties(network)
                appendLine("interface=${link?.interfaceName} addresses=${link?.linkAddresses} routes=${link?.routes}")
            }
        }.onFailure { appendLine("networkSnapshotError=${it.javaClass.simpleName}") }
    }
}
