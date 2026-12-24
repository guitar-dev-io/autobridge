package dev.autobridge.boxmode.session

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** The byte pipe to a head unit: a USB accessory, or a socket over Wi-Fi. */
interface Transport {
    val name: String
    val input: InputStream
    val output: OutputStream

    /** Closes both ways and unblocks a pending read. Safe to call twice. */
    fun close()
}

class SocketTransport(private val socket: Socket) : Transport {
    init {
        socket.tcpNoDelay = true
    }

    override val name = "tcp ${socket.remoteSocketAddress}"
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()
    override fun close() {
        runCatching { socket.close() }
    }
}
