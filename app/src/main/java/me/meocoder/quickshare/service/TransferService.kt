package me.meocoder.quickshare.service

import me.meocoder.quickshare.R
import me.meocoder.quickshare.MainActivity
import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.TransferStateStore
import me.meocoder.quickshare.data.PeerConnector
import me.meocoder.quickshare.data.DiagnosticLog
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
import me.meocoder.quickshare.protocol.TransferUnconfirmed
import me.meocoder.quickshare.protocol.BootstrapFailure
import me.meocoder.quickshare.protocol.TransferObserver
import me.meocoder.quickshare.protocol.WireConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.Collections
import java.io.Closeable
import java.io.IOException

class TransferService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val incoming = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(4))
    private val pendingSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val pendingBle = Collections.synchronizedSet(mutableSetOf<WireConnection>())
    private val guard = Any()
    private var server: ServerSocket? = null
    private var discovery: LanDiscovery? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var ble: BleWakeSignal? = null
    private var bluetoothFallback: BluetoothFallback? = null
    private var bleReceiver: BleReceiver? = null
    @Volatile private var destroyed = false
    @Volatile private var operation: Operation? = null
    @Volatile private var consent: Consent? = null
    private var lastNotification = 0L
    private var wifiNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** Classic MACs of peers whose advertised LAN port dropped TCP; go straight to Bluetooth. */
    private val lanBlocked = Collections.synchronizedSet(mutableSetOf<String>())

    private class Operation {
        @Volatile var cancelled = false
        @Volatile var socket: Socket? = null
        @Volatile var session: SharingSession? = null
        @Volatile var transport: Closeable? = null
        @Volatile var upgrading = false
        fun cancel() {
            cancelled = true
            session?.close()
            runCatching { socket?.close() }
            runCatching { transport?.close() }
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
        DiagnosticLog.event("SERVICE", "command=${intent?.action}")
        when (intent?.action) {
            START -> startLan()
            SEND -> sendTo(intent.getStringExtra(PEER) ?: "")
            CANCEL -> cancelTransfer()
            STOP -> stopSelf()
            RECEIVE_MODE -> configureReceiveMode()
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
                    trace("NETWORK LOST $lost selected=$wifiNetwork")
                    if (!destroyed && lost == wifiNetwork && operation?.upgrading != true) {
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
            trace("LISTEN port=${listener.localPort} hosts=${connectivity.getLinkProperties(network)?.linkAddresses?.joinToString { it.address.hostAddress.orEmpty() }} network=$network")
            val lan = LanDiscovery(this, network)
            discovery = lan
            val endpointId = DiscoveryRecord.endpointId()
            val bleOnly = getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(BLE_ONLY_SETTING, false)
            fun ready() {
                    if (destroyed) return
                    TransferStateStore.update { it.copy(receiving = true, bleOnlyReceive = bleOnly,
                        message = if (bleOnly) "Đang nhận thử qua Bluetooth: BLE ${deviceName(this)}" else "Đang hiển thị trong cùng Wi-Fi") }
                    notifyStatus("Sẵn sàng nhận tệp")
                    lan.scan()
                    bluetoothFallback = BluetoothFallback(this, ::trace).also { it.start() }
                    val advertisedName = if (bleOnly) "BLE ${deviceName(this)}" else deviceName(this)
                    trace("RECEIVE MODE ${if (bleOnly) "BLE_ONLY" else "LAN_AND_BLE"} name=$advertisedName")
                    bleReceiver = BleReceiver(this, endpointId, advertisedName, ::trace, ::prepareBle).also { it.start() }
                    ble = BleWakeSignal(this).also { signal ->
                        signal.start { hint ->
                            trace("BLE $hint")
                            if (!destroyed) TransferStateStore.update { it.copy(discoveryMessage = hint) }
                        }
                    }
                }
            if (bleOnly) ready() else lan.advertise(listener.localPort, endpointId, deviceName(this),
                ready = ::ready,
                failed = { message ->
                    trace("ADVERTISE FAILED $message")
                    TransferStateStore.update { it.copy(message = message) }
                    stopSelf()
                })
            Thread({
                try {
                    while (!destroyed && !listener.isClosed) {
                        val socket = listener.accept()
                        trace("TCP ACCEPT remote=${socket.remoteSocketAddress} local=${socket.localSocketAddress}")
                        val wifiAddresses = connectivity.getLinkProperties(network)?.linkAddresses
                            ?.map { it.address }.orEmpty()
                        if (socket.localAddress !in wifiAddresses) {
                            trace("TCP REJECT wrong network local=${socket.localAddress}")
                            socket.close()
                            continue
                        }
                        pendingSockets.add(socket)
                        try {
                            incoming.execute { prepareIncoming(socket) }
                        } catch (_: RejectedExecutionException) {
                            trace("TCP REJECT pending connection limit")
                            pendingSockets.remove(socket)
                            socket.close()
                        }
                    }
                } catch (e: Exception) {
                    if (!destroyed && !listener.isClosed) {
                        DiagnosticLog.event("LISTENER", "Accept loop failed", e)
                        TransferStateStore.update { it.copy(message = "Bộ nhận đã dừng: ${e.message}") }
                        stopSelf()
                    }
                }
            }, "quickshare-listener").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            DiagnosticLog.event("SERVICE", "Could not start LAN receiver", e)
            TransferStateStore.update { it.copy(message = e.message ?: "Không bật được chia sẻ") }
            stopSelf()
        }
    }
    private fun configureReceiveMode() {
        val lan = discovery ?: return
        val listener = server ?: return
        if (operation != null || destroyed) return
        val bleOnly = getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(BLE_ONLY_SETTING, false)
        lan.stopAdvertising()
        bleReceiver?.close()
        val endpoint = DiscoveryRecord.endpointId()
        val name = if (bleOnly) "BLE ${deviceName(this)}" else deviceName(this)
        fun ready() {
            if (destroyed) return
            trace("RECEIVE MODE ${if (bleOnly) "BLE_ONLY" else "LAN_AND_BLE"} name=$name")
            bleReceiver = BleReceiver(this, endpoint, name, ::trace, ::prepareBle).also { it.start() }
            TransferStateStore.update { it.copy(bleOnlyReceive = bleOnly,
                message = if (bleOnly) "Chọn $name trên tablet để thử nhận" else "Đang hiển thị trong cùng Wi-Fi") }
        }
        if (bleOnly) ready() else lan.advertise(listener.localPort, endpoint, deviceName(this), ::ready) { failure ->
            trace("ADVERTISE FAILED $failure")
            TransferStateStore.update { it.copy(message = failure) }
        }
    }
    private fun prepareIncoming(socket: Socket) {
        var handedOff = false
        var reserved: Operation? = null
        try {
            if (destroyed) return
            val request = WireConnection.readIncomingRequest(socket)
            if (request == null) {
                trace("TCP PROBE closed without request")
                return
            }
            trace("TCP REQUEST remote=${socket.remoteSocketAddress}")
            val op = reserve()
            if (op == null) {
                trace("TCP REJECT receiver busy")
                return
            }
            reserved = op
            op.socket = socket
            // Keep shutdown and handoff ordered so no accepted socket escapes cleanup.
            if (destroyed || op.cancelled) {
                op.cancel()
                synchronized(guard) { if (operation === op) operation = null }
                return
            }
            runTransfer(op, sending = false) { observer ->
                val sink = DownloadsSink(this)
                val session = SharingSession(socket, observer, request)
                op.session = session
                if (op.cancelled) { session.close(); throw TransferCancelled() }
                session.receive(sink)
                TransferStateStore.update { it.copy(saved = sink.saved) }
            }
            handedOff = true
        } catch (e: Exception) {
            if (!destroyed) trace("TCP PRECHECK ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            pendingSockets.remove(socket)
            if (!handedOff) {
                runCatching { socket.close() }
                reserved?.let { op ->
                    op.cancel()
                    synchronized(guard) {
                        if (operation === op) {
                            operation = null
                            TransferStateStore.update { it.copy(busy = false) }
                        }
                    }
                }
            }
        }
    }

    private fun prepareBle(wire: WireConnection) {
        if (destroyed) { wire.close(); return }
        pendingBle.add(wire)
        try {
            incoming.execute {
                var handedOff = false
                var reserved: Operation? = null
                try {
                    if (destroyed) return@execute
                    wire.setReadTimeout(5_000)
                    val request = wire.read()
                    WireConnection.validateIncomingRequest(request)
                    trace("BLE RX CONNECTION_REQUEST")
                    val op = reserve() ?: throw IOException("Receiver busy")
                    reserved = op
                    op.transport = wire
                    if (destroyed || op.cancelled) throw TransferCancelled()
                    wire.setReadTimeout(45_000)
                    runTransfer(op, sending = false) { observer ->
                        val sink = DownloadsSink(this)
                        val direct = WifiDirectClient(this, {
                            if (op.cancelled || destroyed) throw TransferCancelled()
                        }) { event ->
                            if (event.startsWith("BWU P2P HOST requested")) op.upgrading = true
                            trace(event)
                        }
                        val upgrade = direct.takeIf { it.available }
                        if (upgrade == null) direct.close()
                        val session = SharingSession(wire, observer, request, SharingSession.Medium.BLE, upgrade)
                        op.session = session
                        if (op.cancelled) { session.close(); throw TransferCancelled() }
                        session.receive(sink)
                        TransferStateStore.update { it.copy(saved = sink.saved) }
                    }
                    handedOff = true
                } catch (e: Exception) {
                    if (!destroyed) trace("BLE RX PRECHECK ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    pendingBle.remove(wire)
                    if (!handedOff) {
                        wire.close()
                        reserved?.let { op ->
                            op.cancel()
                            synchronized(guard) { if (operation === op) operation = null }
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingBle.remove(wire)
            wire.close()
        }
    }

    private fun trace(event: String) {
        DiagnosticLog.event("SERVICE", event)
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        TransferStateStore.update { it.copy(discoveryDetails =
            (it.discoveryDetails.lines().filter(String::isNotBlank).takeLast(59) + "$time $event").joinToString("\n")) }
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
        // A fresh sender pulse per operation lets stock receivers react after the previous session.
        ble?.close()
        ble = BleWakeSignal(this).also { signal -> signal.start { hint -> trace("BLE SEND $hint") } }
        runTransfer(op, sending = true) { observer ->
            var currentPeer = peer
            var usingBluetooth = false
            fun openBluetoothSession(lanFailure: IOException): SharingSession {
                if (op.cancelled || destroyed) throw TransferCancelled()
                val mac = currentPeer.bluetoothMac ?: bluetoothFallback?.mac(peer.id)
                if (mac == null) {
                    trace("BT FALLBACK SKIPPED: no usable Classic MAC from TXT b / BLE")
                    throw lanFailure
                }
                observer.stage("Đang thử thiết lập phiên qua Bluetooth…")
                try {
                    val bluetooth = bluetoothFallback ?: throw IOException("Bluetooth chưa sẵn sàng")
                    val connected = bluetooth.connect(mac,
                        checkActive = { if (op.cancelled || destroyed) throw TransferCancelled() },
                        onSocket = { op.transport = it })
                    op.transport = connected
                    val wire = WireConnection.bluetooth(connected.inputStream, connected.outputStream, { connected.close() })
                    usingBluetooth = true
                    val direct = WifiDirectClient(this, {
                        if (op.cancelled || destroyed) throw TransferCancelled()
                    }) { event ->
                        if (event.startsWith("BWU P2P JOIN requested")) op.upgrading = true
                        trace(event)
                    }
                    val upgrade = direct.takeIf { it.available }
                    if (upgrade == null) direct.close()
                    trace("TRANSPORT BLUETOOTH RFCOMM wifiDirectAvailable=${upgrade != null}")
                    return SharingSession(wire, observer, medium = SharingSession.Medium.BLUETOOTH,
                        wifiDirect = upgrade)
                } catch (e: IOException) {
                    if (op.cancelled || destroyed) throw TransferCancelled()
                    throw IOException("Không thiết lập được phiên qua LAN và Bluetooth. Hãy chia sẻ file log để kiểm tra.", e)
                        .also { it.addSuppressed(lanFailure) }
                }
            }
            val knownMac = peer.bluetoothMac ?: bluetoothFallback?.mac(peer.id)
            val session = if (knownMac != null && knownMac in lanBlocked) {
                trace("LAN SKIPPED: peer port was unreachable earlier this session; using Bluetooth")
                try { openBluetoothSession(IOException("LAN port unreachable earlier")) }
                catch (e: IOException) { lanBlocked.remove(knownMac); throw e }
            } else try {
                val socket = PeerConnector().connect(
                resolve = {
                    currentPeer = discovery?.refresh(peer.id) {
                        if (op.cancelled || destroyed) throw TransferCancelled()
                    } ?: error("Hãy bật lại chia sẻ")
                    val network = currentPeer.network ?: wifiNetwork ?: requireWifi()
                    val connectivity = getSystemService(ConnectivityManager::class.java)
                    val alternatives = mutableListOf(PeerConnector.Route("wifi-explicit-source") { remote ->
                        val local = connectivity.getLinkProperties(network)?.linkAddresses
                            ?.map { it.address }?.firstOrNull { it.javaClass == remote.javaClass }
                            ?: throw IOException("Wi-Fi không có địa chỉ cùng loại với thiết bị nhận")
                        val candidate = Socket()
                        try {
                            network.bindSocket(candidate)
                            candidate.bind(InetSocketAddress(local, 0))
                            candidate
                        } catch (e: Exception) { candidate.close(); throw e }
                    })
                    // Do not route around a VPN or switch to cellular for this experiment.
                    if (connectivity.activeNetwork == network) alternatives.add(
                        PeerConnector.Route("default-wifi") { Socket() })
                    val hasBluetooth = currentPeer.bluetoothMac != null || bluetoothFallback?.mac(peer.id) != null
                    PeerConnector.Endpoint(currentPeer.addresses, currentPeer.port, alternatives,
                        quickFallback = hasBluetooth) {
                        network.socketFactory.createSocket()
                    }
                },
                checkActive = { if (op.cancelled || destroyed) throw TransferCancelled() },
                onSocket = { op.socket = it }, report = observer::stage, diagnostic = ::trace)
                SharingSession(socket, observer)
            } catch (lanFailure: IOException) {
                if (op.cancelled || destroyed) throw TransferCancelled()
                (currentPeer.bluetoothMac ?: bluetoothFallback?.mac(peer.id))?.let { mac ->
                    if (lanFailure.cause is java.net.SocketTimeoutException) lanBlocked.add(mac)
                }
                openBluetoothSession(lanFailure)
            }
            op.session = session
            if (op.cancelled) { session.close(); throw TransferCancelled() }
            val outgoing = files.map { selected ->
                OutgoingFile(selected.file) {
                    contentResolver.openInputStream(selected.uri) ?: error("Không mở được ${selected.file.name}")
                }
            }
            try { session.send(deviceName(this), currentPeer.name, outgoing) }
            catch (e: BootstrapFailure) {
                if (usingBluetooth || op.cancelled || destroyed) throw e
                trace("LAN BOOTSTRAP FAILED; trying Bluetooth before metadata/file transfer")
                session.close()
                val fallback = openBluetoothSession(e)
                op.session = fallback
                if (op.cancelled) { fallback.close(); throw TransferCancelled() }
                fallback.send(deviceName(this), currentPeer.name, outgoing)
            }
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
                    override fun diagnostic(message: String) = trace("PROTOCOL $message")
                    private var sampleTime = android.os.SystemClock.elapsedRealtime()
                    private var sampleBytes = 0L
                    private var speed = 0L
                    override fun stage(message: String) {
                        trace("STAGE $message")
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
                trace("TRANSFER FAILED ${e.javaClass.simpleName}: ${e.message}")
                DiagnosticLog.event("TRANSFER", "Failed at ${TransferStateStore.state.value.message}", e)
                TransferStateStore.update { it.copy(
                    errorDetails = "Bước: ${it.message}\n" + e.stackTraceToString().take(8000),
                    message = if (op.cancelled || e is InterruptedException) "Đã hủy truyền tệp"
                        else if (e is TransferUnconfirmed) e.message.orEmpty()
                        else if (sending && op.session == null) e.message ?: "Không kết nối được thiết bị nhận"
                        else "Không thể hoàn tất truyền tệp. Thử lại hoặc bật Debug trong Cài đặt để xem chi tiết."
                ) }
            } finally {
                op.cancel()
                if (!destroyed) bluetoothFallback?.start()
                if (wake.isHeld) wake.release()
                synchronized(guard) { if (operation === op) operation = null }
                TransferStateStore.update { it.copy(busy = false, offer = null, senderPin = null, bytesPerSecond = 0) }
                if (!destroyed) notifyStatus(TransferStateStore.state.value.message)
                if (op.upgrading && !destroyed && wifiNetwork?.let {
                    getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(it)
                } == null) stopSelf()
            }
        }
    }
    private fun answer(accepted: Boolean) {
        DiagnosticLog.event("CONSENT", "accepted=$accepted")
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
        DiagnosticLog.event("SERVICE", "Destroyed")
        destroyed = true
        cancelTransfer()
        runCatching { server?.close() }
        incoming.shutdownNow()
        synchronized(pendingSockets) {
            pendingSockets.forEach { runCatching { it.close() } }
            pendingSockets.clear()
        }
        synchronized(pendingBle) { pendingBle.forEach { it.close() }; pendingBle.clear() }
        discovery?.close()
        ble?.close()
        bluetoothFallback?.close()
        bleReceiver?.close()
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
        const val RECEIVE_MODE = "me.meocoder.quickshare.RECEIVE_MODE"
        const val BLE_ONLY_SETTING = "receive_ble_only"
        const val PEER = "peer"
        @Volatile private var instance: TransferService? = null
        fun confirm(accepted: Boolean) { instance?.answer(accepted) }
        fun deviceName(context: Context): String = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("name", null)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }
}
