package me.meocoder.quickshare.data

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class PeerConnectorTest {
    private val address = InetAddress.getByName("192.0.2.1")
    private class Attempt(private val fail: Boolean) : Socket() {
        var destination: InetSocketAddress? = null
        var timeout = 0
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            this.timeout = timeout
            destination = endpoint as InetSocketAddress
            if (fail) throw SocketTimeoutException("unreachable")
        }
    }

    @Test fun timeoutRefreshesPortAndClosesFailedSocket() {
        val first = Attempt(true)
        val second = Attempt(false)
        var resolutions = 0
        val connected = PeerConnector().connect(resolve = {
            resolutions++
            PeerConnector.Endpoint(listOf(address), 5000 + resolutions) {
                if (resolutions == 1) first else second
            }
        }, checkActive = {}, onSocket = {}, report = {})
        assertSame(second, connected)
        assertEquals(2, resolutions)
        assertTrue(first.isClosed)
        assertEquals(5002, second.destination!!.port)
        second.close()
    }

    @Test fun triesAlternateAddressWithoutRepeatingSuccessfulConnection() {
        val secondAddress = InetAddress.getByName("192.0.2.2")
        val attempts = mutableListOf<Attempt>()
        var resolutions = 0
        val connected = PeerConnector().connect(resolve = {
            resolutions++
            PeerConnector.Endpoint(listOf(address, secondAddress), 5000) {
                Attempt(attempts.isEmpty()).also(attempts::add)
            }
        }, checkActive = {}, onSocket = {}, report = {})
        assertEquals(1, resolutions)
        assertEquals(secondAddress, attempts.last().destination!!.address)
        assertTrue(attempts.first().isClosed)
        connected.close()
    }

    @Test fun cancellationClosesSocketAndDoesNotRetry() {
        val candidate = Attempt(false)
        var cancelled = false
        var resolutions = 0
        assertThrows(IOException::class.java) {
            PeerConnector().connect(resolve = {
                resolutions++
                PeerConnector.Endpoint(listOf(address), 5000) { candidate }
            }, checkActive = { if (cancelled) throw IOException("cancelled") },
                onSocket = { cancelled = true }, report = {})
        }
        assertEquals(1, resolutions)
        assertTrue(candidate.isClosed)
        assertNull(candidate.destination)
    }

    @Test fun unreachablePeerStopsAfterTwoRounds() {
        val attempts = mutableListOf<Attempt>()
        var resolutions = 0
        val error = assertThrows(IOException::class.java) {
            PeerConnector().connect(resolve = {
                resolutions++
                PeerConnector.Endpoint(listOf(address), 5000) {
                    Attempt(true).also(attempts::add)
                }
            }, checkActive = {}, onSocket = {}, report = {})
        }
        assertEquals(2, resolutions)
        assertTrue(attempts.all { it.isClosed })
        assertTrue(error.cause is SocketTimeoutException)
        assertEquals(1, error.suppressed.size)
    }

    @Test fun failedFactoryTriesExplicitThenDefaultRouteOnFreshResolution() {
        val normal = Attempt(true)
        val explicit = Attempt(true)
        val default = Attempt(false)
        val events = mutableListOf<String>()
        var resolutions = 0
        val result = PeerConnector().connect(resolve = {
            resolutions++
            PeerConnector.Endpoint(listOf(address), 5000, listOf(
                PeerConnector.Route("explicit") { explicit }, PeerConnector.Route("default") { default })) { normal }
        }, checkActive = {}, onSocket = {}, report = {}, diagnostic = events::add)
        assertSame(default, result)
        assertEquals(2, resolutions)
        assertTrue(normal.isClosed && explicit.isClosed)
        assertTrue(events.any { it.contains("LAN CONNECTED route=default") })
        default.close()
    }

    @Test fun normalAttemptsUseFullTimeout() {
        val candidate = Attempt(false)
        PeerConnector().connect(resolve = { PeerConnector.Endpoint(listOf(address), 5000) { candidate } },
            checkActive = {}, onSocket = {}, report = {})
        assertEquals(PeerConnector.TIMEOUT_MS, candidate.timeout)
        candidate.close()
    }

    @Test fun bluetoothCapablePeerFailsFastAfterOneShortRound() {
        val attempts = mutableListOf<Attempt>()
        var resolutions = 0
        val addresses = listOf(address, InetAddress.getByName("192.0.2.2"), InetAddress.getByName("192.0.2.3"))
        assertThrows(IOException::class.java) {
            PeerConnector().connect(resolve = {
                resolutions++
                PeerConnector.Endpoint(addresses, 5000, listOf(PeerConnector.Route("explicit") {
                    Attempt(true).also(attempts::add) }), quickFallback = true) {
                    Attempt(true).also(attempts::add)
                }
            }, checkActive = {}, onSocket = {}, report = {})
        }
        assertEquals(1, resolutions)
        assertEquals(2, attempts.size)
        assertTrue(attempts.all { it.timeout == PeerConnector.QUICK_TIMEOUT_MS && it.isClosed })
    }
}
