package me.meocoder.quickshare.data.discovery

import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.discovery.*
import me.meocoder.quickshare.data.storage.*
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.security.SecureRandom
import java.util.UUID

/** Only a discovery wake-up signal. File data still travels over the shared LAN. */
class BleWakeSignal(private val context: Context) : Closeable {
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null

    @SuppressLint("MissingPermission")
    fun start(report: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            report("Chưa có quyền Bluetooth; một số máy Quick Share có thể chưa xuất hiện.")
            return
        }
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val radio = adapter?.bluetoothLeAdvertiser
            if (radio == null) {
                report("Bluetooth chưa sẵn sàng; hãy bật Bluetooth trên hai máy nếu không tìm thấy.")
                return
            }
            advertiser = radio
            val signal = byteArrayOf(0xfc.toByte(), 0x12, 0x8e.toByte(), 0x01, 0x42) +
                ByteArray(9) + ByteArray(10).also(SecureRandom()::nextBytes)
            val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceData(
                ParcelUuid(UUID.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")), signal).build()
            val cb = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                    report("BLE FE2C đã bật; truyền tệp vẫn dùng LAN.")
                }
                override fun onStartFailure(errorCode: Int) {
                    report("Không phát được tín hiệu Bluetooth ($errorCode). LAN vẫn đang hoạt động.")
                }
            }
            callback = cb
            radio.startAdvertising(AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                .setConnectable(false).build(), data, cb)
        } catch (_: Exception) { report("Không bật được tín hiệu Bluetooth; hãy thử mở màn hình nhận ở máy kia.") }
    }
    @SuppressLint("MissingPermission")
    override fun close() {
        callback?.let { cb -> runCatching { advertiser?.stopAdvertising(cb) } }
        callback = null
        advertiser = null
    }
}
