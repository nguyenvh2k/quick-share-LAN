package me.meocoder.quickshare.data.discovery

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import me.meocoder.quickshare.protocol.BleWeave
import me.meocoder.quickshare.protocol.ProtocolException
import me.meocoder.quickshare.protocol.WireConnection
import java.io.*
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Connectable Nearby BLE receiver. Protocol/file work never executes on GATT callbacks. */
@SuppressLint("MissingPermission")
internal class BleReceiver(private val context: Context, endpointId: String, name: String,
    private val report: (String) -> Unit, private val onStream: (WireConnection) -> Unit) : Closeable {
    private val advertisement = BleWeave.advertisement(endpointId, name)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter = manager?.adapter
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private val closed = AtomicBoolean()
    private val control = Executors.newSingleThreadExecutor { task -> Thread(task, "quickshare-ble-control").apply { isDaemon = true } }
    private val peers = mutableMapOf<BluetoothDevice, Peer>()
    private val fromPeripheral = BluetoothGattCharacteristic(FROM, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
        addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
    }
    private inner class Peer(val device: BluetoothDevice) : Closeable {
        val weave = BleWeave()
        @Volatile var mtu = 23
        @Volatile var subscribed = false
        var started = false
        val chunks = ArrayBlockingQueue<ByteArray>(4)
        val stopped = AtomicBoolean()
        val sendLock = Any()
        @Volatile var notification: CompletableFuture<Int>? = null
        private var buffered = byteArrayOf()
        private var position = 0
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }
            override fun read(destination: ByteArray, offset: Int, length: Int): Int {
                if (offset < 0 || length < 0 || offset > destination.size - length) throw IndexOutOfBoundsException()
                if (length == 0) return 0
                while (position == buffered.size) {
                    val next = chunks.poll(250, TimeUnit.MILLISECONDS)
                    if (next != null) { buffered = next; position = 0 }
                    else if (stopped.get()) return -1
                }
                val count = minOf(length, buffered.size - position)
                buffered.copyInto(destination, offset, position, position + count)
                position += count
                return count
            }
        }
        val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            override fun write(value: Int) {
                if (pending.size() >= WireConnection.MAX_FRAME + 4) throw ProtocolException("BLE write too large")
                pending.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length < 0 || pending.size().toLong() + length > WireConnection.MAX_FRAME + 4)
                    throw ProtocolException("BLE write too large")
                pending.write(bytes, offset, length)
            }
            override fun flush() {
                if (pending.size() == 0) return
                synchronized(sendLock) {
                    for (packet in weave.encode(pending.toByteArray())) notify(packet)
                    pending.reset()
                }
            }
        }
        fun notify(packet: ByteArray) {
            if (closed.get() || stopped.get() || !subscribed) throw IOException("BLE notifications unavailable")
            val result = CompletableFuture<Int>()
            notification = result
            val gatt = server ?: throw IOException("BLE receiver closed")
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                gatt.notifyCharacteristicChanged(device, fromPeripheral, false, packet) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                fromPeripheral.value = packet
                @Suppress("DEPRECATION")
                gatt.notifyCharacteristicChanged(device, fromPeripheral, false)
            }
            val status = try { if (accepted) result.get(5, TimeUnit.SECONDS) else BluetoothGatt.GATT_FAILURE }
                catch (_: Exception) { throw IOException("BLE notification timed out or disconnected") }
            if (status != BluetoothGatt.GATT_SUCCESS)
                throw IOException("BLE notification failed")
            notification = null
        }
        override fun close() {
            if (!stopped.compareAndSet(false, true)) return
            notification?.complete(BluetoothGatt.GATT_FAILURE)
            runCatching { server?.cancelConnection(device) }
        }
    }
    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS && !closed.get()) startAdvertising()
            else report("BLE RX service rejected status=$status")
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            synchronized(peers) {
                if (newState == BluetoothProfile.STATE_CONNECTED && !closed.get()) {
                    if (peers.size >= 4) { server?.cancelConnection(device); return }
                    peers.put(device, Peer(device))?.close()
                    report("BLE RX GATT CONNECTED status=$status")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    peers.remove(device)?.close()
                    report("BLE RX GATT DISCONNECTED status=$status")
                }
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            synchronized(peers) { peers[device]?.mtu = mtu.coerceIn(23, 517) }
        }
        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid != SLOT || offset !in 0..advertisement.size) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                advertisement.copyOfRange(offset, minOf(advertisement.size, offset + 512)))
        }
        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val enabled = synchronized(peers) { peers[device]?.subscribed == true }
            server?.sendResponse(device, requestId, if (offset == 0) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_INVALID_OFFSET,
                offset, if (enabled) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val valid = descriptor.uuid == CCCD && !preparedWrite && offset == 0 &&
                (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) || value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE))
            if (valid) synchronized(peers) { peers[device]?.subscribed = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
            if (responseNeeded) server?.sendResponse(device, requestId,
                if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, null)
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val peer = synchronized(peers) { peers[device] }
            var accepted = false
            try {
                if (peer == null || characteristic.uuid != TO || preparedWrite || offset != 0 || peer.stopped.get())
                    throw ProtocolException("Unexpected GATT write")
                val result = peer.weave.accept(value.copyOf(), peer.mtu)
                result.streamBytes?.let {
                    if (it.isNotEmpty() && !peer.chunks.offer(it)) throw ProtocolException("BLE input queue full")
                }
                if (result.opened) {
                    if (!peer.subscribed) throw ProtocolException("Missing BLE notification subscription")
                    report("BLE RX WEAVE OPEN packetSize=${peer.weave.packetSize}")
                    control.execute {
                        try {
                            synchronized(peer.sendLock) { peer.notify(result.reply!!) }
                            if (!peer.started && !peer.stopped.get()) {
                                peer.started = true
                                onStream(WireConnection(peer.input, peer.output, { peer.close() }))
                            }
                        } catch (e: Exception) {
                            report("BLE RX OPEN FAILED ${e.javaClass.simpleName}")
                            peer.close()
                        }
                    }
                }
                accepted = true
            } catch (e: Exception) {
                report("BLE RX PACKET FAILED ${e.javaClass.simpleName}: ${e.message}")
                peer?.close()
            }
            if (responseNeeded) server?.sendResponse(device, requestId,
                if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, null)
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(peers) { peers[device]?.notification?.complete(status) }
        }
    }
    private val advertisingCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            if (closed.get()) runCatching { advertiser?.stopAdvertisingSet(this) }
            else report("BLE RX ADVERTISE FEF3 status=$status")
        }
    }
    fun start() {
        if (Build.VERSION.SDK_INT < 26 || adapter?.isLeExtendedAdvertisingSupported != true) {
            report("BLE RX unavailable: extended advertising unsupported")
            return
        }
        try {
            val gatt = manager?.openGattServer(context, callback) ?: throw IOException("GATT server unavailable")
            server = gatt
            val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(SLOT, BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ))
                addCharacteristic(BluetoothGattCharacteristic(TO, BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE))
                addCharacteristic(fromPeripheral)
            }
            if (!gatt.addService(service)) throw IOException("GATT service rejected")
        } catch (e: Exception) { report("BLE RX START FAILED ${e.javaClass.simpleName}"); close() }
    }
    private fun startAdvertising() {
        try {
            val radio = adapter?.bluetoothLeAdvertiser ?: throw IOException("BLE advertiser unavailable")
            advertiser = radio
            radio.startAdvertisingSet(AdvertisingSetParameters.Builder().setLegacyMode(false)
                .setConnectable(true).setScannable(false).setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).addServiceData(ParcelUuid(SERVICE), advertisement)
                    .setIncludeDeviceName(false).build(), null, null, null, advertisingCallback)
        } catch (e: Exception) { report("BLE RX ADVERTISE FAILED ${e.javaClass.simpleName}") }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { advertiser?.stopAdvertisingSet(advertisingCallback) }
        synchronized(peers) { peers.values.toList().forEach { it.close() }; peers.clear() }
        runCatching { server?.close() }
        server = null
        control.shutdownNow()
    }
    companion object {
        private val SERVICE = UUID.fromString("0000fef3-0000-1000-8000-00805f9b34fb")
        private val SLOT = UUID.fromString("00000000-0000-3000-8000-000000000000")
        private val TO = UUID.fromString("00000100-0004-1000-8000-001a11000101")
        private val FROM = UUID.fromString("00000100-0004-1000-8000-001a11000102")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
