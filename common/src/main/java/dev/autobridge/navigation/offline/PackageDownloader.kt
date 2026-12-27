package dev.autobridge.navigation.offline

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class DownloadError { NETWORK, SERVER, NO_SPACE, CHECKSUM, INSTALL }

class DownloadException(val error: DownloadError, message: String? = null) : IOException(message ?: error.name)

/** Why a download stopped without failing. */
class DownloadStopped : IOException("stopped")

/**
 * Fetches one package into [dir], continuing where an earlier attempt stopped. A partial file is
 * named after the checksum it should end up with, so it is never continued with another version.
 */
class PackageDownloader(
    private val dir: File,
    private val userAgent: String,
    private val freeBytes: () -> Long = { dir.usableSpace }
) {
    fun partial(item: RegionPackage) = File(dir, "${item.sha256}.part")

    fun leftovers(wanted: Set<File>): List<File> = dir.listFiles().orEmpty().filter { it !in wanted }

    /**
     * Blocking. Returns the verified file, which the caller deletes. [keepGoing] is asked between
     * blocks; answering false ends in [DownloadStopped] and keeps the part.
     */
    @Throws(IOException::class)
    fun fetch(item: RegionPackage, keepGoing: () -> Boolean, onProgress: (Long) -> Unit): File {
        dir.mkdirs()
        val part = partial(item)
        if (part.length() > item.bytes) part.delete()
        // The archive and what comes out of it are on the disk together for a moment.
        if (freeBytes() < item.bytes - part.length() + item.unpackedBytes + SPARE_BYTES) throw DownloadException(DownloadError.NO_SPACE)
        if (part.length() < item.bytes) download(item, part, keepGoing, onProgress)
        if (part.length() != item.bytes || sha256(part, keepGoing) != item.sha256) {
            part.delete()
            throw DownloadException(DownloadError.CHECKSUM)
        }
        return part
    }

    private fun download(item: RegionPackage, part: File, keepGoing: () -> Boolean, onProgress: (Long) -> Unit) {
        val have = part.length()
        val connection = URL(item.url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) connection.setRequestProperty("Range", "bytes=$have-")
            val status = connection.responseCode
            if (status != 200 && status != 206) throw DownloadException(DownloadError.SERVER, "HTTP $status")
            // A server without ranges sends the whole file again.
            var done = if (status == 206) have else 0L
            FileOutputStream(part, status == 206).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    onProgress(done)
                    while (true) {
                        if (!keepGoing()) throw DownloadStopped()
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > item.bytes) throw DownloadException(DownloadError.CHECKSUM, "longer than announced")
                        out.write(buffer, 0, read)
                        onProgress(done)
                    }
                }
            }
            if (done < item.bytes) throw DownloadException(DownloadError.NETWORK, "ended early")
        } catch (error: DownloadException) {
            throw error
        } catch (error: DownloadStopped) {
            throw error
        } catch (error: IOException) {
            throw DownloadException(if (freeBytes() < SPARE_BYTES / 4) DownloadError.NO_SPACE else DownloadError.NETWORK, error.message)
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File, keepGoing: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (!keepGoing()) throw DownloadStopped()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Left free for the rest of the phone. */
        const val SPARE_BYTES = 200L * 1024 * 1024
        private const val TIMEOUT_MS = 20_000
    }
}
