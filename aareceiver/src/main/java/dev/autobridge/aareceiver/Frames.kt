package dev.autobridge.aareceiver

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/** One complete message on a channel. [payload] starts after the two-byte [type]. */
class AaMessage(val channel: Int, val type: Int, val payload: ByteArray, val control: Boolean = false)

/**
 * The link's framing.
 *
 * A frame is `channel(1) flags(1) length(2)`, then a four-byte total when it is the first of
 * several, then [length] bytes: plaintext, or TLS records when [ENCRYPTED] is set. A message longer
 * than [MAX_PLAIN] is split; frames of different channels may be interleaved, so the parts are
 * collected per channel.
 */
object Frames {
    const val FIRST = 0x01
    const val LAST = 0x02
    const val CONTROL = 0x04
    const val ENCRYPTED = 0x08
    const val MAX_PLAIN = 0x4000

    /** Far above any real access unit at 1080p; keeps a corrupt length from exhausting memory. */
    const val MAX_MESSAGE = 8 * 1024 * 1024

    class Frame(val channel: Int, val flags: Int, val body: ByteArray)

    fun read(input: DataInputStream): Frame {
        val channel = input.readUnsignedByte()
        val flags = input.readUnsignedByte()
        val length = input.readUnsignedShort()
        if (flags and (FIRST or LAST) == FIRST) {
            val total = input.readInt()
            if (total < 0 || total > MAX_MESSAGE) throw ProtocolException("message of $total bytes refused")
        }
        val body = ByteArray(length)
        input.readFully(body)
        return Frame(channel, flags, body)
    }

    /**
     * Encodes [message], passing each part through [encrypt] when the link is secured. The parts
     * are returned as one buffer so a message is written in one call.
     */
    fun encode(message: AaMessage, encrypt: ((ByteArray) -> ByteArray)?): ByteArray {
        val plain = ByteArray(message.payload.size + 2)
        plain[0] = (message.type shr 8).toByte()
        plain[1] = message.type.toByte()
        message.payload.copyInto(plain, 2)
        val out = ByteArrayOutputStream(plain.size + 64)
        var at = 0
        do {
            val end = minOf(at + MAX_PLAIN, plain.size)
            val first = at == 0
            val last = end == plain.size
            val part = plain.copyOfRange(at, end)
            val body = encrypt?.invoke(part) ?: part
            if (body.size > 0xFFFF) throw ProtocolException("frame too large")
            var flags = 0
            if (first) flags = flags or FIRST
            if (last) flags = flags or LAST
            if (message.control) flags = flags or CONTROL
            if (encrypt != null) flags = flags or ENCRYPTED
            out.write(message.channel)
            out.write(flags)
            out.write(body.size shr 8)
            out.write(body.size)
            if (first && !last) for (shift in 24 downTo 0 step 8) out.write(plain.size shr shift)
            out.write(body, 0, body.size)
            at = end
        } while (at < plain.size)
        return out.toByteArray()
    }
}

/** Joins the frames of each channel back into messages. */
class FrameAssembler(private val decrypt: (ByteArray) -> ByteArray) {
    private val partial = HashMap<Int, ByteArrayOutputStream>()

    /** The message [frame] completes, or null while more of it is to come. */
    fun add(frame: Frames.Frame): AaMessage? {
        val first = frame.flags and Frames.FIRST != 0
        val last = frame.flags and Frames.LAST != 0
        val part = if (frame.flags and Frames.ENCRYPTED != 0) decrypt(frame.body) else frame.body
        if (first && last) return message(frame, part)
        if (first) partial[frame.channel] = ByteArrayOutputStream(part.size * 2)
        val buffer = partial[frame.channel] ?: throw ProtocolException("continuation without a start on channel ${frame.channel}")
        if (buffer.size() + part.size > Frames.MAX_MESSAGE) throw ProtocolException("message too large")
        buffer.write(part, 0, part.size)
        if (!last) return null
        partial.remove(frame.channel)
        return message(frame, buffer.toByteArray())
    }

    private fun message(frame: Frames.Frame, plain: ByteArray): AaMessage {
        if (plain.size < 2) throw ProtocolException("message without a type")
        val type = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
        return AaMessage(frame.channel, type, plain.copyOfRange(2, plain.size), frame.flags and Frames.CONTROL != 0)
    }
}

/** Reads whole messages from a link; [decrypt] is only called for frames marked encrypted. */
class MessageReader(input: InputStream, decrypt: (ByteArray) -> ByteArray) {
    private val data = DataInputStream(input)
    private val assembler = FrameAssembler(decrypt)

    /** The next message, or null at a clean end of stream. */
    fun next(): AaMessage? {
        while (true) {
            val frame = try { Frames.read(data) } catch (_: EOFException) { return null }
            assembler.add(frame)?.let { return it }
        }
    }
}
