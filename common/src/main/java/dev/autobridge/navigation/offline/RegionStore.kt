package dev.autobridge.navigation.offline

import dev.autobridge.navigation.route.Coverage
import dev.autobridge.navigation.route.GeoPoint
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** An installed package. */
data class InstalledPackage(val regionId: String, val kind: PackageKind, val version: String, val bytes: Long)

/** An installed map: one PMTiles file and the fonts its labels need. */
data class InstalledMap(val regionId: String, val bounds: Bounds, val tiles: File, val fonts: File)

/**
 * The downloaded regions on disk. Blocking; every method may be called from any thread.
 *
 * ```
 * routing/<version>/tiles/2/000/762/485.gph   road tiles, shared by the regions that need them
 * routing/<version>/graph.txt                 every tile that build has, installed or not
 * routing/<version>/regions/<id>.txt          "path size crc" of one region's tiles
 * maps/<id>/map.pmtiles, fonts/, map.txt
 * ```
 *
 * Neighbouring regions share the tiles on their border. Because all of them were cut from one
 * build the copies are identical, and a route crosses from one region into the next as if they
 * had been downloaded together.
 */
class RegionStore(root: File) {
    private val routing = File(root, "routing")
    private val maps = File(root, "maps")

    @Volatile private var graphs: List<Graph>? = null
    @Volatile private var installedMaps: List<InstalledMap>? = null

    /** The road tiles of one build. */
    class Graph internal constructor(val version: String, val tileDir: File, internal val present: Set<Int>, private val known: Set<Int>) {
        fun coverage(points: List<GeoPoint>): Coverage {
            if (points.any { TileGrid.tile(it) !in present }) return Coverage.NONE
            // A tile the build does not have either is sea, or another country: nothing is missing.
            val gap = points.zipWithNext().any { (a, b) -> TileGrid.between(a, b).any { it !in present && it in known } }
            return if (gap) Coverage.PARTIAL else Coverage.FULL
        }
    }

    private class Entry(val path: String, val size: Long, val crc: Long) {
        fun line() = "$path $size ${crc.toString(16)}"
    }

    fun installed(): List<InstalledPackage> {
        val roads = routing.dirs().flatMap { graph ->
            File(graph, "regions").list().orEmpty().filter { it.endsWith(".txt") }.sorted().map { name ->
                val id = name.removeSuffix(".txt")
                InstalledPackage(id, PackageKind.ROUTING, graph.name, entries(graph, id).sumOf { it.size })
            }
        }
        val drawn = maps.dirs().mapNotNull { dir ->
            val version = runCatching { File(dir, "map.txt").readLines().first() }.getOrNull() ?: return@mapNotNull null
            InstalledPackage(dir.name, PackageKind.MAP, version, dir.walkTopDown().filter { it.isFile }.sumOf { it.length() })
        }
        return roads + drawn
    }

    fun usedBytes(): Long = (routing.walkTopDown() + maps.walkTopDown()).filter { it.isFile }.sumOf { it.length() }

    /** The build that covers [points] best, or null when none has all of them. */
    fun graphFor(points: List<GeoPoint>): Graph? = loadGraphs().map { it to it.coverage(points) }
        .filter { it.second != Coverage.NONE }.maxByOrNull { it.second }?.first

    private fun loadGraphs(): List<Graph> = graphs ?: synchronized(this) {
        graphs ?: routing.dirs().mapNotNull { dir ->
            // Only tiles that are really there count, so one that went missing reads as a gap.
            val present = File(dir, "regions").list().orEmpty().flatMap { entries(dir, it.removeSuffix(".txt")) }
                .filter { File(dir, "tiles/${it.path}").length() == it.size }.mapNotNullTo(HashSet()) { TileGrid.fromPath(it.path) }
            val known = runCatching { File(dir, "graph.txt").readLines().mapNotNullTo(HashSet()) { it.toIntOrNull() } }.getOrDefault(HashSet())
            Graph(dir.name, File(dir, "tiles"), present, known).takeIf { present.isNotEmpty() }
        }.sortedByDescending { it.version }.also { graphs = it }
    }

    /** From memory only, so a screen may ask while it draws; [reload] fills it. */
    fun coverageNow(point: GeoPoint): Coverage =
        graphs.orEmpty().maxOfOrNull { it.coverage(listOf(point)) } ?: Coverage.NONE

    /** From memory only, like [coverageNow]. The one that reaches furthest: a map that changes on the way is drawn anew. */
    fun mapFor(point: GeoPoint): InstalledMap? =
        installedMaps.orEmpty().filter { point in it.bounds }.maxByOrNull { it.bounds.area }

    /** Every installed map, from memory only. */
    fun maps(): List<InstalledMap> = installedMaps.orEmpty()

    /** Reads the disk again. A path already handed out stays valid until its files are deleted. */
    fun reload() {
        synchronized(this) {
            graphs = null
            loadGraphs()
            installedMaps = maps.dirs().mapNotNull { dir ->
                val lines = runCatching { File(dir, "map.txt").readLines() }.getOrNull() ?: return@mapNotNull null
                val bounds = lines.getOrNull(1)?.let(Bounds::parse) ?: return@mapNotNull null
                InstalledMap(dir.name, bounds, File(dir, MAP_FILE), File(dir, "fonts")).takeIf { it.tiles.isFile }
            }
        }
    }

    /**
     * Unpacks a verified download and takes over from the version before it. Nothing counts as
     * installed until the last step, and a failure leaves what was there before.
     */
    @Throws(IOException::class)
    fun install(item: RegionPackage, bounds: Bounds, archive: File, cancelled: () -> Boolean = { false }) = synchronized(this) {
        try {
            if (item.kind == PackageKind.ROUTING) installRoads(item, archive, cancelled) else installMap(item, bounds, archive, cancelled)
        } finally {
            reload()
        }
    }

    private fun installRoads(item: RegionPackage, archive: File, cancelled: () -> Boolean) {
        val graph = File(routing, item.version)
        val listed = ArrayList<Entry>()
        try {
            ZipFile(archive).use { zip ->
                val index = zip.getEntry("graph.txt") ?: throw IOException("no graph.txt")
                for (entry in zip.entries()) {
                    if (cancelled()) throw IOException("cancelled")
                    val path = entry.name.removePrefix("tiles/")
                    if (path == entry.name || entry.isDirectory) continue
                    if (!TILE.matches(path)) throw IOException("unexpected file ${entry.name}")
                    val target = File(graph, "tiles/$path")
                    listed += Entry(path, entry.size, entry.crc)
                    if (target.length() == entry.size && crc(target) == entry.crc) continue
                    zip.getInputStream(entry).use { write(it, target) }
                    if (target.length() != entry.size) throw IOException("short tile $path")
                }
                if (listed.isEmpty()) throw IOException("no tiles")
                zip.getInputStream(index).use { write(it, File(graph, "graph.txt")) }
            }
            writeText(File(graph, "regions/${item.regionId}.txt"), listed.joinToString("\n") { it.line() })
        } catch (error: Exception) {
            sweep(graph)
            throw error as? IOException ?: IOException(error)
        }
        routing.dirs().filter { it.name != item.version }.forEach { removeRoads(it, item.regionId) }
    }

    private fun installMap(item: RegionPackage, bounds: Bounds, archive: File, cancelled: () -> Boolean) {
        val target = File(maps, item.regionId)
        val fresh = File(maps, ".${item.regionId}.new")
        fresh.deleteRecursively()
        try {
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) {
                    if (cancelled()) throw IOException("cancelled")
                    if (entry.isDirectory) continue
                    if (entry.name != MAP_FILE && !FONT.matches(entry.name)) throw IOException("unexpected file ${entry.name}")
                    zip.getInputStream(entry).use { write(it, File(fresh, entry.name)) }
                }
            }
            if (!File(fresh, MAP_FILE).isFile) throw IOException("no map")
            writeText(File(fresh, "map.txt"), "${item.version}\n$bounds")
            target.deleteRecursively()
            if (!fresh.renameTo(target)) throw IOException("cannot move the map into place")
        } catch (error: Exception) {
            fresh.deleteRecursively()
            throw error as? IOException ?: IOException(error)
        }
    }

    fun delete(regionId: String, kind: PackageKind) = synchronized(this) {
        if (kind == PackageKind.MAP) File(maps, regionId).deleteRecursively()
        else routing.dirs().forEach { removeRoads(it, regionId) }
        reload()
    }

    private fun removeRoads(graph: File, regionId: String) {
        if (File(graph, "regions/$regionId.txt").delete()) sweep(graph)
    }

    /** Deletes the tiles no installed region lists, and the build itself once it has no region. */
    private fun sweep(graph: File) {
        val regions = File(graph, "regions").list().orEmpty().filter { it.endsWith(".txt") }
        if (regions.isEmpty()) {
            graph.deleteRecursively()
            return
        }
        val wanted = regions.flatMapTo(HashSet()) { name -> entries(graph, name.removeSuffix(".txt")).map { it.path } }
        val tiles = File(graph, "tiles")
        tiles.walkBottomUp().forEach { file ->
            if (file.isDirectory) file.delete() // Only succeeds once it is empty.
            else if (file.relativeTo(tiles).invariantSeparatorsPath !in wanted) file.delete()
        }
    }

    /** The regions with a road tile that is missing or whose contents changed. Reads every byte. */
    fun damaged(): Set<String> = routing.dirs().flatMapTo(HashSet()) { graph ->
        File(graph, "regions").list().orEmpty().map { it.removeSuffix(".txt") }.filter { id ->
            val entries = entries(graph, id)
            entries.isEmpty() || entries.any { File(graph, "tiles/${it.path}").let { f -> f.length() != it.size || crc(f) != it.crc } }
        }
    }

    /** The regions with a road tile that is gone or has the wrong size. Quick: only asks for the sizes. */
    fun incomplete(): Set<String> = routing.dirs().flatMapTo(HashSet()) { graph ->
        File(graph, "regions").list().orEmpty().map { it.removeSuffix(".txt") }.filter { id ->
            val entries = entries(graph, id)
            entries.isEmpty() || entries.any { File(graph, "tiles/${it.path}").length() != it.size }
        }
    }

    private fun entries(graph: File, regionId: String): List<Entry> = runCatching {
        File(graph, "regions/$regionId.txt").readLines().map { line ->
            val (path, size, crc) = line.split(' ')
            Entry(path, size.toLong(), crc.toLong(16))
        }
    }.getOrDefault(emptyList())

    private fun write(from: java.io.InputStream, to: File) {
        to.parentFile?.mkdirs()
        val part = File(to.path + ".tmp")
        part.outputStream().use { from.copyTo(it, 64 * 1024) }
        if (!part.renameTo(to)) throw IOException("cannot write ${to.name}")
    }

    private fun writeText(to: File, text: String) = write(text.byteInputStream(), to)

    private fun crc(file: File): Long {
        val sum = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                sum.update(buffer, 0, read)
            }
        }
        return sum.value
    }

    private fun File.dirs(): List<File> = listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.sortedBy { it.name }.orEmpty()

    private companion object {
        const val MAP_FILE = "map.pmtiles"
        // Whole names only, so nothing in an archive can point outside its folder.
        val TILE = Regex("[0-2](/[0-9]{3}){2,3}\\.gph")
        val FONT = Regex("fonts/[A-Za-z0-9 ]+/[0-9]+-[0-9]+\\.pbf")
    }
}
