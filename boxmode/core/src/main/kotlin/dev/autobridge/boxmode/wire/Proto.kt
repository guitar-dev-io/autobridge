package dev.autobridge.boxmode.wire

import java.io.ByteArrayOutputStream

/** The peer sent something that is not valid protocol. */
class ProtocolException(message: String) : Exception(message)

/**
 * Writes the protobuf wire format, field by field. Box Mode uses a few dozen fields, so spelling
 * them out keeps generated code, and anyone else's .proto files, out of the build.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun int(field: Int, value: Int) = long(field, value.toLong())

    fun long(field: Int, value: Long) = apply {
        varint((field.toLong() shl 3) or WIRE_VARINT)
        varint(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun bytes(field: Int, value: ByteArray) = apply {
        varint((field.toLong() shl 3) or WIRE_BYTES)
        varint(value.size.toLong())
        out.write(value, 0, value.size)
    }

    fun message(field: Int, build: ProtoWriter.() -> Unit) = bytes(field, ProtoWriter().apply(build).toByteArray())

    fun packedInts(field: Int, values: List<Int>) = apply {
        val packed = ProtoWriter()
        values.forEach { packed.varint(it.toLong()) }
        bytes(field, packed.toByteArray())
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun varint(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            out.write(((rest and 0x7F) or 0x80).toInt())
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }

    internal companion object {
        const val WIRE_VARINT = 0L
        const val WIRE_BYTES = 2L
    }
}

/** A parsed protobuf message: unknown fields are kept but ignored, the last scalar wins. */
class ProtoMessage private constructor(private val fields: Map<Int, List<Any>>) {
    fun long(field: Int): Long? = fields[field]?.lastOrNull { it is Long } as Long?
    fun int(field: Int): Int? = long(field)?.toInt()
    fun bool(field: Int): Boolean? = long(field)?.let { it != 0L }
    fun string(field: Int): String? = lastBytes(field)?.toString(Charsets.UTF_8)
    fun has(field: Int): Boolean = field in fields
    fun message(field: Int): ProtoMessage? = lastBytes(field)?.let(::parse)
    fun messages(field: Int): List<ProtoMessage> =
        fields[field].orEmpty().filterIsInstance<ByteArray>().map(::parse)

    /** A repeated integer, packed or not: both encodings are legal for the same field. */
    fun ints(field: Int): List<Int> = fields[field].orEmpty().flatMap { value ->
        when (value) {
            is Long -> listOf(value.toInt())
            is ByteArray -> Cursor(value).run { buildList { while (!atEnd) add(varint().toInt()) } }
            else -> emptyList()
        }
    }

    private fun lastBytes(field: Int) = fields[field]?.lastOrNull { it is ByteArray } as ByteArray?

    private class Cursor(private val data: ByteArray) {
        private var at = 0
        val atEnd: Boolean get() = at >= data.size

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (atEnd) throw ProtocolException("truncated varint")
                val byte = data[at++].toInt()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
            throw ProtocolException("varint too long")
        }

        fun take(count: Long): ByteArray {
            if (count < 0 || count > data.size - at) throw ProtocolException("field runs past the message")
            return data.copyOfRange(at, at + count.toInt()).also { at += count.toInt() }
        }
    }

    companion object {
        fun parse(data: ByteArray): ProtoMessage {
            val cursor = Cursor(data)
            val fields = HashMap<Int, MutableList<Any>>()
            while (!cursor.atEnd) {
                val tag = cursor.varint()
                val field = (tag ushr 3).toInt()
                if (field <= 0) throw ProtocolException("bad field number")
                val value: Any = when ((tag and 7).toInt()) {
                    0 -> cursor.varint()
                    1 -> cursor.take(8)
                    2 -> cursor.take(cursor.varint())
                    5 -> cursor.take(4)
                    else -> throw ProtocolException("unsupported wire type ${tag and 7}")
                }
                fields.getOrPut(field) { ArrayList(1) }.add(value)
            }
            return ProtoMessage(fields)
        }
    }
}
