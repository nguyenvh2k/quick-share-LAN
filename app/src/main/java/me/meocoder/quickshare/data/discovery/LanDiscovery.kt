package me.meocoder.quickshare.data.discovery

import me.meocoder.quickshare.model.*
import me.meocoder.quickshare.data.TransferStateStore
import me.meocoder.quickshare.data.discovery.*
import me.meocoder.quickshare.data.storage.*
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import me.meocoder.quickshare.protocol.DiscoveryRecord
import java.io.Closeable
import java.util.ArrayDeque

/** Serialize legacy NSD resolutions; late callbacks cannot repopulate a stopped scan. */
@Suppress("DEPRECATION")
class LanDiscovery(context: Context) : Closeable {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var ownName = ""
    private val queue = ArrayDeque<NsdServiceInfo>()
    private val found = mutableSetOf<String>()
    private val peers = mutableMapOf<String, Peer>()
    private var resolving = false

    fun advertise(port: Int, id: String, name: String, ready: () -> Unit, failed: (String) -> Unit) {
        main.post {
            if (closed) return@post
            ownName = DiscoveryRecord.serviceName(id)
            val info = NsdServiceInfo().apply {
                serviceName = ownName
                serviceType = DiscoveryRecord.SERVICE_TYPE
                this.port = port
                setAttribute("n", DiscoveryRecord.txt(DiscoveryRecord.endpointInfo(name)))
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    main.post {
                        if (closed) runCatching { manager.unregisterService(this) }
                        else { ownName = info.serviceName; ready() }
                    }
                }
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                    main.post { if (!closed) failed("Không thể hiển thị thiết bị (NSD $code)") }
                }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }
            registration = listener
            try { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            catch (e: Exception) { registration = null; failed("Không thể hiển thị: ${e.message}") }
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
                    if (info.serviceName != ownName &&
                        info.serviceType.trimEnd('.') == DiscoveryRecord.SERVICE_TYPE.trimEnd('.')) {
                        if (found.size < 256 && found.add(info.serviceName)) {
                            queue.add(info)
                            resolveNext()
                        }
                    }
                }
                override fun onServiceLost(info: NsdServiceInfo) = post {
                    found.remove(info.serviceName)
                    peers.remove(info.serviceName)
                    publish()
                }
                override fun onDiscoveryStopped(type: String) {}
                override fun onStartDiscoveryFailed(type: String, code: Int) = post {
                    discovery = null
                    TransferStateStore.update { it.copy(discovering = false,
                        discoveryMessage = "Không thể tìm thiết bị (NSD $code). Dừng rồi thử lại.") }
                }
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
                private fun post(action: () -> Unit) { main.post { if (!closed) action() } }
            }
            discovery = listener
            try { manager.discoverServices(DiscoveryRecord.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            catch (e: Exception) {
                discovery = null
                TransferStateStore.update { it.copy(discovering = false, discoveryMessage = "Không thể tìm: ${e.message}") }
            }
        }
    }
    private fun resolveNext() {
        if (closed || resolving || queue.isEmpty()) return
        val info = queue.removeFirst()
        if (info.serviceName !in found || info.serviceName == ownName) { resolveNext(); return }
        resolving = true
        try {
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, code: Int) {
                    main.post { resolving = false; if (!closed) resolveNext() }
                }
                override fun onServiceResolved(service: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        if (!closed && service.serviceName in found && service.serviceName != ownName) {
                            val host = service.host
                            if (host != null && service.port in 1..65535) {
                                val name = service.attributes["n"]?.let(DiscoveryRecord::fromTxt) ?: "Quick Share"
                                peers[service.serviceName] = Peer(service.serviceName, name, host, service.port,
                                    if (Build.VERSION.SDK_INT >= 33) service.network else null)
                                publish()
                            }
                        }
                        if (!closed) resolveNext()
                    }
                }
            })
        } catch (_: Exception) { resolving = false; resolveNext() }
    }
    private fun publish() = TransferStateStore.update { it.copy(peers = peers.values.sortedBy(Peer::name)) }
    override fun close() {
        main.post {
            closed = true
            discovery?.let { runCatching { manager.stopServiceDiscovery(it) } }
            registration?.let { runCatching { manager.unregisterService(it) } }
            discovery = null
            registration = null
            queue.clear()
            found.clear()
            peers.clear()
            TransferStateStore.update { it.copy(discovering = false, peers = emptyList(), discoveryMessage = "") }
        }
    }
}
