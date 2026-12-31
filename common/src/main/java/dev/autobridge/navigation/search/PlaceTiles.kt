package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.GeoPoint
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sinh

/** Protocol Buffers' wire format, as far as directories and vector tiles need it. */
internal class Wire(val data: ByteArray, var at: Int = 0, val end: Int = data.size) {
    val more get() = at < end

    fun varint(): Long {
        var value = 0L
        var shift = 0
        while (true) {
            if (at >= end || shift > 63) throw IOException("bad varint")
            val byte = data[at++].toInt()
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte >= 0) return value
            shift += 7
        }
    }

    fun signed(): Int = varint().toInt().let { (it ushr 1) xor -(it and 1) }

    /** The bytes of a length-delimited field, as a reader of their own. */
    fun part(): Wire {
        val length = varint()
        if (length < 0 || length > end - at) throw IOException("bad length")
        return Wire(data, at, at + length.toInt()).also { at += length.toInt() }
    }

    fun text() = part().let { String(data, it.at, it.end - it.at, Charsets.UTF_8) }

    fun skip(type: Int) {
        when (type) {
            0 -> varint()
            1 -> at += 8
            2 -> part()
            5 -> at += 4
            else -> throw IOException("bad field")
        }
        if (at > end) throw IOException("cut short")
    }
}

/** A PMTiles 3 archive read front to back, for its deepest zoom. Written from the published specification. */
internal class TileArchive(file: File) : Closeable {
    private val input = RandomAccessFile(file, "r")
    private val header = read(0, 127)
    private val root: Wire
    private val leaves = long(40)
    private val tiles = long(56)
    private val packed: Boolean
    val zoom = header[101].toInt()

    init {
        if (String(header, 0, 7, Charsets.US_ASCII) != "PMTiles" || header[7].toInt() != 3) throw IOException("not PMTiles 3")
        // 1 is none, 2 gzip; tiles of type 1 are vector tiles.
        if (header[97].toInt() !in 1..2 || header[98].toInt() !in 1..2 || header[99].toInt() != 1) throw IOException("unsupported tiles")
        packed = header[98].toInt() == 2
        root = directory(long(8), long(16))
    }

    private fun long(at: Int) = (7 downTo 0).fold(0L) { value, i -> (value shl 8) or (header[at + i].toLong() and 0xFF) }

    private fun read(at: Long, length: Int): ByteArray {
        if (length < 0 || at < 0 || at + length > input.length()) throw IOException("outside the file")
        return ByteArray(length).also { input.seek(at); input.readFully(it) }
    }

    private fun unpack(bytes: ByteArray) = GZIPInputStream(bytes.inputStream(), 32 * 1024).use { it.readBytes() }

    private fun directory(at: Long, length: Long): Wire {
        if (length > MAX_BYTES) throw IOException("directory too large")
        val bytes = read(at, length.toInt())
        return Wire(if (header[97].toInt() == 2) unpack(bytes) else bytes)
    }

    /** Every different tile of the deepest zoom, once. */
    fun each(visit: (x: Int, y: Int, tile: Wire) -> Unit) = walk(root, 0, visit)

    private fun walk(wire: Wire, depth: Int, visit: (Int, Int, Wire) -> Unit) {
        val count = wire.varint().toInt()
        if (count < 0 || count > wire.end) throw IOException("bad directory")
        var last = 0L
        val ids = LongArray(count) { last += wire.varint(); last }
        val runs = LongArray(count) { wire.varint() }
        val lengths = LongArray(count) { wire.varint() }
        val offsets = LongArray(count)
        for (i in 0 until count) {
            val value = wire.varint()
            offsets[i] = if (value == 0L && i > 0) offsets[i - 1] + lengths[i - 1] else value - 1
        }
        val first = ((1L shl (2 * zoom)) - 1) / 3
        for (i in 0 until count) {
            if (lengths[i] > MAX_BYTES) throw IOException("tile too large")
            if (runs[i] == 0L) {
                if (depth > 3) throw IOException("directories too deep")
                // The deepest zoom is at the end: a leaf that ends before it holds nothing wanted.
                if (i + 1 < count && ids[i + 1] <= first) continue
                walk(directory(leaves + offsets[i], lengths[i]), depth + 1, visit)
            } else if (ids[i] >= first) {
                val (x, y) = spot(ids[i] - first, zoom)
                val bytes = read(tiles + offsets[i], lengths[i].toInt())
                visit(x, y, Wire(if (packed) unpack(bytes) else bytes))
            }
        }
    }

    override fun close() = input.close()

    companion object {
        private const val MAX_BYTES = 16L * 1024 * 1024

        /** The tile at place [index] along the Hilbert curve through a whole zoom. */
        fun spot(index: Long, zoom: Int): Pair<Int, Int> {
            var x = 0L
            var y = 0L
            var rest = index
            var side = 1L
            while (side < (1L shl zoom)) {
                val right = 1 and (rest / 2).toInt()
                val up = 1 and (rest xor right.toLong()).toInt()
                if (up == 0) {
                    if (right == 1) {
                        x = side - 1 - x
                        y = side - 1 - y
                    }
                    val swap = x
                    x = y
                    y = swap
                }
                x += side * right
                y += side * up
                rest /= 4
                side *= 2
            }
            return x.toInt() to y.toInt()
        }
    }
}

/** A named thing in a vector tile. */
internal class TileFeature(val layer: String, val id: Long, val facts: Map<String, String>, val point: GeoPoint)

/** The features of [layers] that belong to one tile; those only reaching over its edge are the neighbour's. */
internal fun Wire.features(x: Int, y: Int, zoom: Int, layers: Set<String>, keep: Set<String>, visit: (TileFeature) -> Unit) {
    while (more) {
        val key = varint().toInt()
        if (key == 26) part().layer(x, y, zoom, layers, keep, visit) else skip(key and 7)
    }
}

private fun Wire.layer(x: Int, y: Int, zoom: Int, layers: Set<String>, keep: Set<String>, visit: (TileFeature) -> Unit) {
    var name = ""
    var extent = 4096
    val features = ArrayList<Wire>()
    val keys = ArrayList<String>()
    val values = ArrayList<Wire>()
    while (more) {
        val key = varint().toInt()
        when (key) {
            10 -> name = text().also { if (it !in layers) return }
            18 -> features += part()
            26 -> keys += text()
            34 -> values += part()
            40 -> extent = varint().toInt()
            else -> skip(key and 7)
        }
    }
    if (name !in layers || extent <= 0) return
    val scale = 1.0 / (1L shl zoom)
    for (feature in features) {
        var id = 0L
        var shape: Wire? = null
        val facts = HashMap<String, String>()
        while (feature.more) {
            val key = feature.varint().toInt()
            when (key) {
                8 -> id = feature.varint()
                18 -> feature.part().let { tags ->
                    while (tags.more) {
                        val label = keys.getOrNull(tags.varint().toInt())
                        val value = tags.varint().toInt()
                        // Only words are kept; numbers and switches say nothing to search by.
                        if (label in keep) values.getOrNull(value)?.let { Wire(it.data, it.at, it.end) }
                            ?.let { if (it.varint() == 10L) facts[label!!] = it.text() }
                    }
                }
                34 -> shape = feature.part()
                else -> feature.skip(key and 7)
            }
        }
        if (facts.isEmpty()) continue
        val (px, py) = shape?.middle() ?: continue
        if (px !in 0 until extent || py !in 0 until extent) continue
        val lon = (x + px.toDouble() / extent) * scale * 360 - 180
        val lat = Math.toDegrees(atan(sinh(PI * (1 - 2 * (y + py.toDouble() / extent) * scale))))
        visit(TileFeature(name, id, facts, GeoPoint(lat, lon)))
    }
}

/** The point itself, or the middle corner of a line. */
private fun Wire.middle(): Pair<Int, Int>? {
    var px = 0
    var py = 0
    val corners = ArrayList<Pair<Int, Int>>()
    while (more) {
        val command = varint().toInt()
        if (command and 7 == 7) continue
        repeat(command ushr 3) {
            px += signed()
            py += signed()
            corners += px to py
        }
    }
    return corners.getOrNull(corners.size / 2)
}
