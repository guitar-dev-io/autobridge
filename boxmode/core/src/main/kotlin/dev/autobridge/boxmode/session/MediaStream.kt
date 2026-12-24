package dev.autobridge.boxmode.session

import dev.autobridge.boxmode.wire.Ids
import dev.autobridge.boxmode.wire.ProtoMessage
import dev.autobridge.boxmode.wire.ProtoWriter

/**
 * The part video and audio share: start and stop, and never having more messages in flight than
 * the head unit allows. Callers hold the session's media lock.
 */
internal class MediaStream(private val send: (id: Int, body: ByteArray) -> Unit) {
    private var window = 1
    private var inFlight = 0
    private var session = -1

    var configured = false
        private set
    var running = false
        private set
    val hasRoom: Boolean get() = running && inFlight < window

    fun configure(maxUnacked: Int) {
        window = maxUnacked.coerceAtLeast(1)
        configured = true
    }

    fun start(configIndex: Int) {
        if (running || !configured) return
        running = true
        inFlight = 0
        session++
        send(Ids.MEDIA_START, ProtoWriter().int(1, session).int(2, configIndex).toByteArray())
    }

    fun stop() {
        if (!running) return
        running = false
        send(Ids.MEDIA_STOP, ByteArray(0))
    }

    fun data(payload: ByteArray, timestampUs: Long) {
        inFlight++
        val body = ByteArray(8 + payload.size)
        for (i in 0 until 8) body[i] = (timestampUs ushr (56 - 8 * i)).toByte()
        payload.copyInto(body, 8)
        send(Ids.MEDIA_DATA, body)
    }

    fun onAck(ack: ProtoMessage) {
        // A late ack for the stream before a stop says nothing about this one.
        if (ack.int(1)?.let { it != session } == true) return
        val count = ack.ints(3).size.takeIf { it > 0 } ?: ack.int(2)?.takeIf { it > 0 } ?: 1
        inFlight = (inFlight - count).coerceAtLeast(0)
    }
}
