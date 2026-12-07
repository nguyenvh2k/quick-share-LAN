package me.meocoder.quickshare.data.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import me.meocoder.quickshare.protocol.TransferCancelled
import me.meocoder.quickshare.protocol.WifiDirectOffer
import me.meocoder.quickshare.protocol.WifiDirectUpgrade
import me.meocoder.quickshare.protocol.WifiDirectHost
import me.meocoder.quickshare.protocol.WireConnection
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Joins only credentials received over UKEY2. No Wi-Fi scan or process-wide network binding. */
@SuppressLint("MissingPermission")
internal class WifiDirectClient(context: Context, private val checkActive: () -> Unit,
    private val report: (String) -> Unit) : WifiDirectUpgrade {
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val channel = manager?.initialize(context.applicationContext, Looper.getMainLooper(), null)
    private val closed = AtomicBoolean()
    @Volatile private var requested = false
    @Volatile private var socket: Socket? = null
    @Volatile private var listener: java.net.ServerSocket? = null
    private val supported = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT)
    val available get() = Build.VERSION.SDK_INT >= 29 && supported && manager != null && channel != null && !closed.get()
    override val supports5Ghz = runCatching {
        context.getSystemService(android.net.wifi.WifiManager::class.java)?.is5GHzBandSupported == true
    }.getOrDefault(false)

    private fun active() { if (closed.get()) throw TransferCancelled(); checkActive() }
    private fun <T> await(result: CompletableFuture<T>, timeoutMillis: Long): T {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMillis
        while (true) {
            active()
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) throw IOException("Wi-Fi Direct operation timed out")
            try { return result.get(minOf(remaining, 200), TimeUnit.MILLISECONDS) }
            catch (_: TimeoutException) { /* Keep cancellation responsive while Android works. */ }
            catch (e: java.util.concurrent.ExecutionException) { throw IOException("Wi-Fi Direct operation failed", e.cause) }
        }
    }
    private fun info(): WifiP2pInfo? {
        val result = CompletableFuture<WifiP2pInfo?>()
        manager!!.requestConnectionInfo(channel!!) { result.complete(it) }
        return await(result, 2_000)
    }
    override fun connect(offer: WifiDirectOffer): WireConnection = try { join(offer) }
        catch (e: RuntimeException) {
            // Framework errors may contain credentials. Keep them out of diagnostic exports.
            report("BWU P2P API FAILED type=${e.javaClass.simpleName}")
            throw IOException("Wi-Fi Direct API failed (${e.javaClass.simpleName})")
        }
    private fun join(offer: WifiDirectOffer): WireConnection {
        if (!available) throw IOException("Wi-Fi Direct unavailable")
        active()
        // Do not tear down another app's active group to perform this transfer.
        if (info()?.groupFormed == true) {
            report("BWU P2P UNAVAILABLE group_in_use")
            throw IOException("Wi-Fi Direct group already in use")
        }
        if (Build.VERSION.SDK_INT < 29) throw IOException("Wi-Fi Direct credentials require Android 10")
        val config = WifiP2pConfig.Builder().setNetworkName(offer.ssid).setPassphrase(offer.passphrase)
            .enablePersistentMode(false).apply {
                if (offer.frequency > 0) setGroupOperatingFrequency(offer.frequency)
            }.build()
        report("BWU P2P JOIN requested port=${offer.port} frequency=${offer.frequency}")
        val accepted = CompletableFuture<Boolean>()
        requested = true
        manager!!.connect(channel!!, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { accepted.complete(true) }
            override fun onFailure(reason: Int) {
                report("BWU P2P JOIN rejected reason=$reason")
                accepted.complete(false)
            }
        })
        if (!await(accepted, 5_000)) throw IOException("Wi-Fi Direct join rejected")
        val deadline = android.os.SystemClock.elapsedRealtime() + 25_000
        var connected: WifiP2pInfo? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            active()
            val candidate = info()
            if (candidate?.groupFormed == true && !candidate.isGroupOwner && candidate.groupOwnerAddress != null) {
                connected = candidate
                break
            }
            Thread.sleep(200)
        }
        val owner = connected?.groupOwnerAddress ?: throw IOException("Wi-Fi Direct group did not become ready")
        // Android's negotiated group owner is authoritative; never connect through the default LAN.
        if (offer.gateway != "0.0.0.0" && offer.gateway != owner.hostAddress)
            throw IOException("Wi-Fi Direct gateway differs from negotiated group owner")
        val candidate = Socket()
        socket = candidate
        active()
        candidate.connect(InetSocketAddress(owner, offer.port), 5_000)
        active()
        report("BWU P2P TCP CONNECTED")
        return WireConnection(candidate)
    }
    override fun host(): WifiDirectHost = try { createHost() }
        catch (e: RuntimeException) {
            report("BWU P2P HOST API FAILED type=${e.javaClass.simpleName}")
            throw IOException("Wi-Fi Direct host API failed (${e.javaClass.simpleName})")
        }
    private fun createHost(): WifiDirectHost {
        if (!available || Build.VERSION.SDK_INT < 29) throw IOException("Wi-Fi Direct hosting unavailable")
        active()
        if (info()?.groupFormed == true) {
            report("BWU P2P UNAVAILABLE group_in_use")
            throw IOException("Wi-Fi Direct group already in use")
        }
        val suffix = java.util.UUID.randomUUID().toString().take(6)
        val config = WifiP2pConfig.Builder().setNetworkName("DIRECT-qs-$suffix")
            .setPassphrase(java.util.UUID.randomUUID().toString().replace("-", ""))
            .enablePersistentMode(false).build()
        val accepted = CompletableFuture<Boolean>()
        requested = true
        report("BWU P2P HOST requested")
        manager!!.createGroup(channel!!, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { accepted.complete(true) }
            override fun onFailure(reason: Int) { report("BWU P2P HOST rejected reason=$reason"); accepted.complete(false) }
        })
        if (!await(accepted, 5_000)) throw IOException("Wi-Fi Direct host rejected")
        val deadline = android.os.SystemClock.elapsedRealtime() + 25_000
        var owner: java.net.InetAddress? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            active()
            val candidate = info()
            if (candidate?.groupFormed == true && candidate.isGroupOwner && candidate.groupOwnerAddress != null) {
                owner = candidate.groupOwnerAddress
                break
            }
            Thread.sleep(200)
        }
        val address = owner ?: throw IOException("Wi-Fi Direct host not ready")
        val groupResult = CompletableFuture<android.net.wifi.p2p.WifiP2pGroup?>()
        manager.requestGroupInfo(channel) { groupResult.complete(it) }
        val group = await(groupResult, 2_000) ?: throw IOException("Missing Wi-Fi Direct host credentials")
        val host = java.net.ServerSocket()
        listener = host
        active()
        host.bind(InetSocketAddress(address, 0))
        host.soTimeout = 500
        val offer = WifiDirectOffer(group.networkName.orEmpty(), group.passphrase.orEmpty(), host.localPort,
            address.hostAddress.orEmpty(), group.frequency)
        report("BWU P2P HOST READY port=${host.localPort}")
        return WifiDirectHost(offer) {
            val acceptDeadline = android.os.SystemClock.elapsedRealtime() + 30_000
            var acceptedSocket: Socket? = null
            while (android.os.SystemClock.elapsedRealtime() < acceptDeadline) {
                active()
                try { acceptedSocket = host.accept(); break }
                catch (_: java.net.SocketTimeoutException) { /* Poll cancellation. */ }
            }
            val connected = acceptedSocket ?: throw IOException("Wi-Fi Direct incoming connection timed out")
            socket = connected
            active()
            host.close()
            report("BWU P2P INCOMING TCP")
            WireConnection(connected)
        }
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        runCatching { listener?.close() }
        if (requested) {
            runCatching { manager?.cancelConnect(channel, null) }
            runCatching { manager?.removeGroup(channel, null) }
        }
        runCatching { channel?.close() }
    }
}
