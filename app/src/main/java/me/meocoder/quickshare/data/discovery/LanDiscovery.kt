package me.meocoder.quickshare.data.discovery

import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.TransferStateStore
import me.meocoder.quickshare.data.DiagnosticLog
import me.meocoder.quickshare.data.discovery.*
import me.meocoder.quickshare.data.storage.*
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.annotation.TargetApi
import java.net.Inet4Address
import me.meocoder.quickshare.protocol.DiscoveryRecord
import me.meocoder.quickshare.protocol.BluetoothRoute
import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Serialize legacy NSD resolutions; late callbacks cannot repopulate a stopped scan. */
@Suppress("DEPRECATION")
class LanDiscovery(context: Context, private val network: Network) : Closeable {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var ownName = ""
    private data class Resolution(val info: NsdServiceInfo, val result: CompletableFuture<Peer>? = null)
    private val queue = ArrayDeque<Resolution>()
    private val services = mutableMapOf<String, NsdServiceInfo>()
    private val found = mutableSetOf<String>()
    private val peers = mutableMapOf<String, Peer>()
    private var resolving = false
    private var activeResult: CompletableFuture<Peer>? = null
    private val tracking = mutableMapOf<String, NsdManager.ServiceInfoCallback>()

    private fun trace(event: String) {
        DiagnosticLog.event("NSD", event)
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        TransferStateStore.update {
            it.copy(discoveryDetails = (it.discoveryDetails.lineSequence().filter(String::isNotBlank).takeLastLines(39) + "$time $event").joinToString("\n"))
        }
    }
    private fun Sequence<String>.takeLastLines(count: Int): List<String> = toList().takeLast(count)

    fun advertise(port: Int, id: String, name: String, ready: () -> Unit, failed: (String) -> Unit) {
        main.post {
            if (closed) return@post
            ownName = DiscoveryRecord.serviceName(id)
            val info = NsdServiceInfo().apply {
                serviceName = ownName
                serviceType = DiscoveryRecord.SERVICE_TYPE
                this.port = port
                if (Build.VERSION.SDK_INT >= 33) this.network = this@LanDiscovery.network
                setAttribute("n", DiscoveryRecord.txt(DiscoveryRecord.endpointInfo(name)))
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    main.post {
                        if (closed || registration !== this) runCatching { manager.unregisterService(this) }
                        else {
                            ownName = info.serviceName
                            trace("REGISTERED name=$ownName port=$port network=$network")
                            ready()
                        }
                    }
                }
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                    main.post { if (!closed && registration === this) failed("Không thể hiển thị thiết bị (NSD $code)") }
                }
                override fun onServiceUnregistered(info: NsdServiceInfo) { main.post { trace("UNREGISTERED") } }
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }
            registration = listener
            try { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            catch (e: Exception) {
                DiagnosticLog.event("NSD", "Registration threw", e)
                registration = null
                failed("Không thể hiển thị: ${e.message}")
            }
        }
    }

    fun scan() {
        main.post {
            if (closed || discovery != null) return@post
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) = post {
                    TransferStateStore.update { it.copy(discovering = true,
                        discoveryMessage = "Đang tìm thiết bị trong cùng Wi-Fi…") }
                }
                override fun onServiceFound(info: NsdServiceInfo) = post {
                    trace("FOUND ${info.serviceName} type=${info.serviceType}")
                    if (info.serviceName != ownName &&
                        info.serviceType.trimEnd('.').equals(DiscoveryRecord.SERVICE_TYPE.trimEnd('.'), ignoreCase = true)) {
                        if (found.size < 256 || info.serviceName in found) {
                            found.add(info.serviceName)
                            services[info.serviceName] = info
                            if (queue.none { it.info.serviceName == info.serviceName && it.result == null })
                                queue.add(Resolution(info))
                            resolveNext()
                        }
                    }
                }
                override fun onServiceLost(info: NsdServiceInfo) = post {
                    trace("LOST ${info.serviceName}")
                    found.remove(info.serviceName)
                    services.remove(info.serviceName)
                    if (Build.VERSION.SDK_INT >= 34) untrack(info.serviceName)
                    peers.remove(info.serviceName)
                    publish()
                }
                override fun onDiscoveryStopped(type: String) = post {
                    discovery = null
                    trace("SCAN STOPPED")
                    TransferStateStore.update { it.copy(discovering = false) }
                }
                override fun onStartDiscoveryFailed(type: String, code: Int) = post {
                    discovery = null
                    TransferStateStore.update { it.copy(discovering = false,
                        discoveryMessage = "Không thể tìm thiết bị (NSD $code). Dừng rồi thử lại.") }
                }
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
                private fun post(action: () -> Unit) { main.post { if (!closed) action() } }
            }
            discovery = listener
            try {
                if (Build.VERSION.SDK_INT >= 33) manager.discoverServices(
                    DiscoveryRecord.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network,
                    { command -> main.post(command) }, listener)
                else manager.discoverServices(DiscoveryRecord.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
            catch (e: Exception) {
                discovery = null
                TransferStateStore.update { it.copy(discovering = false, discoveryMessage = "Không thể tìm: ${e.message}") }
            }
        }
    }

    /** Stop only our LAN advertisement; browsing and live peer resolutions continue. */
    fun stopAdvertising() {
        main.post {
            registration?.let { runCatching { manager.unregisterService(it) } }
            registration = null
        }
    }
    /** Worker-thread only. Resolve the service again rather than reusing a cached TCP port. */
    fun refresh(id: String, checkActive: () -> Unit = {}): Peer {
        check(Looper.myLooper() != Looper.getMainLooper())
        val result = CompletableFuture<Peer>()
        main.post {
            if (result.isCancelled) return@post
            val info = services[id]
            if (closed || info == null) result.completeExceptionally(java.io.IOException("Thiết bị không còn hiển thị"))
            else {
                queue.addFirst(Resolution(info, result))
                resolveNext()
            }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(14)
            while (true) {
                checkActive()
                if (System.nanoTime() >= deadline) throw java.util.concurrent.TimeoutException()
                try { return result.get(250, TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.TimeoutException) { /* Poll cancellation while NSD runs. */ }
            }
        }
        catch (e: Exception) {
            result.cancel(false)
            checkActive()
            throw java.io.IOException("Không cập nhật được thiết bị. Mở Quick Share ở máy nhận và thử lại.", e)
        }
    }

    private fun resolveNext() {
        if (closed || resolving || queue.isEmpty()) return
        val task = queue.removeFirst()
        val info = task.info
        if (task.result?.isCancelled == true || info.serviceName !in found || info.serviceName == ownName) {
            task.result?.completeExceptionally(java.io.IOException("Device disappeared"))
            resolveNext()
            return
        }
        resolving = true
        activeResult = task.result
        if (Build.VERSION.SDK_INT >= 34) {
            track(task)
            return
        }
        try {
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) {
                    main.post {
                        trace("RESOLVE FAILED code=$code ${info.serviceName}")
                        task.result?.completeExceptionally(java.io.IOException("NSD resolve failed: $code"))
                        resolving = false
                        if (!closed) resolveNext()
                    }
                }
                override fun onServiceResolved(service: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        if (!closed && service.serviceName in found && service.serviceName != ownName) {
                            val host = service.host
                            if (host != null && service.port in 1..65535) {
                                val name = service.attributes["n"]?.let(DiscoveryRecord::fromTxt) ?: "Quick Share"
                                peers[service.serviceName] = Peer(service.serviceName, name, host, service.port,
                                    if (Build.VERSION.SDK_INT >= 33) service.network else null,
                                    bluetoothMac = BluetoothRoute.fromTxt(service.attributes["b"]))
                                trace("TXT keys=${service.attributes.mapValues { it.value.size }} btRoute=${peers[service.serviceName]?.bluetoothMac != null}")
                                trace("RESOLVED ${service.serviceName} host=${host.hostAddress} port=${service.port}")
                                publish()
                                task.result?.complete(peers.getValue(service.serviceName))
                            }
                        }
                        if (task.result?.isDone == false)
                            task.result.completeExceptionally(java.io.IOException("Device unavailable"))
                        if (!closed) resolveNext()
                    }
                }
            })
        } catch (e: Exception) { task.result?.completeExceptionally(e); resolving = false; resolveNext() }
    }
    /** Keep receiving address/port changes, rather than retaining a one-shot NSD result. */
    @TargetApi(34)
    private fun track(task: Resolution) {
        val id = task.info.serviceName
        untrack(id)
        var pending = true
        var timeout: Runnable? = null
        fun finish(error: Exception? = null) {
            if (!pending) return
            pending = false
            timeout?.let(main::removeCallbacks)
            if (error != null) task.result?.completeExceptionally(error)
            resolving = false
            activeResult = null
            resolveNext()
        }
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(service: NsdServiceInfo) {
                if (closed || tracking[id] !== this || id !in found) return
                val addresses = service.hostAddresses.distinct()
                    .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                if (addresses.isEmpty() || service.port !in 1..65535) return
                val name = service.attributes["n"]?.let(DiscoveryRecord::fromTxt) ?: "Quick Share"
                val peer = Peer(id, name, addresses.first(), service.port, service.network, addresses,
                    BluetoothRoute.fromTxt(service.attributes["b"]))
                trace("TXT keys=${service.attributes.mapValues { it.value.size }} btRoute=${peer.bluetoothMac != null}")
                peers[id] = peer
                trace("UPDATED $id hosts=${addresses.joinToString { it.hostAddress.orEmpty() }} port=${service.port} network=${service.network}")
                publish()
                task.result?.complete(peer)
                finish()
            }
            override fun onServiceLost() {
                if (tracking[id] !== this) return
                peers.remove(id)
                publish()
                finish(java.io.IOException("Thiết bị đã ngừng quảng bá địa chỉ nhận"))
            }
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                if (tracking[id] !== this) return
                tracking.remove(id)
                trace("TRACK FAILED code=$code $id")
                finish(java.io.IOException("Không cập nhật được địa chỉ thiết bị (NSD $code)"))
            }
            override fun onServiceInfoCallbackUnregistered() {
                finish(java.io.IOException("Đã dừng cập nhật địa chỉ thiết bị"))
            }
        }
        tracking[id] = callback
        timeout = Runnable {
            if (pending) {
                untrack(id)
                finish(java.io.IOException("Hết thời gian cập nhật địa chỉ thiết bị"))
            }
        }
        main.postDelayed(timeout, if (task.result == null) 4_000 else 8_000)
        try {
            manager.registerServiceInfoCallback(task.info, { command -> main.post(command) }, callback)
        } catch (e: Exception) {
            tracking.remove(id)
            finish(e)
        }
    }

    @TargetApi(34)
    private fun untrack(id: String) {
        tracking.remove(id)?.let { runCatching { manager.unregisterServiceInfoCallback(it) } }
    }

    private fun publish() = TransferStateStore.update { it.copy(peers = peers.values.sortedBy(Peer::name)) }
    override fun close() {
        main.post {
            closed = true
            trace("DISCOVERY CLOSED")
            discovery?.let { runCatching { manager.stopServiceDiscovery(it) } }
            registration?.let { runCatching { manager.unregisterService(it) } }
            discovery = null
            registration = null
            activeResult?.completeExceptionally(java.io.IOException("Discovery stopped"))
            activeResult = null
            if (Build.VERSION.SDK_INT >= 34) tracking.keys.toList().forEach(::untrack)
            queue.forEach { it.result?.completeExceptionally(java.io.IOException("Discovery stopped")) }
            queue.clear()
            services.clear()
            found.clear()
            peers.clear()
            TransferStateStore.update { it.copy(discovering = false, peers = emptyList(), discoveryMessage = "") }
        }
    }
}
