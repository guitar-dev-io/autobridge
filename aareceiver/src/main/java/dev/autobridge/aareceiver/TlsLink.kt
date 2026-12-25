package dev.autobridge.aareceiver

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus

/**
 * TLS carried inside Android Auto messages instead of on the socket: the handshake travels in
 * control messages, and afterwards each frame body is the TLS records of that frame.
 *
 * The head unit is the TLS *client* even when the phone opened the socket. Encryption and
 * decryption may run on different threads; [SSLEngine] allows one wrap and one unwrap at a time.
 */
class TlsLink(context: SSLContext, client: Boolean = true) {
    private val engine: SSLEngine = context.createSSLEngine().apply {
        useClientMode = client
        if (!client) needClientAuth = true
        // The protocol carries no post-handshake TLS messages, which 1.3 would send.
        enabledProtocols = arrayOf("TLSv1.2")
    }
    private var incoming: ByteBuffer = ByteBuffer.allocate(engine.session.packetBufferSize * 2).apply { flip() }
    private var started = false

    val isComplete: Boolean
        get() = started && engine.handshakeStatus.let { it == HandshakeStatus.NOT_HANDSHAKING || it == HandshakeStatus.FINISHED }

    /** Takes the peer's handshake bytes (none for the first call) and returns the bytes to answer with. */
    fun handshake(received: ByteArray?): ByteArray {
        if (!started) {
            started = true
            engine.beginHandshake()
        }
        if (received != null) append(received)
        val answer = ByteArrayOutputStream()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> generateSequence { engine.delegatedTask }.forEach { it.run() }
                HandshakeStatus.NEED_WRAP -> answer.write(wrap(ByteBuffer.allocate(0)))
                HandshakeStatus.NEED_UNWRAP -> {
                    val plain = ByteBuffer.allocate(engine.session.applicationBufferSize)
                    val result = engine.unwrap(incoming, plain)
                    if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) return answer.toByteArray()
                    if (result.status == SSLEngineResult.Status.CLOSED) throw ProtocolException("TLS closed during the handshake")
                }
                else -> return answer.toByteArray()
            }
        }
    }

    fun encrypt(plain: ByteArray): ByteArray = wrap(ByteBuffer.wrap(plain))

    private fun wrap(source: ByteBuffer): ByteArray {
        val out = ByteArrayOutputStream(source.remaining() + 64)
        do {
            val record = ByteBuffer.allocate(engine.session.packetBufferSize)
            val result = engine.wrap(source, record)
            if (result.status != SSLEngineResult.Status.OK) throw ProtocolException("TLS wrap: ${result.status}")
            out.write(record.array(), 0, record.position())
        } while (source.hasRemaining())
        return out.toByteArray()
    }

    fun decrypt(records: ByteArray): ByteArray {
        append(records)
        val out = ByteArrayOutputStream(records.size)
        val plain = ByteBuffer.allocate(engine.session.applicationBufferSize)
        while (incoming.hasRemaining()) {
            plain.clear()
            val result = engine.unwrap(incoming, plain)
            when (result.status) {
                SSLEngineResult.Status.OK -> out.write(plain.array(), 0, plain.position())
                SSLEngineResult.Status.CLOSED -> throw ProtocolException("TLS closed by the peer")
                else -> throw ProtocolException("TLS unwrap: ${result.status}")
            }
        }
        return out.toByteArray()
    }

    private fun append(bytes: ByteArray) {
        val merged = ByteBuffer.allocate(maxOf(incoming.remaining() + bytes.size, 1))
        merged.put(incoming)
        merged.put(bytes)
        merged.flip()
        incoming = merged
    }
}
