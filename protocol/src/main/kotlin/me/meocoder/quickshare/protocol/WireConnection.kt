package me.meocoder.quickshare.protocol

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto as O

class EmptyIncomingConnection : IOException("Incoming connection closed before sending data")

class ProtocolException(message: String) : IOException(message)

/** Check the length before allocation. Closing interrupts both directions. */
class WireConnection(inputStream: InputStream, outputStream: OutputStream,
                     private val closeTransport: () -> Unit, @Volatile private var streamTimeoutMillis: Long = 45_000) : Closeable {
    private val input = DataInputStream(inputStream.buffered())
    private val output = DataOutputStream(outputStream.buffered())
    private val closed = AtomicBoolean()
    private var socketTimeout: ((Int) -> Unit)? = null
    private var bluetoothStream = false
    init { require(streamTimeoutMillis >= 0) }
    constructor(socket: Socket) : this(socket.getInputStream(), socket.getOutputStream(), { socket.close() }, 0) {
        socket.soTimeout = 45_000
        socketTimeout = { socket.soTimeout = it }
        socket.tcpNoDelay = true
    }
    fun setReadTimeout(millis: Int) {
        require(millis > 0)
        socketTimeout?.invoke(millis) ?: run { streamTimeoutMillis = millis.toLong() }
    }
    fun read(): ByteArray {
        return readOrNull() ?: throw java.io.EOFException("Peer closed connection")
    }
    /** Null only for a clean EOF before any header byte; truncated frames still fail. */
    fun readOrNull(): ByteArray? {
        return timed { readFrame(input, MAX_FRAME, bluetoothStream) }
    }
    companion object {
        const val MAX_FRAME = 1024 * 1024
        /** Android RFCOMM reports a negative read as IOException rather than InputStream EOF. */
        fun bluetooth(input: InputStream, output: OutputStream, close: () -> Unit): WireConnection =
            WireConnection(input, output, close).apply { bluetoothStream = true }
        private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "quickshare-transport-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /** Read without buffering: following handshake bytes must remain on the socket. */
        fun readIncomingRequest(socket: Socket): ByteArray? {
            val previousTimeout = socket.soTimeout
            try {
                socket.soTimeout = 3_000
                val bytes = readFrame(DataInputStream(socket.getInputStream()), 64 * 1024) ?: return null
                validateIncomingRequest(bytes)
                return bytes
            } finally {
                runCatching { socket.soTimeout = previousTimeout }
            }
        }
        fun validateIncomingRequest(bytes: ByteArray) {
            if (bytes.size > 64 * 1024) throw ProtocolException("Connection request too large")
            val request = O.OfflineFrame.parseFrom(bytes)
            if (request.version != O.OfflineFrame.Version.V1 ||
                request.v1.type != O.V1Frame.FrameType.CONNECTION_REQUEST ||
                !request.v1.hasConnectionRequest()) throw ProtocolException("Expected connection request")
        }

        private fun readFrame(input: DataInputStream, limit: Int, bluetooth: Boolean = false): ByteArray? {
            val first = try { input.read() } catch (e: IOException) {
                // Normalize only the known RFCOMM EOF, and only before any frame header byte.
                // Mid-header/body closure, timeouts and other transport failures remain errors.
                if (bluetooth && e.javaClass == IOException::class.java &&
                    e.message == "bt socket closed, read return: -1") return null
                throw e
            }
            if (first == -1) return null
            val size = (first shl 24) or (input.readUnsignedByte() shl 16) or
                (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
            if (size !in 1..limit) throw ProtocolException("Invalid frame length: $size")
            return ByteArray(size).also(input::readFully)
        }
    }
    @Synchronized fun write(bytes: ByteArray) {
        require(bytes.size in 1..MAX_FRAME)
        timed {
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
    }
    private fun <T> timed(action: () -> T): T {
        if (streamTimeoutMillis == 0L) return action()
        val active = AtomicBoolean(true)
        val expired = AtomicBoolean()
        val deadline = deadlines.schedule({
            if (active.compareAndSet(true, false)) {
                expired.set(true)
                runCatching { close() }
            }
        }, streamTimeoutMillis, TimeUnit.MILLISECONDS)
        try {
            val result = action()
            if (expired.get()) throw SocketTimeoutException("Bluetooth stream timed out")
            return result
        } catch (e: IOException) {
            if (expired.get()) throw SocketTimeoutException("Bluetooth stream timed out").apply { initCause(e) }
            throw e
        } finally {
            active.set(false)
            deadline.cancel(false)
        }
    }
    override fun close() { if (closed.compareAndSet(false, true)) closeTransport() }
}
