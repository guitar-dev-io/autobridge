package dev.autobridge.navigation.offline

import dev.autobridge.navigation.route.Coverage
import dev.autobridge.navigation.route.GeoPoint
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private val BANGKOK = GeoPoint(13.75, 100.50)
private val AYUTTHAYA = GeoPoint(14.35, 100.57)
private val BOX = Bounds(100.0, 13.0, 101.0, 15.0)

private fun path(tile: Int) = "%09d".format(tile).chunked(3).joinToString("/", "2/", ".gph")
private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
private fun item(id: String, kind: PackageKind = PackageKind.ROUTING, version: String = "th-1", bytes: ByteArray = ByteArray(1), url: String = "") =
    RegionPackage(id, kind, url, bytes.size.toLong(), bytes.size.toLong(), sha(bytes), version)

class TileGridTest {
    @Test
    fun numbersMatchValhalla() {
        // Andorra, in Valhalla Mobile's own test data: 2/000/763/925.gph.
        assertEquals(763925, TileGrid.tile(GeoPoint(42.5, 1.4)))
        assertEquals(763925, TileGrid.fromPath("2/000/763/925.gph"))
        assertNull(TileGrid.fromPath("1/047/701.gph"))
    }

    @Test
    fun aLineNamesEveryTileOnIt() {
        val tiles = TileGrid.between(BANGKOK, AYUTTHAYA)
        assertTrue(TileGrid.tile(BANGKOK) in tiles && TileGrid.tile(AYUTTHAYA) in tiles)
        assertEquals(3, tiles.size)
    }
}

class RegionStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { RegionStore(File(folder.root, "offline")) }
    private val line = TileGrid.between(BANGKOK, AYUTTHAYA).toList()

    private fun zip(vararg files: Pair<String, String>): File = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            files.forEach { (name, text) ->
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
            }
        }
    }

    private fun roads(vararg tiles: Int, contents: String = "tile", known: List<Int> = line) =
        zip("graph.txt" to known.joinToString("\n"), *tiles.map { "tiles/${path(it)}" to "$contents $it" }.toTypedArray())

    private fun coverage() = store.graphFor(listOf(BANGKOK, AYUTTHAYA))?.coverage(listOf(BANGKOK, AYUTTHAYA)) ?: Coverage.NONE

    @Test
    fun neighboursOfOneBuildJoinUp() {
        store.install(item("south"), BOX, roads(line[0], line[1]))
        assertEquals(Coverage.NONE, coverage())
        store.install(item("north"), BOX, roads(line[1], line[2]))
        assertEquals(Coverage.FULL, coverage())
        // The shared tile stays for the region that still needs it.
        store.delete("south", PackageKind.ROUTING)
        assertEquals(Coverage.FULL, store.graphFor(listOf(AYUTTHAYA))!!.coverage(listOf(AYUTTHAYA)))
        assertEquals(emptySet<String>(), store.damaged())
        store.delete("north", PackageKind.ROUTING)
        assertEquals(0, store.usedBytes())
    }

    @Test
    fun aRegionMissingOnTheWayIsPartial() {
        store.install(item("ends"), BOX, roads(line[0], line[2]))
        assertEquals(Coverage.PARTIAL, coverage())
    }

    @Test
    fun seaOnTheWayIsNotMissing() {
        store.install(item("ends"), BOX, roads(line[0], line[2], known = listOf(line[0], line[2])))
        assertEquals(Coverage.FULL, coverage())
    }

    @Test
    fun differentBuildsDoNotJoinUp() {
        store.install(item("south", version = "th-1"), BOX, roads(line[0], line[1]))
        store.install(item("north", version = "th-2"), BOX, roads(line[1], line[2]))
        assertEquals(Coverage.NONE, coverage())
        // Updating the old one joins them, and leaves nothing of the old build behind.
        store.install(item("south", version = "th-2"), BOX, roads(line[0], line[1]))
        assertEquals(Coverage.FULL, coverage())
        assertEquals(setOf("th-2"), store.installed().map { it.version }.toSet())
        assertFalse(File(folder.root, "offline/routing/th-1").exists())
    }

    @Test
    fun aLostOrChangedTileIsFoundAndRepaired() {
        store.install(item("all"), BOX, roads(*line.toIntArray()))
        val tiles = File(folder.root, "offline/routing/th-1/tiles")
        File(tiles, path(line[1])).writeText("tile ${line[1]}".reversed())
        assertEquals(setOf("all"), store.damaged())
        File(tiles, path(line[1])).delete()
        store.reload()
        assertEquals(Coverage.PARTIAL, coverage())
        store.install(item("all"), BOX, roads(*line.toIntArray()))
        assertEquals(emptySet<String>(), store.damaged())
        assertEquals(Coverage.FULL, coverage())
    }

    @Test
    fun aBadArchiveChangesNothing() {
        store.install(item("south"), BOX, roads(line[0]))
        for (bad in listOf(
            zip("graph.txt" to "1", "tiles/../../../escaped.gph" to "x"),
            zip("graph.txt" to "1"),
            zip("tiles/${path(line[1])}" to "x"),
            folder.newFile().apply { writeText("not a zip") }
        )) try {
            store.install(item("north"), BOX, bad)
            fail("accepted ${bad.name}")
        } catch (expected: IOException) {
        }
        assertEquals(listOf("south"), store.installed().map { it.regionId })
        assertFalse(folder.root.walk().any { it.name == "escaped.gph" })
        assertEquals(emptySet<String>(), store.damaged())
    }

    @Test
    fun theMapThatReachesFurthestWins() {
        val file = "map.pmtiles" to "map"
        store.install(item("country", PackageKind.MAP), Bounds(97.0, 5.0, 106.0, 21.0), zip(file))
        store.install(item("city", PackageKind.MAP, "th-2"), BOX, zip(file, "fonts/Noto Sans Regular/0-255.pbf" to "a"))
        assertEquals("country", store.mapFor(BANGKOK)!!.regionId)
        assertEquals("country", store.mapFor(GeoPoint(18.8, 98.98))!!.regionId)
        assertNull(store.mapFor(GeoPoint(35.0, 139.0)))
        store.delete("country", PackageKind.MAP)
        assertEquals("city", store.mapFor(BANGKOK)!!.regionId)
        // A new start reads the same from the disk.
        assertEquals("city", RegionStore(File(folder.root, "offline")).apply { reload() }.mapFor(BANGKOK)!!.regionId)
    }
}

class CatalogTest {
    private fun json(sha: String = "a".repeat(64), id: String = "th-10", format: Int = 1) = """{"format":$format,"attribution":"OSM","regions":[
        {"id":"$id","names":{"en":"Bangkok","th":"กรุงเทพ"},"group":"Thailand","bbox":[100,13,101,14],"packages":{
        "routing":{"url":"r.zip","bytes":10,"unpacked_bytes":20,"sha256":"$sha","version":"th-1"}}}]}"""

    @Test
    fun reads() {
        val region = OfflineCatalog.parse(json(), "https://host.example/maps/catalog.json")!!.regions.single()
        assertEquals("กรุงเทพ", region.name("th"))
        assertEquals("Bangkok", region.name("de"))
        assertEquals("https://host.example/maps/r.zip", region.find(PackageKind.ROUTING)!!.url)
        assertNull(region.find(PackageKind.MAP))
    }

    @Test
    fun refusesWhatItCannotTrust() {
        val base = "https://host.example/catalog.json"
        assertNull(OfflineCatalog.parse(json(sha = "short"), base))
        assertNull(OfflineCatalog.parse(json(id = "../up"), base))
        assertNull(OfflineCatalog.parse(json(format = 2), base))
        assertNull(OfflineCatalog.parse("<html>", base))
    }
}

class PackageDownloaderTest {
    @get:Rule val folder = TemporaryFolder()
    private val data = ByteArray(300_000) { (it * 31).toByte() }
    private val ranges = mutableListOf<String?>()
    private var honourRanges = true
    private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val url = "http://127.0.0.1:${server.localPort}/p.zip"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching { server.accept().use(::answer) }
        }
    }

    private fun answer(socket: Socket) {
        val lines = generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
        val out = socket.getOutputStream()
        if ("/p.zip" !in lines.first()) return out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        val range = lines.firstOrNull { it.startsWith("Range: ") }?.removePrefix("Range: ")
        ranges += range
        val from = range?.takeIf { honourRanges }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
        out.write("HTTP/1.1 ${if (from > 0) "206 Partial Content" else "200 OK"}\r\nContent-Length: ${data.size - from}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(data, from, data.size - from)
    }

    private val downloader by lazy { PackageDownloader(folder.root, "test") { Long.MAX_VALUE / 2 } }

    @After fun stop() = server.close()

    private fun error(block: () -> Unit): DownloadError? = try {
        block()
        null
    } catch (e: DownloadException) {
        e.error
    }

    @Test
    fun resumesWhereItStopped() {
        val wanted = item("a", bytes = data, url = url)
        var seen = 0L
        try {
            downloader.fetch(wanted, { seen < 100_000 }) { seen = it }
            fail("did not stop")
        } catch (expected: DownloadStopped) {
        }
        val kept = downloader.partial(wanted).length()
        assertTrue(kept in 1 until data.size)
        assertTrue(downloader.fetch(wanted, { true }) {}.readBytes().contentEquals(data))
        assertEquals(listOf(null, "bytes=$kept-"), ranges)
    }

    @Test
    fun startsOverWhenTheServerCannotResume() {
        honourRanges = false
        val wanted = item("a", bytes = data, url = url)
        downloader.partial(wanted).writeBytes(ByteArray(1000))
        assertTrue(downloader.fetch(wanted, { true }) {}.readBytes().contentEquals(data))
    }

    @Test
    fun aWrongFileIsNotKept() {
        val wanted = item("a", bytes = data, url = url).copy(sha256 = "0".repeat(64))
        assertEquals(DownloadError.CHECKSUM, error { downloader.fetch(wanted, { true }) {} })
        assertFalse(downloader.partial(wanted).exists())
    }

    @Test
    fun failuresAreTyped() {
        val wanted = item("a", bytes = data, url = url)
        assertEquals(DownloadError.SERVER, error { downloader.fetch(wanted.copy(url = url.replace("/p.zip", "/q")), { true }) {} })
        assertEquals(DownloadError.NETWORK, error { downloader.fetch(wanted.copy(url = "http://127.0.0.1:1/p.zip"), { true }) {} })
        assertEquals(DownloadError.NO_SPACE, error { PackageDownloader(folder.root, "test") { 1000 }.fetch(wanted, { true }) {} })
    }
}
