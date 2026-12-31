package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.PlaceSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaceIndexTest {
    @get:Rule val folder = TemporaryFolder()

    // Zoom 14 round Siam in Bangkok.
    private val x = 12767
    private val y = 7561

    @Test fun tileOrderFollowsTheSpecification() {
        // Zoom 1: down, right, up along the curve.
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 1, 1 to 0), (0L..3L).map { TileArchive.spot(it, 1) })
        (0L until 4096).map { TileArchive.spot(it, 6) }.let { all ->
            assertEquals(4096, all.toSet().size)
            assertTrue(all.zipWithNext().all { (a, b) -> kotlin.math.abs(a.first - b.first) + kotlin.math.abs(a.second - b.second) == 1 })
        }
    }

    @Test fun findsThaiNamesInsideWordsWithoutMarksAndByEnglish() {
        val index = index()
        fun first(query: String, language: String = "th") = index.search(query, HERE, language, 5).firstOrNull()
        assertEquals("เซ็นทรัลเวิลด์", first("เซ็นทรัลเวิลด์")!!.name)
        assertEquals("เซ็นทรัลเวิลด์", first("เซนทรัล เวิลด")!!.name)
        assertEquals("เซ็นทรัลเวิลด์", first("เวิลด์")!!.name)
        assertEquals("เซ็นทรัลเวิลด์", first("central world")!!.name)
        assertEquals("CentralWorld", first("เซ็นทรัลเวิลด์", "en")!!.name)
        assertEquals("โรงพยาบาลตำรวจ", first("รพ.ตำรวจ")!!.name)
        assertEquals("W157482067", first("เซ็นทรัลเวิลด์")!!.osmId)
        assertEquals(PlaceSource.OFFLINE, first("เซ็นทรัลเวิลด์")!!.source)
        assertEquals("เซ็นทรัลเวิลด์, ปทุมวัน", first("เซ็นทรัลเวิลด์")!!.place.label)
        assertEquals(null, first("ไม่มีที่นี่"))
        assertEquals(null, first("ก"))
    }

    @Test fun aSecondWordMayNameTheTownButNotAnother() {
        val index = index()
        assertEquals(1, index.search("เซ็นทรัลเวิลด์ ปทุมวัน", HERE, "th", 5).size)
        assertEquals(0, index.search("เซ็นทรัลเวิลด์ เชียงใหม่", HERE, "th", 5).size)
    }

    @Test fun aTownInTheQueryIsWhereToLook() {
        val file = folder.newFile()
        fun line(name: String, at: String, kind: String, id: String) = "${PlaceText.squeeze(name)}\t$name\t\t$at\t$kind\t$id\n"
        file.writeText(line("ขอนแก่น", "16.43000,102.83000", "city", "N1") + "#\n" +
            line("โลตัส", "13.74700,100.53500", "supermarket", "N2") + line("โลตัส", "16.44000,102.82000", "supermarket", "N3") +
            line("เชลล์", "16.42000,102.82000", "fuel", "N4"))
        val index = PlaceIndex(file)
        assertEquals(listOf("N3"), index.search("โลตัส ขอนแก่น", HERE, "th", 5).map { it.osmId })
        assertEquals(listOf("N4"), index.search("ปั๊ม ขอนแก่น", HERE, "th", 5).map { it.osmId })
        assertEquals("N2", index.search("โลตัส", HERE, "th", 5).first().osmId)
    }

    @Test fun nearbyKeepsToTheKindAndTheRadius() {
        val index = index()
        assertEquals(listOf("ปตท."), index.nearby("fuel", HERE, "th", 5).map { it.name })
        assertEquals(0, index.nearby("fuel", GeoPoint(18.8, 98.9), "th", 5).size)
        assertEquals(0, index.nearby("fue", HERE, "th", 5).size)
    }

    @Test fun aNeighboursFeatureAndASecondPieceOfARoadAreLeftOut() {
        val lines = built().readLines()
        assertEquals(1, lines.count { "ถนนพระรามที่ 1" in it })
        assertFalse(lines.any { "ข้างเคียง" in it })
        assertEquals("#", lines[1])
    }

    @Test fun aLineAcrossTwoPartsOfTheFileIsFoundOnce() {
        val file = folder.newFile()
        file.bufferedWriter().use { out ->
            out.write("#\n")
            repeat(20_000) { out.write("${PlaceText.squeeze("ร้าน")}$it\tร้าน $it\t\t13.70000,100.50000\tshop\tN${it + 1}\n") }
        }
        val index = PlaceIndex(file)
        (0 until 20_000 step 997).forEach { assertEquals("N${it + 1}", index.search("ร้าน $it", null, "th", 1).single().osmId) }
        assertEquals("N20000", index.search("ร้าน 19999", null, "th", 1).single().osmId)
    }

    @Test fun aDamagedMapLeavesNoIndex() {
        val target = File(folder.root, PlaceIndex.FILE)
        val whole = archive().readBytes()
        listOf(whole.copyOf(60), whole.copyOf(whole.size - 40), ByteArray(300)).forEach { bytes ->
            val broken = folder.newFile().apply { writeBytes(bytes) }
            assertThrows(IOException::class.java) { PlaceIndex.build(broken, target) }
            assertFalse(target.exists())
        }
        assertThrows(IOException::class.java) { PlaceIndex.build(archive(), target) { true } }
        assertFalse(target.exists())
    }

    /** `AUTOBRIDGE_PMTILES=/path/map.pmtiles` tries a real map and says how long it takes. */
    @Test fun realMap() {
        val tiles = System.getenv("AUTOBRIDGE_PMTILES")?.let(::File)
        assumeTrue(tiles?.isFile == true)
        val target = File(folder.root, PlaceIndex.FILE)
        var began = System.nanoTime()
        fun ms() = ((System.nanoTime() - began) / 1_000_000).also { began = System.nanoTime() }
        PlaceIndex.build(tiles!!, target)
        println("built in ${ms()} ms, ${target.length() / 1024} KB, ${target.useLines { it.count() }} lines")
        val index = PlaceIndex(target)
        listOf("เซ็นทรัลเวิลด์", "เซนทรัลเวิลด", "รพ.ศิริราช", "วัดอรุณ", "เชียงใหม่", "7-eleven", "สยาม", "ถนนสุขุมวิท", "suvarnabhumi",
            "ร้าน", "โลตัส ขอนแก่น", "มหาลัยเกษตร", "ปั๊ม ขอนแก่น", "สนามบินสุวรรณภูมิ", "ดอนเมือง", "siam paragon", "ซ.อารีย์").forEach { query ->
            ms()
            val found = index.search(query, HERE, "th", 4)
            println("$query (${ms()} ms)")
            found.forEach { println("   ${it.place.label} [${it.kind} ${it.osmId}] ${it.place.point}") }
        }
        ms()
        listOf("fuel", "charging_station", "hospital", "atm", "hotel", "convenience", "toilets", "pharmacy", "supermarket", "police", "bank").forEach { kind ->
            println("$kind: " + index.nearby(kind, HERE, "th", 3).joinToString { it.place.label } + " (${ms()} ms)")
        }
    }

    private fun built() = File(folder.root, PlaceIndex.FILE).also { PlaceIndex.build(archive(), it) }
    private fun index() = PlaceIndex(built())

    // ----- A small archive, written by hand -----

    private class Out(val bytes: ByteArrayOutputStream = ByteArrayOutputStream()) {
        fun varint(value: Long) = apply {
            var rest = value
            while (rest ushr 7 != 0L) { bytes.write((rest and 0x7F or 0x80).toInt()); rest = rest ushr 7 }
            bytes.write(rest.toInt())
        }
        fun part(field: Int, part: ByteArray) = apply { varint(field * 8L + 2); varint(part.size.toLong()); bytes.write(part) }
        fun number(field: Int, value: Long) = apply { varint(field * 8L); varint(value) }
        fun done(): ByteArray = bytes.toByteArray()
    }

    private class Thing(val id: Long, val at: List<Pair<Int, Int>>, vararg val facts: Pair<String, String>)

    private fun layer(name: String, vararg things: Thing): ByteArray {
        val keys = things.flatMap { it.facts.map { f -> f.first } }.distinct()
        val values = things.flatMap { it.facts.map { f -> f.second } }.distinct()
        fun zig(v: Int) = ((v shl 1) xor (v shr 31)).toLong()
        val out = Out().number(15, 2).part(1, name.toByteArray())
        things.forEach { thing ->
            val shape = Out()
            var last = 0 to 0
            thing.at.forEachIndexed { i, p ->
                if (i == 0) shape.varint(9) else if (i == 1) shape.varint((thing.at.size - 1) * 8L + 2)
                shape.varint(zig(p.first - last.first)).varint(zig(p.second - last.second))
                last = p
            }
            val tags = Out().also { t -> thing.facts.forEach { t.varint(keys.indexOf(it.first).toLong()).varint(values.indexOf(it.second).toLong()) } }
            out.part(2, Out().number(1, thing.id).part(2, tags.done()).number(3, if (thing.at.size > 1) 2 else 1).part(4, shape.done()).done())
        }
        keys.forEach { out.part(3, it.toByteArray()) }
        values.forEach { out.part(4, Out().part(1, it.toByteArray()).done()) }
        return out.number(5, 4096).done()
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun archive(): File {
        val tile = gzip(Out()
            .part(3, layer("water", Thing(1, listOf(5 to 5), "name" to "คลอง")))
            .part(3, layer("poi",
                Thing(1574820672, listOf(100 to 100), "name" to "เซ็นทรัลเวิลด์", "name:en" to "CentralWorld", "subclass" to "mall"),
                Thing(112, listOf(300 to 300), "name" to "โรงพยาบาลตำรวจ", "class" to "hospital", "subclass" to "hospital"),
                Thing(121, listOf(700 to 900), "name" to "ปตท.", "subclass" to "fuel"),
                Thing(131, listOf(4100 to 900), "name" to "ข้างเคียง", "subclass" to "fuel")))
            .part(3, layer("transportation_name",
                Thing(0, listOf(10 to 10, 60 to 20, 90 to 30), "name" to "ถนนพระรามที่ 1", "class" to "primary"),
                Thing(0, listOf(900 to 10, 960 to 20), "name" to "ถนนพระรามที่ 1", "class" to "primary")))
            .part(3, layer("place", Thing(143, listOf(500 to 500), "name" to "ปทุมวัน", "class" to "suburb")))
            .done())
        val first = ((1L shl 28) - 1) / 3
        val at = first + (0L until (1L shl 28)).let { hilbert(x, y, 14) }
        val leaf = gzip(Out().varint(1).varint(at).varint(1).varint(tile.size.toLong()).varint(1).done())
        val root = gzip(Out().varint(1).varint(0).varint(0).varint(leaf.size.toLong()).varint(1).done())
        val header = ByteArray(127)
        "PMTiles".toByteArray().copyInto(header)
        header[7] = 3
        fun long(where: Int, value: Int) = (0..3).forEach { header[where + it] = (value ushr (8 * it)).toByte() }
        long(8, 127); long(16, root.size)
        long(40, 127 + root.size); long(48, leaf.size)
        long(56, 127 + root.size + leaf.size); long(64, tile.size)
        header[97] = 2; header[98] = 2; header[99] = 1; header[101] = 14
        return folder.newFile().apply { writeBytes(header + root + leaf + tile) }
    }

    /** The other way round from [TileArchive.spot], halving the square each time. */
    private fun hilbert(x: Int, y: Int, zoom: Int): Long {
        var low = 0L
        var size = 1L shl (2 * zoom)
        for (level in 1..zoom) {
            size /= 4
            low = (0..3).map { low + it * size }.first { start ->
                val (px, py) = TileArchive.spot(start, zoom)
                px shr (zoom - level) == x shr (zoom - level) && py shr (zoom - level) == y shr (zoom - level)
            }
        }
        return low
    }

    private companion object {
        val HERE = GeoPoint(13.7463, 100.5347)
    }
}
