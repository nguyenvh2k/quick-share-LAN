package me.meocoder.quickshare.service

import me.meocoder.quickshare.R
import me.meocoder.quickshare.MainActivity
import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.TransferStateStore
import me.meocoder.quickshare.data.discovery.*
import me.meocoder.quickshare.data.storage.*
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import me.meocoder.quickshare.protocol.EmptyIncomingConnection
import me.meocoder.quickshare.protocol.DiscoveryRecord
import me.meocoder.quickshare.protocol.Offer
import me.meocoder.quickshare.protocol.OutgoingFile
import me.meocoder.quickshare.protocol.SharingSession
import me.meocoder.quickshare.protocol.TransferCancelled
import me.meocoder.quickshare.protocol.TransferObserver
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TransferService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val guard = Any()
    private var server: ServerSocket? = null
    private var discovery: LanDiscovery? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var ble: BleWakeSignal? = null
    @Volatile private var destroyed = false
    @Volatile private var operation: Operation? = null
    @Volatile private var consent: Consent? = null
    private var lastNotification = 0L
    private var wifiNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private class Operation {
        @Volatile var cancelled = false
        @Volatile var socket: Socket? = null
        @Volatile var session: SharingSession? = null
        fun cancel() {
            cancelled = true
            session?.close()
            runCatching { socket?.close() }
        }
    }
    private class Consent {
        val latch = CountDownLatch(1)
        @Volatile var accepted = false
    }
    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Chia sẻ trong Wi-Fi", NotificationManager.IMPORTANCE_LOW))
        val initial = notification("Đang khởi động chia sẻ…")
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIFICATION, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION, initial)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> startLan()
            SEND -> sendTo(intent.getStringExtra(PEER) ?: "")
            CANCEL -> cancelTransfer()
            STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun startLan() {
        if (server != null) return
        try {
            val network = requireWifi()
            wifiNetwork = network
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(lost: Network) {
                    if (!destroyed && lost == wifiNetwork) {
                        TransferStateStore.update { it.copy(message = "Wi-Fi đã ngắt. Kết nối lại rồi bật chia sẻ.") }
                        stopSelf()
                    }
                }
            }
            networkCallback = callback
            connectivity.registerNetworkCallback(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
            DownloadsSink.recover(this)
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            multicast = wifi.createMulticastLock("quickshare-discovery").apply {
                setReferenceCounted(false); acquire()
            }
            val listener = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
            server = listener
            val lan = LanDiscovery(this)
            discovery = lan
            lan.advertise(listener.localPort, DiscoveryRecord.endpointId(), deviceName(this),
                ready = {
                    TransferStateStore.update { it.copy(receiving = true, message = "Đang hiển thị trong cùng Wi-Fi") }
                    notifyStatus("Sẵn sàng nhận tệp")
                    lan.scan()
                    ble = BleWakeSignal(this).also { signal ->
                        signal.start { hint ->
                            if (!destroyed) TransferStateStore.update { it.copy(discoveryMessage = hint) }
                        }
                    }
                },
                failed = { message ->
                    TransferStateStore.update { it.copy(message = message) }
                    stopSelf()
                })
            Thread({
                try {
                    while (!destroyed && !listener.isClosed) {
                        val socket = listener.accept()
                        val wifiAddresses = connectivity.getLinkProperties(network)?.linkAddresses
                            ?.map { it.address }.orEmpty()
                        if (socket.localAddress !in wifiAddresses) {
                            socket.close()
                            continue
                        }
                        val op = reserve()
                        if (op == null) socket.close()
                        else {
                            op.socket = socket
                            runTransfer(op, sending = false) { observer ->
                                val sink = DownloadsSink(this)
                                val session = SharingSession(socket, observer)
                                op.session = session
                                if (op.cancelled) { session.close(); throw TransferCancelled() }
                                session.receive(sink)
                                TransferStateStore.update { it.copy(saved = sink.saved) }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!destroyed && !listener.isClosed) {
                        TransferStateStore.update { it.copy(message = "Bộ nhận đã dừng: ${e.message}") }
                        stopSelf()
                    }
                }
            }, "quickshare-listener").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            TransferStateStore.update { it.copy(message = e.message ?: "Không bật được chia sẻ") }
            stopSelf()
        }
    }
    private fun requireWifi(): android.net.Network {
        val manager = getSystemService(ConnectivityManager::class.java)
        return manager.allNetworks.firstOrNull {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: error("Hãy kết nối Wi-Fi trước khi bật chia sẻ")
    }
    private fun reserve(): Operation? = synchronized(guard) {
        if (destroyed || operation != null) null else Operation().also { operation = it }
    }
    private fun sendTo(id: String) {
        val state = TransferStateStore.state.value
        val peer = state.peers.firstOrNull { it.id == id } ?: return
        val files = state.selected.toList()
        if (files.isEmpty()) return
        val op = reserve() ?: return
        runTransfer(op, sending = true) { observer ->
            observer.stage("Đang cập nhật địa chỉ thiết bị nhận…")
            val currentPeer = discovery?.refresh(peer.id) ?: error("Hãy bật lại chia sẻ")
            if (op.cancelled) throw TransferCancelled()
            val network = currentPeer.network ?: requireWifi()
            val socket = network.socketFactory.createSocket()
            op.socket = socket
            if (op.cancelled) { socket.close(); throw TransferCancelled() }
            observer.stage("Đang kết nối tới thiết bị nhận…")
            try {
                socket.connect(InetSocketAddress(currentPeer.host, currentPeer.port), 10_000)
            } catch (e: java.net.ConnectException) {
                throw java.io.IOException("Thiết bị nhận từ chối kết nối. Hãy mở Quick Share trên máy nhận, bật hiển thị với mọi người rồi thử lại.", e)
            }
            val session = SharingSession(socket, observer)
            op.session = session
            if (op.cancelled) { session.close(); throw TransferCancelled() }
            session.send(deviceName(this), currentPeer.name, files.map { selected ->
                OutgoingFile(selected.file) {
                    contentResolver.openInputStream(selected.uri) ?: error("Không mở được ${selected.file.name}")
                }
            })
        }
    }
    private fun runTransfer(op: Operation, sending: Boolean, action: (TransferObserver) -> Unit) {
        val previous = TransferStateStore.state.value
        TransferStateStore.update { it.copy(busy = true, sending = sending, bytes = 0, total = 0, bytesPerSecond = 0,
            offer = null, senderPin = null, errorDetails = null, saved = emptyList(), message = "Đang kết nối…") }
        worker.execute {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quickshare:transfer")
            try {
                wake.acquire(TimeUnit.HOURS.toMillis(2))
                if (op.cancelled) throw TransferCancelled()
                action(object : TransferObserver {
                    private var sampleTime = android.os.SystemClock.elapsedRealtime()
                    private var sampleBytes = 0L
                    private var speed = 0L
                    override fun stage(message: String) {
                        TransferStateStore.update { it.copy(message = message) }
                        notifyStatus(message)
                    }
                    override fun confirm(offer: Offer): Boolean {
                        if (sending) {
                            TransferStateStore.update { it.copy(senderPin = offer.pin, total = offer.totalBytes) }
                            return !op.cancelled
                        }
                        val pending = Consent()
                        consent = pending
                        TransferStateStore.update { it.copy(offer = offer, total = offer.totalBytes) }
                        notifyStatus("Mở ứng dụng để đối chiếu mã ${offer.pin}")
                        return try {
                            pending.latch.await(90, TimeUnit.SECONDS) && pending.accepted && !op.cancelled
                        } finally {
                            consent = null
                            TransferStateStore.update { it.copy(offer = null) }
                        }
                    }
                    override fun progress(bytes: Long, total: Long) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (bytes == 0L) {
                            sampleTime = now
                            sampleBytes = 0
                            speed = 0
                        } else if (now - sampleTime >= 500) {
                            speed = ((bytes - sampleBytes).coerceAtLeast(0).toDouble() * 1000 / (now - sampleTime)).toLong()
                            sampleTime = now
                            sampleBytes = bytes
                        }
                        TransferStateStore.update { it.copy(bytes = bytes, total = total, bytesPerSecond = speed) }
                        if (now - lastNotification > 500) {
                            lastNotification = now
                            notifyStatus(if (sending) "Đang gửi tệp…" else "Đang nhận tệp…")
                        }
                    }
                })
            } catch (e: EmptyIncomingConnection) {
                // A TCP discovery probe is not a file transfer. Preserve the last real result.
                TransferStateStore.update { it.copy(message = previous.message, saved = previous.saved,
                    bytes = previous.bytes, total = previous.total, sending = previous.sending) }
            } catch (e: Exception) {
                TransferStateStore.update { it.copy(
                    errorDetails = "Bước: ${it.message}\n" + e.stackTraceToString().take(8000),
                    message = if (op.cancelled || e is InterruptedException) "Đã hủy truyền tệp"
                        else "Không thể hoàn tất truyền tệp. Thử lại hoặc bật Debug trong Cài đặt để xem chi tiết."
                ) }
            } finally {
                op.cancel()
                if (wake.isHeld) wake.release()
                synchronized(guard) { if (operation === op) operation = null }
                TransferStateStore.update { it.copy(busy = false, offer = null, senderPin = null, bytesPerSecond = 0) }
                if (!destroyed) notifyStatus(TransferStateStore.state.value.message)
            }
        }
    }
    private fun answer(accepted: Boolean) {
        consent?.let { it.accepted = accepted; it.latch.countDown() }
    }
    private fun cancelTransfer() {
        operation?.cancel()
        answer(false)
    }
    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, TransferService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 2,
            Intent(this, TransferService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val state = TransferStateStore.state.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_share_notification)
            .setContentTitle("QuickShare LAN").setContentText(message).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, if (state.busy) "Hủy truyền" else "Dừng chia sẻ", if (state.busy) cancel else stop)
            .apply {
                if (state.busy && state.total > 0) setProgress(100,
                    (state.bytes.toDouble() / state.total * 100).toInt().coerceIn(0, 100), false)
            }.build()
    }
    private fun notifyStatus(message: String) {
        if (!destroyed) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(message))
    }
    override fun onDestroy() {
        destroyed = true
        cancelTransfer()
        runCatching { server?.close() }
        discovery?.close()
        ble?.close()
        multicast?.let { if (it.isHeld) it.release() }
        worker.shutdownNow()
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        if (instance === this) instance = null
        TransferStateStore.update { it.copy(receiving = false, discovering = false, peers = emptyList()) }
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "lan-transfer"
        private const val NOTIFICATION = 1
        const val START = "me.meocoder.quickshare.START"
        const val SEND = "me.meocoder.quickshare.SEND"
        const val STOP = "me.meocoder.quickshare.STOP"
        const val CANCEL = "me.meocoder.quickshare.CANCEL"
        const val PEER = "peer"
        @Volatile private var instance: TransferService? = null
        fun confirm(accepted: Boolean) { instance?.answer(accepted) }
        fun deviceName(context: Context): String = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("name", null)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }
}
