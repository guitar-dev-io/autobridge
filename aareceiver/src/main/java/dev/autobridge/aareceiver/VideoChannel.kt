package dev.autobridge.aareceiver

import dev.autobridge.remotestream.H264Nal

/**
 * One display's media channel: setup, focus, the stream itself and its acknowledgements.
 *
 * Focus is the only control the receiver has over the stream. Giving it up (NATIVE) makes the phone
 * stop its encoder; taking it back (PROJECTED) starts a new one with fresh parameter sets and an
 * IDR frame. That is used three ways: to stop the stream while nothing shows it, to start it again,
 * and - there being no key-frame request in the protocol - to get a key frame after a loss.
 *
 * Not thread-safe; [ReceiverSession] calls it under its own lock.
 */
internal class VideoChannel(
    val role: DisplayRole,
    private val send: (type: Int, payload: ByteArray) -> Unit,
    private val onStream: (Boolean) -> Unit,
    private val onUnit: (ByteArray) -> Unit,
) {
    var isSetUp = false
        private set
    var isStreaming = false
        private set

    /** Whether something shows this picture right now. */
    private var wanted = true
    private var focused = false
    private var session = 0
    private var parameterSets: ByteArray? = null
    private var needKey = true
    private var refocusAt = 0L
    private var lastCycleMs = Long.MIN_VALUE / 2

    fun onMessage(type: Int, payload: ByteArray) {
        when (type) {
            SETUP -> {
                if (ProtoMessage.parse(payload).int(1) != Discovery.CODEC_H264) throw ProtocolException("phone chose a codec that was not offered")
                isSetUp = true
                send(CONFIG, proto { int(1, CONFIG_READY); int(2, MAX_UNACKED); int(3, 0) })
                focus(wanted)
            }
            START -> {
                session = ProtoMessage.parse(payload).int(1) ?: 0
                isStreaming = true
                needKey = true
                parameterSets = null
                onStream(true)
            }
            STOP -> {
                isStreaming = false
                onStream(false)
                if (refocusAt != 0L) refocus()
            }
            CODEC_CONFIG -> {
                parameterSets = payload
                ack()
            }
            DATA -> {
                if (payload.size < TIMESTAMP_BYTES) throw ProtocolException("media without a timestamp")
                deliver(payload.copyOfRange(TIMESTAMP_BYTES, payload.size))
                ack()
            }
            // Asked by the phone, e.g. when the driver leaves the projected screen: granted as asked.
            FOCUS_REQUEST -> focus((ProtoMessage.parse(payload).int(2) ?: FOCUS_PROJECTED) != FOCUS_NATIVE && wanted, unsolicited = false)
        }
    }

    private fun deliver(unit: ByteArray) {
        val types = H264Nal.types(unit)
        val key = H264Nal.TYPE_IDR in types
        if (H264Nal.TYPE_SPS in types && !key) {
            parameterSets = unit
            return
        }
        if (needKey && !key) return
        needKey = false
        // Every key frame carries its parameter sets, so a decoder can be started at any of them.
        val sets = parameterSets
        onUnit(if (key && H264Nal.TYPE_SPS !in types && sets != null) sets + unit else unit)
    }

    fun setWanted(value: Boolean) {
        if (wanted == value) return
        wanted = value
        refocusAt = 0
        if (isSetUp) focus(value)
    }

    /** Asks for a fresh key frame, at most once per [CYCLE_INTERVAL_MS]. Returns whether it did. */
    fun requestKeyFrame(nowMs: Long): Boolean {
        if (!isSetUp || !wanted || refocusAt != 0L || nowMs - lastCycleMs < CYCLE_INTERVAL_MS) return false
        lastCycleMs = nowMs
        needKey = true
        refocusAt = nowMs + STOP_WAIT_MS
        focus(false)
        return true
    }

    /** Takes focus back when the phone never answered the release with a STOP. */
    fun tick(nowMs: Long) {
        if (refocusAt != 0L && nowMs >= refocusAt) refocus()
    }

    private fun refocus() {
        refocusAt = 0
        if (wanted) focus(true)
    }

    private fun focus(projected: Boolean, unsolicited: Boolean = true) {
        focused = projected
        send(FOCUS, proto { int(1, if (projected) FOCUS_PROJECTED else FOCUS_NATIVE); bool(2, unsolicited) })
    }

    private fun ack() = send(ACK, proto { int(1, session); int(2, 1) })

    companion object {
        const val DATA = 0
        const val CODEC_CONFIG = 1
        const val SETUP = 0x8000
        const val START = 0x8001
        const val STOP = 0x8002
        const val CONFIG = 0x8003
        const val ACK = 0x8004
        const val FOCUS_REQUEST = 0x8007
        const val FOCUS = 0x8008
        const val FOCUS_PROJECTED = 1
        const val FOCUS_NATIVE = 2
        const val CONFIG_READY = 2
        const val TIMESTAMP_BYTES = 8

        /** Frames the phone may have in flight. Small, so a slow decoder slows the phone's encoder
         *  down instead of building up a queue that can only be shown late. */
        const val MAX_UNACKED = 4
        const val STOP_WAIT_MS = 500L
        const val CYCLE_INTERVAL_MS = 2_000L
    }
}
