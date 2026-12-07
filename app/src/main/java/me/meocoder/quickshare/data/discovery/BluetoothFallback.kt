package me.meocoder.quickshare.data.discovery

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import me.meocoder.quickshare.protocol.BluetoothRoute
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Discovers Classic routes only when explicitly published by the peer; never guesses its MAC. */
internal class BluetoothFallback(private val context: Context, private val report: (String) -> Unit) : Closeable {
    private data class Seen(val mac: String, val time: Long)
    private val routes = ConcurrentHashMap<String, Seen>()
    private val advertisedCount = AtomicInteger()
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    @Volatile private var closed = false
    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = accept(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach(::accept) }
        override fun onScanFailed(errorCode: Int) { report("BT SCAN FAILED code=$errorCode") }
    }
    private fun permitted(permission: String) = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    @Synchronized fun start() {
        if (scanner != null || closed) return
        if (closed || !permitted(Manifest.permission.BLUETOOTH_SCAN) ||
            !permitted(Manifest.permission.BLUETOOTH_CONNECT)) {
            report("BT SCAN unavailable: missing Bluetooth scan/connect permission")
            return
        }
        try {
            val radio = adapter?.bluetoothLeScanner ?: run { report("BT SCAN unavailable: Bluetooth off"); return }
            scanner = radio
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            val extended = adapter?.isLeExtendedAdvertisingSupported == true
            if (extended) settings.setLegacy(false)
            radio.startScan(listOf(ScanFilter.Builder().setServiceUuid(SERVICE).build()),
                settings.build(), callback)
            report("BT SCAN started FEF3 extended=$extended")
        } catch (e: Exception) { report("BT SCAN FAILED ${e.javaClass.simpleName}: ${e.message}") }
    }

    private fun accept(result: ScanResult) {
        if (closed) return
        val bytes = result.scanRecord?.getServiceData(SERVICE) ?: return
        val route = BluetoothRoute.fromBle(bytes)
        if (advertisedCount.getAndIncrement() < 5) report("BT ADVERT bytes=${bytes.size} classicRoute=${route != null}")
        if (route == null) return
        if (routes.size >= 256 && !routes.containsKey(route.endpointId)) return
        val old = routes.put(route.endpointId, Seen(route.mac, android.os.SystemClock.elapsedRealtime()))
        if (old?.mac != route.mac) report("BT ROUTE endpoint=${route.endpointId} source=regular-advertisement")
    }

    fun mac(serviceName: String): String? {
        val id = BluetoothRoute.endpointId(serviceName) ?: return null
        val seen = routes[id] ?: return null
        return seen.mac.takeIf { android.os.SystemClock.elapsedRealtime() - seen.time <= 120_000 }
    }

    @SuppressLint("MissingPermission")
    fun connect(mac: String, checkActive: () -> Unit, onSocket: (Closeable) -> Unit): BluetoothSocket {
        checkActive()
        if (!permitted(Manifest.permission.BLUETOOTH_CONNECT)) throw IOException("Chưa có quyền kết nối Bluetooth")
        val radio = adapter ?: throw IOException("Máy không hỗ trợ Bluetooth")
        if (!radio.isEnabled) throw IOException("Hãy bật Bluetooth để thử đường kết nối dự phòng")
        synchronized(this) {
            runCatching { scanner?.stopScan(callback) }
            scanner = null
        }
        if (permitted(Manifest.permission.BLUETOOTH_SCAN)) runCatching { radio.cancelDiscovery() }
        val socket = radio.getRemoteDevice(mac).createInsecureRfcommSocketToServiceRecord(NEARBY_UUID)
        onSocket(socket)
        val timer = Executors.newSingleThreadScheduledExecutor()
        val connecting = AtomicBoolean(true)
        val deadline = timer.schedule({
            if (connecting.compareAndSet(true, false)) runCatching { socket.close() }
        }, 12, TimeUnit.SECONDS)
        try {
            checkActive()
            report("BT RFCOMM TRY service=$NEARBY_UUID")
            socket.connect()
            if (!connecting.compareAndSet(true, false)) throw IOException("Bluetooth connect timed out")
            checkActive()
            report("BT RFCOMM CONNECTED")
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            checkActive()
            throw IOException("Không kết nối được Bluetooth RFCOMM: ${e.message}", e)
        } finally {
            connecting.set(false)
            deadline.cancel(false)
            timer.shutdownNow()
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized override fun close() {
        closed = true
        runCatching { scanner?.stopScan(callback) }
        routes.clear()
        scanner = null
    }

    companion object {
        private val SERVICE = ParcelUuid(UUID.fromString("0000fef3-0000-1000-8000-00805f9b34fb"))
        private val NEARBY_UUID = UUID.nameUUIDFromBytes("NearbySharing".toByteArray(Charsets.UTF_8))
    }
}
