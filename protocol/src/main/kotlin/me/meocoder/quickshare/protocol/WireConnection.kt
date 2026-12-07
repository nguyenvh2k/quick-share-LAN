package me.meocoder.quickshare.protocol

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket

class EmptyIncomingConnection : IOException("Incoming connection closed before sending data")

class ProtocolException(message: String) : IOException(message)

/** Check the length before allocation. Closing interrupts both directions. */
class WireConnection(private val socket: Socket) : Closeable {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())
    init {
        socket.soTimeout = 45_000
        socket.tcpNoDelay = true
    }
    fun read(): ByteArray {
        return readOrNull() ?: throw java.io.EOFException("Peer closed connection")
    }
    /** Null only for a clean EOF before any header byte; truncated frames still fail. */
    fun readOrNull(): ByteArray? {
        val first = input.read()
        if (first == -1) return null
        val size = (first shl 24) or (input.readUnsignedByte() shl 16) or
            (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
        if (size !in 1..MAX_FRAME) throw ProtocolException("Invalid frame length: $size")
        return ByteArray(size).also(input::readFully)
    }
    @Synchronized fun write(bytes: ByteArray) {
        require(bytes.size in 1..MAX_FRAME)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }
    override fun close() = socket.close()
    companion object { const val MAX_FRAME = 1024 * 1024 }
}
