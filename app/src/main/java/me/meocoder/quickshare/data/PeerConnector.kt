package me.meocoder.quickshare.data

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Retries only TCP establishment, never a handshake or a partially sent file. */
internal class PeerConnector {
    data class Route(val name: String, val socket: (InetAddress) -> Socket)
    /**
     * [quickFallback]: the peer also published a Bluetooth route. Stock Xiaomi/Samsung receivers
     * advertise an mDNS port that silently drops TCP, so each attempt costs the whole timeout.
     * Then try one short round only and hand over to Bluetooth instead of waiting ~24 s.
     */
    data class Endpoint(val addresses: List<InetAddress>, val port: Int,
                        val alternatives: List<Route> = emptyList(),
                        val quickFallback: Boolean = false, val socket: () -> Socket)

    fun connect(resolve: () -> Endpoint, checkActive: () -> Unit,
                onSocket: (Socket) -> Unit, report: (String) -> Unit,
                diagnostic: (String) -> Unit = {}): Socket {
        val failures = mutableListOf<IOException>()
        var quick = false
        for (attempt in 0 until 2) {
            if (quick) break
            checkActive()
            report(if (attempt == 0) "Đang cập nhật địa chỉ thiết bị nhận…"
                else "Đang tìm lại địa chỉ và thử kết nối lần 2/2…")
            val endpoint = try { resolve() } catch (e: IOException) {
                checkActive()
                failures.add(e)
                diagnostic("LAN RESOLVE FAILED round=${attempt + 1} ${e.message}")
                continue
            }
            quick = endpoint.quickFallback
            val timeout = if (quick) QUICK_TIMEOUT_MS else TIMEOUT_MS
            val routes = if (attempt == 0 || endpoint.alternatives.isEmpty())
                listOf(Route("network-factory") { endpoint.socket() }) else endpoint.alternatives.take(2)
            for (route in routes) {
            // Bound the wait even if a responder advertises many unusable addresses.
            for (address in endpoint.addresses.distinct().take(if (quick) 2 else 4)) {
                checkActive()
                var candidate: Socket? = null
                val started = System.nanoTime()
                try {
                    diagnostic("LAN TRY round=${attempt + 1} route=${route.name} host=${address.hostAddress} port=${endpoint.port} timeoutMs=$timeout")
                    candidate = route.socket(address)
                    onSocket(candidate)
                    checkActive()
                    report("Đang kết nối tới thiết bị nhận (${attempt + 1}/2)…")
                    candidate.connect(InetSocketAddress(address, endpoint.port), timeout)
                    checkActive()
                    diagnostic("LAN CONNECTED route=${route.name} remote=${candidate.remoteSocketAddress} local=${candidate.localSocketAddress}")
                    return candidate
                } catch (e: Exception) {
                    runCatching { candidate?.close() }
                    checkActive()
                    if (e !is IOException) throw e
                    failures.add(e)
                    diagnostic("LAN FAILED route=${route.name} host=${address.hostAddress} port=${endpoint.port} elapsedMs=${(System.nanoTime() - started) / 1_000_000} ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            }
            if (quick) diagnostic("LAN QUICK FALLBACK: peer has a Bluetooth route; skipping LAN round 2")
        }
        throw IOException("Không kết nối được cổng nhận của thiết bị. Hãy mở màn hình nhận Quick Share, " +
            "bật hiển thị với mọi người và kiểm tra hai máy cùng Wi-Fi.", failures.lastOrNull()).also { final ->
            failures.dropLast(1).forEach(final::addSuppressed)
        }
    }
    companion object {
        const val TIMEOUT_MS = 4_000
        const val QUICK_TIMEOUT_MS = 1_500
    }
}
