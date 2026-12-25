package dev.autobridge.aareceiver

import java.io.ByteArrayOutputStream

/**
 * The few protobuf wire types Android Auto messages use, written and read by field number.
 *
 * A generated schema would be the usual way, but the session needs about fifteen small messages and
 * the published schemas carry licences this project cannot take in. Fields are named where they are
 * used.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long): ProtoWriter = apply {
        raw((field.toLong() shl 3) or WIRE_VARINT.toLong())
        raw(value)
    }

    /** Negative int32 values go out as ten-byte varints, as protobuf requires. */
    fun int(field: Int, value: Int): ProtoWriter = varint(field, value.toLong())
    fun bool(field: Int, value: Boolean): ProtoWriter = varint(field, if (value) 1 else 0)
    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun message(field: Int, build: ProtoWriter.() -> Unit): ProtoWriter = bytes(field, ProtoWriter().apply(build).toByteArray())

    fun bytes(field: Int, value: ByteArray): ProtoWriter = apply {
        raw((field.toLong() shl 3) or WIRE_BYTES.toLong())
        raw(value.size.toLong())
        out.write(value, 0, value.size)
    }

    fun packed(field: Int, values: List<Int>): ProtoWriter =
        bytes(field, ProtoWriter().apply { values.forEach { raw(it.toLong()) } }.toByteArray())

    private fun raw(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            out.write((rest.toInt() and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    internal companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_BYTES = 2
        const val WIRE_FIXED32 = 5
    }
}

fun proto(build: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(build).toByteArray()

/**
 * A parsed message: every field by number, in order. Unknown fields are kept and ignored, so a
 * newer phone that adds some does not break the parse.
 */
class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {
    fun long(field: Int): Long? = fields[field]?.lastOrNull { it is Long } as Long?
    fun int(field: Int): Int? = long(field)?.toInt()
    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull { it is ByteArray } as ByteArray?
    fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun message(field: Int): ProtoMessage? = bytes(field)?.let(::parse)
    fun messages(field: Int): List<ProtoMessage> = fields[field].orEmpty().filterIsInstance<ByteArray>().map(::parse)

    companion object {
        /** Throws [ProtocolException] on malformed input; never reads outside [data]. */
        fun parse(data: ByteArray): ProtoMessage {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            var at = 0
            fun varint(): Long {
                var value = 0L
                var shift = 0
                while (true) {
                    if (at >= data.size || shift > 63) throw ProtocolException("malformed varint")
                    val byte = data[at++].toInt()
                    value = value or ((byte and 0x7F).toLong() shl shift)
                    if (byte and 0x80 == 0) return value
                    shift += 7
                }
            }
            fun skip(count: Long) {
                if (count < 0 || count > data.size - at) throw ProtocolException("field runs past the message")
                at += count.toInt()
            }
            while (at < data.size) {
                val tag = varint()
                val field = (tag ushr 3).toInt()
                if (field <= 0) throw ProtocolException("bad field number")
                when ((tag and 7).toInt()) {
                    ProtoWriter.WIRE_VARINT -> fields.getOrPut(field, ::mutableListOf).add(varint())
                    ProtoWriter.WIRE_BYTES -> {
                        val length = varint()
                        val start = at
                        skip(length)
                        fields.getOrPut(field, ::mutableListOf).add(data.copyOfRange(start, at))
                    }
                    ProtoWriter.WIRE_FIXED64 -> skip(8)
                    ProtoWriter.WIRE_FIXED32 -> skip(4)
                    else -> throw ProtocolException("unsupported wire type")
                }
            }
            return ProtoMessage(fields)
        }
    }
}

/** The peer sent something that is not this protocol, or stopped following it. */
class ProtocolException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)
