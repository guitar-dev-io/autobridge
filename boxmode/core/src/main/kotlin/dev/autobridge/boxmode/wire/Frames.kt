package dev.autobridge.boxmode.wire

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream

/** One whole message. [control] marks a channel-control message sent on a service channel. */
class WireMessage(val channel: Int, val control: Boolean, val encrypted: Boolean, val id: Int, val body: ByteArray) {
    fun proto(): ProtoMessage = ProtoMessage.parse(body)
    override fun toString() = "ch=$channel id=0x${id.toString(16)} len=${body.size}"
}

/** Seals and opens frame payloads once the TLS handshake is done. */
interface RecordCipher {
    fun seal(plain: ByteArray, offset: Int, length: Int): ByteArray
    fun open(record: ByteArray): ByteArray
}

/**
 * Frame layout: channel (1), flags (1), payload size (2, big endian), then on the first frame of a
 * fragmented message its total plaintext size (4), then the payload. The plaintext of a message is
 * a 2-byte id and a body.
 */
internal object Frames {
    const val FIRST = 1
    const val LAST = 2
    const val CONTROL = 4
    const val ENCRYPTED = 8

    /** Plaintext per frame. Head units size their receive buffer for frames of about 16 KB. */
    const val MAX_CHUNK = 16_000

    /** Everything a head unit sends us is small except microphone audio, which is not used. */
    const val MAX_MESSAGE = 4 * 1024 * 1024
}

class FrameReader(input: InputStream, private val cipher: () -> RecordCipher?) {
    private class Partial(val total: Int, var encrypted: Boolean) { val data = ByteArrayOutputStream() }

    // A USB accessory loses the rest of a transfer that is read into a smaller buffer.
    private val input = DataInputStream(input.buffered(64 * 1024))
    private val partials = HashMap<Int, Partial>()

    /** Blocks for the next complete message. Throws at end of stream or on broken framing. */
    fun read(): WireMessage {
        while (true) {
            val channel = input.readUnsignedByte()
            val flags = input.readUnsignedByte()
            val size = input.readUnsignedShort()
            val first = flags and Frames.FIRST != 0
            val last = flags and Frames.LAST != 0
            val encrypted = flags and Frames.ENCRYPTED != 0
            val total = if (first && !last) input.readInt() else 0
            val payload = ByteArray(size).also(input::readFully)
            val plain = if (encrypted) {
                (cipher() ?: throw ProtocolException("encrypted frame before the handshake finished")).open(payload)
            } else {
                payload
            }
            if (first && last) return message(channel, flags, encrypted, plain)
            val partial = if (first) {
                if (total !in 0..Frames.MAX_MESSAGE) throw ProtocolException("message of $total bytes")
                Partial(total, encrypted).also { partials[channel] = it }
            } else {
                partials[channel] ?: throw ProtocolException("continuation without a first frame on $channel")
            }
            // One clear fragment makes the whole message clear: it must not pass as authenticated.
            partial.encrypted = partial.encrypted && encrypted
            if (partial.data.size() + plain.size > partial.total) throw ProtocolException("message longer than declared")
            partial.data.write(plain, 0, plain.size)
            if (last) {
                partials.remove(channel)
                return message(channel, flags, partial.encrypted, partial.data.toByteArray())
            }
        }
    }

    private fun message(channel: Int, flags: Int, encrypted: Boolean, plain: ByteArray): WireMessage {
        if (plain.size < 2) throw ProtocolException("message without an id")
        val id = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
        return WireMessage(channel, flags and Frames.CONTROL != 0, encrypted, id, plain.copyOfRange(2, plain.size))
    }
}

/** Not thread safe: TLS records must leave in the order they were sealed, so one thread writes. */
class FrameWriter(private val output: OutputStream, private val cipher: () -> RecordCipher?) {
    fun write(channel: Int, control: Boolean, encrypted: Boolean, plain: ByteArray) {
        val seal = if (encrypted) cipher() ?: throw ProtocolException("handshake not finished") else null
        var offset = 0
        do {
            val length = minOf(Frames.MAX_CHUNK, plain.size - offset)
            val first = offset == 0
            val last = offset + length == plain.size
            val payload = seal?.seal(plain, offset, length) ?: plain.copyOfRange(offset, offset + length)
            val frame = ByteArrayOutputStream(payload.size + 8)
            frame.write(channel)
            frame.write(
                (if (first) Frames.FIRST else 0) or (if (last) Frames.LAST else 0) or
                    (if (control) Frames.CONTROL else 0) or (if (encrypted) Frames.ENCRYPTED else 0)
            )
            frame.write(payload.size ushr 8)
            frame.write(payload.size)
            if (first && !last) for (shift in 24 downTo 0 step 8) frame.write(plain.size ushr shift)
            frame.write(payload, 0, payload.size)
            // One write per frame: over USB it is one transfer, which is what some head units parse.
            output.write(frame.toByteArray())
            output.flush()
            offset += length
        } while (offset < plain.size)
    }
}
