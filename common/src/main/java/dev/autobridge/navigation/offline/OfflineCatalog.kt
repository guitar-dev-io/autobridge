package dev.autobridge.navigation.offline

import dev.autobridge.navigation.route.GeoPoint
import java.net.URI
import org.json.JSONException
import org.json.JSONObject

/** The two things a region can have on the phone. They are downloaded, updated and deleted apart. */
enum class PackageKind { ROUTING, MAP }

/** One file to download. */
data class RegionPackage(
    val regionId: String,
    val kind: PackageKind,
    val url: String,
    val bytes: Long,
    /** Room it takes once unpacked. */
    val unpackedBytes: Long,
    val sha256: String,
    /**
     * Which build it comes from. Road tiles of different regions fit together only when they were
     * cut from the same build, so this is also the folder they share.
     */
    val version: String
) {
    val key: String get() = "$regionId-${kind.name.lowercase()}"
}

data class OfflineRegion(
    val id: String,
    /** By language tag; `en` is always there. */
    val names: Map<String, String>,
    val group: String,
    val bounds: Bounds,
    val packages: List<RegionPackage>
) {
    fun name(language: String) = names[language] ?: names.getValue("en")
    fun find(kind: PackageKind) = packages.firstOrNull { it.kind == kind }
}

data class Bounds(val west: Double, val south: Double, val east: Double, val north: Double) {
    operator fun contains(p: GeoPoint) = p.lat in south..north && p.lon in west..east
    val area: Double get() = (east - west) * (north - south)

    override fun toString() = "$west,$south,$east,$north"

    companion object {
        fun parse(text: String): Bounds? = text.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            .takeIf { it.size == 4 }?.let { Bounds(it[0], it[1], it[2], it[3]) }
    }
}

/** What a server of region files offers: `catalog.json`, written by tools/offline-regions. */
data class OfflineCatalog(val attribution: String, val regions: List<OfflineRegion>) {
    companion object {
        const val FORMAT = 1
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        private val SHA = Regex("[0-9a-f]{64}")

        /** Addresses inside may be relative to [baseUrl]. Null when it is not a catalog this app reads. */
        fun parse(json: String, baseUrl: String): OfflineCatalog? = try {
            val root = JSONObject(json)
            if (root.getInt("format") != FORMAT) null else {
                val list = root.getJSONArray("regions")
                OfflineCatalog(root.optString("attribution"), (0 until list.length()).map { region(list.getJSONObject(it), baseUrl) })
            }
        } catch (error: JSONException) {
            null
        } catch (error: IllegalArgumentException) {
            null
        }

        private fun region(json: JSONObject, baseUrl: String): OfflineRegion {
            val id = json.getString("id").also { require(ID.matches(it)) { "bad id" } }
            val names = json.getJSONObject("names")
            val box = json.getJSONArray("bbox")
            val packages = json.getJSONObject("packages")
            return OfflineRegion(
                id = id,
                names = names.keys().asSequence().associateWith { names.getString(it) }.also { require("en" in it) { "no name" } },
                group = json.optString("group"),
                bounds = Bounds(box.getDouble(0), box.getDouble(1), box.getDouble(2), box.getDouble(3)),
                packages = PackageKind.entries.mapNotNull { kind ->
                    packages.optJSONObject(kind.name.lowercase())?.let { item ->
                        RegionPackage(
                            regionId = id, kind = kind,
                            url = URI(baseUrl).resolve(item.getString("url")).toString(),
                            bytes = item.getLong("bytes").also { require(it > 0) { "bad size" } },
                            unpackedBytes = item.getLong("unpacked_bytes"),
                            sha256 = item.getString("sha256").lowercase().also { require(SHA.matches(it)) { "bad checksum" } },
                            // Becomes a folder name.
                            version = item.getString("version").also { require(ID.matches(it)) { "bad version" } }
                        )
                    }
                }
            )
        }
    }
}
