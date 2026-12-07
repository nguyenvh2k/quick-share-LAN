package me.meocoder.quickshare.protocol

import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BootstrapFailureTest {
    @Test(timeout = 5000) fun closedInitialHandshakeIsRetryableBeforeAnyFileIsOpened() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { listener ->
                val peer = pool.submit(Callable {
                    WireConnection(listener.accept()).use { it.read() }
                })
                var opened = false
                var confirmed = false
                SharingSession(Socket("127.0.0.1", listener.localPort), object : TransferObserver {
                    override fun confirm(offer: Offer): Boolean { confirmed = true; return true }
                }).use { session ->
                    assertThrows(BootstrapFailure::class.java) {
                        session.send("Sender", "Receiver", listOf(OutgoingFile(SharedFile(1, "one", 1)) {
                            opened = true
                            ByteArrayInputStream(byteArrayOf(1))
                        }))
                    }
                }
                peer.get(1, TimeUnit.SECONDS)
                assertFalse(opened)
                assertFalse(confirmed)
            }
        } finally { pool.shutdownNow() }
    }
}
